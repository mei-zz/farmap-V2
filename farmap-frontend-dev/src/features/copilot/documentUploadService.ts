import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import { readServerSentEvents, requestUrl, type ServerSentEvent } from "@/utils/sse";

export const MAX_USER_DOC_BYTES = 20 * 1024 * 1024; // 20 MiB hard limit
export const ALLOWED_DOC_EXTENSIONS = [
  "pdf", "docx", "pptx", "txt", "md", "markdown", "jpg", "jpeg", "png", "webp",
] as const;

export type RequestedUploadMode = "AUTO" | "SESSION_ONLY" | "USER_OVERLAY";
export type DocumentTrack = "USER_OVERLAY" | "SESSION_ONLY";
export type DocumentLifecycleStatus =
  | "INITIATED"
  | "UPLOADING"
  | "FAST_READY"
  | "SESSION_READY"
  | "SESSION_MEDIA_READY"
  | "OCR_PROCESSING"
  | "OCR_DEGRADED"
  | "DEEP_PROCESSING"
  | "MEDIA_AND_KG_READY"
  | "OVERLAY_INDEXED"
  | "DELETING"
  | "DELETED"
  | "FAILED"
  | string;

/** Clean inline SVG fallback for broken or temporarily unavailable document/reference images. */
export const MEDIA_FALLBACK_SVG =
  "data:image/svg+xml;charset=utf-8," +
  encodeURIComponent(
    `<svg xmlns="http://www.w3.org/2000/svg" width="240" height="160" viewBox="0 0 240 160">` +
      `<rect width="240" height="160" rx="10" fill="#f1f5f3"/>` +
      `<rect x="88" y="42" width="64" height="48" rx="6" fill="none" stroke="#94a89d" stroke-width="2.2"/>` +
      `<circle cx="106" cy="58" r="5" fill="#94a89d"/>` +
      `<path d="M94 84 L112 66 L124 77 L134 68 L146 84" fill="none" stroke="#94a89d" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/>` +
      `<text x="120" y="114" text-anchor="middle" fill="#64748b" font-family="sans-serif" font-size="12">图片暂不可用</text>` +
    `</svg>`,
  );

export function formatTrackLabel(track?: string | null): string {
  if (track === "USER_OVERLAY") return "农事叠加层";
  if (track === "SESSION_ONLY") return "仅当前会话";
  return "文档处理中";
}

export function formatMediaTypeLabel(type?: string | null): string {
  const key = (type || "").toUpperCase();
  if (key === "PHOTO") return "实拍配图";
  if (key === "CHART") return "统计图表";
  if (key === "DIAGRAM") return "流程图/示意图";
  if (key === "TABLE") return "结构化表格";
  return "文档配图";
}

export function formatDocStatusMeta(
  doc: Pick<UserDocumentItem, "status" | "track" | "mediaCount" | "errorMessage">,
): { label: string; color: string; spinning?: boolean; needsRetry?: boolean } {
  const st = doc.status;
  const mediaSuffix = doc.mediaCount && doc.mediaCount > 0 ? ` · ${doc.mediaCount} 图/表` : "";
  if (st === "OVERLAY_INDEXED") {
    return { label: `图文与图谱已就绪${mediaSuffix}`, color: "success" };
  }
  if (st === "SESSION_READY") {
    return { label: "已就绪（仅当前会话）", color: "success" };
  }
  if (st === "SESSION_MEDIA_READY") {
    return { label: `图文已就绪（仅当前会话）${mediaSuffix}`, color: "success" };
  }
  if (st === "MEDIA_AND_KG_READY") {
    return doc.track === "SESSION_ONLY"
      ? { label: `图文已就绪（仅当前会话）${mediaSuffix}`, color: "success" }
      : { label: `图文与图谱已就绪${mediaSuffix}`, color: "success" };
  }
  if (st === "OCR_DEGRADED") {
    return { label: "扫描件 OCR 降级，待重试", color: "warning", needsRetry: true };
  }
  if (st === "OCR_PROCESSING") {
    return { label: "扫描件加速 OCR 中…", color: "gold", spinning: true };
  }
  if (st === "DEEP_PROCESSING") {
    return { label: "已可提问 · 后台解析配图与图谱中…", color: "processing", spinning: true };
  }
  if (st === "FAST_READY") {
    return doc.track === "USER_OVERLAY"
      ? { label: "已可提问 · 后台增强图文与图谱中…", color: "processing", spinning: true }
      : { label: "已就绪（仅当前会话）", color: "success" };
  }
  if (st === "DELETING") {
    return { label: "正在清理图谱与云端存储…", color: "warning", spinning: true };
  }
  if (st === "FAILED") {
    return { label: doc.errorMessage || "处理失败，可重试", color: "error", needsRetry: true };
  }
  return { label: "处理中…", color: "default", spinning: true };
}

