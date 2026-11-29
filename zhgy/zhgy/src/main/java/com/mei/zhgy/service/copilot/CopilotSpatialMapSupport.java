package com.mei.zhgy.service.copilot;

import com.mei.zhgy.service.camera.FarmCamera;
import com.mei.zhgy.service.camera.FarmCameraService;
import com.mei.zhgy.service.field.FarmField;
import com.mei.zhgy.service.map.FarmMapBoundaryPoint;
import com.mei.zhgy.service.map.FarmMapData;
import com.mei.zhgy.service.map.FarmMapDataService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** Shared spatial map payload builder and global/local intent matcher for Copilot tools and SSE scope cards. */
final class CopilotSpatialMapSupport {
    private static final int MAX_BOUNDARY_POINTS = 180;
    private static final int MAX_LOCATIONS = 50;
    private static final int MAX_CAMERAS = 80;

    private CopilotSpatialMapSupport() {}

    record SpatialCard(String componentType, String title, String blockKey, Map<String, Object> data, boolean hasAnyGeometry) {}

    record QueryScope(String focusScope, String fieldId, String cameraId, String partitionMode) {}

    static SpatialCard buildSpatialMapCard(
            Integer farmId,
            Long actorId,
            List<FarmField> authorizedFields,
            String requestedScope,
            String requestedFieldId,
            String requestedCameraId,
            String requestedPartitionMode,
            FarmMapDataService mapDataService,
            FarmCameraService cameraService) {
        List<FarmField> fields = authorizedFields == null ? List.of() : authorizedFields;
        FarmMapData mapData = mapDataService == null ? null : safely(() -> mapDataService.list(farmId, actorId));
        List<FarmCamera> rawCameras = cameraService == null ? List.of() : safelyList(() -> cameraService.list(farmId, actorId));

        List<Map<String, Object>> locations = fields.stream()
                .filter(item -> isValidCoord(item.getLongitude(), item.getLatitude()))
                .limit(MAX_LOCATIONS)
                .map(CopilotSpatialMapSupport::toLocationMap)
                .toList();

        List<List<Double>> boundary = mapData == null ? List.of() : downsampleBoundary(mapData.locations());
        List<Map<String, Object>> cameras = rawCameras.stream()
                .filter(cam -> isValidCoord(cam.longitude(), cam.latitude()))
                .limit(MAX_CAMERAS)
                .map(CopilotSpatialMapSupport::toCameraMap)
                .toList();

        FarmCamera matchedCamera = matchCamera(rawCameras, requestedCameraId);
        String candidateFieldId = requestedFieldId != null ? requestedFieldId
                : matchedCamera != null ? matchedCamera.fieldId() : null;
        FarmField matchedField = matchField(fields, candidateFieldId);

        String focusScope = resolveFocusScope(requestedScope, matchedCamera, matchedField);
        String resolvedFieldId = matchedField != null ? matchedField.getFieldId()
                : matchedCamera != null ? matchedCamera.fieldId() : null;
        String resolvedCameraId = matchedCamera != null ? matchedCamera.cameraId() : null;

        List<Double> center = resolveCenter(focusScope, matchedCamera, matchedField, mapData, locations, cameras, boundary);
        double zoom = "camera".equals(focusScope) ? 14D
                : "field".equals(focusScope) ? 12.5D
                : mapData != null && mapData.zoom() != null ? mapData.zoom().doubleValue() : 11D;

        String partitionMode = "fields".equalsIgnoreCase(requestedPartitionMode) ? "fields"
                : "cameras".equalsIgnoreCase(requestedPartitionMode) ? "cameras"
                : !cameras.isEmpty() ? "cameras" : "fields";

        String farmName = mapData != null && mapData.farmName() != null && !mapData.farmName().isBlank()
                ? mapData.farmName()
                : rawCameras.stream().map(FarmCamera::farmName).filter(n -> n != null && !n.isBlank()).findFirst().orElse(null);

        String title;
        String blockKey;
        if ("camera".equals(focusScope) && matchedCamera != null) {
            title = matchedCamera.name() + " · 空间定位";
            blockKey = "farm-map-" + farmId + "-cam-" + matchedCamera.cameraId();
        } else if ("field".equals(focusScope) && matchedField != null) {
            title = matchedField.getName() + " · 空间分布";
            blockKey = "farm-map-" + farmId + "-field-" + matchedField.getFieldId();
        } else {
            title = (farmName != null ? farmName + " · " : "") + "授权农场地块分布";
            blockKey = "farm-map-" + farmId;
        }

        Map<String, Object> data = new LinkedHashMap<>();
        if (farmId != null) data.put("farmId", farmId);
        if (farmName != null) data.put("farmName", farmName);
        data.put("focusScope", focusScope);
        data.put("partitionMode", partitionMode);
        data.put("zoom", zoom);
        if (center != null) data.put("center", center);
        if (resolvedFieldId != null) data.put("fieldId", resolvedFieldId);
        if (resolvedCameraId != null) data.put("cameraId", resolvedCameraId);
        data.put("locations", locations);
        if (!boundary.isEmpty()) data.put("boundary", boundary);
        if (!cameras.isEmpty()) data.put("cameras", cameras);

        boolean hasAnyGeometry = !locations.isEmpty() || !boundary.isEmpty() || !cameras.isEmpty();
        return new SpatialCard("FarmMapCard", title, blockKey, data, hasAnyGeometry);
    }

