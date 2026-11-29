/* eslint-disable @typescript-eslint/no-explicit-any */
import "@amap/amap-jsapi-types";
import { load as loadAMap } from "@amap/amap-jsapi-loader";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useSearchParams } from "react-router";
import type { FarmStoreState } from "@/store/farm";
import { getPercentageColor } from "./utils/color";
import type { SliderProps } from "./slider/Slider";
import type { ModeSelectType } from "./selects/ModeSelect";
import VideoPlayer from "../monitor/VideoPlayer";
import { permanence } from "@/utils/permanence";
import { Flex } from "antd";
import { CloseCircleOutlined } from "@ant-design/icons";
import Window from "@/components/Window";
import { getMonitorAccessToken, getMonitorPreview } from "../monitor/monitorService";
import type { FarmCamera } from "@/features/farm/cameras";
import { cameraBindingLabel, cameraSourceLabel, selectedCameraContext } from "@/features/farm/cameras";
import { stageLabel, type MaturityParcel } from "@/features/maturity/service";
import { maturityMapColor, maturityShapes, type Coordinate } from "@/features/maturity/geometry";
import MaturitySchematic from "@/features/maturity/MaturitySchematic";
import { useCopilotStore } from "@/store/copilot";
import { useAIContextStore } from "@/store/aiContext";
import {
  buildClippedVoronoiCells,
  type LngLatTuple,
  type PartitionSite,
} from "@/utils/voronoiPartition";

export type ZoneStatusTone = "healthy" | "warning" | "monitoring";

export type FieldVisualStatus = {
  tone: ZoneStatusTone;
  label?: string;
};

export type MapControlApi = {
  zoomIn: () => void;
  zoomOut: () => void;
  resetView: () => void;
  focusPoint: (lng: number, lat: number, zoom?: number) => void;
  fitField: (fieldId?: string) => void;
};

export type MapProps = {
  farmId?: number;
  center: [number, number];
  zoom: number;
  crops: FarmStoreState["crops"];
  farmLocations: FarmStoreState["locations"];
  infoKey: keyof FarmStoreState["crops"][number]["info"];
  modeKey: ModeSelectType["value"];
  slider: Omit<SliderProps, "onChangeEnd" | "disabled">;
  cameras?: FarmCamera[];
  readOnly?: boolean;
  fields?: Array<{ fieldId: string; name: string; longitude?: number; latitude?: number; crop?: string; growthStage?: string; area?: number }>;
  onFieldSelect?: (fieldId: string) => void;
  maturityParcels?: MaturityParcel[];
  demoMaturityGeometry?: boolean;
  selectedMaturity?: number;
  onMaturitySelect?: (index: number) => void;
  /** 空间工作台与对话流嵌入式地图增强属性 */
  basemap?: "satellite" | "vector";
  partitionMode?: "cameras" | "fields" | "none";
  showCameraLabels?: boolean;
  selectedFieldId?: string;
  selectedCameraId?: string;
  filterFieldId?: string;
  fieldStatuses?: Record<string, FieldVisualStatus>;
  cameraStages?: Record<string, string>;
  onCameraSelect?: (camera: FarmCamera) => void;
  suppressVideoModal?: boolean;
  embedded?: boolean;
  focusScope?: "farm" | "field" | "camera";
  viewPitch?: number;
  onMapControlReady?: (api: MapControlApi | null) => void;
};

const TONE_PALETTE: Record<ZoneStatusTone, { fill: string; stroke: string; dot: string }> = {
  healthy: { fill: "#10b981", stroke: "#34d399", dot: "#10b981" },
  warning: { fill: "#f59e0b", stroke: "#fbbf24", dot: "#f59e0b" },
  monitoring: { fill: "#06b6d4", stroke: "#22d3ee", dot: "#0ea5e9" },
};

const FALLBACK_ZONE_TONES: ZoneStatusTone[] = [
  "healthy",
  "healthy",
  "warning",
  "monitoring",
  "monitoring",
  "healthy",
];

function shortFieldCode(name: string): string {
  const m = name.match(/^(L-\d+)/i);
  return m ? m[1].toUpperCase() : name.slice(0, 6);
}

