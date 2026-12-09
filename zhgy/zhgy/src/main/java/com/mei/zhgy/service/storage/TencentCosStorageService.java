package com.mei.zhgy.service.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mei.zhgy.service.camera.FarmCamera;
import com.qcloud.cos.COSClient;
import com.qcloud.cos.ClientConfig;
import com.qcloud.cos.auth.BasicCOSCredentials;
import com.qcloud.cos.auth.COSCredentials;
import com.qcloud.cos.exception.CosServiceException;
import com.qcloud.cos.http.HttpMethodName;
import com.qcloud.cos.model.AbortMultipartUploadRequest;
import com.qcloud.cos.model.COSObject;
import com.qcloud.cos.model.COSObjectSummary;
import com.qcloud.cos.model.CompleteMultipartUploadRequest;
import com.qcloud.cos.model.CopyObjectRequest;
import com.qcloud.cos.model.DeleteObjectsRequest;
import com.qcloud.cos.model.InitiateMultipartUploadRequest;
import com.qcloud.cos.model.InitiateMultipartUploadResult;
import com.qcloud.cos.model.ListObjectsRequest;
import com.qcloud.cos.model.ObjectListing;
import com.qcloud.cos.model.ObjectMetadata;
import com.qcloud.cos.model.PartETag;
import com.qcloud.cos.model.PutObjectRequest;
import com.qcloud.cos.model.PutObjectResult;
import com.qcloud.cos.model.StorageClass;
import com.qcloud.cos.model.UploadPartRequest;
import com.qcloud.cos.model.UploadPartResult;
import com.qcloud.cos.region.Region;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.annotation.PreDestroy;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Server-side Tencent COS boundary for camera frames, diagnosis images, and
 * user-uploaded agent documents (STS scoped upload, multipart resumable relay,
 * HeadObject <=20MB verification, signed reads, and batch prefix deletion).
 * SecretId/SecretKey never leave the backend.
 */
@Service
public class TencentCosStorageService {
    private static final Logger log = LoggerFactory.getLogger(TencentCosStorageService.class);
    private static final long MAX_IMAGE_SIZE = 10 * 1024 * 1024L;
    public static final long MAX_USER_DOC_BYTES = 20L * 1024L * 1024L; // 20 MiB
    public static final long MAX_PART_BYTES = 2L * 1024L * 1024L;      // 2 MiB per chunk

    @Value("${tencent-cos.enabled:false}")
    private boolean enabled;

    @Value("${tencent-cos.secret-id:}")
    private String secretId;

    @Value("${tencent-cos.secret-key:}")
    private String secretKey;

    @Value("${tencent-cos.region:}")
    private String region;

    @Value("${tencent-cos.bucket:}")
    private String bucket;

    @Value("${tencent-cos.public-base-url:}")
    private String publicBaseUrl;

    @Value("${tencent-cos.prefix:farmap/diagnosis}")
    private String prefix;

    @Value("${farmap.doc-upload.local-fallback-dir:${user.home}/.farmap/user-docs-cos-fallback}")
    private String localFallbackDir = defaultLocalFallbackDir();

    @Value("${zhgy.jwt.user-secret-key:${JWT_SECRET_KEY:farmap-local-media-blob-signing-v2}}")
    private String localBlobSigningSecret = "farmap-local-media-blob-signing-v2";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient stsHttp = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile COSClient client;

    public boolean configured() {
        return enabled && !blank(secretId) && !blank(secretKey) && !blank(region) && !blank(bucket);
    }

    public String getBucket() { return bucket; }
    public String getRegion() { return region; }

    public UploadResult upload(MultipartFile file, FarmCamera camera) throws IOException {
        validate(file);
        if (!configured()) {
            throw new IllegalStateException("腾讯云 COS 尚未配置，请在本机 .env 填写 TENCENT_COS_SECRET_ID 和 TENCENT_COS_SECRET_KEY");
        }

        String extension = "image/png".equalsIgnoreCase(file.getContentType()) ? ".png" : ".jpg";
        String fieldSegment = safeSegment(camera.fieldId(), "unassigned-field");
        String key = trimSlashes(prefix) + "/farm-" + camera.farmId()
                + "/" + fieldSegment + "/" + LocalDate.now(ZoneOffset.UTC)
                + "/camera-" + safeSegment(camera.serial(), "unknown") + "-" + UUID.randomUUID() + extension;
        return put(file, key);
    }

