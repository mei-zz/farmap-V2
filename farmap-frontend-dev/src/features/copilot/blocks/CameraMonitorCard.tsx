import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { ArrowUpRight, Camera, MapPin, RefreshCw, Sparkles, Video } from "lucide-react";
import VideoPlayer from "@/views/monitor/VideoPlayer";
import { getMonitorAccessToken, getMonitorPreview } from "@/views/monitor/monitorService";
import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import type { AgentUiBlock } from "../uiBlocks";

type Props = {
  block: AgentUiBlock;
  onPrompt: (message: string) => void;
  onOpenDetail?: (route: string) => void;
};

export function CameraMonitorCard({ block, onPrompt, onOpenDetail }: Props) {
  const cameras = useMemo(() => block.data?.cameras ?? [], [block.data?.cameras]);
  const [selectedId, setSelectedId] = useState<string | undefined>(block.data?.cameraId ?? cameras[0]?.cameraId);
  const activeCamera = useMemo(
    () => cameras.find((c) => c.cameraId === selectedId) ?? cameras[0],
    [cameras, selectedId],
  );

  const [accessToken, setAccessToken] = useState("");
  const [videoUrl, setVideoUrl] = useState("");
  const [videoLoading, setVideoLoading] = useState(false);
  const [videoError, setVideoError] = useState("");
  const [snapshotUrl, setSnapshotUrl] = useState("");
  const [capturing, setCapturing] = useState(false);
  const reqSeq = useRef(0);

  const loadLivePreview = useCallback(async (serial?: string) => {
    if (!serial) return;
    const ver = ++reqSeq.current;
    setVideoLoading(true);
    setVideoError("");
    setSnapshotUrl("");
    try {
      const tok = accessToken || (await getMonitorAccessToken()).accessToken;
      if (!accessToken && tok) setAccessToken(tok);
      const preview = await getMonitorPreview(tok, serial);
      if (reqSeq.current !== ver) return;
      setVideoUrl(preview.previewUrl);
      setVideoError("");
    } catch (err: unknown) {
      if (reqSeq.current !== ver) return;
      setVideoUrl("");
      setVideoError(err instanceof Error ? err.message : "当前摄像头实时视频流暂不可用，可尝试抓拍或前往监控大屏。");
    } finally {
      if (reqSeq.current === ver) setVideoLoading(false);
    }
  }, [accessToken]);

  useEffect(() => {
    if (!activeCamera) return;
    void loadLivePreview(activeCamera.serial);
  }, [activeCamera, loadLivePreview]);

  const handleCapture = async () => {
    if (!activeCamera || capturing) return;
    setCapturing(true);
    setVideoError("");
    try {
      const token = permanence.token.useToken();
      const res = await req.post<{ cameraId: string }, { code?: number; msg?: string; data?: { imageUrl?: string } }>(
        "/monitor/capture",
        { cameraId: activeCamera.cameraId },
        { Authorization: `Bearer ${token}` },
      );
      if (res.data?.imageUrl) {
        setSnapshotUrl(res.data.imageUrl);
      } else {
        setVideoError(res.msg || "抓拍暂未返回画面，请确认设备在线状态。");
      }
    } catch (err: unknown) {
      setVideoError(err instanceof Error ? err.message : "单帧抓拍暂不可用。");
    } finally {
      setCapturing(false);
    }
  };

  if (!cameras.length) {
    return (
      <div className="farmap-camera-card__empty">
        <Camera size={18} aria-hidden="true" />
        <span>当前农场暂无已登记的授权摄像头点位。</span>
      </div>
    );
  }

  return (
    <section className="farmap-camera-card" aria-label={block.title}>
      {activeCamera && (
        <div className="farmap-camera-card__current-bar">
          <strong>当前镜头：{activeCamera.name}</strong>
          <span>
            {activeCamera.fieldName ? `${activeCamera.fieldName} · ` : ""}序列号 {activeCamera.serial}
          </span>
        </div>
      )}
      <div className="farmap-camera-card__stage">
        <span className={`farmap-camera-card__live${videoUrl ? " is-live" : ""}`}>
          <i aria-hidden="true" />
          {videoUrl ? "LIVE 实时流" : snapshotUrl ? "实时抓拍" : videoLoading ? "正在连接…" : "待机"}
        </span>

        {snapshotUrl ? (
          <img src={snapshotUrl} alt={`${activeCamera?.name}抓拍画面`} className="farmap-camera-card__snapshot" />
        ) : videoUrl ? (
          <VideoPlayer videoUrl={videoUrl} />
        ) : (
          <div className="farmap-camera-card__placeholder">
            <Video size={26} aria-hidden="true" />
            <strong>{activeCamera?.name || "田间摄像头"}</strong>
            <span>{videoLoading ? `正在接入 ${activeCamera?.serial} 实时视频流…` : videoError || "点击下方按钮连接实时画面"}</span>
          </div>
        )}

        {activeCamera && (
          <div className="farmap-camera-card__meta-overlay">
            <span><Camera size={12} aria-hidden="true" /> {activeCamera.name}</span>
            <span>序列号：{activeCamera.serial}</span>
            {activeCamera.fieldName && <span><MapPin size={12} aria-hidden="true" /> {activeCamera.fieldName}</span>}
          </div>
        )}
      </div>

      <div className="farmap-camera-card__picker" role="tablist" aria-label="切换果园摄像头">
        {cameras.map((cam) => {
          const isActive = activeCamera?.cameraId === cam.cameraId;
          return (
            <button
              key={cam.cameraId}
              type="button"
              role="tab"
              aria-selected={isActive}
              className={`farmap-camera-card__chip${isActive ? " is-active" : ""}`}
              onClick={() => setSelectedId(cam.cameraId)}
            >
              <span>{cam.name}</span>
              {cam.fieldName && <small>{cam.fieldName}</small>}
            </button>
          );
        })}
      </div>

      <div className="farmap-camera-card__actions">
        <button type="button" disabled={videoLoading} onClick={() => void loadLivePreview(activeCamera?.serial)}>
          <RefreshCw size={12} aria-hidden="true" />
          刷新实时流
        </button>
        <button type="button" disabled={capturing} onClick={() => void handleCapture()}>
          <Camera size={12} aria-hidden="true" />
          {capturing ? "正在抓拍…" : "单帧抓拍"}
        </button>
        {activeCamera && (
          <button
            type="button"
            onClick={() => onPrompt(`请用摄像头 ${activeCamera.cameraId}（${activeCamera.name}）评估当前画面的果实成熟度与果园长势。`)}
          >
            <Sparkles size={12} aria-hidden="true" />
            AI 识别此画面
          </button>
        )}
        {onOpenDetail && (
          <button
            type="button"
            className="is-primary"
            onClick={() => onOpenDetail(activeCamera ? `/farm/map?cameraId=${encodeURIComponent(activeCamera.cameraId)}` : "/farm/map")}
          >
            进入空间监控大屏 <ArrowUpRight size={12} aria-hidden="true" />
          </button>
        )}
      </div>
    </section>
  );
}