/** Strips internal [PHOTO · 第N页] prefixes and deduplicates repeated document titles. */
export function sanitizeMediaText(raw?: string | null, docTitle?: string | null): string {
  if (!raw) return "";
  let s = raw
    .replace(/^\[(?:PHOTO|CHART|DIAGRAM|TABLE)\s*·\s*第\d+页\]\s*/i, "")
    .trim();
  if (docTitle && docTitle.trim()) {
    const cleanTitle = docTitle.trim();
    const escaped = cleanTitle.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    s = s.replace(new RegExp(`《${escaped}》[：:\\s]*《?${escaped}》?`, "g"), `《${cleanTitle}》`);
    s = s.replace(new RegExp(`(?:${escaped}\\s*){2,}`, "g"), `${cleanTitle} `);
    if (s === cleanTitle || s === `《${cleanTitle}》`) {
      return "";
    }
  }
  return s.replace(/\s+/g, " ").trim();
}

export interface UserDocMediaUnit {
  mediaId: string;
  docId: string;
  docTitle?: string;
  imageOrigin?: "USER_DOC_MEDIA" | string;
  scope?: DocumentTrack | string;
  mediaType: "PHOTO" | "CHART" | "DIAGRAM" | "TABLE" | string;
  cropScope?: string;
  pageNum: number;
  bboxJson?: string | null;
  labelCn?: string;
  sourceLabel?: string;
  captionText?: string | null;
  detailedDescription?: string | null;
  structuredDataJson?: string | null;
  imageUrl?: string | null;
  score?: number | null;
  width?: number | null;
  height?: number | null;
}

export interface UserDocumentItem {
  docId: string;
  ownerUserId?: number;
  sessionId?: string | null;
  fileName: string;
  contentType?: string;
  fileSize: number;
  sha256?: string;
  track: DocumentTrack;
  requestedMode?: RequestedUploadMode | string;
  domainClassification?: "AGRI_RELEVANT" | "NON_AGRI" | string | null;
  cropScope?: "plum" | "general_agri" | "none" | string;
  classificationConfidence?: number | null;
  classificationReason?: string | null;
  cosPrefix?: string;
  cosRawKey?: string;
  status: DocumentLifecycleStatus;
  fastReadyAt?: string | null;
  deepReadyAt?: string | null;
  pageCount?: number;
  chunkCount?: number;
  mediaCount?: number;
  isScanned?: boolean;
  errorMessage?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
  downloadUrl?: string | null;
  mediaUnits?: UserDocMediaUnit[];
}

export interface UploadInitResponse {
  instantHit: boolean;
  docId: string;
  document?: UserDocumentItem;
  message?: string;
  sessionId?: string;
  fileName?: string;
  fileSize?: number;
  contentType?: string;
  requestedMode?: RequestedUploadMode;
  maxFileBytes?: number;
  multipart?: boolean;
  chunkThresholdBytes?: number;
  chunkSizeBytes?: number;
  totalParts?: number;
  concurrency?: number;
  uploadId?: string | null;
  cosRawKey?: string;
  uploadStrategy?: string;
  relayPartUrlTemplate?: string;
  relayDirectUrl?: string;
  completeUrl?: string;
}

export interface UploadCompleteResponse {
  docId: string;
  status: DocumentLifecycleStatus;
  track: DocumentTrack;
  domainClassification?: string;
  cropScope?: string;
  classificationConfidence?: number;
  classificationStage?: string;
  classificationReason?: string;
  lockedToSessionOnly?: boolean;
  isScanned?: boolean;
  fastChunkCount?: number;
  asyncDeepQueued?: boolean;
  userHint?: string;
  document?: UserDocumentItem;
}

export interface UploadProgressState {
  phase: "HASHING" | "INIT" | "UPLOADING" | "COMPLETING" | "DONE";
  percent: number;
  loadedBytes: number;
  totalBytes: number;
  completedParts: number;
  totalParts: number;
  retryingPart?: number;
  resumed?: boolean;
}