    static boolean hasSpatialTriggerCandidate(String query) {
        String lower = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) return false;
        return containsAny(lower, "农场地图", "地块地图", "空间地图", "全园地图", "全局地图", "局部地图",
                "地块位置", "地块分布", "片区分布", "片区划分", "微区分布", "微区划分",
                "摄像头位置", "摄像头分布", "监控分布", "监控位置", "地块在哪里", "农场位置",
                "在哪", "在哪里", "位置", "分布图");
    }

    static boolean isSpatialQuery(String query, List<FarmField> fields, List<FarmCamera> cameras) {
        String lower = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) return false;
        if (containsAny(lower, "农场地图", "地块地图", "空间地图", "全园地图", "全局地图", "局部地图",
                "地块位置", "地块分布", "片区分布", "片区划分", "微区分布", "微区划分",
                "摄像头位置", "摄像头分布", "监控分布", "监控位置", "地块在哪里", "农场位置")) {
            return true;
        }
        boolean asksWhere = containsAny(lower, "在哪", "在哪里", "位置", "分布图");
        if (!asksWhere) return false;
        return containsAny(lower, "摄像头", "球机", "监测区", "片区", "地块", "全园")
                || matchCameraInText(cameras, lower) != null
                || matchFieldInText(fields, lower) != null;
    }

    static SpatialCard resolveAndBuildFromQuery(
            String query,
            Integer farmId,
            Long actorId,
            String contextFieldId,
            List<FarmField> authorizedFields,
            FarmMapDataService mapDataService,
            FarmCameraService cameraService) {
        List<FarmCamera> farmCameras = cameraService == null ? List.of() : safelyList(() -> cameraService.list(farmId, actorId));
        if (!isSpatialQuery(query, authorizedFields, farmCameras)) {
            return null;
        }
        QueryScope scope = inferQueryScope(query, contextFieldId, authorizedFields, farmCameras);
        return buildSpatialMapCard(
                farmId, actorId, authorizedFields, scope.focusScope(), scope.fieldId(),
                scope.cameraId(), scope.partitionMode(), mapDataService, cameraService);
    }

    static QueryScope inferQueryScope(String query, String contextFieldId, List<FarmField> fields, List<FarmCamera> cameras) {
        String text = query == null ? "" : query.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        String partitionMode = containsAny(lower, "片区划分", "6区", "按片区", "地块划分") ? "fields"
                : containsAny(lower, "24路", "摄像头划分", "微区划分", "泰森") ? "cameras" : null;

        FarmCamera mentionedCamera = matchCameraInText(cameras, lower);
        if (mentionedCamera != null) {
            return new QueryScope("camera", mentionedCamera.fieldId(), mentionedCamera.cameraId(), partitionMode);
        }

        FarmField mentionedField = matchFieldInText(fields, lower);
        if (mentionedField != null) {
            return new QueryScope("field", mentionedField.getFieldId(), null, partitionMode);
        }

        boolean explicitGlobal = containsAny(lower, "全园", "农场地图", "全场", "全部", "全局", "分布图", "总览", "有哪些", "24路", "片区分布");
        boolean explicitLocal = containsAny(lower, "当前地块", "这个地块", "在哪", "在哪里", "位置在哪", "周边", "局部");
        if (!explicitGlobal && explicitLocal && contextFieldId != null && !contextFieldId.isBlank()) {
            return new QueryScope("field", contextFieldId, null, partitionMode);
        }
        return new QueryScope("farm", null, null, partitionMode);
    }

    private static String resolveFocusScope(String requestedScope, FarmCamera matchedCamera, FarmField matchedField) {
        if ("camera".equalsIgnoreCase(requestedScope) && matchedCamera != null) return "camera";
        if ("field".equalsIgnoreCase(requestedScope) && matchedField != null) return "field";
        if ("farm".equalsIgnoreCase(requestedScope)) return "farm";
        if (matchedCamera != null) return "camera";
        if (matchedField != null) return "field";
        return "farm";
    }

    private static Map<String, Object> toLocationMap(FarmField item) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", item.getFieldId());
        map.put("label", item.getName());
        map.put("latitude", item.getLatitude());
        map.put("longitude", item.getLongitude());
        if (item.getCrop() != null) map.put("crop", item.getCrop());
        if (item.getGrowthStage() != null) map.put("growthStage", item.getGrowthStage());
        if (item.getArea() != null) map.put("area", item.getArea());
        return map;
    }

    private static Map<String, Object> toCameraMap(FarmCamera cam) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("cameraId", cam.cameraId());
        map.put("serial", cam.serial());
        map.put("name", cam.name());
        if (cam.fieldId() != null) map.put("fieldId", cam.fieldId());
        if (cam.fieldName() != null) map.put("fieldName", cam.fieldName());
        map.put("longitude", cam.longitude());
        map.put("latitude", cam.latitude());
        if (cam.status() != null) map.put("status", cam.status());
        return map;
    }

    private static List<List<Double>> downsampleBoundary(List<FarmMapBoundaryPoint> points) {
        if (points == null || points.isEmpty()) return List.of();
        List<List<Double>> raw = new ArrayList<>(points.size());
        for (FarmMapBoundaryPoint pt : points) {
            if (isValidCoord(pt.longitude(), pt.latitude())) {
                raw.add(List.of(pt.longitude(), pt.latitude()));
            }
        }
        if (raw.size() <= MAX_BOUNDARY_POINTS) return raw;
        List<List<Double>> sampled = new ArrayList<>(MAX_BOUNDARY_POINTS);
        double step = (double) (raw.size() - 1) / (MAX_BOUNDARY_POINTS - 1);
        for (int i = 0; i < MAX_BOUNDARY_POINTS - 1; i++) {
            sampled.add(raw.get((int) Math.round(i * step)));
        }
        sampled.add(raw.get(raw.size() - 1));
        return sampled;
    }

    private static List<Double> resolveCenter(
            String focusScope,
            FarmCamera matchedCamera,
            FarmField matchedField,
            FarmMapData mapData,
            List<Map<String, Object>> locations,
            List<Map<String, Object>> cameras,
            List<List<Double>> boundary) {
        if ("camera".equals(focusScope) && matchedCamera != null && isValidCoord(matchedCamera.longitude(), matchedCamera.latitude())) {
            return List.of(matchedCamera.longitude(), matchedCamera.latitude());
        }
        if ("field".equals(focusScope) && matchedField != null && isValidCoord(matchedField.getLongitude(), matchedField.getLatitude())) {
            return List.of(matchedField.getLongitude(), matchedField.getLatitude());
        }
        List<Double> explicit = parseCenter(mapData == null ? null : mapData.center());
        if (explicit != null) return explicit;
        if (!locations.isEmpty()) {
            return averageCoordMap(locations, "longitude", "latitude");
        }
        if (!cameras.isEmpty()) {
            return averageCoordMap(cameras, "longitude", "latitude");
        }
        if (!boundary.isEmpty()) {
            double lng = 0D;
            double lat = 0D;
            for (List<Double> pt : boundary) {
                lng += pt.get(0);
                lat += pt.get(1);
            }
            return List.of(lng / boundary.size(), lat / boundary.size());
        }
        return null;
    }

    private static List<Double> averageCoordMap(List<Map<String, Object>> rows, String lngKey, String latKey) {
        double lng = 0D;
        double lat = 0D;
        int count = 0;
        for (Map<String, Object> row : rows) {
            if (row.get(lngKey) instanceof Number x && row.get(latKey) instanceof Number y) {
                lng += x.doubleValue();
                lat += y.doubleValue();
                count++;
            }
        }
        return count == 0 ? null : List.of(lng / count, lat / count);
    }

    private static List<Double> parseCenter(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.split(",");
        if (parts.length != 2) return null;
        try {
            double lng = Double.parseDouble(parts[0].trim());
            double lat = Double.parseDouble(parts[1].trim());
            return isValidCoord(lng, lat) ? List.of(lng, lat) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static FarmCamera matchCamera(List<FarmCamera> cameras, String key) {
        if (cameras == null || key == null || key.isBlank()) return null;
        String target = key.trim().toLowerCase(Locale.ROOT);
        for (FarmCamera cam : cameras) {
            if (equalsIgnoreCase(cam.cameraId(), target)
                    || equalsIgnoreCase(cam.serial(), target)
                    || equalsIgnoreCase(cam.name(), target)) {
                return cam;
            }
        }
        return null;
    }

    private static FarmField matchField(List<FarmField> fields, String key) {
        if (fields == null || key == null || key.isBlank()) return null;
        String target = key.trim().toLowerCase(Locale.ROOT);
        for (FarmField field : fields) {
            if (equalsIgnoreCase(field.getFieldId(), target) || equalsIgnoreCase(field.getName(), target)) {
                return field;
            }
            String name = field.getName() == null ? "" : field.getName().trim().toLowerCase(Locale.ROOT);
            if (!name.isEmpty() && name.startsWith(target + " ")) {
                return field;
            }
        }
        return null;
    }

    private static FarmCamera matchCameraInText(List<FarmCamera> cameras, String lowerQuery) {
        if (cameras == null || lowerQuery.isEmpty()) return null;
        for (FarmCamera cam : cameras) {
            String serial = cam.serial() == null ? "" : cam.serial().trim().toLowerCase(Locale.ROOT);
            String cameraId = cam.cameraId() == null ? "" : cam.cameraId().trim().toLowerCase(Locale.ROOT);
            String name = cam.name() == null ? "" : cam.name().trim().toLowerCase(Locale.ROOT);
            if ((!serial.isEmpty() && lowerQuery.contains(serial))
                    || (!cameraId.isEmpty() && lowerQuery.contains(cameraId))
                    || (name.length() >= 2 && lowerQuery.contains(name))) {
                return cam;
            }
        }
        return null;
    }

    private static FarmField matchFieldInText(List<FarmField> fields, String lowerQuery) {
        if (fields == null || lowerQuery.isEmpty()) return null;
        for (FarmField field : fields) {
            String name = field.getName() == null ? "" : field.getName().trim().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) continue;
            if (lowerQuery.contains(name)) return field;
            String[] parts = name.split("\\s+");
            if (parts.length > 0 && parts[0].length() >= 3 && lowerQuery.contains(parts[0])) {
                return field;
            }
        }
        return null;
    }

    private static boolean equalsIgnoreCase(String a, String lowerB) {
        return a != null && a.trim().toLowerCase(Locale.ROOT).equals(lowerB);
    }

    private static boolean isValidCoord(Double lng, Double lat) {
        return lng != null && lat != null && Double.isFinite(lng) && Double.isFinite(lat)
                && Math.abs(lng) <= 180D && Math.abs(lat) <= 90D;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String needle : needles) {
            if (haystack.contains(needle.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static <T> T safely(Supplier<T> supplier) {
        try {
            return supplier.get();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static <T> List<T> safelyList(Supplier<List<T>> supplier) {
        try {
            List<T> result = supplier.get();
            return result == null ? List.of() : result;
        } catch (RuntimeException ignored) {
            return List.of();
        }
    }
}