function shortCameraTag(serial: string): string {
  return serial.length > 4 ? serial.slice(-4) : serial;
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function spreadCoLocatedCameras(cameras: FarmCamera[]): Map<string, [number, number]> {
  const buckets = new Map<string, FarmCamera[]>();
  for (const cam of cameras) {
    if (!Number.isFinite(cam.longitude) || !Number.isFinite(cam.latitude)) continue;
    const key = `${cam.longitude.toFixed(4)}:${cam.latitude.toFixed(4)}`;
    const list = buckets.get(key) ?? [];
    list.push(cam);
    buckets.set(key, list);
  }
  const offsets = new Map<string, [number, number]>();
  for (const group of buckets.values()) {
    if (group.length <= 1) {
      for (const cam of group) offsets.set(cam.cameraId, [cam.longitude, cam.latitude]);
      continue;
    }
    group.forEach((cam, idx) => {
      const angle = (idx / group.length) * Math.PI * 2;
      const radiusLng = 0.0022;
      const radiusLat = 0.0018;
      offsets.set(cam.cameraId, [
        cam.longitude + Math.cos(angle) * radiusLng,
        cam.latitude + Math.sin(angle) * radiusLat,
      ]);
    });
  }
  return offsets;
}

export default function MapContainer(props: MapProps) {
  const shapes = useMemo(
    () => maturityShapes(props.maturityParcels ?? [], props.farmLocations, !!props.demoMaturityGeometry),
    [props.maturityParcels, props.farmLocations, props.demoMaturityGeometry],
  );
  const [searchParams] = useSearchParams();
  const focusCameraId = searchParams.get("cameraId");
  const centerLongitude = props.center[0];
  const centerLatitude = props.center[1];
  const setAIContext = useAIContextStore((state) => state.setContext);
  const openAgent = useCopilotStore((state) => state.open);
  const setAgentDraft = useCopilotStore((state) => state.setDraft);

  const partitionMode = props.partitionMode ?? "none";
  const basemap = props.basemap ?? (partitionMode !== "none" || props.embedded ? "satellite" : "vector");
  const viewPitch = props.viewPitch ?? (basemap === "satellite" ? (props.embedded ? 26 : 36) : 0);

  const containerRef = useRef<HTMLDivElement>(null);
  const amapApiRef = useRef<any>(null);
  const amapRef = useRef<AMap.Map | null>(null);
  const layersRef = useRef<{
    satellite?: any;
    roadNet?: any;
    standard?: ReturnType<typeof AMap.createDefaultLayer>;
  }>({});
  const [mapError, setMapError] = useState("");
  const [mapReady, setMapReady] = useState(false);

  const farmOutline = useMemo<LngLatTuple[]>(
    () =>
      props.farmLocations
        .filter((l) => Number.isFinite(l.longitude) && Number.isFinite(l.latitude))
        .map((l) => [l.longitude, l.latitude]),
    [props.farmLocations],
  );

  const fieldIndexMap = useMemo(() => {
    const map = new Map<string, number>();
    (props.fields ?? []).forEach((f, idx) => map.set(f.fieldId, idx));
    return map;
  }, [props.fields]);

  const fieldTone = useCallback(
    (fieldId?: string): ZoneStatusTone => {
      if (fieldId && props.fieldStatuses?.[fieldId]) {
        return props.fieldStatuses[fieldId].tone;
      }
      if (fieldId && fieldIndexMap.has(fieldId)) {
        const idx = fieldIndexMap.get(fieldId)!;
        return FALLBACK_ZONE_TONES[idx % FALLBACK_ZONE_TONES.length];
      }
      return "monitoring";
    },
    [props.fieldStatuses, fieldIndexMap],
  );

  const voronoiCells = useMemo(() => {
    if (partitionMode === "none" || farmOutline.length < 3) return [];
    if (partitionMode === "cameras" && (props.cameras?.length ?? 0) > 0) {
      const sites: PartitionSite[] = (props.cameras ?? [])
        .filter((c) => Number.isFinite(c.longitude) && Number.isFinite(c.latitude))
        .map((c) => ({
          id: c.cameraId,
          lng: c.longitude,
          lat: c.latitude,
          fieldId: c.fieldId,
        }));
      return buildClippedVoronoiCells(farmOutline, sites);
    }
    const fieldSites: PartitionSite[] = (props.fields ?? [])
      .filter((f) => Number.isFinite(f.longitude) && Number.isFinite(f.latitude))
      .map((f) => ({
        id: f.fieldId,
        lng: f.longitude!,
        lat: f.latitude!,
        fieldId: f.fieldId,
      }));
    return buildClippedVoronoiCells(farmOutline, fieldSites);
  }, [partitionMode, farmOutline, props.cameras, props.fields]);

  // Keep refs to callbacks to avoid tearing down AMap instance unnecessarily
  const onControlReadyRef = useRef(props.onMapControlReady);
  onControlReadyRef.current = props.onMapControlReady;

  // Initialize AMap 2.0 (3D Satellite-ready)
  useEffect(() => {
    if (![centerLongitude, centerLatitude].every((value) => Number.isFinite(value))) return;

    let active = true;
    let map: AMap.Map | null = null;
    setMapError("");
    setMapReady(false);

    const key = import.meta.env.VITE_GAODE_API_KEY;
    if (!key) {
      setMapError("地图服务未配置高德地图 Key，当前显示空间示意图。");
      onControlReadyRef.current?.(null);
      return () => {
        active = false;
        amapApiRef.current = null;
        amapRef.current = null;
      };
    }

    void loadAMap({ key, version: "2.0" })
      .then((api) => {
        if (!active || !containerRef.current) return;
        amapApiRef.current = api as typeof AMap;

        const satellite = new api.TileLayer.Satellite();
        const roadNet = new api.TileLayer.RoadNet({ opacity: 0.48 });
        const standard = api.createDefaultLayer();
        layersRef.current = { satellite, roadNet, standard };

        const initialLayers =
          basemap === "satellite" ? [satellite, roadNet] : [standard];

        map = new api.Map(containerRef.current, {
          center: [centerLongitude, centerLatitude],
          zoom: props.zoom,
          viewMode: basemap === "satellite" ? "3D" : "2D",
          pitch: viewPitch,
          pitchEnable: true,
          rotateEnable: true,
          layers: initialLayers,
        });
        amapRef.current = map;
        setMapReady(true);

        onControlReadyRef.current?.({
          zoomIn: () => map?.zoomIn(),
          zoomOut: () => map?.zoomOut(),
          resetView: () => {
            if (!map) return;
            map.setZoomAndCenter(props.zoom, [centerLongitude, centerLatitude]);
            map.setPitch(viewPitch);
          },
          focusPoint: (lng: number, lat: number, targetZoom?: number) => {
            if (!map || !Number.isFinite(lng) || !Number.isFinite(lat)) return;
            map.setZoomAndCenter(targetZoom ?? Math.max(props.zoom + 1.5, 13), [lng, lat]);
          },
          fitField: (fieldId?: string) => {
            if (!map) return;
            if (!fieldId) {
              map.setZoomAndCenter(props.zoom, [centerLongitude, centerLatitude]);
              return;
            }
            const field = props.fields?.find((f) => f.fieldId === fieldId);
            if (field && Number.isFinite(field.longitude) && Number.isFinite(field.latitude)) {
              map.setZoomAndCenter(Math.max(props.zoom + 1, 12.5), [field.longitude!, field.latitude!]);
            }
          },
        });
      })
      .catch((error: unknown) => {
        if (!active) return;
        onControlReadyRef.current?.(null);
        setMapError(
          error instanceof Error ? `地图加载失败：${error.message}` : "地图加载失败，请稍后重试。",
        );
      });

    return () => {
      active = false;
      onControlReadyRef.current?.(null);
      map?.destroy();
      if (amapRef.current === map) amapRef.current = null;
      amapApiRef.current = null;
      layersRef.current = {};
      setMapReady(false);
    };
    // Intentionally initialize once per farm center/zoom change; basemap switches dynamically below
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [centerLatitude, centerLongitude, props.zoom]);

  // Switch basemap layers & 3D pitch dynamically without rebuilding the map
  useEffect(() => {
    const map = amapRef.current;
    const { satellite, roadNet, standard } = layersRef.current;
    if (!mapReady || !map || !satellite || !standard) return;
    if (basemap === "satellite") {
      map.setLayers(roadNet ? [satellite, roadNet] : [satellite]);
      map.setPitch(props.viewPitch ?? (props.embedded ? 26 : 36));
    } else {
      map.setLayers([standard]);
      map.setPitch(0);
    }
  }, [basemap, mapReady, props.embedded, props.viewPitch]);

  // Auto-pan for embedded / local focus modes
  useEffect(() => {
    const map = amapRef.current;
    if (!mapReady || !map) return;
    if (props.focusScope === "camera" && props.selectedCameraId) {
      const cam = props.cameras?.find((c) => c.cameraId === props.selectedCameraId);
      if (cam && Number.isFinite(cam.longitude) && Number.isFinite(cam.latitude)) {
        map.setZoomAndCenter(Math.max(props.zoom + 2, 14), [cam.longitude, cam.latitude]);
      }
      return;
    }
    if (props.focusScope === "field" && (props.selectedFieldId || props.filterFieldId)) {
      const targetId = props.selectedFieldId || props.filterFieldId;
      const field = props.fields?.find((f) => f.fieldId === targetId);
      if (field && Number.isFinite(field.longitude) && Number.isFinite(field.latitude)) {
        map.setZoomAndCenter(Math.max(props.zoom + 1, 12.5), [field.longitude!, field.latitude!]);
      }
      return;
    }
    if (props.filterFieldId) {
      const field = props.fields?.find((f) => f.fieldId === props.filterFieldId);
      if (field && Number.isFinite(field.longitude) && Number.isFinite(field.latitude)) {
        map.setZoomAndCenter(Math.max(props.zoom + 0.8, 12), [field.longitude!, field.latitude!]);
      }
    }
  }, [mapReady, props.focusScope, props.selectedCameraId, props.selectedFieldId, props.filterFieldId, props.cameras, props.fields, props.zoom]);

  const drawMarkers = useCallback(
    (amap: AMap.Map, crops: FarmStoreState["crops"]) => {
      const api = amapApiRef.current;
      if (!api) return;
      amap.clearMap();

      const max = props.slider.value.right;
      const min = props.slider.value.left;
      const range = max - min;

      crops.forEach((c) => {
        const color = getPercentageColor(
          Number.isFinite(range) && range > 0
            ? (((c.info[props.infoKey] as number) - min) / range) * 100
            : 50,
        );
        const content = `<div style="background-color: ${color}; width: 7px; height: 7px; border-radius: 50%"></div>`;
        const position = new api.LngLat(c.longitude, c.latitude);
        const marker = new api.Marker({ content, position });
        amap.add(marker);
      });
    },
    [props.slider.value, props.infoKey],
  );

  // Monitors & Video preview
  const [videoUrl, setVideoUrl] = useState("");
  const [monitorError, setMonitorError] = useState("");
  const [selectedCamera, setSelectedCamera] = useState<FarmCamera>();
  const focusedCameraRef = useRef<string>("");

  useEffect(() => {
    setSelectedCamera(undefined);
    setVideoUrl("");
    setMonitorError("");
    focusedCameraRef.current = "";
  }, [props.farmId]);

  const localAccessToken = permanence.accessToken.useAccessToken();
  const [accessToken, setAccessToken] = useState<string>("");
  useEffect(() => {
    if (props.readOnly || props.suppressVideoModal || props.embedded) return;
    let active = true;
    getMonitorAccessToken()
      .then((token) => {
        if (active) setAccessToken(token.accessToken);
      })
      .catch((error: unknown) => {
        if (active) setMonitorError(error instanceof Error ? error.message : "摄像头服务连接失败");
      });
    return () => {
      active = false;
    };
  }, [localAccessToken?.accessToken, localAccessToken?.expiresAt, props.readOnly, props.suppressVideoModal, props.embedded]);

  const {
    readOnly,
    suppressVideoModal,
    embedded,
    onCameraSelect,
    onFieldSelect,
    onMaturitySelect,
    farmLocations,
    fields,
    cameras,
    maturityParcels,
    selectedFieldId,
    selectedCameraId,
    filterFieldId,
    selectedMaturity,
    modeKey,
    crops,
    infoKey,
    slider,
  } = props;

  const handleSelect = useCallback(
    async (camera: FarmCamera): Promise<void> => {
      setSelectedCamera(camera);
      onCameraSelect?.(camera);
      if (camera.fieldId) onFieldSelect?.(camera.fieldId);

      setAIContext({
        selectedDevice: selectedCameraContext(camera),
        currentField: camera.fieldId
          ? {
              id: camera.fieldId,
              name: camera.fieldName || camera.fieldId,
              area: camera.fieldArea ?? 0,
              crop: camera.crop || "未配置作物",
            }
          : undefined,
        currentCrop: camera.crop ? { name: camera.crop, growthStage: camera.growthStage } : undefined,
        currentPhenology: camera.growthStage ? { stage: camera.growthStage, progress: 0 } : undefined,
        currentLocation: {
          label: cameraBindingLabel(camera),
          longitude: camera.longitude,
          latitude: camera.latitude,
        },
      });

      if (suppressVideoModal || embedded) return;
      if (!accessToken) {
        setMonitorError(readOnly ? "当前地图为只读模式，无法获取实时画面。" : "摄像头服务正在连接，请稍后重试。");
        return;
      }
      try {
        const preview = await getMonitorPreview(accessToken, camera.serial);
        setMonitorError("");
        setVideoUrl(preview.previewUrl);
        setAIContext({ selectedDevice: selectedCameraContext(camera, true) });
      } catch (error: unknown) {
        setVideoUrl("");
        setMonitorError(error instanceof Error ? error.message : "该摄像头暂时无法获取画面。");
      }
    },
    [accessToken, readOnly, suppressVideoModal, embedded, onCameraSelect, onFieldSelect, setAIContext],
  );

  // Draw legacy polygon or upgraded Voronoi + glowing field polygons
  const drawPolygon = useCallback(
    (amap: AMap.Map) => {
      const api = amapApiRef.current;
      if (!api) return;
      amap.clearMap();

      const pathArr = farmLocations.map(
        (l): [number, number] => [l.longitude, l.latitude],
      );

      // Legacy / maturity baseline outline
      if (partitionMode === "none" || voronoiCells.length === 0) {
        if (pathArr.length >= 3) {
          const polygon = new api.Polygon();
          polygon.setOptions({
            path: pathArr,
            fillColor: maturityParcels ? "#e7ece9" : basemap === "satellite" ? "#10b981" : "#ccebc5",
            strokeOpacity: 0.9,
            fillOpacity: maturityParcels ? 0.5 : basemap === "satellite" ? 0.16 : 0.45,
            strokeColor: maturityParcels ? "#8c9b92" : basemap === "satellite" ? "#6ee7b7" : "#2b8cbe",
            strokeWeight: basemap === "satellite" ? 2 : 1,
            strokeStyle: "dashed",
            strokeDasharray: [5, 5],
          });

          if (!maturityParcels && partitionMode === "none") {
            polygon.on("mouseover", () => {
              polygon.setOptions({ fillOpacity: basemap === "satellite" ? 0.28 : 0.7, fillColor: "#7bccc4" });
            });
            polygon.on("mouseout", () => {
              polygon.setOptions({
                fillOpacity: basemap === "satellite" ? 0.16 : 0.45,
                fillColor: basemap === "satellite" ? "#10b981" : "#ccebc5",
              });
            });
          }
          amap.add(polygon);
        }

        if (!maturityParcels) {
          (fields ?? []).forEach((field) => {
            if (!Number.isFinite(field.longitude) || !Number.isFinite(field.latitude)) return;
            const isSelected = selectedFieldId === field.fieldId;
            const code = shortFieldCode(field.name);
            const tone = TONE_PALETTE[fieldTone(field.fieldId)];
            const marker = new api.Marker({
              position: new api.LngLat(field.longitude!, field.latitude!),
              title: field.name,
              content: `<div style="display:inline-flex;align-items:center;gap:5px;padding:3px 8px;border-radius:999px;background:${isSelected ? "#176b4d" : "rgba(15,34,26,0.85)"};color:#fff;border:1.5px solid ${tone.stroke};font-size:11px;font-weight:600;box-shadow:0 2px 8px rgba(0,0,0,.35);white-space:nowrap;cursor:pointer;"><span style="width:7px;height:7px;border-radius:50%;background:${tone.dot};"></span>${escapeHtml(code)}</div>`,
              zIndex: isSelected ? 140 : 110,
            });
            marker.on("click", () => onFieldSelect?.(field.fieldId));
            amap.add(marker);
          });
        }
        return;
      }

      // Upgraded 3D Glowing Voronoi Polygons (24-camera micro-zones or 6 monitoring regions)
      for (const cell of voronoiCells) {
        const tone = TONE_PALETTE[fieldTone(cell.fieldId)];
        const isCellCameraSelected =
          Boolean(selectedCameraId) && cell.siteIds.includes(selectedCameraId!);
        const isCellFieldSelected =
          Boolean(selectedFieldId) && cell.fieldId === selectedFieldId;
        const isFilterMatch = !filterFieldId || cell.fieldId === filterFieldId;
        const isHighlighted = isCellCameraSelected || isCellFieldSelected;

        const baseFillOpacity = !isFilterMatch ? 0.1 : isHighlighted ? 0.54 : 0.34;
        const baseStrokeOpacity = !isFilterMatch ? 0.25 : isHighlighted ? 0.96 : 0.72;

        const cellParcel = maturityParcels?.find((p) => p.fieldId === cell.fieldId);
        const cellFill = maturityParcels
          ? cellParcel && cellParcel.stage && cellParcel.stage !== "UNKNOWN"
            ? maturityMapColor(cellParcel.stage)
            : "#94a3b8"
          : tone.fill;
        const cellPolygons: AMap.Polygon[] = [];
        for (const ring of cell.polygons) {
          const poly = new api.Polygon({
            path: ring as [number, number][],
            fillColor: cellFill,
            fillOpacity: baseFillOpacity,
            strokeColor: isHighlighted ? "#ecfdf5" : tone.stroke,
            strokeOpacity: baseStrokeOpacity,
            strokeWeight: isHighlighted ? 2.4 : 1.3,
            zIndex: isHighlighted ? 60 : 30,
            cursor: "pointer",
          });
          cellPolygons.push(poly);
        }

        const bindInteractions = (poly: AMap.Polygon) => {
          poly.on("mouseover", () => {
            cellPolygons.forEach((p) =>
              p.setOptions({ fillOpacity: Math.min(0.68, baseFillOpacity + 0.16), strokeWeight: 2.2 }),
            );
          });
          poly.on("mouseout", () => {
            cellPolygons.forEach((p) =>
              p.setOptions({ fillOpacity: baseFillOpacity, strokeWeight: isHighlighted ? 2.4 : 1.3 }),
            );
          });
          poly.on("click", () => {
            if (partitionMode === "cameras") {
              const cam = cameras?.find((c) => cell.siteIds.includes(c.cameraId));
              if (cam) {
                void handleSelect(cam);
                return;
              }
            }
            if (cell.fieldId) onFieldSelect?.(cell.fieldId);
          });
          amap.add(poly);
        };
        cellPolygons.forEach(bindInteractions);
      }

      // Outer farm boundary crisp rim
      if (pathArr.length >= 3) {
        const outerBorder = new api.Polygon({
          path: pathArr,
          fillOpacity: 0,
          strokeColor: "#a7f3d0",
          strokeOpacity: 0.72,
          strokeWeight: 2,
          strokeStyle: "dashed",
          strokeDasharray: [6, 4],
          zIndex: 20,
          bubble: true,
        });
        amap.add(outerBorder);
      }

      // Zone cluster pill badges (L-01 · 6路, L-02 · 7路, etc.)
      if (!embedded || partitionMode === "fields") {
        (fields ?? []).forEach((field) => {
          if (!Number.isFinite(field.longitude) || !Number.isFinite(field.latitude)) return;
          if (filterFieldId && filterFieldId !== field.fieldId) return;
          const camCount = (cameras ?? []).filter((c) => c.fieldId === field.fieldId).length;
          const isSelected = selectedFieldId === field.fieldId;
          const tone = TONE_PALETTE[fieldTone(field.fieldId)];
          const code = shortFieldCode(field.name);
          const badgeParcel = maturityParcels?.find((p) => p.fieldId === field.fieldId);
          const text = maturityParcels
            ? `${code} · ${badgeParcel?.stage ? stageLabel(badgeParcel.stage) : "未评估"}`
            : camCount > 0
              ? `${code} · ${camCount}路`
              : code;
          const badge = new api.Marker({
            position: new api.LngLat(field.longitude!, field.latitude!),
            title: field.name,
            content: `<div style="display:inline-flex;align-items:center;gap:5px;padding:3px 9px;border-radius:999px;background:${isSelected ? "rgba(16,185,129,0.95)" : "rgba(10,25,18,0.84)"};color:#fff;border:1.5px solid ${isSelected ? "#ecfdf5" : tone.stroke};font-size:11px;font-weight:700;letter-spacing:.02em;box-shadow:0 2px 10px rgba(0,0,0,.45);white-space:nowrap;cursor:pointer;backdrop-filter:blur(4px);width:max-content;">${escapeHtml(text)}</div>`,
            zIndex: isSelected ? 150 : 120,
          });
          badge.on("click", () => onFieldSelect?.(field.fieldId));
          amap.add(badge);
        });
      }
    },
    [
      farmLocations,
      maturityParcels,
      fields,
      cameras,
      selectedFieldId,
      selectedCameraId,
      filterFieldId,
      onFieldSelect,
      embedded,
      partitionMode,
      basemap,
      voronoiCells,
      fieldTone,
      handleSelect,
    ],
  );

  const drawMonitor = useCallback(
    (amap: AMap.Map) => {
      const api = amapApiRef.current;
      if (!api || !(props.cameras?.length)) return;
      const spread = spreadCoLocatedCameras(props.cameras);

      props.cameras.forEach((camera) => {
        if (!Number.isFinite(camera.longitude) || !Number.isFinite(camera.latitude)) return;
        const posTuple =
          props.showCameraLabels || props.selectedCameraId === camera.cameraId
            ? spread.get(camera.cameraId) ?? [camera.longitude, camera.latitude]
            : [camera.longitude, camera.latitude];

        const isSelected = props.selectedCameraId === camera.cameraId || selectedCamera?.cameraId === camera.cameraId;
        const isFilteredOut = Boolean(props.filterFieldId && camera.fieldId !== props.filterFieldId);
        const tone = TONE_PALETTE[fieldTone(camera.fieldId)];
        const dotColor = isSelected ? "#34d399" : tone.dot;
        const showLabel = props.showCameraLabels || isSelected;
        const labelText = isSelected ? camera.serial : shortCameraTag(camera.serial);

        const content = showLabel
          ? `<div title="${escapeHtml(camera.name)} (${escapeHtml(camera.serial)})" style="display:inline-flex;align-items:center;gap:5px;padding:2px 7px;border-radius:999px;background:${isSelected ? "#059669" : "rgba(12,26,20,0.88)"};color:#f8fafc;border:1.5px solid ${isSelected ? "#ecfdf5" : tone.stroke};font-size:10.5px;font-weight:600;box-shadow:0 2px 8px rgba(0,0,0,.45);white-space:nowrap;opacity:${isFilteredOut ? 0.35 : 1};cursor:pointer;"><span style="width:7px;height:7px;border-radius:50%;background:${dotColor};box-shadow:0 0 6px ${dotColor};"></span>${escapeHtml(labelText)}</div>`
          : `<div title="${escapeHtml(camera.name)} (${escapeHtml(camera.serial)})" style="background-color:${dotColor};border:2px solid #ffffff;box-shadow:0 0 8px ${dotColor}, 0 1px 4px rgba(0,0,0,.45);width:${isSelected ? 15 : 11}px;height:${isSelected ? 15 : 11}px;border-radius:50%;opacity:${isFilteredOut ? 0.35 : 1};cursor:pointer;"></div>`;

        const marker = new api.Marker({
          content,
          position: new api.LngLat(posTuple[0], posTuple[1]),
          zIndex: isSelected ? 160 : 100,
        });
        marker.on("click", () => {
          void handleSelect(camera);
        });
        amap.add(marker);
      });
    },
    [
      handleSelect,
      props.cameras,
      props.showCameraLabels,
      props.selectedCameraId,
      props.filterFieldId,
      selectedCamera?.cameraId,
      fieldTone,
    ],
  );

  useEffect(() => {
    const amap = amapRef.current;
    const camera = (props.cameras ?? []).find((item) => item.cameraId === focusCameraId);
    if (!amap || props.maturityParcels || props.modeKey !== "monitor" || !camera || focusedCameraRef.current === camera.cameraId) return;
    focusedCameraRef.current = camera.cameraId;
    amap.setZoomAndCenter(Math.max(props.zoom + 2, 15), [camera.longitude, camera.latitude]);
    void handleSelect(camera);
  }, [focusCameraId, handleSelect, props.cameras, props.modeKey, props.zoom, props.maturityParcels]);

  useEffect(() => {
    const amap = amapRef.current;
    if (!amap || !mapReady) return;

    if (maturityParcels) {
      drawPolygon(amap);
      const api = amapApiRef.current;
      if (api && partitionMode !== "fields") {
        for (const shape of shapes) {
          const color = maturityMapColor(maturityParcels[shape.parcelIndex].stage);
          const selected = selectedMaturity === shape.parcelIndex;
          const polygon = new api.Polygon();
          polygon.setOptions({
            path: shape.path,
            fillColor: color,
            fillOpacity: 0.65,
            strokeColor: selected ? "#26352d" : color,
            strokeWeight: selected ? 2 : shape.demo ? 0 : 1,
          });
          polygon.on("click", () => onMaturitySelect?.(shape.parcelIndex));
          amap.add(polygon);
        }
        maturityParcels.forEach((parcel, index) => {
          const color = maturityMapColor(parcel.stage);
          if (Number.isFinite(parcel.longitude) && Number.isFinite(parcel.latitude)) {
            const markerContent = document.createElement("div");
            const dot = document.createElement("span");
            dot.style.cssText = `display:inline-block;width:${selectedMaturity === index ? 18 : 12}px;height:${selectedMaturity === index ? 18 : 12}px;border-radius:50%;background:${color};border:2px solid white;box-shadow:0 0 0 2px ${color}`;
            const caption = document.createElement("span");
            caption.textContent = parcel.name || "观测位置";
            caption.style.cssText = "background:white;padding:2px 4px;border-radius:3px;font-size:12px;white-space:nowrap;width:max-content";
            markerContent.style.cssText = "display:inline-flex;align-items:center;gap:4px;white-space:nowrap;width:max-content";
            markerContent.append(dot, caption);
            const marker = new api.Marker({
              position: new api.LngLat(parcel.longitude!, parcel.latitude!),
              title: parcel.name || "观测位置",
              content: markerContent,
            });
            marker.on("click", () => onMaturitySelect?.(index));
            amap.add(marker);
          }
        });
      }
    } else if (modeKey === "crop") {
      drawPolygon(amap);
      const api = amapApiRef.current;
      if (api) {
        const max = slider.value.right;
        const min = slider.value.left;
        const range = max - min;
        crops.forEach((c) => {
          const color = getPercentageColor(
            Number.isFinite(range) && range > 0
              ? (((c.info[infoKey] as number) - min) / range) * 100
              : 50,
          );
          const content = `<div style="background-color: ${color}; width: 7px; height: 7px; border-radius: 50%; border: 1px solid rgba(255,255,255,.7)"></div>`;
          const marker = new api.Marker({ content, position: new api.LngLat(c.longitude, c.latitude) });
          amap.add(marker);
        });
      }
    } else if (modeKey === "monitor") {
      drawPolygon(amap);
      drawMonitor(amap);
    } else {
      amap.clearMap();
    }
  }, [
    drawMarkers,
    drawMonitor,
    drawPolygon,
    mapReady,
    crops,
    modeKey,
    infoKey,
    slider.value,
    maturityParcels,
    selectedMaturity,
    onMaturitySelect,
    shapes,
  ]);

  const showVoronoiSchematicFallback = Boolean(
    mapError &&
      !props.maturityParcels &&
      props.modeKey === "monitor" &&
      (voronoiCells.length > 0 || (props.fields?.length ?? 0) > 0 || (props.cameras?.length ?? 0) > 0),
  );

  return (
    <>
      <div
        ref={containerRef}
        hidden={Boolean((mapError && props.maturityParcels) || showVoronoiSchematicFallback)}
        style={{
          flexGrow: 1,
          borderRadius: props.embedded ? 10 : 8,
          minHeight: props.embedded ? 240 : 300,
          height: "100%",
          width: "100%",
        }}
      />
      {mapError && props.maturityParcels && (
        <MaturitySchematic
          parcels={props.maturityParcels}
          shapes={shapes}
          outline={props.farmLocations.map(({ longitude, latitude }): Coordinate => [longitude, latitude])}
          selected={props.selectedMaturity}
          onSelect={props.onMaturitySelect}
        />
      )}
      {showVoronoiSchematicFallback && (
        <VoronoiSchematicFallback
          outline={farmOutline}
          cells={voronoiCells}
          fields={props.fields ?? []}
          cameras={props.cameras ?? []}
          selectedFieldId={props.selectedFieldId}
          selectedCameraId={props.selectedCameraId}
          filterFieldId={props.filterFieldId}
          showCameraLabels={props.showCameraLabels}
          fieldTone={fieldTone}
          onFieldSelect={props.onFieldSelect}
          onCameraSelect={(cam) => void handleSelect(cam)}
          embedded={props.embedded}
          notice={mapError}
        />
      )}
      {mapReady && shapes.some(({ demo }) => demo) && (
        <div className="maturity-note">演示分区 · 根据登记位置切分，不作为测绘或采收范围</div>
      )}
      {mapError && !props.maturityParcels && !showVoronoiSchematicFallback && (
        <div style={{ color: "#b54708", fontSize: 12, marginTop: 6 }}>{mapError}</div>
      )}
      {!props.maturityParcels &&
        !props.suppressVideoModal &&
        !props.embedded &&
        props.modeKey === "monitor" &&
        props.cameras?.length === 0 && (
          <div style={{ color: "#667085", fontSize: 12, marginTop: 6 }}>
            当前农场没有已绑定的实时摄像头；地图仍显示农场边界，摄像头需要由农场管理员完成绑定。
          </div>
        )}
      {!props.maturityParcels &&
        !props.suppressVideoModal &&
        !props.embedded &&
        selectedCamera &&
        props.modeKey === "monitor" && (
          <div
            style={{
              background: "#f4faf7",
              border: "1px solid #d6eee2",
              borderRadius: 8,
              padding: "8px 10px",
              marginTop: 6,
              fontSize: 12,
            }}>
            <b>{selectedCamera.name}</b>
            <span style={{ marginLeft: 8, color: "#667085" }}>{selectedCamera.serial}</span>
            <span style={{ marginLeft: 8, color: "#16704f" }}>{cameraBindingLabel(selectedCamera)}</span>
            <span style={{ marginLeft: 8, color: "#667085" }}>{cameraSourceLabel(selectedCamera)}</span>
            <button
              type="button"
              onClick={() => {
                setAIContext({ selectedDevice: selectedCameraContext(selectedCamera) });
                setAgentDraft(
                  `请判断摄像头 ${selectedCamera.name}（${selectedCamera.cameraId}）当前画面中可见果实的成熟度，说明依据和不确定性。`,
                );
                openAgent();
              }}>
              让 Agent 判断此摄像头成熟度
            </button>
          </div>
        )}
      {monitorError && !props.suppressVideoModal && !props.embedded && props.modeKey === "monitor" && (
        <div style={{ color: "#b54708", fontSize: 12, marginTop: 6 }}>{monitorError}</div>
      )}
      {!props.maturityParcels && !props.suppressVideoModal && !props.embedded && videoUrl.length > 0 && (
        <Window
          title={
            <Flex justify="space-between">
              <span>监控预览</span>
              <CloseCircleOutlined
                style={{ color: "#dd0000", marginLeft: 5 }}
                onClick={() => {
                  setVideoUrl("");
                }}
              />
            </Flex>
          }
          style={{
            zIndex: 1000,
            position: "fixed",
          }}>
          <VideoPlayer videoUrl={videoUrl} />
        </Window>
      )}
    </>
  );
}

function VoronoiSchematicFallback({
  outline,
  cells,
  fields,
  cameras,
  selectedFieldId,
  selectedCameraId,
  filterFieldId,
  showCameraLabels,
  fieldTone,
  onFieldSelect,
  onCameraSelect,
  embedded,
  notice,
}: {
  outline: LngLatTuple[];
  cells: ReturnType<typeof buildClippedVoronoiCells>;
  fields: NonNullable<MapProps["fields"]>;
  cameras: FarmCamera[];
  selectedFieldId?: string;
  selectedCameraId?: string;
  filterFieldId?: string;
  showCameraLabels?: boolean;
  fieldTone: (fieldId?: string) => ZoneStatusTone;
  onFieldSelect?: (fieldId: string) => void;
  onCameraSelect?: (camera: FarmCamera) => void;
  embedded?: boolean;
  notice: string;
}) {
  const coords: LngLatTuple[] = [
    ...outline,
    ...cells.flatMap((c) => c.polygon),
    ...fields
      .filter((f) => Number.isFinite(f.longitude) && Number.isFinite(f.latitude))
      .map((f): LngLatTuple => [f.longitude!, f.latitude!]),
    ...cameras
      .filter((c) => Number.isFinite(c.longitude) && Number.isFinite(c.latitude))
      .map((c): LngLatTuple => [c.longitude, c.latitude]),
  ];

  if (!coords.length) {
    return <div className="fm-empty">{notice}</div>;
  }

  const west = Math.min(...coords.map(([lng]) => lng));
  const east = Math.max(...coords.map(([lng]) => lng));
  const south = Math.min(...coords.map(([, lat]) => lat));
  const north = Math.max(...coords.map(([, lat]) => lat));
  const project = ([lng, lat]: LngLatTuple): [number, number] => [
    east === west ? 320 : 32 + ((lng - west) / (east - west)) * 576,
    north === south ? 180 : 328 - ((lat - south) / (north - south)) * 296,
  ];
  const polyPoints = (ring: LngLatTuple[]) => ring.map((pt) => project(pt).join(",")).join(" ");
  const spread = spreadCoLocatedCameras(cameras);

  return (
    <div
      className="fm-voronoi-fallback"
      style={{
        position: "relative",
        width: "100%",
        height: "100%",
        minHeight: embedded ? 220 : 360,
        background: "radial-gradient(circle at 50% 42%, #193829 0%, #0d1f17 75%, #091610 100%)",
        borderRadius: embedded ? 10 : 8,
        overflow: "hidden",
        display: "flex",
        flexDirection: "column",
      }}>
      <svg
        viewBox="0 0 640 360"
        style={{ width: "100%", height: "100%", flex: 1 }}
        role="img"
        aria-label="农场空间泰森多边形分区示意，北向朝上">
        <defs>
          <pattern id="fm-grid" width="32" height="32" patternUnits="userSpaceOnUse">
            <path d="M 32 0 L 0 0 0 32" fill="none" stroke="rgba(167, 243, 208, 0.08)" strokeWidth="1" />
          </pattern>
        </defs>
        <rect width="640" height="360" fill="url(#fm-grid)" />
        {outline.length >= 3 && (
          <polygon
            points={polyPoints(outline)}
            fill="rgba(16, 185, 129, 0.08)"
            stroke="#6ee7b7"
            strokeOpacity="0.65"
            strokeWidth="1.5"
            strokeDasharray="5 4"
          />
        )}
        {cells.map((cell) => {
          const tone = TONE_PALETTE[fieldTone(cell.fieldId)];
          const isSelected =
            (selectedCameraId && cell.siteIds.includes(selectedCameraId)) ||
            (selectedFieldId && cell.fieldId === selectedFieldId);
          const isDimmed = Boolean(filterFieldId && cell.fieldId !== filterFieldId);
          return cell.polygons.map((ring, idx) => (
            <polygon
              key={`${cell.siteId}-${idx}`}
              points={polyPoints(ring)}
              fill={tone.fill}
              fillOpacity={isDimmed ? 0.12 : isSelected ? 0.54 : 0.32}
              stroke={isSelected ? "#ecfdf5" : tone.stroke}
              strokeOpacity={isDimmed ? 0.3 : isSelected ? 0.95 : 0.72}
              strokeWidth={isSelected ? 2 : 1.1}
              style={{ cursor: "pointer" }}
              onClick={() => {
                const cam = cameras.find((c) => cell.siteIds.includes(c.cameraId));
                if (cam) onCameraSelect?.(cam);
                else if (cell.fieldId) onFieldSelect?.(cell.fieldId);
              }}
            />
          ));
        })}
        {cameras.map((cam) => {
          if (!Number.isFinite(cam.longitude) || !Number.isFinite(cam.latitude)) return null;
          const pos = showCameraLabels || selectedCameraId === cam.cameraId
            ? spread.get(cam.cameraId) ?? ([cam.longitude, cam.latitude] as LngLatTuple)
            : ([cam.longitude, cam.latitude] as LngLatTuple);
          const [cx, cy] = project(pos);
          const isSelected = selectedCameraId === cam.cameraId;
          const tone = TONE_PALETTE[fieldTone(cam.fieldId)];
          const isDimmed = Boolean(filterFieldId && cam.fieldId !== filterFieldId);
          return (
            <g
              key={cam.cameraId}
              style={{ cursor: "pointer", opacity: isDimmed ? 0.35 : 1 }}
              onClick={() => onCameraSelect?.(cam)}>
              <circle
                cx={cx}
                cy={cy}
                r={isSelected ? 6.5 : 4.5}
                fill={isSelected ? "#34d399" : tone.dot}
                stroke="#ffffff"
                strokeWidth="1.5"
              />
              {(showCameraLabels || isSelected) && (
                <text
                  x={cx + 8}
                  y={cy + 3}
                  fill="#ecfdf5"
                  fontSize="9"
                  fontWeight="600">
                  {isSelected ? cam.serial : shortCameraTag(cam.serial)}
                </text>
              )}
              <title>{`${cam.name} (${cam.serial})`}</title>
            </g>
          );
        })}
        {fields.map((field) => {
          if (!Number.isFinite(field.longitude) || !Number.isFinite(field.latitude)) return null;
          if (filterFieldId && filterFieldId !== field.fieldId) return null;
          const [fx, fy] = project([field.longitude!, field.latitude!]);
          const isSelected = selectedFieldId === field.fieldId;
          const code = shortFieldCode(field.name);
          return (
            <g
              key={field.fieldId}
              style={{ cursor: "pointer" }}
              onClick={() => onFieldSelect?.(field.fieldId)}>
              <rect
                x={fx - 26}
                y={fy - 10}
                width="52"
                height="18"
                rx="9"
                fill={isSelected ? "#10b981" : "rgba(10, 25, 18, 0.85)"}
                stroke="#6ee7b7"
                strokeWidth="1"
              />
              <text
                x={fx}
                y={fy + 2.5}
                textAnchor="middle"
                fill="#ffffff"
                fontSize="9.5"
                fontWeight="700">
                {code}
              </text>
              <title>{field.name}</title>
            </g>
          );
        })}
        <text x="622" y="20" textAnchor="end" fill="#a7f3d0" fontSize="10.5">
          北
        </text>
      </svg>
      <div
        style={{
          position: "absolute",
          top: 8,
          right: 10,
          padding: "3px 8px",
          borderRadius: 6,
          background: "rgba(9, 22, 16, 0.72)",
          color: "#a7f3d0",
          fontSize: 11,
        }}>
        {notice}
      </div>
    </div>
  );
}