    /**
     * Uploads a server-side camera frame (remote capture or headless preview
     * frame) so the vision model receives a stable, signed image URL.
     */
    public UploadResult uploadFrame(byte[] bytes, FarmCamera camera) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_IMAGE_SIZE) {
            throw new IllegalArgumentException("监控画面为空或超过 10MB");
        }
        if (!configured()) {
            throw new IllegalStateException("腾讯云 COS 尚未配置");
        }
        boolean png = isPng(bytes);
        String extension = png ? ".png" : ".jpg";
        String contentType = png ? "image/png" : "image/jpeg";
        String fieldSegment = safeSegment(camera.fieldId(), "unassigned-field");
        String key = trimSlashes(prefix) + "/farm-" + camera.farmId()
                + "/" + fieldSegment + "/" + LocalDate.now(ZoneOffset.UTC)
                + "/camera-" + safeSegment(camera.serial(), "unknown") + "-" + UUID.randomUUID() + extension;

        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(contentType);
        metadata.setContentLength(bytes.length);
        metadata.setCacheControl("public,max-age=86400");
        try (var input = new ByteArrayInputStream(bytes)) {
            PutObjectRequest request = new PutObjectRequest(bucket, key, input, metadata);
            PutObjectResult result = getClient().putObject(request);
            if (result == null) throw new IllegalStateException("腾讯云 COS 未返回上传结果");
        }
        return new UploadResult(key, buildReadUrl(key));
    }

    /**
     * Uploads a user-selected field image.
     */
    public UploadResult uploadDiagnosis(MultipartFile file, Integer farmId, String fieldId,
                                        String pointId, String cameraId) throws IOException {
        validate(file);
        if (!configured()) {
            throw new IllegalStateException("腾讯云 COS 尚未配置，请在本机 .env 填写 TENCENT_COS_SECRET_ID 和 TENCENT_COS_SECRET_KEY");
        }
        String extension = "image/png".equalsIgnoreCase(file.getContentType()) ? ".png" : ".jpg";
        String farmSegment = safeSegment(farmId == null ? null : String.valueOf(farmId), "unknown-farm");
        String fieldSegment = safeSegment(fieldId, "unassigned-field");
        String cameraSegment = safeSegment(cameraId, "manual-upload");
        String pointSegment = safeSegment(pointId, "unassigned-point");
        String key = trimSlashes(prefix) + "/farm-" + farmSegment + "/" + fieldSegment
                + "/point-" + pointSegment + "/" + LocalDate.now(ZoneOffset.UTC)
                + "/" + cameraSegment + "-" + UUID.randomUUID() + extension;
        return put(file, key);
    }

    // ===================== User Document Storage, STS & Multipart =====================

    /**
     * Issues a 10-minute Tencent Cloud CAM STS temporary credential scoped strictly
     * to a single COS objectKey with cos:content-length enforcement.
     */
    public ScopedStsCredentials issueScopedUploadCredentials(String objectKey, long maxSingleRequestBytes, boolean multipart) {
        if (!configured()) {
            return null;
        }
        String cleanKey = trimLeadingSlash(objectKey);
        long boundedBytes = Math.max(1L, Math.min(multipart ? MAX_PART_BYTES : MAX_USER_DOC_BYTES, maxSingleRequestBytes));
        String appId = extractAppId(bucket);
        if (blank(appId)) {
            log.warn("Cannot extract AppId from COS bucket '{}' for STS policy", bucket);
            return null;
        }
        try {
            List<String> actions = multipart
                    ? List.of(
                    "name/cos:InitiateMultipartUpload",
                    "name/cos:ListParts",
                    "name/cos:UploadPart",
                    "name/cos:CompleteMultipartUpload",
                    "name/cos:AbortMultipartUpload")
                    : List.of("name/cos:PutObject", "name/cos:PostObject");

            Map<String, Object> statement = new LinkedHashMap<>();
            statement.put("effect", "allow");
            statement.put("action", actions);
            statement.put("resource", List.of("qcs::cos:" + region + ":uid/" + appId + ":" + bucket + "/" + cleanKey));
            if (!multipart) {
                statement.put("condition", Map.of(
                        "numeric_less_than_equal", Map.of("cos:content-length", boundedBytes)
                ));
            }
            Map<String, Object> policyObj = new LinkedHashMap<>();
            policyObj.put("version", "2.0");
            policyObj.put("statement", List.of(statement));
            String policyJson = objectMapper.writeValueAsString(policyObj);

            long durationSeconds = 600L; // 10 minutes
            Map<String, Object> payloadMap = new LinkedHashMap<>();
            payloadMap.put("Name", "farmap-doc-up-" + UUID.randomUUID().toString().substring(0, 8));
            payloadMap.put("Policy", URLEncoder.encode(policyJson, StandardCharsets.UTF_8));
            payloadMap.put("DurationSeconds", durationSeconds);
            String payload = objectMapper.writeValueAsString(payloadMap);

            String host = "sts.tencentcloudapi.com";
            String service = "sts";
            String action = "GetFederationToken";
            String version = "2018-08-13";
            long timestamp = Instant.now().getEpochSecond();
            String date = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)
                    .format(Instant.ofEpochSecond(timestamp));

            String canonicalHeaders = "content-type:application/json; charset=utf-8\nhost:" + host
                    + "\nx-tc-action:" + action.toLowerCase() + "\n";
            String signedHeaders = "content-type;host;x-tc-action";
            String canonicalRequest = "POST\n/\n\n" + canonicalHeaders + "\n" + signedHeaders + "\n" + sha256Hex(payload);
            String credentialScope = date + "/" + service + "/tc3_request";
            String stringToSign = "TC3-HMAC-SHA256\n" + timestamp + "\n" + credentialScope + "\n" + sha256Hex(canonicalRequest);

            byte[] secretDate = hmacSha256(("TC3" + secretKey).getBytes(StandardCharsets.UTF_8), date);
            byte[] secretService = hmacSha256(secretDate, service);
            byte[] secretSigning = hmacSha256(secretService, "tc3_request");
            String signature = bytesToHex(hmacSha256(secretSigning, stringToSign));
            String authorization = "TC3-HMAC-SHA256 Credential=" + secretId + "/" + credentialScope
                    + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://" + host + "/"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", authorization)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-TC-Action", action)
                    .header("X-TC-Timestamp", String.valueOf(timestamp))
                    .header("X-TC-Version", version)
                    .header("X-TC-Region", region)
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = stsHttp.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                log.warn("Tencent STS HTTP {}: {}", resp.statusCode(), truncate(resp.body(), 200));
                return null;
            }
            JsonNode root = objectMapper.readTree(resp.body()).path("Response");
            if (root.has("Error")) {
                log.warn("Tencent STS error: {}", root.path("Error").toString());
                return null;
            }
            JsonNode creds = root.path("Credentials");
            String tmpSecretId = creds.path("TmpSecretId").asText("");
            String tmpSecretKey = creds.path("TmpSecretKey").asText("");
            String sessionToken = creds.path("Token").asText("");
            long expiredTime = root.path("ExpiredTime").asLong(timestamp + durationSeconds);
            if (blank(tmpSecretId) || blank(tmpSecretKey) || blank(sessionToken)) {
                return null;
            }
            return new ScopedStsCredentials(
                    tmpSecretId, tmpSecretKey, sessionToken,
                    timestamp, expiredTime, bucket, region, cleanKey, boundedBytes, multipart
            );
        } catch (Exception ex) {
            log.warn("Failed to issue Tencent COS STS token: {}", ex.getMessage());
            return null;
        }
    }

    /** Initiates a Standard-storage multipart upload (COS or local fallback when COS disabled). */
    public String initiateMultipartUpload(String objectKey, String contentType) throws IOException {
        String cleanKey = trimLeadingSlash(objectKey);
        if (!configured()) {
            String uploadId = "local-up-" + UUID.randomUUID();
            Path partsDir = localPartsDir(uploadId);
            Files.createDirectories(partsDir);
            return uploadId;
        }
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(blank(contentType) ? "application/octet-stream" : contentType);
        metadata.setHeader("x-cos-storage-class", StorageClass.Standard.toString());
        InitiateMultipartUploadRequest req = new InitiateMultipartUploadRequest(bucket, cleanKey, metadata);
        InitiateMultipartUploadResult res = getClient().initiateMultipartUpload(req);
        return res.getUploadId();
    }

    /** Uploads one part (1-based partNumber, <= 2 MiB) into COS multipart or local fallback. */
    public String uploadMultipartPart(String objectKey, String uploadId, int partNumber, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_PART_BYTES) {
            throw new IllegalArgumentException("分块大小必须在 1B 至 2MB 之间");
        }
        String cleanKey = trimLeadingSlash(objectKey);
        if (!configured()) {
            Path partFile = localPartsDir(uploadId).resolve(String.format("part-%05d.bin", partNumber));
            Files.createDirectories(partFile.getParent());
            Files.write(partFile, bytes);
            return "\"" + sha256Hex(bytes).substring(0, 32) + "\"";
        }
        UploadPartRequest req = new UploadPartRequest()
                .withBucketName(bucket)
                .withKey(cleanKey)
                .withUploadId(uploadId)
                .withPartNumber(partNumber)
                .withInputStream(new ByteArrayInputStream(bytes))
                .withPartSize(bytes.length);
        UploadPartResult res = getClient().uploadPart(req);
        return res.getETag();
    }

    /** Completes a multipart upload (COS or local fallback). */
    public void completeMultipartUpload(String objectKey, String uploadId, List<UploadedPart> parts) throws IOException {
        String cleanKey = trimLeadingSlash(objectKey);
        List<UploadedPart> sorted = new ArrayList<>(parts);
        sorted.sort(Comparator.comparingInt(UploadedPart::partNumber));
        if (!configured()) {
            Path target = localObjectPath(cleanKey);
            Files.createDirectories(target.getParent());
            try (var out = Files.newOutputStream(target)) {
                for (UploadedPart p : sorted) {
                    Path partFile = localPartsDir(uploadId).resolve(String.format("part-%05d.bin", p.partNumber()));
                    if (!Files.exists(partFile)) {
                        throw new IOException("Missing local upload part " + p.partNumber());
                    }
                    out.write(Files.readAllBytes(partFile));
                }
            }
            deleteDirectoryQuietly(localPartsDir(uploadId));
            return;
        }
        List<PartETag> tags = sorted.stream()
                .map(p -> new PartETag(p.partNumber(), p.eTag()))
                .toList();
        CompleteMultipartUploadRequest req = new CompleteMultipartUploadRequest(bucket, cleanKey, uploadId, tags);
        getClient().completeMultipartUpload(req);
    }

    /** Aborts an incomplete multipart upload cleanly. */
    public void abortMultipartUpload(String objectKey, String uploadId) {
        if (blank(uploadId)) return;
        String cleanKey = trimLeadingSlash(objectKey);
        if (!configured()) {
            deleteDirectoryQuietly(localPartsDir(uploadId));
            return;
        }
        try {
            getClient().abortMultipartUpload(new AbortMultipartUploadRequest(bucket, cleanKey, uploadId));
        } catch (Exception ex) {
            log.debug("Abort multipart upload ignored for key={}: {}", cleanKey, ex.getMessage());
        }
    }

    /** Uploads raw bytes directly using Standard storage class (no early-deletion fee). */
    public UploadResult putBytes(String objectKey, byte[] bytes, String contentType) throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("上传内容为空");
        }
        String cleanKey = trimLeadingSlash(objectKey);
        if (!configured()) {
            Path target = localObjectPath(cleanKey);
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
            return new UploadResult(cleanKey, buildLocalPseudoUrl(cleanKey));
        }
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(blank(contentType) ? "application/octet-stream" : contentType);
        metadata.setContentLength(bytes.length);
        metadata.setHeader("x-cos-storage-class", StorageClass.Standard.toString());
        try (var input = new ByteArrayInputStream(bytes)) {
            PutObjectRequest req = new PutObjectRequest(bucket, cleanKey, input, metadata);
            PutObjectResult res = getClient().putObject(req);
            if (res == null) throw new IllegalStateException("腾讯云 COS 未返回上传结果");
        }
        return new UploadResult(cleanKey, generateSignedGetUrl(cleanKey, Duration.ofHours(2)));
    }

    /** Layer-3 server-side HeadObject size check. Returns -1 if object does not exist. */
    public long headObjectContentLength(String objectKey) {
        String cleanKey = trimLeadingSlash(objectKey);
        if (!configured()) {
            Path target = resolveExistingLocalPath(cleanKey);
            try {
                return Files.exists(target) ? Files.size(target) : -1L;
            } catch (IOException ex) {
                return -1L;
            }
        }
        try {
            ObjectMetadata meta = getClient().getObjectMetadata(bucket, cleanKey);
            return meta == null ? -1L : meta.getContentLength();
        } catch (CosServiceException ex) {
            if (ex.getStatusCode() == 404) return -1L;
            throw ex;
        }
    }

    /** Reads object bytes with a strict upper bound to prevent memory exhaustion. */
    public byte[] getObjectBytes(String objectKey, long maxBytes) throws IOException {
        String cleanKey = trimLeadingSlash(objectKey);
        long limit = Math.max(1L, Math.min(MAX_USER_DOC_BYTES, maxBytes));
        if (!configured()) {
            Path target = resolveExistingLocalPath(cleanKey);
            if (!Files.exists(target)) throw new IOException("Local object not found: " + cleanKey);
            long size = Files.size(target);
            if (size > limit) throw new IOException("Object exceeds maxBytes limit: " + size);
            return Files.readAllBytes(target);
        }
        try (COSObject obj = getClient().getObject(bucket, cleanKey);
             InputStream in = obj.getObjectContent()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > limit) {
                    throw new IOException("COS object exceeds maxBytes limit: " + total);
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** Copies an object within the same bucket (used when promoting ephemeral -> users/{uid}/docs/{docId}/). */
    public void copyObject(String sourceKey, String destKey) throws IOException {
        String src = trimLeadingSlash(sourceKey);
        String dst = trimLeadingSlash(destKey);
        if (src.equals(dst)) return;
        if (!configured()) {
            Path srcPath = resolveExistingLocalPath(src);
            Path dstPath = localObjectPath(dst);
            if (!Files.exists(srcPath)) throw new IOException("Source object missing: " + src);
            Files.createDirectories(dstPath.getParent());
            Files.copy(srcPath, dstPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        CopyObjectRequest req = new CopyObjectRequest(bucket, src, bucket, dst);
        getClient().copyObject(req);
    }

    /** Deletes a single object from COS (or local fallback, pruning empty parent dirs). */
    public void deleteObject(String objectKey) {
        if (blank(objectKey)) return;
        String cleanKey = trimLeadingSlash(objectKey);
        if (!configured()) {
            Path primaryRoot = resolveLocalFallbackRoot();
            Path target = resolveUnderRoot(primaryRoot, cleanKey);
            try {
                Files.deleteIfExists(target);
                pruneEmptyLocalParents(target.getParent(), primaryRoot);
            } catch (IOException ignored) { }
            if (isUsingDefaultFallbackDir()) {
                for (Path legacyRoot : legacyFallbackRoots(primaryRoot)) {
                    try {
                        Path legacyTarget = resolveUnderRoot(legacyRoot, cleanKey);
                        if (Files.deleteIfExists(legacyTarget)) {
                            pruneEmptyLocalParents(legacyTarget.getParent(), legacyRoot);
                        }
                    } catch (IOException | IllegalArgumentException ignored) { }
                }
            }
            return;
        }
        try {
            getClient().deleteObject(bucket, cleanKey);
        } catch (Exception ex) {
            log.warn("COS deleteObject failed for key={}: {}", cleanKey, ex.getMessage());
        }
    }

    /**
     * Batch physical deletion of all objects under a prefix via COS DeleteMultipleObjects
     * (never permits deleting empty prefix or system/reference/).
     */
    public int deletePrefix(String objectPrefix) {
        String cleanPrefix = trimLeadingSlash(objectPrefix);
        if (blank(cleanPrefix) || cleanPrefix.startsWith("system/") || !cleanPrefix.contains("/")) {
            throw new IllegalArgumentException("Refused unsafe COS prefix deletion: " + objectPrefix);
        }
        if (!cleanPrefix.endsWith("/")) cleanPrefix = cleanPrefix + "/";
        if (!configured()) {
            Path primaryRoot = resolveLocalFallbackRoot();
            int removed = deleteDirectoryCount(resolveUnderRoot(primaryRoot, cleanPrefix), primaryRoot);
            if (isUsingDefaultFallbackDir()) {
                for (Path legacyRoot : legacyFallbackRoots(primaryRoot)) {
                    try {
                        removed += deleteDirectoryCount(resolveUnderRoot(legacyRoot, cleanPrefix), legacyRoot);
                    } catch (IllegalArgumentException ignored) { }
                }
            }
            return removed;
        }
        int deleted = 0;
        ListObjectsRequest listReq = new ListObjectsRequest();
        listReq.setBucketName(bucket);
        listReq.setPrefix(cleanPrefix);
        listReq.setMaxKeys(1000);
        ObjectListing listing;
        do {
            listing = getClient().listObjects(listReq);
            List<DeleteObjectsRequest.KeyVersion> keys = new ArrayList<>();
            for (COSObjectSummary summary : listing.getObjectSummaries()) {
                keys.add(new DeleteObjectsRequest.KeyVersion(summary.getKey()));
            }
            if (!keys.isEmpty()) {
                DeleteObjectsRequest delReq = new DeleteObjectsRequest(bucket).withKeys(keys).withQuiet(true);
                getClient().deleteObjects(delReq);
                deleted += keys.size();
            }
            listReq.setMarker(listing.getNextMarker());
        } while (listing.isTruncated());
        return deleted;
    }

    /** Generates a short-lived signed GET URL for private COS objects. */
    public String generateSignedGetUrl(String key, Duration ttl) {
        if (blank(key)) return null;
        String cleanKey = trimLeadingSlash(key);
        if (!configured()) {
            return buildLocalPseudoUrl(cleanKey, ttl);
        }
        if (!blank(publicBaseUrl)) {
            return trimSlashes(publicBaseUrl) + "/" + cleanKey;
        }
        Duration effective = (ttl == null || ttl.isNegative() || ttl.isZero()) ? Duration.ofMinutes(30) : ttl;
        try {
            Date expires = Date.from(Instant.now().plus(effective));
            URL url = getClient().generatePresignedUrl(bucket, cleanKey, expires, HttpMethodName.GET);
            return url.toExternalForm();
        } catch (Exception error) {
            throw new IllegalStateException("腾讯云 COS 签名地址生成失败", error);
        }
    }

    private UploadResult put(MultipartFile file, String key) throws IOException {
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(file.getContentType());
        metadata.setContentLength(file.getSize());
        metadata.setCacheControl("public,max-age=86400");

        try (var input = file.getInputStream()) {
            PutObjectRequest request = new PutObjectRequest(bucket, key, input, metadata);
            PutObjectResult result = getClient().putObject(request);
            if (result == null) throw new IllegalStateException("腾讯云 COS 未返回上传结果");
        }
        return new UploadResult(key, buildReadUrl(key));
    }

    /** A stable bucket origin used by Diagnosis URL-boundary validation. */
    public String referenceBaseUrl() {
        if (!blank(publicBaseUrl)) return trimSlashes(publicBaseUrl);
        if (blank(bucket) || blank(region)) return "";
        return "https://" + bucket + ".cos." + region + ".myqcloud.com";
    }

    private String buildReadUrl(String key) {
        return generateSignedGetUrl(key, Duration.ofHours(2));
    }

    private COSClient getClient() {
        COSClient current = client;
        if (current != null) return current;
        synchronized (this) {
            if (client == null) {
                COSCredentials credentials = new BasicCOSCredentials(secretId, secretKey);
                ClientConfig config = new ClientConfig(new Region(region));
                config.setMaxConnectionsCount(20);
                config.setConnectionTimeout(10000);
                config.setSocketTimeout(30000);
                client = new COSClient(credentials, config);
            }
            return client;
        }
    }

    private void validate(MultipartFile file) {
        if (file == null || file.isEmpty()) throw new IllegalArgumentException("请提供一张监控画面");
        if (file.getSize() > MAX_IMAGE_SIZE) throw new IllegalArgumentException("监控画面不能超过 10MB");
        String contentType = file.getContentType();
        if (!("image/jpeg".equalsIgnoreCase(contentType) || "image/png".equalsIgnoreCase(contentType))) {
            throw new IllegalArgumentException("监控画面只支持 JPG/PNG");
        }
    }

    public static String defaultLocalFallbackDir() {
        String home = System.getProperty("user.home", ".");
        return Path.of(home, ".farmap", "user-docs-cos-fallback").toAbsolutePath().normalize().toString();
    }

    public Path resolveLocalFallbackRoot() {
        if (blank(localFallbackDir)) {
            return Path.of(defaultLocalFallbackDir());
        }
        String raw = localFallbackDir.trim();
        if (raw.startsWith("~/") || raw.startsWith("~\\")) {
            return Path.of(System.getProperty("user.home", "."), raw.substring(2)).toAbsolutePath().normalize();
        }
        return Path.of(raw).toAbsolutePath().normalize();
    }

    private boolean isUsingDefaultFallbackDir() {
        return blank(localFallbackDir) || resolveLocalFallbackRoot().equals(Path.of(defaultLocalFallbackDir()));
    }

    private List<Path> legacyFallbackRoots(Path primaryRoot) {
        List<Path> candidates = List.of(
                Path.of(".runtime/user-docs-cos-fallback").toAbsolutePath().normalize(),
                Path.of("zhgy/zhgy/.runtime/user-docs-cos-fallback").toAbsolutePath().normalize(),
                Path.of("../.runtime/user-docs-cos-fallback").toAbsolutePath().normalize()
        );
        List<Path> unique = new ArrayList<>();
        for (Path p : candidates) {
            if (!p.equals(primaryRoot) && !unique.contains(p) && Files.isDirectory(p)) {
                unique.add(p);
            }
        }
        return unique;
    }

    private Path resolveUnderRoot(Path root, String cleanKey) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(cleanKey).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Invalid object key path traversal");
        }
        return resolved;
    }

    private Path localObjectPath(String cleanKey) {
        return resolveUnderRoot(resolveLocalFallbackRoot(), cleanKey);
    }

    /**
     * Resolves an existing local blob under the primary stable absolute fallback directory,
     * falling back to legacy relative `.runtime/user-docs-cos-fallback` directories for
     * previously uploaded files when using the default configuration.
     */
    private Path resolveExistingLocalPath(String cleanKey) {
        Path primaryRoot = resolveLocalFallbackRoot();
        Path primary = resolveUnderRoot(primaryRoot, cleanKey);
        if (Files.exists(primary)) return primary;
        if (isUsingDefaultFallbackDir()) {
            for (Path legacyRoot : legacyFallbackRoots(primaryRoot)) {
                try {
                    Path legacy = resolveUnderRoot(legacyRoot, cleanKey);
                    if (Files.exists(legacy)) return legacy;
                } catch (IllegalArgumentException ignored) { }
            }
        }
        return primary;
    }

    private Path localPartsDir(String uploadId) {
        return localObjectPath("_multipart/" + safeSegment(uploadId, "unknown"));
    }

    private String buildLocalPseudoUrl(String cleanKey) {
        return buildLocalPseudoUrl(cleanKey, Duration.ofMinutes(15));
    }

    /**
     * Generates a short-lived HMAC-SHA256 signed local fallback URL so browser <img> tags
     * can load extracted document media without a custom JWT header while enforcing strict
     * owner-prefix isolation and expiration.
     */
    public String buildLocalPseudoUrl(String cleanKey, Duration ttl) {
        String normalized = trimLeadingSlash(cleanKey);
        Long uid = extractOwnerIdFromKey(normalized);
        long seconds = ttl == null ? 900L : Math.max(60L, Math.min(7200L, ttl.getSeconds()));
        long exp = Instant.now().getEpochSecond() + seconds;
        String base = "/api/v2/agentd/uploads/media-blob?key=" + URLEncoder.encode(normalized, StandardCharsets.UTF_8);
        if (uid == null) {
            return base;
        }
        String sig = signLocalMediaBlob(normalized, uid, exp);
        return base + "&uid=" + uid + "&exp=" + exp + "&sig=" + sig;
    }

    /** Constant-time verification for local media-blob query signature & owner-prefix boundary. */
    public boolean verifyLocalBlobSignature(String key, Long uid, Long exp, String sig) {
        if (blank(key) || uid == null || uid <= 0 || exp == null || blank(sig)) {
            return false;
        }
        String normalized = trimLeadingSlash(key);
        if (!normalized.startsWith("users/" + uid + "/") && !normalized.startsWith("ephemeral/" + uid + "/")) {
            return false;
        }
        if (exp < Instant.now().getEpochSecond()) {
            return false;
        }
        String expected = signLocalMediaBlob(normalized, uid, exp);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                sig.trim().toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
    }

    private String signLocalMediaBlob(String normalizedKey, long uid, long exp) {
        try {
            String secret = !blank(localBlobSigningSecret) ? localBlobSigningSecret
                    : (!blank(secretKey) ? secretKey : "farmap-local-media-blob-signing-v2");
            String msg = normalizedKey + "|" + uid + "|" + exp;
            return bytesToHex(hmacSha256(secret.getBytes(StandardCharsets.UTF_8), msg));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign local media blob URL", ex);
        }
    }

    private Long extractOwnerIdFromKey(String normalizedKey) {
        if (blank(normalizedKey)) return null;
        String[] parts = normalizedKey.split("/");
        if (parts.length >= 2 && ("users".equals(parts[0]) || "ephemeral".equals(parts[0]))) {
            try {
                long id = Long.parseLong(parts[1]);
                return id > 0 ? id : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private void deleteDirectoryQuietly(Path dir) {
        deleteDirectoryCount(dir, resolveLocalFallbackRoot());
    }

    private int deleteDirectoryCount(Path dir, Path rootBoundary) {
        if (dir == null || !Files.exists(dir)) return 0;
        int[] count = {0};
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    if (Files.isRegularFile(p)) count[0]++;
                    Files.deleteIfExists(p);
                } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
        pruneEmptyLocalParents(dir.getParent(), rootBoundary);
        return count[0];
    }

    /** N6: Recursively prunes empty parent folders strictly beneath the given root boundary after file deletion/promotion. */
    private void pruneEmptyLocalParents(Path startDir, Path rootBoundary) {
        if (startDir == null || rootBoundary == null) return;
        Path root = rootBoundary.toAbsolutePath().normalize();
        Path cur = startDir.toAbsolutePath().normalize();
        while (cur != null && cur.startsWith(root) && !cur.equals(root)) {
            if (!Files.exists(cur) || !Files.isDirectory(cur)) {
                cur = cur.getParent();
                continue;
            }
            try (var stream = Files.list(cur)) {
                if (stream.findAny().isPresent()) {
                    break;
                }
            } catch (IOException ex) {
                break;
            }
            try {
                Files.deleteIfExists(cur);
            } catch (IOException ex) {
                break;
            }
            cur = cur.getParent();
        }
    }

    private String extractAppId(String bucketName) {
        if (blank(bucketName)) return "";
        int idx = bucketName.lastIndexOf('-');
        if (idx <= 0 || idx >= bucketName.length() - 1) return "";
        String tail = bucketName.substring(idx + 1);
        return tail.matches("\\d+") ? tail : "";
    }

    private static String sha256Hex(String s) throws Exception {
        return sha256Hex(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return bytesToHex(md.digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static byte[] hmacSha256(byte[] key, String msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg.getBytes(StandardCharsets.UTF_8));
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private String safeSegment(String value, String fallback) {
        if (blank(value)) return fallback;
        return value.replaceAll("[^a-zA-Z0-9._-]", "-");
    }

    private String trimSlashes(String value) {
        return value == null ? "" : value.replaceAll("/+$", "").replaceAll("^/+", "");
    }

    private String trimLeadingSlash(String value) {
        return value == null ? "" : value.replaceAll("^/+", "");
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private boolean blank(String value) { return value == null || value.isBlank(); }

    private boolean isPng(byte[] bytes) {
        return bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A;
    }

    @PreDestroy
    public void close() {
        COSClient current = client;
        if (current != null) current.shutdown();
    }

    public record UploadResult(String objectKey, String url) {}
    public record UploadedPart(int partNumber, String eTag) {}
    public record ScopedStsCredentials(
            String tmpSecretId,
            String tmpSecretKey,
            String sessionToken,
            long startTime,
            long expiredTime,
            String bucket,
            String region,
            String objectKey,
            long maxBytes,
            boolean multipart
    ) {}
}