export interface UserDocSsePayload {
  event?: string;
  docId?: string;
  status?: DocumentLifecycleStatus;
  track?: DocumentTrack;
  progressPct?: number;
  stageMessage?: string;
  message?: string;
  error?: string;
  document?: UserDocumentItem;
}

type ApiResult<T> = { code?: number; msg?: string; message?: string; data?: T };

type ResumeCheckpoint = {
  docId: string;
  uploadId?: string | null;
  chunkSizeBytes: number;
  totalParts: number;
  completedParts: Array<{ partNumber: number; eTag: string }>;
  updatedAt: number;
};

const RESUME_STORAGE_PREFIX = "farmap.doc-upload.resume.v1:";

function authHeaders(): Record<string, string> {
  return { Authorization: `Bearer ${permanence.token.useToken()}` };
}

export function validateUserDocFile(file: File): string | null {
  if (!file) return "请选择要上传的文件。";
  if (file.size <= 0) return "文件为空，无法上传。";
  if (file.size > MAX_USER_DOC_BYTES) {
    const mb = (file.size / (1024 * 1024)).toFixed(1);
    return `文件大小 ${mb} MB 超过 20 MB 硬限制，系统不允许上传超过 20 MB 的文档。`;
  }
  const dot = file.name.lastIndexOf(".");
  const ext = dot >= 0 ? file.name.slice(dot + 1).toLowerCase() : "";
  if (!ALLOWED_DOC_EXTENSIONS.includes(ext as (typeof ALLOWED_DOC_EXTENSIONS)[number])) {
    return "仅支持 PDF、DOCX、PPTX、TXT、Markdown 及 JPG/PNG/WEBP 文件。";
  }
  return null;
}

export function formatFileSize(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

/** Computes SHA-256 hex digest using native Web Crypto API (~50-150ms for 20MB). */
export async function computeFileSha256(file: File): Promise<string> {
  if (typeof crypto === "undefined" || !crypto.subtle) return "";
  const buffer = await file.arrayBuffer();
  const digest = await crypto.subtle.digest("SHA-256", buffer);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function resumeKey(sha256: string, fileSize: number, sessionId?: string): string {
  return `${RESUME_STORAGE_PREFIX}${sha256}:${fileSize}:${sessionId || "default"}`;
}

function readCheckpoint(key: string): ResumeCheckpoint | null {
  if (typeof window === "undefined") return null;
  try {
    const raw = window.localStorage.getItem(key);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as ResumeCheckpoint;
    // Expire resume checkpoint after 6 hours
    if (!parsed?.docId || Date.now() - parsed.updatedAt > 6 * 3600 * 1000) {
      window.localStorage.removeItem(key);
      return null;
    }
    return parsed;
  } catch {
    return null;
  }
}

function saveCheckpoint(key: string, cp: ResumeCheckpoint): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.setItem(key, JSON.stringify(cp));
  } catch { /* ignore storage quota */ }
}

function clearCheckpoint(key: string): void {
  if (typeof window === "undefined") return;
  try {
    window.localStorage.removeItem(key);
  } catch { /* ignore */ }
}

async function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, ms));
}

async function uploadPartWithRetry(
  docId: string,
  partNumber: number,
  blob: Blob,
  onRetry?: () => void,
  signal?: AbortSignal,
): Promise<{ partNumber: number; eTag: string }> {
  const maxAttempts = 4;
  let lastError: Error | undefined;
  for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
    if (signal?.aborted) throw new Error("上传已取消");
    try {
      const resp = await fetch(
        requestUrl(`/api/v2/agentd/uploads/${encodeURIComponent(docId)}/parts/${partNumber}`),
        {
          method: "PUT",
          headers: {
            "Content-Type": "application/octet-stream",
            ...authHeaders(),
          },
          body: blob,
          signal,
        },
      );
      if (!resp.ok) {
        let msg = `分块 #${partNumber} 上传失败（HTTP ${resp.status}）`;
        try {
          const errBody = await resp.json() as { message?: string; msg?: string };
          msg = errBody.message || errBody.msg || msg;
        } catch { /* keep msg */ }
        // Don't retry 4xx validation errors
        if (resp.status >= 400 && resp.status < 500 && resp.status !== 408 && resp.status !== 429) {
          throw new Error(msg);
        }
        throw new Error(msg);
      }
      const json = await resp.json() as ApiResult<{ partNumber: number; eTag: string }>;
      const eTag = json.data?.eTag;
      if (!eTag) throw new Error(`分块 #${partNumber} 未返回 ETag`);
      return { partNumber, eTag };
    } catch (err) {
      lastError = err instanceof Error ? err : new Error(String(err));
      if (signal?.aborted || attempt >= maxAttempts) break;
      onRetry?.();
      await sleep(Math.min(5000, 400 * Math.pow(2, attempt - 1)));
    }
  }
  throw lastError ?? new Error(`分块 #${partNumber} 上传失败`);
}

