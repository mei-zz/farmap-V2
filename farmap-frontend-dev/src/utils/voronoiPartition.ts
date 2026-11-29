/**
 * FarMap 空间分区工具：将完整农场边界（farmLocations）按 24 台摄像头或 6 大监测区
 * 自动切分为无缝、无重叠的泰森多边形（Clipped Voronoi），直接用于高德 AMap.Polygon 渲染。
 *
 * 放置路径：farmap-frontend-dev/src/utils/voronoiPartition.ts
 * 零外部依赖，兼容 AMap 2.0 [lng, lat] 坐标格式；支持复杂凹多边形外轮廓的精确裁剪与外环合并。
 */

export type LngLatTuple = [number, number];

export interface PartitionSite {
  id: string;
  lng: number;
  lat: number;
  fieldId?: string;
}

export interface PartitionCell {
  siteId: string;
  siteIds: string[];
  fieldId?: string;
  polygon: LngLatTuple[];
  polygons: LngLatTuple[][];
  centroid: LngLatTuple;
}

const EPSILON = 1e-11;
const SITE_DUPLICATE_EPS = 1e-7;
const KEY_SCALE = 1e8;

function samePoint(a: LngLatTuple, b: LngLatTuple): boolean {
  return Math.abs(a[0] - b[0]) < EPSILON && Math.abs(a[1] - b[1]) < EPSILON;
}

function cross(a: LngLatTuple, b: LngLatTuple, c: LngLatTuple): number {
  return (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]);
}

function signedArea(poly: LngLatTuple[]): number {
  let sum = 0;
  for (let i = 1; i + 1 < poly.length; i++) {
    sum += cross(poly[0], poly[i], poly[i + 1]);
  }
  return sum / 2;
}

function cleanRing(ring: LngLatTuple[]): LngLatTuple[] {
  const cleaned: LngLatTuple[] = [];
  for (const pt of ring) {
    if (!Number.isFinite(pt[0]) || !Number.isFinite(pt[1])) continue;
    if (!cleaned.length || !samePoint(pt, cleaned[cleaned.length - 1])) {
      cleaned.push([pt[0], pt[1]]);
    }
  }
  if (cleaned.length > 1 && samePoint(cleaned[0], cleaned[cleaned.length - 1])) {
    cleaned.pop();
  }
  return cleaned;
}

function simplifyArc(points: LngLatTuple[], toleranceSq: number): LngLatTuple[] {
  const keep = new Set([0, points.length - 1]);
  const stack: [number, number][] = [[0, points.length - 1]];
  while (stack.length) {
    const [from, to] = stack.pop()!;
    const a = points[from];
    const b = points[to];
    const dx = b[0] - a[0];
    const dy = b[1] - a[1];
    const lenSq = dx * dx + dy * dy;
    let split = -1;
    let maxDistSq = toleranceSq;
    for (let i = from + 1; i < to; i++) {
      const p = points[i];
      const t = lenSq > 0 ? Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / lenSq)) : 0;
      const distSq = (p[0] - a[0] - t * dx) ** 2 + (p[1] - a[1] - t * dy) ** 2;
      if (distSq > maxDistSq) {
        maxDistSq = distSq;
        split = i;
      }
    }
    if (split >= 0) {
      keep.add(split);
      stack.push([from, split], [split, to]);
    }
  }
  return points.filter((_, idx) => keep.has(idx));
}

function convexHull(path: LngLatTuple[]): LngLatTuple[] {
  const ordered = [...path].sort((a, b) => a[0] - b[0] || a[1] - b[1]);
  const half = (pts: LngLatTuple[]) => {
    const res: LngLatTuple[] = [];
    for (const pt of pts) {
      while (res.length > 1 && cross(res[res.length - 2], res[res.length - 1], pt) <= EPSILON) {
        res.pop();
      }
      res.push(pt);
    }
    return res.slice(0, -1);
  };
  return [...half(ordered), ...half(ordered.reverse())];
}

