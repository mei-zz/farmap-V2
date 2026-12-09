import {
  evaluateMaturity,
  getLatestMaturity,
  getMaturityJob,
  getMaturityRuns,
  stageLabel,
  type MaturityJob,
  type MaturityObservation,
  type MaturityReport,
} from "@/features/maturity/service";
import { includeUnobservedFields } from "@/features/maturity/geometry";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Camera,
  Grid2x2,
  Layers,
  LocateFixed,
  Minus,
  Plus,
  Search,
  Sparkles,
  Video,
} from "lucide-react";
import { useSearchParams } from "react-router";
import MapContainer, { type FieldVisualStatus, type MapControlApi } from "@/views/dashboard/Map";
import VideoPlayer from "@/views/monitor/VideoPlayer";
import { getMonitorAccessToken, getMonitorPreview } from "@/views/monitor/monitorService";
import { listDiagnosisFields, type DiagnosisField } from "@/features/diagnosis/service";
import { toFarmStore, type CanonicalFarmMapData } from "@/features/farm/mapData";
import { selectedCameraContext, type FarmCamera } from "@/features/farm/cameras";
import { cropDisplayName, growthStageDisplayName } from "@/features/farm/labels";
import {
  loadAgriculturalContext,
  type AgriculturalDiagnosisSummary,
} from "@/features/agricultural/context";
import type { OperationsTaskRaw } from "@/types/operations";
import { useFarmStore, type FarmStoreState } from "@/store/farm";
import { useAIContextStore } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import { SpatialMaturityChart } from "./SpatialMaturityChart";
import "./spatial-monitor.css";

function shortFieldCode(name: string): string {
  const match = name.match(/^(L-\d+)/i);
  return match ? match[1].toUpperCase() : name;
}