async function uploadSmallFileDirect(docId: string, file: File, signal?: AbortSignal): Promise<void> {
  const maxAttempts = 3;
  let lastError: Error | undefined;
  for (let attempt = 1; attempt <= maxAttempts; attempt += 1) {
    try {
      const resp = await fetch(
        requestUrl(`/api/v2/agentd/uploads/${encodeURIComponent(docId)}/direct`),
        {
          method: "PUT",
          headers: { "Content-Type": "application/octet-stream", ...authHeaders() },
          body: file,
          signal,
        },
      );
      if (!resp.ok) {
        let msg = `文件上传失败（HTTP ${resp.status}）`;
        try {
          const errBody = await resp.json() as { message?: string; msg?: string };
          msg = errBody.message || errBody.msg || msg;
        } catch { /* keep */ }
        throw new Error(msg);
      }
      return;
    } catch (err) {
      lastError = err instanceof Error ? err : new Error(String(err));
      if (signal?.aborted || attempt >= maxAttempts) break;
      await sleep(500 * attempt);
    }
  }
  throw lastError ?? new Error("文件上传失败");
}

/**
 * Full <=20MB resilient upload pipeline:
 * 1) Layer-1 size & extension validation
 * 2) Client SHA-256 preflight instant-dedup check
 * 3) Resumable chunked transfer (2MB threshold, 1-2MB parts, concurrency 3, exponential backoff, localStorage checkpoint)
 * 4) /complete -> Layer-3 HeadObject <=20MB verification + Fast Lane (1-3s) FAST_READY!
 */