function simplifyOutline(path: LngLatTuple[], maxVertices = 220): LngLatTuple[] {
  if (path.length <= maxVertices) return path;
  let pivot = 1;
  const distSq = (i: number) => (path[i][0] - path[0][0]) ** 2 + (path[i][1] - path[0][1]) ** 2;
  for (let i = 2; i < path.length; i++) {
    if (distSq(i) > distSq(pivot)) pivot = i;
  }
  const first = path.slice(0, pivot + 1);
  const second = [...path.slice(pivot), path[0]];
  let tol = Math.sqrt(distSq(pivot)) / 3000;
  for (let attempt = 0; attempt < 20; attempt++) {
    const reduced = [...simplifyArc(first, tol * tol).slice(0, -1), ...simplifyArc(second, tol * tol).slice(0, -1)];
    if (reduced.length >= 3 && reduced.length <= maxVertices) return reduced;
    tol *= 1.5;
  }
  return convexHull(path);
}

/** 耳切法将简单凹多边形剖分为 CCW 三角形，确保凹边界裁剪不产生跨凹桥接边 */
function triangulate(outline: LngLatTuple[]): LngLatTuple[][] {
  const path = cleanRing(outline);
  if (path.length < 3) return [];
  const area = signedArea(path);
  if (Math.abs(area) <= EPSILON) return [];
  if (area < 0) path.reverse();

  const triangles: LngLatTuple[][] = [];
  while (path.length > 3) {
    let found = false;
    for (let i = 0; i < path.length; i++) {
      const prevIdx = (i + path.length - 1) % path.length;
      const nextIdx = (i + 1) % path.length;
      const a = path[prevIdx];
      const b = path[i];
      const c = path[nextIdx];
      const turn = cross(a, b, c);
      if (Math.abs(turn) <= EPSILON) {
        path.splice(i, 1);
        found = true;
        break;
      }
      if (turn < 0) continue;
      const containsVertex = path.some(
        (p, j) =>
          j !== prevIdx &&
          j !== i &&
          j !== nextIdx &&
          cross(a, b, p) >= -EPSILON &&
          cross(b, c, p) >= -EPSILON &&
          cross(c, a, p) >= -EPSILON,
      );
      if (containsVertex) continue;
      triangles.push([a, b, c]);
      path.splice(i, 1);
      found = true;
      break;
    }
    if (!found) return [];
  }
  if (path.length === 3 && Math.abs(cross(path[0], path[1], path[2])) > EPSILON) {
    triangles.push(path);
  }
  return triangles;
}

/**
 * 使用 Sutherland-Hodgman 半平面裁剪：保留多边形中距离 siteA 比 siteB 更近的区域。
 * 支持经度余弦加权，以保证中低纬度（如 31°N 巫山）下的等距垂直平分线方向准确。
 */
function clipPolygonByBisector(
  poly: LngLatTuple[],
  ax: number,
  ay: number,
  bx: number,
  by: number,
  lonWeight: number,
): LngLatTuple[] {
  if (poly.length < 3) return [];
  const mx = (ax + bx) / 2;
  const my = (ay + by) / 2;
  const nx = (bx - ax) * lonWeight;
  const ny = by - ay;

  // <= 0 表示位于垂直平分线靠近 siteA 的一侧（保留）
  const signedDist = (p: LngLatTuple) => (p[0] - mx) * nx + (p[1] - my) * ny;

  const output: LngLatTuple[] = [];
  for (let i = 0; i < poly.length; i++) {
    const curr = poly[i];
    const prev = poly[(i + poly.length - 1) % poly.length];
    const dCurr = signedDist(curr);
    const dPrev = signedDist(prev);

    if (dCurr <= 0) {
      if (dPrev > 0) {
        const t = dPrev / (dPrev - dCurr);
        output.push([
          prev[0] + t * (curr[0] - prev[0]),
          prev[1] + t * (curr[1] - prev[1]),
        ]);
      }
      output.push(curr);
    } else if (dPrev <= 0) {
      const t = dPrev / (dPrev - dCurr);
      output.push([
        prev[0] + t * (curr[0] - prev[0]),
        prev[1] + t * (curr[1] - prev[1]),
      ]);
    }
  }
  return output;
}

function pointKey(p: LngLatTuple): string {
  return `${Math.round(p[0] * KEY_SCALE)},${Math.round(p[1] * KEY_SCALE)}`;
}