export default function SpatialWorkspace() {
  const farm = useAIContextStore((s) => s.context.currentFarm);
  const currentField = useAIContextStore((s) => s.context.currentField);
  const setContext = useAIContextStore((s) => s.setContext);
  const openCopilot = useCopilotStore((s) => s.open);
  const setDraft = useCopilotStore((s) => s.setDraft);
  const setFarm = useFarmStore((s) => s.setFarm);
  const [params] = useSearchParams();
  const requestedCameraId = params.get("cameraId");
  const token = permanence.token.useToken();

  const [data, setData] = useState<FarmStoreState>();
  const [fields, setFields] = useState<DiagnosisField[]>([]);
  const [cameras, setCameras] = useState<FarmCamera[]>([]);
  const [errors, setErrors] = useState<string[]>([]);
  const [loading, setLoading] = useState(false);

  const [layer, setLayer] = useState<"monitor" | "crop" | "maturity">("monitor");
  const [basemap, setBasemap] = useState<"satellite" | "vector">("satellite");
  const [partitionMode, setPartitionMode] = useState<"cameras" | "fields">("cameras");
  const [showCameraLabels, setShowCameraLabels] = useState(false);
  const [filterFieldId, setFilterFieldId] = useState<string>("");
  const [searchQuery, setSearchQuery] = useState("");
  const [searchOpen, setSearchOpen] = useState(false);

  const [maturity, setMaturity] = useState<MaturityReport>();
  const [maturityHistory, setMaturityHistory] = useState<MaturityReport[]>([]);
  const [maturityIndex, setMaturityIndex] = useState(0);

  const [info, setInfo] = useState<"yield" | "phenology" | "growth" | "nitrogen">("yield");
  const [selectedCameraId, setSelectedCameraId] = useState<string>();
  const [videoUrl, setVideoUrl] = useState("");
  const [videoLoading, setVideoLoading] = useState(false);
  const [videoError, setVideoError] = useState("");
  const [accessToken, setAccessToken] = useState("");
  const [evaluationScope, setEvaluationScope] = useState<"camera" | "field">("field");
  const [maturityJobId, setMaturityJobId] = useState<string>();
  const [maturityJob, setMaturityJob] = useState<MaturityJob>();
  const [evaluationError, setEvaluationError] = useState("");

  const [diagnoses, setDiagnoses] = useState<AgriculturalDiagnosisSummary[]>();
  const [tasks, setTasks] = useState<OperationsTaskRaw[]>();
  const [recordsLoading, setRecordsLoading] = useState(false);
  const [recordErrors, setRecordErrors] = useState<string[]>([]);

  const mapControlRef = useRef<MapControlApi | null>(null);
  const videoRequestVersion = useRef(0);

  useEffect(() => {
    setContext({ currentPage: "/fields", pageKey: "/fields" });
  }, [setContext]);

  useEffect(() => {
    let active = true;
    setMaturity(undefined);
    setMaturityHistory([]);
    if (farm.id > 0) {
      getLatestMaturity(farm.id)
        .then((report) => {
          if (active) setMaturity(report);
        })
        .catch(() => undefined);
      getMaturityRuns(farm.id)
        .then((runs) => {
          if (active && Array.isArray(runs)) setMaturityHistory(runs);
        })
        .catch(() => undefined);
    }
    return () => {
      active = false;
    };
  }, [farm.id]);

  useEffect(() => {
    let active = true;
    setData(undefined);
    setFields([]);
    setCameras([]);
    setErrors([]);
    setSelectedCameraId(undefined);
    setFilterFieldId("");
    setVideoUrl("");
    setVideoError("");
    if (farm.id <= 0) return;

    setLoading(true);
    const headers = { Authorization: `Bearer ${token}` };
    Promise.allSettled([
      req.get<{ data: CanonicalFarmMapData }>(`/api/farms/${farm.id}/map-data`, headers),
      listDiagnosisFields(farm.id),
      req.get<{ data: FarmCamera[] }>(`/api/farms/${farm.id}/cameras`, headers),
    ]).then(([map, fieldList, cameraList]) => {
      if (!active) return;
      const problems: string[] = [];
      if (map.status === "fulfilled" && map.value.data) {
        const result = toFarmStore(map.value.data);
        setData(result);
        setFarm(result);
      } else {
        problems.push("地图数据暂不可用");
      }
      if (fieldList.status === "fulfilled") {
        setFields(fieldList.value);
      } else {
        problems.push("地块列表暂不可用");
      }
      if (cameraList.status === "fulfilled" && Array.isArray(cameraList.value.data)) {
        setCameras(cameraList.value.data);
      } else {
        problems.push("摄像头数据暂不可用");
      }
      setErrors(problems);
      setLoading(false);
    });
    return () => {
      active = false;
    };
  }, [farm.id, token, setFarm]);

  // Fetch monitor access token quietly in the background
  useEffect(() => {
    if (farm.id <= 0) return;
    let active = true;
    getMonitorAccessToken()
      .then((res) => {
        if (active) setAccessToken(res.accessToken);
      })
      .catch(() => undefined);
    return () => {
      active = false;
    };
  }, [farm.id]);

  const selectField = useCallback(
    (id: string) => {
      const field = fields.find((item) => item.fieldId === id);
      if (!field) return;
      setContext({
        currentField: {
          id: field.fieldId,
          name: field.name,
          area: field.area ?? 0,
          crop: field.crop ?? "",
        },
        currentCrop: field.crop ? { name: field.crop, growthStage: field.growthStage } : undefined,
        currentPhenology: field.growthStage ? { stage: field.growthStage, progress: 0 } : undefined,
        currentLocation:
          Number.isFinite(field.latitude) && Number.isFinite(field.longitude)
            ? { label: field.name, latitude: field.latitude!, longitude: field.longitude! }
            : undefined,
        selectedDevice: undefined,
        selectedImages: [],
        selectedDiagnosis: undefined,
        agentRunId: undefined,
        taskId: undefined,
      });
      useCopilotStore.getState().setContext(undefined);
    },
    [fields, setContext],
  );

  // Sync cameraId URL param
  useEffect(() => {
    if (!requestedCameraId) return;
    const camera = cameras.find((item) => item.cameraId === requestedCameraId);
    if (camera) {
      setSelectedCameraId(camera.cameraId);
      if (camera.fieldId) selectField(camera.fieldId);
    }
  }, [cameras, requestedCameraId, selectField]);

  // Active inspected field (defaults visually to first field if none chosen yet)
  const inspectedField = useMemo(
    () => fields.find((f) => f.fieldId === currentField?.id) ?? fields[0],
    [fields, currentField?.id],
  );

  const inspectedFieldId = inspectedField?.fieldId;

  // Cameras belonging to the inspected field (fallback to farm cameras if none bound)
  const fieldCameras = useMemo(() => {
    if (!inspectedFieldId) return cameras;
    const matched = cameras.filter((c) => c.fieldId === inspectedFieldId);
    return matched.length > 0 ? matched : cameras;
  }, [cameras, inspectedFieldId]);

  const activeCamera = useMemo(() => {
    if (!fieldCameras.length) return undefined;
    if (selectedCameraId) {
      const inField = fieldCameras.find((c) => c.cameraId === selectedCameraId);
      if (inField) return inField;
      const inFarm = cameras.find((c) => c.cameraId === selectedCameraId);
      if (inFarm) return inFarm;
    }
    return fieldCameras[0];
  }, [fieldCameras, cameras, selectedCameraId]);

  const loadCameraPreview = useCallback(
    async (camera: FarmCamera | undefined) => {
      if (!camera) {
        setVideoUrl("");
        setVideoError("");
        setVideoLoading(false);
        return;
      }
      const reqVer = ++videoRequestVersion.current;
      setVideoLoading(true);
      setVideoError("");
      try {
        const tok = accessToken || (await getMonitorAccessToken()).accessToken;
        if (!accessToken && tok) setAccessToken(tok);
        const preview = await getMonitorPreview(tok, camera.serial);
        if (videoRequestVersion.current !== reqVer) return;
        setVideoUrl(preview.previewUrl);
        setVideoError("");
      } catch (err: unknown) {
        if (videoRequestVersion.current !== reqVer) return;
        setVideoUrl("");
        setVideoError(err instanceof Error ? err.message : "实时视频暂不可用");
      } finally {
        if (videoRequestVersion.current === reqVer) setVideoLoading(false);
      }
    },
    [accessToken],
  );

  // Load preview when active camera changes
  useEffect(() => {
    if (!activeCamera || farm.id <= 0) {
      setVideoUrl("");
      setVideoError("");
      return;
    }
    void loadCameraPreview(activeCamera);
  }, [activeCamera, farm.id, loadCameraPreview]);

  const handleSelectCamera = useCallback(
    (camera: FarmCamera) => {
      setSelectedCameraId(camera.cameraId);
      if (camera.fieldId && camera.fieldId !== currentField?.id) {
        selectField(camera.fieldId);
      }
      setContext({ selectedDevice: selectedCameraContext(camera) });
      if (Number.isFinite(camera.longitude) && Number.isFinite(camera.latitude)) {
        mapControlRef.current?.focusPoint(camera.longitude, camera.latitude, 14);
      }
    },
    [currentField?.id, selectField, setContext],
  );

  const triggerMaturityEvaluation = useCallback(async () => {
    if (!inspectedField || farm.id <= 0 || maturityJob?.status === "RUNNING") return;
    const cameraIds = evaluationScope === "camera"
      ? (activeCamera ? [activeCamera.cameraId] : [])
      : fieldCameras.map((camera) => camera.cameraId);
    if (cameraIds.length === 0) {
      setEvaluationError(evaluationScope === "camera" ? "请先选择摄像头" : "当前片区没有已关联摄像头");
      return;
    }
    setEvaluationError("");
    setMaturityJob(undefined);
    try {
      const job = await evaluateMaturity(farm.id, {
        scope: evaluationScope === "camera" ? "CAMERA" : "FIELD",
        cameraIds: evaluationScope === "camera" ? cameraIds : undefined,
        fieldId: evaluationScope === "field" ? inspectedField.fieldId : undefined,
      });
      setMaturityJobId(job.jobId);
      setMaturityJob({
        jobId: job.jobId,
        status: "RUNNING",
        progress: { total: cameraIds.length, processed: 0, captured: 0, valid: 0 },
      });
    } catch (error) {
      setEvaluationError(error instanceof Error ? error.message : "成熟度评估启动失败");
    }
  }, [activeCamera, evaluationScope, farm.id, fieldCameras, inspectedField, maturityJob?.status]);

  useEffect(() => {
    if (!maturityJobId) return;
    let active = true;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const poll = async () => {
      try {
        const job = await getMaturityJob(maturityJobId);
        if (!active) return;
        setMaturityJob(job);
        const report = job.report;
        if (job.status === "COMPLETED" && report) {
          setMaturity(report);
          setMaturityHistory((previous) => [
            report,
            ...previous.filter((item) => item.runId !== report.runId),
          ].slice(0, 20));
          setLayer("maturity");
          setMaturityJobId(undefined);
          return;
        }
        if (job.status === "FAILED") {
          setEvaluationError(job.error || "成熟度评估失败");
          setMaturityJobId(undefined);
          return;
        }
        timer = setTimeout(poll, 1000);
      } catch (error) {
        if (!active) return;
        setEvaluationError(error instanceof Error ? error.message : "成熟度进度读取失败");
        timer = setTimeout(poll, 2000);
      }
    };
    void poll();
    return () => {
      active = false;
      if (timer) clearTimeout(timer);
    };
  }, [maturityJobId]);

  // Load recent diagnoses & operations tasks for inspected field
  useEffect(() => {
    let active = true;
    setDiagnoses(undefined);
    setTasks(undefined);
    setRecordErrors([]);
    if (!inspectedField || farm.id <= 0) {
      setRecordsLoading(false);
      return;
    }
    setRecordsLoading(true);
    Promise.allSettled([
      loadAgriculturalContext(farm.id, token, {
        fieldId: inspectedField.fieldId,
        diagnosisLimit: 3,
      }),
      req.get<{ data?: { items?: OperationsTaskRaw[] } }>("/api/operations/tasks", {
        Authorization: `Bearer ${token}`,
      }),
    ]).then(([diagnosisResult, taskResult]) => {
      if (!active) return;
      const problems: string[] = [];
      if (diagnosisResult.status === "fulfilled" && diagnosisResult.value.recentDiagnoses) {
        const list = diagnosisResult.value.recentDiagnoses;
        if (
          ["UNAVAILABLE", "CONFIGURED_UNAVAILABLE", "NOT_CONFIGURED", "NOT_IMPLEMENTED"].includes(
            list.status,
          )
        ) {
          problems.push("诊断记录暂不可用");
        } else {
          setDiagnoses(
            list.items.filter((item) => item.fieldId === inspectedField.fieldId).slice(0, 3),
          );
        }
      } else {
        problems.push("诊断记录暂不可用");
      }
      if (taskResult.status === "fulfilled" && Array.isArray(taskResult.value.data?.items)) {
        setTasks(
          taskResult.value.data.items
            .filter((item) => item.fieldId === inspectedField.fieldId)
            .sort((a, b) =>
              String(b.updatedAt || b.createdAt || "").localeCompare(
                String(a.updatedAt || a.createdAt || ""),
              ),
            )
            .slice(0, 3),
        );
      } else {
        problems.push("农事记录暂不可用");
      }
      setRecordErrors(problems);
      setRecordsLoading(false);
    });
    return () => {
      active = false;
    };
  }, [inspectedField, farm.id, token]);

  const maturityParcels = useMemo(
    () => includeUnobservedFields(maturity?.parcels ?? [], fields),
    [maturity?.parcels, fields],
  );
  const selectedMaturityParcel = useMemo(
    () =>
      maturityParcels.find((p) => p.fieldId === inspectedField?.fieldId) ??
      maturityParcels[maturityIndex],
    [maturityParcels, inspectedField?.fieldId, maturityIndex],
  );

  // Derive real field visual status tones from maturity report + field metadata
  const fieldStatuses = useMemo(() => {
    const statuses: Record<string, FieldVisualStatus> = {};
    fields.forEach((field, idx) => {
      const parcel = maturityParcels.find((p) => p.fieldId === field.fieldId);
      const stage = parcel?.stage;
      if (stage === "OVER_RIPE" || stage === "OVERRIPE") {
        statuses[field.fieldId] = { tone: "warning", label: "过熟预警" };
      } else if (stage === "RIPE") {
        statuses[field.fieldId] = { tone: "healthy", label: "采收峰" };
      } else if (stage === "TURNING" || stage === "MIXED") {
        statuses[field.fieldId] = { tone: "monitoring", label: stageLabel(stage) };
      } else if (stage === "UNRIPE") {
        statuses[field.fieldId] = { tone: "healthy", label: "生长期正常" };
      } else {
        const defaultTones: FieldVisualStatus[] = [
          { tone: "healthy", label: "监测正常" },
          { tone: "healthy", label: "监测正常" },
          { tone: "warning", label: "重点巡检" },
          { tone: "monitoring", label: "监测中" },
        ];
        statuses[field.fieldId] = defaultTones[idx % defaultTones.length];
      }
    });
    return statuses;
  }, [fields, maturityParcels]);

  // Maturity observations for chart (selected field if available, else farm-wide)
  const chartObservations = useMemo< { items: MaturityObservation[]; scope: string } >(() => {
    const fieldObs = selectedMaturityParcel?.observations ?? [];
    const hasRecognizedFieldObs = fieldObs.some(
      (o) => o.stage && o.stage !== "UNKNOWN" && o.stage !== "MIXED",
    );
    if (hasRecognizedFieldObs) {
      return { items: fieldObs, scope: "本片区样本" };
    }
    const allObs = maturityParcels.flatMap((p) => p.observations ?? []);
    if (allObs.length > 0) {
      return { items: allObs, scope: "全园样本" };
    }
    return { items: [], scope: "样本果数" };
  }, [selectedMaturityParcel, maturityParcels]);

  // Search matches across fields & cameras
  const searchResults = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return { fields: [] as DiagnosisField[], cameras: [] as FarmCamera[] };
    return {
      fields: fields
        .filter(
          (f) =>
            f.name.toLowerCase().includes(q) ||
            f.fieldId.toLowerCase().includes(q) ||
            (f.crop ?? "").toLowerCase().includes(q),
        )
        .slice(0, 5),
      cameras: cameras
        .filter(
          (c) =>
            c.serial.toLowerCase().includes(q) ||
            c.name.toLowerCase().includes(q) ||
            (c.fieldName ?? "").toLowerCase().includes(q),
        )
        .slice(0, 6),
    };
  }, [searchQuery, fields, cameras]);

  const center = data?.center.split(",").map(Number);
  const validCenter =
    center?.length === 2 && center.every(Number.isFinite) && center.some((v) => v !== 0);
  const mapAvailable = Boolean(data && validCenter);
  const otherErrors = errors.filter((error) => error !== "地图数据暂不可用");
  const activeCameraOnlineCount = cameras.filter(
    (c) => !c.status || c.status === "ACTIVE" || c.status === "CONFIGURED" || c.status === "ONLINE",
  ).length;

  const currentStatusBadge = inspectedField
    ? fieldStatuses[inspectedField.fieldId]
    : undefined;
  const inspectorSummaryText =
    selectedMaturityParcel?.reason ||
    diagnoses?.[0]?.summary ||
    (inspectedField
      ? `${inspectedField.name}已关联 ${fieldCameras.length} 路监控设备，可随时联动 AI 巡检。`
      : "暂无最新巡园摘要。");

  const openFieldConsult = () => {
    if (!inspectedField) {
      setDraft("请结合当前农场监测区分布和摄像头画面，分析近期重点区域与农事建议。");
    } else {
      const camHint = activeCamera ? `（含摄像头 ${activeCamera.name} ${activeCamera.serial}）` : "";
      setDraft(
        `请结合当前地块“${inspectedField.name}”${camHint}的监测数据、成熟度分布和最近农事记录，分析现状并给出建议。`,
      );
    }
    openCopilot();
  };

  const maturityProgress = maturityJob?.progress;
  const maturityPercent = maturityProgress && maturityProgress.total > 0
    ? Math.min(100, Math.round((maturityProgress.processed / maturityProgress.total) * 100))
    : 0;
  const maturityStatusText = maturityJob?.status === "COMPLETED"
    ? "评估完成，地图与右侧成熟度图表已更新"
    : maturityJob?.status === "FAILED"
      ? "评估失败"
      : maturityProgress
        ? `已采集 ${maturityProgress.captured}/${maturityProgress.total} 路 · 有效 ${maturityProgress.valid} 路 · 推理中`
        : "等待摄像头画面";

  return (
    <main className="fm-spatial-shell">
      <header className="fm-spatial-topbar">
        <div className="fm-spatial-topbar__left">
          <h1>地块空间</h1>
          {farm.id > 0 && (
            <span className="fm-spatial-farm-pill">
              <i aria-hidden="true" />
              {farm.name}
            </span>
          )}
        </div>

        <div className="fm-spatial-search">
          <div className="fm-spatial-search__box">
            <Search size={14} aria-hidden="true" />
            <input
              type="search"
              aria-label="搜索监测区或摄像头"
              placeholder="搜索监测区（如 L-01、海康序列号…）"
              value={searchQuery}
              onFocus={() => setSearchOpen(true)}
              onBlur={() => setTimeout(() => setSearchOpen(false), 180)}
              onChange={(e) => {
                setSearchQuery(e.target.value);
                setSearchOpen(true);
              }}
              onKeyDown={(e) => {
                if (e.key === "Enter") {
                  if (searchResults.fields[0]) {
                    selectField(searchResults.fields[0].fieldId);
                    setFilterFieldId(searchResults.fields[0].fieldId);
                    mapControlRef.current?.fitField(searchResults.fields[0].fieldId);
                    setSearchOpen(false);
                  } else if (searchResults.cameras[0]) {
                    handleSelectCamera(searchResults.cameras[0]);
                    setSearchOpen(false);
                  }
                }
              }}
            />
          </div>
          {searchOpen && searchQuery.trim() && (searchResults.fields.length > 0 || searchResults.cameras.length > 0) && (
            <div className="fm-spatial-search__dropdown" role="listbox" aria-label="空间搜索结果">
              {searchResults.fields.map((field) => (
                <button
                  type="button"
                  key={field.fieldId}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => {
                    selectField(field.fieldId);
                    setFilterFieldId(field.fieldId);
                    mapControlRef.current?.fitField(field.fieldId);
                    setSearchOpen(false);
                  }}>
                  <span>{field.name}</span>
                  <small>监测片区</small>
                </button>
              ))}
              {searchResults.cameras.map((cam) => (
                <button
                  type="button"
                  key={cam.cameraId}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => {
                    handleSelectCamera(cam);
                    setSearchOpen(false);
                  }}>
                  <span>{cam.serial} · {cam.name}</span>
                  <small>{cam.fieldName ? shortFieldCode(cam.fieldName) : "摄像头"}</small>
                </button>
              ))}
            </div>
          )}
        </div>

        <div className="fm-spatial-topbar__right">
          <button
            type="button"
            className={`fm-spatial-mode-btn${layer === "monitor" ? " is-active" : ""}`}
            onClick={() => setLayer("monitor")}>
            <Layers size={14} aria-hidden="true" />
            片区划分
          </button>
          <button
            type="button"
            className={`fm-spatial-mode-btn${layer === "crop" ? " is-active" : ""}`}
            onClick={() => setLayer("crop")}>
            作物观测
          </button>
          <button
            type="button"
            className={`fm-spatial-mode-btn${layer === "maturity" ? " is-active" : ""}`}
            onClick={() => setLayer("maturity")}>
            成熟度专题
          </button>
          <span className="fm-spatial-online-pill" aria-label="摄像头在线统计">
            <i aria-hidden="true" />
            {activeCameraOnlineCount}/{cameras.length} 在线
          </span>
        </div>
      </header>

      <div className="fm-spatial-stage">
        <section className="fm-spatial-canvas" aria-label="农场空间地图画布">
          <div className="fm-map-hud-top">
            <div className="fm-hud-pill-group" role="group" aria-label="底图与空间分区切换">
              <button
                type="button"
                className={`fm-hud-pill${basemap === "satellite" ? " is-active" : ""}`}
                onClick={() => setBasemap(basemap === "satellite" ? "vector" : "satellite")}>
                {basemap === "satellite" ? "卫星影像" : "标准底图"}
              </button>
              {layer === "monitor" && (
                <button
                  type="button"
                  className={`fm-hud-pill${partitionMode === "cameras" ? " is-active" : ""}`}
                  onClick={() =>
                    setPartitionMode(partitionMode === "cameras" ? "fields" : "cameras")
                  }>
                  <Grid2x2 size={13} aria-hidden="true" />
                  {partitionMode === "cameras"
                    ? `当前: ${cameras.length || 24}路摄像头划分`
                    : `当前: ${fields.length || 6}大监测区划分`}
                </button>
              )}
            </div>

            <select
              className="fm-hud-select"
              aria-label="筛选监测区"
              value={filterFieldId}
              onChange={(e) => {
                const val = e.target.value;
                setFilterFieldId(val);
                if (val) {
                  selectField(val);
                  mapControlRef.current?.fitField(val);
                } else {
                  mapControlRef.current?.resetView();
                }
              }}>
              <option value="">全部监测区 ({fields.length})</option>
              {fields.map((field) => (
                <option key={field.fieldId} value={field.fieldId}>
                  {field.name}
                </option>
              ))}
            </select>

            {layer === "monitor" && (
              <button
                type="button"
                className={`fm-hud-btn${showCameraLabels ? " is-active" : ""}`}
                onClick={() => setShowCameraLabels((prev) => !prev)}>
                <Camera size={13} aria-hidden="true" />
                {showCameraLabels ? `收起${cameras.length}路标签` : `展开${cameras.length}路标签`}
              </button>
            )}

            {layer === "crop" && (
              <select
                className="fm-hud-select"
                aria-label="观测指标"
                value={info}
                onChange={(e) => setInfo(e.target.value as typeof info)}>
                <option value="yield">产量</option>
                <option value="phenology">物候</option>
                <option value="growth">长势</option>
                <option value="nitrogen">氮素</option>
              </select>
            )}

            {layer === "maturity" && maturityHistory.length > 0 && (
              <select
                className="fm-hud-select"
                aria-label="选择成熟度历史报告"
                value={maturity?.runId || ""}
                onChange={(e) => {
                  const report = maturityHistory.find((item) => item.runId === e.target.value);
                  if (report) {
                    setMaturity(report);
                    setMaturityIndex(0);
                  }
                }}>
                {maturityHistory.map((item) => (
                  <option key={item.runId} value={item.runId}>
                    {item.observedAt || "时间未知"} · {item.mode || "观测"}
                  </option>
                ))}
              </select>
            )}
          </div>

          {otherErrors.length > 0 && (
            <div className="fm-map-hud-notice" role="status">
              {otherErrors.join("；")}
            </div>
          )}

          {loading ? (
            <div className="fm-empty">正在加载农场空间地图…</div>
          ) : mapAvailable && data && center ? (
            <MapContainer
              farmId={farm.id}
              center={center as [number, number]}
              zoom={data.zoom}
              crops={data.crops}
              farmLocations={data.locations}
              cameras={cameras}
              fields={fields}
              onFieldSelect={(id) => {
                selectField(id);
                const idx = maturityParcels.findIndex((p) => p.fieldId === id);
                if (idx >= 0) setMaturityIndex(idx);
              }}
              infoKey={info}
              modeKey={layer === "maturity" ? "monitor" : layer}
              basemap={basemap}
              partitionMode={layer === "crop" ? "none" : layer === "maturity" ? "fields" : partitionMode}
              showCameraLabels={showCameraLabels}
              selectedFieldId={inspectedField?.fieldId}
              selectedCameraId={activeCamera?.cameraId}
              filterFieldId={filterFieldId || undefined}
              fieldStatuses={fieldStatuses}
              onCameraSelect={handleSelectCamera}
              suppressVideoModal
              onMapControlReady={(api) => {
                mapControlRef.current = api;
              }}
              maturityParcels={layer === "maturity" ? maturityParcels : undefined}
              demoMaturityGeometry={false}
              selectedMaturity={maturityIndex}
              onMaturitySelect={setMaturityIndex}
              slider={{
                value: { left: 0, right: 100 },
                scale: { min: 0, max: 100 },
                decimal: false,
              }}
            />
          ) : (
            <div className="fm-empty">
              {farm.id <= 0
                ? "请先在顶部选择农场"
                : errors.includes("地图数据暂不可用")
                  ? "地图数据暂不可用。"
                  : "地图坐标不可用，请检查农场地图配置。"}
            </div>
          )}

          <div className="fm-map-legend" aria-label="片区状态图例">
            <strong>片区状态</strong>
            <span>
              <i style={{ background: "#3d7a52" }} /> 健康
            </span>
            <span>
              <i style={{ background: "#d49b42" }} /> 采收峰 / 监测中
            </span>
            <span>
              <i style={{ background: "#c86d3b" }} /> 诊断预警
            </span>
          </div>

          <div className="fm-map-controls" aria-label="地图缩放控制">
            <div className="fm-map-control-stack">
              <button
                type="button"
                aria-label="重置地图视角"
                title="重置视角"
                onClick={() => {
                  setFilterFieldId("");
                  mapControlRef.current?.resetView();
                }}>
                <LocateFixed size={16} />
              </button>
              <button
                type="button"
                aria-label="放大地图"
                title="放大"
                onClick={() => mapControlRef.current?.zoomIn()}>
                <Plus size={16} />
              </button>
              <button
                type="button"
                aria-label="缩小地图"
                title="缩小"
                onClick={() => mapControlRef.current?.zoomOut()}>
                <Minus size={16} />
              </button>
            </div>
            <button
              type="button"
              className="fm-map-ai-fab"
              aria-label="打开 AI 空间分析"
              title="向 AI 咨询当前区域"
              onClick={openFieldConsult}>
              <Sparkles size={17} />
            </button>
          </div>
        </section>

        <aside className="fm-spatial-inspector" aria-label="片区实时检视面板">
          <div className="fm-inspector-scroll">
            {fields.length > 0 && (
              <div className="fm-inspector-zones" role="group" aria-label="监测片区快速切换">
                {fields.map((field) => (
                  <button
                    type="button"
                    key={field.fieldId}
                    aria-label={field.name}
                    className={inspectedField?.fieldId === field.fieldId ? "is-selected" : ""}
                    onClick={() => {
                      selectField(field.fieldId);
                      mapControlRef.current?.fitField(field.fieldId);
                    }}>
                    {shortFieldCode(field.name)}
                  </button>
                ))}
              </div>
            )}

            <div className="fm-inspector-header">
              <div className="fm-inspector-header__top">
                <div className="fm-inspector-header__title">
                  <span>片区实时检视</span>
                  {currentStatusBadge && (
                    <span className={`fm-inspector-status is-${currentStatusBadge.tone}`}>
                      {currentStatusBadge.label}
                    </span>
                  )}
                </div>
                <span className="fm-inspector-scope">
                  {partitionMode === "cameras" ? "24路微区" : "监测区视图"}
                </span>
              </div>
              <h2>{inspectedField ? inspectedField.name : farm.name || "暂无可用地块"}</h2>
              {inspectedField && (
                <p>
                  {cropDisplayName(inspectedField.crop) || "未标注作物"} ·{" "}
                  {growthStageDisplayName(inspectedField.growthStage) || "物候未标注"}
                </p>
              )}
            </div>

            {inspectedField ? (
              <div className="fm-inspector-metrics-wrap">
                <div className="fm-inspector-metrics">
                  <div>
                    <span>片区面积</span>
                    <strong>{inspectedField.area != null ? `${inspectedField.area} 亩` : "未记录"}</strong>
                  </div>
                  <div>
                    <span>关联监测</span>
                    <strong>{fieldCameras.length} 路监控</strong>
                  </div>
                  <div>
                    <span>当前物候</span>
                    <strong>
                      {growthStageDisplayName(inspectedField.growthStage) || "未标注"}
                    </strong>
                  </div>
                  <div>
                    <span>诊断 / 农事</span>
                    <strong>
                      {recordsLoading
                        ? "读取中…"
                        : recordErrors.length > 0 && !diagnoses && !tasks
                          ? "暂不可用"
                          : `${diagnoses?.length ?? 0} 诊 · ${tasks?.length ?? 0} 事`}
                    </strong>
                  </div>
                </div>
                <div className="fm-inspector-summary-box">
                  <span>AI 巡园摘要</span>
                  <p className="fm-inspector-summary">{inspectorSummaryText}</p>
                </div>
              </div>
            ) : (
              <div className="fm-inspector-empty">
                {loading ? "正在读取农场地块…" : "当前农场暂无可用的地块数据。"}
              </div>
            )}

            <SpatialMaturityChart
              cropLabel={cropDisplayName(inspectedField?.crop) || "脆李"}
              observations={chartObservations.items}
              stageCounts={selectedMaturityParcel?.stageCounts}
              confidence={selectedMaturityParcel?.confidence}
              scopeLabel={chartObservations.scope}
            />

            <section className="fm-inspector-card" aria-label="片区实时监控画面">
              <div className="fm-inspector-card__head fm-inspector-card__head--camera">
                <strong>
                  <Video size={14} aria-hidden="true" />
                  片区实时监控画面
                </strong>
                <div className="fm-inspector-card__actions">
                  <span className="fm-inspector-scope">
                    {activeCamera ? `${activeCamera.serial} · ${activeCamera.name}` : "未绑定设备"}
                  </span>
                  <button
                    type="button"
                    className="fm-maturity-trigger-btn"
                    disabled={!inspectedField || maturityJob?.status === "RUNNING"}
                    onClick={() => void triggerMaturityEvaluation()}>
                    {maturityJob?.status === "RUNNING" ? "评估中…" : "发起本片区成熟度评估"}
                  </button>
                </div>
              </div>

              <div className="fm-maturity-trigger">
                <label>
                  <span>评估范围</span>
                  <select
                    value={evaluationScope}
                    disabled={maturityJob?.status === "RUNNING"}
                    onChange={(event) => setEvaluationScope(event.target.value as "camera" | "field")}>
                    <option value="field">本片区全部 {fieldCameras.length} 路</option>
                    <option value="camera" disabled={!activeCamera}>仅当前机位</option>
                  </select>
                </label>
              </div>
              {maturityJob?.progress && (
                <div className="fm-maturity-progress" role="status" aria-live="polite">
                  <div className="fm-maturity-progress__bar">
                    <span style={{ width: `${maturityPercent}%` }} />
                  </div>
                  <span>{maturityStatusText}</span>
                </div>
              )}
              {evaluationError && <p className="fm-maturity-error">{evaluationError}</p>}

              <div className="fm-inspector-video">
                <span className={`fm-inspector-video__live${videoUrl ? "" : " is-offline"}`}>
                  <i aria-hidden="true" />
                  {videoUrl ? "LIVE" : videoLoading ? "连接中" : "待机"}
                </span>
                {videoUrl ? (
                  <>
                    <VideoPlayer videoUrl={videoUrl} />
                    {activeCamera && (
                      <div className="fm-inspector-video__overlay">
                        <span>{activeCamera.serial}</span>
                        <span>{activeCamera.name}</span>
                      </div>
                    )}
                  </>
                ) : (
                  <div className="fm-inspector-video__state">
                    <span>
                      {!activeCamera
                        ? "当前片区暂无已关联摄像头"
                        : videoLoading
                          ? `正在接入 ${activeCamera.name} 实时视频流…`
                          : videoError || "点击下方摄像头编号加载实时画面"}
                    </span>
                    {activeCamera && !videoLoading && (
                      <button type="button" onClick={() => void loadCameraPreview(activeCamera)}>
                        重新连接画面
                      </button>
                    )}
                  </div>
                )}
              </div>

              {fieldCameras.length > 0 && (
                <>
                  <div className="fm-camera-chips-head">
                    <span>切换本片区摄像头 ({fieldCameras.length} 路)</span>
                    <span>点击联动定位</span>
                  </div>
                  <div className="fm-camera-chips">
                    {fieldCameras.map((cam) => (
                      <button
                        type="button"
                        key={cam.cameraId}
                        title={`${cam.serial} · ${cam.name}`}
                        className={activeCamera?.cameraId === cam.cameraId ? "is-active" : ""}
                        onClick={() => handleSelectCamera(cam)}>
                        <i aria-hidden="true" />
                        <span>{cam.serial}</span>
                      </button>
                    ))}
                  </div>
                </>
              )}
            </section>

            {(diagnoses?.length || tasks?.length || (layer === "maturity" && maturity)) && (
              <section className="fm-inspector-card" aria-label="近期诊断与农事记录">
                <div className="fm-inspector-card__head">
                  <strong>近期诊断与农事</strong>
                  {layer === "maturity" &&
                    maturity &&
                    selectedMaturityParcel?.observations?.some((o) => o.imageUrl) && (
                      <button
                        type="button"
                        className="fm-text-button"
                        onClick={() =>
                          useCopilotStore.getState().openAnalysis({
                            runId: maturity.runId,
                            farmId: farm.id,
                            fieldId: selectedMaturityParcel.fieldId,
                          })
                        }>
                        影像证据
                      </button>
                    )}
                </div>
                <div className="fm-field-records" style={{ borderTop: 0, paddingTop: 0, marginBottom: 0 }}>
                  {diagnoses?.map((item) => (
                    <p key={item.diagnosisId}>
                      <strong>诊断</strong> {item.summary || item.status || "诊断记录"}
                      <small>{item.createdAt || ""}</small>
                    </p>
                  ))}
                  {tasks?.map((item, idx) => (
                    <p key={typeof item.taskId === "string" ? item.taskId : idx}>
                      <strong>农事</strong>{" "}
                      {typeof item.title === "string" ? item.title : "未命名任务"}
                      <small>
                        {typeof item.updatedAt === "string"
                          ? item.updatedAt
                          : typeof item.createdAt === "string"
                            ? item.createdAt
                            : ""}
                      </small>
                    </p>
                  ))}
                </div>
              </section>
            )}
          </div>

          <div className="fm-inspector-footer">
            <button
              type="button"
              className="fm-inspector-cta"
              disabled={!inspectedField || maturityJob?.status === "RUNNING"}
              onClick={() => void triggerMaturityEvaluation()}>
              {maturityJob?.status === "RUNNING" ? "成熟度评估运行中…" : "发起本片区成熟度评估"}
            </button>
            <button type="button" className="fm-inspector-cta-secondary" onClick={openFieldConsult}>
              <Sparkles size={15} aria-hidden="true" />
              向 AI 咨询 {inspectedField ? shortFieldCode(inspectedField.name) : "本"} 片区
            </button>
          </div>
        </aside>
      </div>
    </main>
  );
}