export async function uploadUserDocument(
  file: File,
  options: {
    sessionId?: string;
    requestedMode?: RequestedUploadMode;
    onProgress?: (progress: UploadProgressState) => void;
    signal?: AbortSignal;
  } = {},
): Promise<UploadCompleteResponse> {
  const validationError = validateUserDocFile(file);
  if (validationError) throw new Error(validationError);

  const requestedMode = options.requestedMode ?? "AUTO";
  options.onProgress?.({
    phase: "HASHING",
    percent: 2,
    loadedBytes: 0,
    totalBytes: file.size,
    completedParts: 0,
    totalParts: 1,
  });

  const sha256 = await computeFileSha256(file);
  const cpKey = sha256 ? resumeKey(sha256, file.size, options.sessionId) : "";
  const existingCp = cpKey ? readCheckpoint(cpKey) : null;

  let docId = existingCp?.docId ?? "";
  let chunkSize = existingCp?.chunkSizeBytes ?? 1024 * 1024;
  let totalParts = existingCp?.totalParts ?? 1;
  let multipart = totalParts > 1;
  let concurrency = 3;
  const completedMap = new Map<number, string>();
  let resumed = false;

  if (existingCp && existingCp.completedParts.length > 0) {
    for (const p of existingCp.completedParts) completedMap.set(p.partNumber, p.eTag);
    resumed = true;
  } else {
    options.onProgress?.({
      phase: "INIT",
      percent: 5,
      loadedBytes: 0,
      totalBytes: file.size,
      completedParts: 0,
      totalParts: 1,
    });
    const initRes = await req.post<Record<string, unknown>, ApiResult<UploadInitResponse>>(
      "/api/v2/agentd/uploads/init",
      {
        fileName: file.name,
        fileSize: file.size,
        contentType: file.type || undefined,
        sha256: sha256 || undefined,
        sessionId: options.sessionId,
        requestedMode,
      },
      authHeaders(),
    );
    const initData = initRes.data;
    if (!initData || !initData.docId) {
      throw new Error(initRes.msg || initRes.message || "初始化文档上传失败");
    }
    if (initData.instantHit && initData.document) {
      options.onProgress?.({
        phase: "DONE",
        percent: 100,
        loadedBytes: file.size,
        totalBytes: file.size,
        completedParts: 1,
        totalParts: 1,
      });
      return {
        docId: initData.docId,
        status: initData.document.status,
        track: initData.document.track,
        domainClassification: initData.document.domainClassification ?? undefined,
        cropScope: initData.document.cropScope,
        classificationReason: initData.document.classificationReason ?? undefined,
        userHint: initData.message || "文件秒传命中，已就绪可直接提问。",
        document: initData.document,
      };
    }

    docId = initData.docId;
    multipart = Boolean(initData.multipart);
    chunkSize = Math.max(512 * 1024, initData.chunkSizeBytes ?? 1024 * 1024);
    totalParts = multipart ? Math.ceil(file.size / chunkSize) : 1;
    concurrency = Math.max(1, Math.min(4, initData.concurrency ?? 3));

    if (cpKey && multipart) {
      saveCheckpoint(cpKey, {
        docId,
        uploadId: initData.uploadId,
        chunkSizeBytes: chunkSize,
        totalParts,
        completedParts: [],
        updatedAt: Date.now(),
      });
    }
  }

  let uploadedPartsPayload: Array<{ partNumber: number; eTag: string }> = [];

  if (!multipart) {
    options.onProgress?.({
      phase: "UPLOADING",
      percent: 25,
      loadedBytes: 0,
      totalBytes: file.size,
      completedParts: 0,
      totalParts: 1,
    });
    await uploadSmallFileDirect(docId, file, options.signal);
    options.onProgress?.({
      phase: "UPLOADING",
      percent: 88,
      loadedBytes: file.size,
      totalBytes: file.size,
      completedParts: 1,
      totalParts: 1,
    });
  } else {
    // Queue pending parts for concurrency=3 resilient chunked upload
    const pendingParts: number[] = [];
    for (let p = 1; p <= totalParts; p += 1) {
      if (!completedMap.has(p)) pendingParts.push(p);
    }

    const reportPartProgress = (retryingPart?: number) => {
      const doneCount = completedMap.size;
      const approxBytes = Math.min(file.size, doneCount * chunkSize);
      const pct = Math.min(90, Math.max(8, Math.round(8 + (doneCount / Math.max(1, totalParts)) * 82)));
      options.onProgress?.({
        phase: "UPLOADING",
        percent: pct,
        loadedBytes: approxBytes,
        totalBytes: file.size,
        completedParts: doneCount,
        totalParts,
        retryingPart,
        resumed,
      });
    };

    reportPartProgress();

    let cursor = 0;
    const workers = Array.from({ length: Math.min(concurrency, Math.max(1, pendingParts.length)) }, async () => {
      while (cursor < pendingParts.length) {
        const partNum = pendingParts[cursor];
        cursor += 1;
        const start = (partNum - 1) * chunkSize;
        const end = Math.min(file.size, start + chunkSize);
        const slice = file.slice(start, end);
        const uploaded = await uploadPartWithRetry(
          docId,
          partNum,
          slice,
          () => reportPartProgress(partNum),
          options.signal,
        );
        completedMap.set(uploaded.partNumber, uploaded.eTag);
        if (cpKey) {
          saveCheckpoint(cpKey, {
            docId,
            uploadId: existingCp?.uploadId,
            chunkSizeBytes: chunkSize,
            totalParts,
            completedParts: Array.from(completedMap.entries()).map(([partNumber, eTag]) => ({ partNumber, eTag })),
            updatedAt: Date.now(),
          });
        }
        reportPartProgress();
      }
    });

    await Promise.all(workers);
    uploadedPartsPayload = Array.from(completedMap.entries())
      .sort((a, b) => a[0] - b[0])
      .map(([partNumber, eTag]) => ({ partNumber, eTag }));
  }

  options.onProgress?.({
    phase: "COMPLETING",
    percent: 94,
    loadedBytes: file.size,
    totalBytes: file.size,
    completedParts: totalParts,
    totalParts,
  });

  const completeRes = await req.post<Record<string, unknown>, ApiResult<UploadCompleteResponse>>(
    `/api/v2/agentd/uploads/${encodeURIComponent(docId)}/complete`,
    {
      requestedMode,
      directCosUploaded: false,
      parts: uploadedPartsPayload,
    },
    authHeaders(),
  );
  if (cpKey) clearCheckpoint(cpKey);
  if (!completeRes.data) {
    throw new Error(completeRes.msg || completeRes.message || "文档入库校验失败");
  }
  options.onProgress?.({
    phase: "DONE",
    percent: 100,
    loadedBytes: file.size,
    totalBytes: file.size,
    completedParts: totalParts,
    totalParts,
  });
  return completeRes.data;
}

