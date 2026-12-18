import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";

export interface MonitorAccessToken {
  accessToken: string;
  expiresAt: number;
}

interface AccessTokenResponse {
  code?: number;
  msg?: string;
  data?: MonitorAccessToken;
}

type PreviewPayload = {
  previewUrl?: string;
  playbackUrl?: string;
};

interface PreviewResponse {
  code?: number;
  msg?: string;
  data?: PreviewPayload | { data?: PreviewPayload };
}

export interface MonitorPreview {
  previewUrl: string;
  playbackUrl?: string;
}

export async function getMonitorAccessToken(): Promise<MonitorAccessToken> {
  const cached = permanence.accessToken.useAccessToken();
  if (cached && cached.accessToken && Date.now() < cached.expiresAt - 30_000) {
    return cached;
  }

  const authToken = permanence.token.useToken();
  const response = await req.get<AccessTokenResponse>(
    "/monitor/get-accesstoken",
    { Authorization: `Bearer ${authToken}` },
  );
  const accessToken = response.data;
  if (!accessToken?.accessToken) {
    throw new Error(response.msg || "摄像头服务尚未配置海康云凭据");
  }

  permanence.accessToken.setAccessToken(accessToken);
  return accessToken;
}

/**
 * Requests a short-lived, token-free in-app playback session for the camera.
 * The first argument is kept for backward compatibility with legacy callers;
 * only the camera device serial is sent to the backend.
 */
export async function getMonitorPreview(
  accessTokenOrSerial: string,
  deviceSerial?: string,
): Promise<MonitorPreview> {
  const serial = (deviceSerial ?? accessTokenOrSerial).trim();
  if (!serial) throw new Error("缺少摄像头序列号，无法接入实时画面");

  const authToken = permanence.token.useToken();
  const response = await req.get<PreviewResponse>(
    `/monitor/preview-session?deviceSerial=${encodeURIComponent(serial)}`,
    { Authorization: `Bearer ${authToken}` },
  );
  const raw = response.data;
  const preview = raw && "previewUrl" in raw
    ? raw
    : raw && "data" in raw
      ? raw.data
      : undefined;
  if (!preview?.previewUrl) {
    throw new Error(response.msg || "该摄像头暂时无法获取预览地址");
  }

  return {
    previewUrl: preview.previewUrl,
    playbackUrl: preview.playbackUrl,
  };
}
