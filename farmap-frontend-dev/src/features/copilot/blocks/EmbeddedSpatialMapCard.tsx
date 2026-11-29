import { useMemo, useState } from "react";
import { ArrowUpRight, Compass, Grid2x2, MapPin } from "lucide-react";
import MapContainer from "@/views/dashboard/Map";
import type { FarmCamera } from "@/features/farm/cameras";
import type { FarmStoreState } from "@/store/farm";
import type { AgentUiBlock } from "../uiBlocks";

type Props = {
  block: AgentUiBlock;
  onSelectField?: (id: string) => void;
  onOpenDetail?: (route: string) => void;
};

export function EmbeddedSpatialMapCard({ block, onSelectField, onOpenDetail }: Props) {
  const data = block.data;
  const locations = useMemo(() => data?.locations ?? [], [data?.locations]);
  const rawCameras = useMemo(() => data?.cameras ?? [], [data?.cameras]);
  const boundary = useMemo(() => data?.boundary ?? [], [data?.boundary]);

  const [partitionMode, setPartitionMode] = useState<"cameras" | "fields">(
    data?.partitionMode ?? (rawCameras.length > 0 && boundary.length >= 3 ? "cameras" : "fields"),
  );
  const [selectedFieldId, setSelectedFieldId] = useState<string | undefined>(data?.fieldId);
  const [selectedCameraId, setSelectedCameraId] = useState<string | undefined>(data?.cameraId);
  const [focusScope, setFocusScope] = useState<"farm" | "field" | "camera">(
    data?.focusScope ?? (data?.cameraId ? "camera" : data?.fieldId ? "field" : "farm"),
  );

  const farmLocations = useMemo<FarmStoreState["locations"]>(
    () =>
      boundary.map(([longitude, latitude], index) => ({
        id: index + 1,
        pointId: `boundary-${index}`,
        longitude,
        latitude,
      })),
    [boundary],
  );

  const fields = useMemo(
    () =>
      locations.map((loc) => ({
        fieldId: loc.id,
        name: loc.label,
        longitude: loc.longitude,
        latitude: loc.latitude,
        crop: loc.crop,
        growthStage: loc.growthStage,
        area: loc.area,
      })),
    [locations],
  );

  const cameras = useMemo<FarmCamera[]>(
    () =>
      rawCameras.map((cam) => ({
        cameraId: cam.cameraId,
        serial: cam.serial,
        name: cam.name,
        farmId: data?.farmId ?? 0,
        farmName: data?.farmName ?? "",
        fieldId: cam.fieldId,
        fieldName: cam.fieldName,
        longitude: cam.longitude,
        latitude: cam.latitude,
        bindingStatus: cam.fieldId ? "BOUND" : "UNBOUND",
        status: cam.status ?? "ACTIVE",
      })),
    [rawCameras, data?.farmId, data?.farmName],
  );

  const center = useMemo<[number, number]>(() => {
    if (data?.center) return data.center;
    const targetCam = selectedCameraId ? cameras.find((c) => c.cameraId === selectedCameraId) : undefined;
    if (targetCam) return [targetCam.longitude, targetCam.latitude];
    const targetField = selectedFieldId ? fields.find((f) => f.fieldId === selectedFieldId) : undefined;
    if (targetField && Number.isFinite(targetField.longitude) && Number.isFinite(targetField.latitude)) {
      return [targetField.longitude!, targetField.latitude!];
    }
    const pts: [number, number][] = [
      ...boundary,
      ...fields
        .filter((f) => Number.isFinite(f.longitude) && Number.isFinite(f.latitude))
        .map((f): [number, number] => [f.longitude!, f.latitude!]),
      ...cameras.map((c): [number, number] => [c.longitude, c.latitude]),
    ];
    if (!pts.length) return [109.9, 31.1];
    return [
      pts.reduce((s, p) => s + p[0], 0) / pts.length,
      pts.reduce((s, p) => s + p[1], 0) / pts.length,
    ];
  }, [data?.center, selectedCameraId, selectedFieldId, cameras, fields, boundary]);

  const activeField = fields.find((f) => f.fieldId === selectedFieldId);
  const activeCam = cameras.find((c) => c.cameraId === selectedCameraId);
  const scopeLabel =
    focusScope === "camera" && activeCam
      ? `局部聚焦 · ${activeCam.serial}`
      : focusScope === "field" && activeField
        ? `局部聚焦 · ${activeField.name}`
        : `全园空间分布${fields.length ? ` (${fields.length}区)` : ""}`;

  const canSwitchPartition = boundary.length >= 3 && cameras.length > 0;

  return (
    <section className="farmap-spatial-embed" aria-label={block.title}>
      <div className="farmap-spatial-embed__bar">
        <span className="farmap-spatial-embed__scope">
          <Compass size={13} aria-hidden="true" />
          {scopeLabel}
        </span>
        <div className="farmap-spatial-embed__tools">
          {canSwitchPartition && (
            <button
              type="button"
              className={partitionMode === "cameras" ? "is-active" : ""}
              onClick={() => setPartitionMode(partitionMode === "cameras" ? "fields" : "cameras")}>
              <Grid2x2 size={12} aria-hidden="true" />
              {partitionMode === "cameras" ? `${cameras.length}路微区` : `${fields.length}片区`}
            </button>
          )}
          {focusScope !== "farm" && (
            <button
              type="button"
              onClick={() => {
                setFocusScope("farm");
                setSelectedFieldId(undefined);
                setSelectedCameraId(undefined);
              }}>
              全园视角
            </button>
          )}
        </div>
      </div>

      <div className="farmap-spatial-embed__canvas">
        <MapContainer
          farmId={data?.farmId}
          center={center}
          zoom={data?.zoom ?? (focusScope === "camera" ? 14 : focusScope === "field" ? 12.5 : 11)}
          crops={[]}
          farmLocations={farmLocations}
          cameras={cameras}
          fields={fields}
          infoKey="yield"
          modeKey="monitor"
          basemap="satellite"
          partitionMode={boundary.length >= 3 ? partitionMode : "none"}
          selectedFieldId={selectedFieldId}
          selectedCameraId={selectedCameraId}
          filterFieldId={focusScope === "field" ? selectedFieldId : undefined}
          focusScope={focusScope}
          showCameraLabels={focusScope !== "farm"}
          embedded
          readOnly
          suppressVideoModal
          onFieldSelect={(id) => {
            setSelectedFieldId(id);
            setSelectedCameraId(undefined);
            setFocusScope("field");
            onSelectField?.(id);
          }}
          onCameraSelect={(cam) => {
            setSelectedCameraId(cam.cameraId);
            if (cam.fieldId) {
              setSelectedFieldId(cam.fieldId);
              onSelectField?.(cam.fieldId);
            }
            setFocusScope("camera");
          }}
          slider={{ value: { left: 0, right: 100 }, scale: { min: 0, max: 100 }, decimal: false }}
        />
      </div>

      {locations.length > 0 && (
        <div className="farmap-spatial-embed__chips" role="group" aria-label="地图地块跳转">
          {locations.map((loc) => (
            <button
              type="button"
              key={loc.id}
              className={selectedFieldId === loc.id ? "is-active" : ""}
              onClick={() => {
                setSelectedFieldId(loc.id);
                setSelectedCameraId(undefined);
                setFocusScope("field");
                onSelectField?.(loc.id);
              }}>
              <MapPin size={11} aria-hidden="true" />
              {loc.label}
            </button>
          ))}
          {onOpenDetail && (
            <button
              type="button"
              className="farmap-spatial-embed__open"
              onClick={() =>
                onOpenDetail(
                  activeCam ? `/fields?cameraId=${encodeURIComponent(activeCam.cameraId)}` : "/fields",
                )
              }>
              进入空间工作台 <ArrowUpRight size={12} aria-hidden="true" />
            </button>
          )}
        </div>
      )}
    </section>
  );
}