export async function listUserDocuments(params: {
  track?: "ALL" | "USER_OVERLAY" | "SESSION_ONLY";
  sessionId?: string;
} = {}): Promise<UserDocumentItem[]> {
  const qs = new URLSearchParams();
  if (params.track && params.track !== "ALL") qs.set("track", params.track);
  if (params.sessionId) qs.set("sessionId", params.sessionId);
  const suffix = qs.toString() ? `?${qs.toString()}` : "";
  const res = await req.get<ApiResult<UserDocumentItem[]>>(`/api/v2/agentd/uploads${suffix}`, authHeaders());
  return Array.isArray(res.data) ? res.data : [];
}

export async function getUserDocumentDetail(docId: string): Promise<UserDocumentItem> {
  const res = await req.get<ApiResult<UserDocumentItem>>(
    `/api/v2/agentd/uploads/${encodeURIComponent(docId)}`,
    authHeaders(),
  );
  if (!res.data) throw new Error(res.msg || "无法读取文档详情");
  return res.data;
}

export async function downgradeUserDocumentToSession(
  docId: string,
  sessionId?: string,
): Promise<{ docId: string; track: DocumentTrack; document?: UserDocumentItem }> {
  const res = await req.post<
    { sessionId?: string },
    ApiResult<{ docId: string; track: DocumentTrack; document?: UserDocumentItem }>
  >(
    `/api/v2/agentd/uploads/${encodeURIComponent(docId)}/downgrade-to-session`,
    { sessionId },
    authHeaders(),
  );
  if (!res.data) throw new Error(res.msg || "降级文档失败");
  return res.data;
}

export async function retryUserDocumentOcr(
  docId: string,
): Promise<{ docId: string; status: DocumentLifecycleStatus; message?: string; document?: UserDocumentItem }> {
  const res = await req.post<
    Record<string, never>,
    ApiResult<{ docId: string; status: DocumentLifecycleStatus; message?: string; document?: UserDocumentItem }>
  >(
    `/api/v2/agentd/uploads/${encodeURIComponent(docId)}/retry-ocr`,
    {},
    authHeaders(),
  );
  if (!res.data) throw new Error(res.msg || "重新触发 OCR 失败");
  return res.data;
}

export async function deleteUserDocument(docId: string): Promise<{
  docId: string;
  status: string;
  cosDeletedObjects?: number;
  removedKgEntities?: number;
  removedKgEdges?: number;
}> {
  const resp = await fetch(requestUrl(`/api/v2/agentd/uploads/${encodeURIComponent(docId)}`), {
    method: "DELETE",
    headers: authHeaders(),
  });
  if (!resp.ok) {
    let msg = `删除文档失败（HTTP ${resp.status}）`;
    try {
      const body = await resp.json() as { message?: string; msg?: string };
      msg = body.message || body.msg || msg;
    } catch { /* ignore */ }
    throw new Error(msg);
  }
  const json = await resp.json() as ApiResult<{
    docId: string;
    status: string;
    cosDeletedObjects?: number;
    removedKgEntities?: number;
    removedKgEdges?: number;
  }>;
  return json.data ?? { docId, status: "DELETED" };
}

/** Subscribes to authenticated SSE document processing notifications (with 10s backend heartbeat). */
export async function subscribeUserDocumentEvents(
  onEvent: (eventName: string, payload: UserDocSsePayload) => void,
  signal: AbortSignal,
): Promise<void> {
  const token = permanence.token.useToken();
  if (!token) return;
  try {
    const response = await fetch(requestUrl("/api/v2/agentd/uploads/events"), {
      method: "GET",
      headers: { Accept: "text/event-stream", ...authHeaders() },
      signal,
    });
    if (!response.ok) return;
    await readServerSentEvents(response, (sse: ServerSentEvent) => {
      if (sse.event === "heartbeat" || sse.event === "connected") return;
      const data = (sse.data && typeof sse.data === "object" ? sse.data : {}) as UserDocSsePayload;
      onEvent(sse.event || data.event || "update", data);
    });
  } catch {
    /* stream closed or aborted cleanly */
  }
}