/** 抵消相邻三角形共享的内部对角线，仅保留外围有向边界环，消除拼接缝隙 */
function dissolveTrianglesToRings(pieces: LngLatTuple[][]): LngLatTuple[][] {
  if (!pieces.length) return [];
  const edgeMap = new Map<string, { from: LngLatTuple; to: LngLatTuple; fromKey: string; toKey: string; count: number }>();

  for (const piece of pieces) {
    const ring = cleanRing(piece);
    if (ring.length < 3 || Math.abs(signedArea(ring)) <= EPSILON) continue;
    if (signedArea(ring) < 0) ring.reverse();
    for (let i = 0; i < ring.length; i++) {
      const from = ring[i];
      const to = ring[(i + 1) % ring.length];
      const fromKey = pointKey(from);
      const toKey = pointKey(to);
      if (fromKey === toKey) continue;
      const revKey = `${toKey}->${fromKey}`;
      const rev = edgeMap.get(revKey);
      if (rev && rev.count > 0) {
        rev.count -= 1;
        if (rev.count === 0) edgeMap.delete(revKey);
      } else {
        const fwdKey = `${fromKey}->${toKey}`;
        const existing = edgeMap.get(fwdKey);
        if (existing) existing.count += 1;
        else edgeMap.set(fwdKey, { from, to, fromKey, toKey, count: 1 });
      }
    }
  }

  const adj = new Map<string, Array<{ from: LngLatTuple; to: LngLatTuple; toKey: string }>>();
  for (const edge of edgeMap.values()) {
    for (let k = 0; k < edge.count; k++) {
      const list = adj.get(edge.fromKey) ?? [];
      list.push({ from: edge.from, to: edge.to, toKey: edge.toKey });
      adj.set(edge.fromKey, list);
    }
  }

  const rings: LngLatTuple[][] = [];
  for (const [startKey, edges] of adj.entries()) {
    while (edges.length > 0) {
      const first = edges.pop()!;
      const ring: LngLatTuple[] = [first.from];
      let currKey = first.toKey;
      let currPt = first.to;
      let guard = 0;
      while (currKey !== startKey && guard < 10_000) {
        ring.push(currPt);
        const nextList = adj.get(currKey);
        const next = nextList?.pop();
        if (!next) break;
        currKey = next.toKey;
        currPt = next.to;
        guard++;
      }
      const cleaned = cleanRing(ring);
      if (cleaned.length >= 3 && Math.abs(signedArea(cleaned)) > EPSILON) {
        rings.push(cleaned);
      }
    }
  }

  return rings.sort((a, b) => Math.abs(signedArea(b)) - Math.abs(signedArea(a)));
}

/** 计算多边形质心 */
export function computeCentroid(poly: LngLatTuple[]): LngLatTuple {
  if (!poly.length) return [0, 0];
  let sumLng = 0;
  let sumLat = 0;
  for (const [lng, lat] of poly) {
    sumLng += lng;
    sumLat += lat;
  }
  return [sumLng / poly.length, sumLat / poly.length];
}

function pointInPolygon(pt: LngLatTuple, ring: LngLatTuple[]): boolean {
  let inside = false;
  for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) {
    const xi = ring[i][0];
    const yi = ring[i][1];
    const xj = ring[j][0];
    const yj = ring[j][1];
    const intersect =
      yi > pt[1] !== yj > pt[1] &&
      pt[0] < ((xj - xi) * (pt[1] - yi)) / (yj - yi + EPSILON) + xi;
    if (intersect) inside = !inside;
  }
  return inside;
}

/** 将落在农场轮廓外部的站点投影至最近轮廓边界内侧一点，确保每个设备/片区在全场内均有分区归属 */
function projectSeedInsideOutline(
  site: PartitionSite,
  outline: LngLatTuple[],
  lonWeight: number,
  centroid: LngLatTuple,
): LngLatTuple {
  const pt: LngLatTuple = [site.lng, site.lat];
  if (pointInPolygon(pt, outline)) return pt;

  let bestDistSq = Infinity;
  let bestPoint: LngLatTuple = outline[0];
  for (let i = 0; i < outline.length; i++) {
    const a = outline[i];
    const b = outline[(i + 1) % outline.length];
    const dx = b[0] - a[0];
    const dy = b[1] - a[1];
    const lenSq = dx * dx + dy * dy;
    const t = lenSq > 0 ? Math.max(0, Math.min(1, ((pt[0] - a[0]) * dx + (pt[1] - a[1]) * dy) / lenSq)) : 0;
    const proj: LngLatTuple = [a[0] + t * dx, a[1] + t * dy];
    const dSq = (proj[0] - pt[0]) ** 2 * lonWeight + (proj[1] - pt[1]) ** 2;
    if (dSq < bestDistSq) {
      bestDistSq = dSq;
      bestPoint = proj;
    }
  }
  // 向轮廓重心微移一点，确保投影种子严格处于边界内侧且不与边线重合
  return [
    bestPoint[0] + (centroid[0] - bestPoint[0]) * 0.005,
    bestPoint[1] + (centroid[1] - bestPoint[1]) * 0.005,
  ];
}

