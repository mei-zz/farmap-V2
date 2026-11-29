import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";

export type MaturityStageCounts = Partial<Record<"UNRIPE" | "TURNING" | "RIPE" | "OVER_RIPE", number>>;
export type MaturityObservation = {
  cameraId?: string;
  cameraName?: string;
  stage?: string;
  reason?: string;
  capturedAt?: string;
  imageUrl?: string;
  source?: string;
  quality?: string;
  qualityScore?: number;
  confidence?: number;
  stageCounts?: MaturityStageCounts;
  visibleFruitCount?: number;
  status?: string;
  label?: string;
};
export type MaturityParcel = {
  fieldId?: string;
  name?: string;
  latitude?: number;
  longitude?: number;
  stage?: string;
  stageCounts?: MaturityStageCounts;
  confidence?: number;
  qualityScore?: number;
  cameraCount?: number;
  validCameraCount?: number;
  reason?: string;
  scope?: string;
  observations?: MaturityObservation[];
  path?: [number, number][];
  polygon?: [number, number][];
};
export type MaturityReport = {
  runId: string;
  farmId?: number;
  farmName?: string;
  mode?: "FARM" | "CAMERA" | "FIELD" | "IMAGE";
  kind?: string;
  topology?: string;
  observedAt?: string;
  parcels?: MaturityParcel[];
  summary?: string;
  status?: string;
  recommendations?: Array<string | { title?: string; detail?: string }>;
};
export type MaturityJob = {
  jobId: string;
  status: "RUNNING" | "COMPLETED" | "FAILED";
  farmId?: number;
  createdAt?: string;
  updatedAt?: string;
  progress?: {
    total: number;
    processed: number;
    captured: number;
    valid: number;
    samples?: MaturityObservation[];
  };
  report?: MaturityReport;
  error?: string;
};
export type MaturityEvaluationRequest = {
  scope: "CAMERA" | "FIELD" | "FARM";
  cameraIds?: string[];
  fieldId?: string;
};

const headers = () => ({ Authorization: `Bearer ${permanence.token.useToken()}` });
async function get<T>(url: string): Promise<T> {
  const response = await req.get<{ data?: T; msg?: string }>(url, headers());
  if (response.data == null) throw new Error(response.msg || "成熟度记录暂不可用");
  return response.data;
}
export const getMaturityRun = (runId: string) => get<MaturityReport>(`/api/maturity/runs/${encodeURIComponent(runId)}`);
export const loadMaturityRun = getMaturityRun;
export const getLatestMaturity = (farmId: number) => get<MaturityReport>(`/api/maturity/farms/${farmId}/latest`);
export const getMaturityRuns = (farmId: number) => get<MaturityReport[]>(`/api/maturity/farms/${farmId}/runs`);
export const stageLabel = (stage?: string) => ({ RIPE: "外观成熟", OVER_RIPE: "过熟", OVERRIPE: "过熟", TURNING: "转色中", UNRIPE: "未成熟", MIXED: "阶段混合", UNKNOWN: "无法判断" }[stage || "UNKNOWN"] || stage || "无法判断");

export async function evaluateMaturity(farmId: number, body: MaturityEvaluationRequest) {
  const response = await req.post<MaturityEvaluationRequest, { data?: { jobId?: string; status?: string }; msg?: string }>(
    `/api/maturity/farms/${farmId}/evaluate`,
    body,
    headers(),
  );
  const jobId = response.data?.jobId;
  if (!jobId) throw new Error(response.msg || "成熟度评估任务创建失败");
  return { jobId, status: response.data?.status || "RUNNING" };
}

export async function getMaturityJob(jobId: string): Promise<MaturityJob> {
  const response = await req.get<{ data?: MaturityJob; msg?: string }>(
    `/api/maturity/jobs/${encodeURIComponent(jobId)}`,
    headers(),
  );
  if (!response.data) throw new Error(response.msg || "成熟度评估进度暂不可用");
  return response.data;
}