/**
 * 将完整农场边界按站点（如 24 台海康摄像头或 6 大监测区中心）裁剪为无缝泰森多边形集合。
 * 对坐标重合的摄像头会合并站点归属（siteIds），避免叠片渲染与交互遮挡。
 *
 * @param farmBoundary 农场外边界坐标数组 [[lng, lat], ...]（对应 Map.tsx 中的 farmLocations）
 * @param sites 站点数组（如 24 台摄像头的 { id: camera.cameraId, lng: camera.longitude, lat: camera.latitude, fieldId: camera.fieldId }）
 */
export function buildClippedVoronoiCells(
  farmBoundary: LngLatTuple[],
  sites: PartitionSite[],
): PartitionCell[] {
  const outline = cleanRing(farmBoundary ?? []);
  if (outline.length < 3 || !sites.length) return [];

  const validSites = sites.filter(
    (s) => Number.isFinite(s.lng) && Number.isFinite(s.lat),
  );
  if (!validSites.length) return [];

  const meanLat = outline.reduce((sum, p) => sum + p[1], 0) / outline.length;
  const lonWeight = Math.cos((meanLat * Math.PI) / 180) ** 2;
  const outlineCenter = computeCentroid(outline);

  // 合并重合坐标站点，避免相同位置生成多层重叠多边形
  const clusters: Array<{ primary: PartitionSite; seed: LngLatTuple; siteIds: string[] }> = [];
  for (const site of validSites) {
    const existing = clusters.find(
      (c) =>
        Math.abs(c.primary.lng - site.lng) < SITE_DUPLICATE_EPS &&
        Math.abs(c.primary.lat - site.lat) < SITE_DUPLICATE_EPS,
    );
    if (existing) {
      existing.siteIds.push(site.id);
    } else {
      clusters.push({
        primary: site,
        seed: projectSeedInsideOutline(site, outline, lonWeight, outlineCenter),
        siteIds: [site.id],
      });
    }
  }

  const simplified = simplifyOutline(outline);
  let triangles = triangulate(simplified);
  if (!triangles.length) {
    triangles = triangulate(convexHull(outline));
  }
  if (!triangles.length) return [];

  const cells: PartitionCell[] = [];
  for (let i = 0; i < clusters.length; i++) {
    const { primary, seed, siteIds } = clusters[i];
    const clippedPieces: LngLatTuple[][] = [];

    for (const tri of triangles) {
      let piece: LngLatTuple[] = tri.map(([lng, lat]) => [lng, lat]);
      for (let j = 0; j < clusters.length; j++) {
        if (j === i) continue;
        if (piece.length < 3) break;
        const otherSeed = clusters[j].seed;
        if (
          Math.abs(seed[0] - otherSeed[0]) < SITE_DUPLICATE_EPS &&
          Math.abs(seed[1] - otherSeed[1]) < SITE_DUPLICATE_EPS
        ) {
          continue;
        }
        piece = clipPolygonByBisector(piece, seed[0], seed[1], otherSeed[0], otherSeed[1], lonWeight);
      }
      if (piece.length >= 3 && Math.abs(signedArea(piece)) > EPSILON) {
        clippedPieces.push(piece);
      }
    }

    const polygons = dissolveTrianglesToRings(clippedPieces);
    if (!polygons.length) continue;

    const primaryPoly = polygons[0];
    cells.push({
      siteId: primary.id,
      siteIds,
      fieldId: primary.fieldId,
      polygon: primaryPoly,
      polygons,
      centroid: computeCentroid(primaryPoly),
    });
  }

  return cells;
}
