import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Alert, Button, Empty, Popconfirm, Spin, Tabs, Tooltip } from "antd";
import {
  BookOpen,
  Cpu,
  Database,
  RefreshCw,
  Search,
  ShieldCheck,
  Users,
  X,
} from "lucide-react";
import { useSearchParams } from "react-router";
import {
  listKnowledgeSources,
  type KnowledgeSource,
} from "@/features/knowledge-expert/service";
import AdminKnowledgeBrowser from "./AdminKnowledgeBrowser";
import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import "./planning-knowledge.css";

type User = { id: number; name: string; role: string };
type Resource<T> = { loading: boolean; data?: T; error?: string };
type HealthTone = "ok" | "warn" | "danger" | "neutral";

const TAB_KEYS = ["users", "models", "system", "sources"] as const;
type AdminTabKey = (typeof TAB_KEYS)[number];

function normalizeRoleKey(role: string): "admin" | "expert" | "user" | "guest" | "other" {
  const lower = (role || "").trim().toLowerCase();
  if (lower === "admin" || lower === "administrator") return "admin";
  if (lower === "expert") return "expert";
  if (lower === "user" || lower === "member") return "user";
  if (lower === "guest" || lower === "viewer") return "guest";
  return "other";
}

function getRoleMeta(role: string): { label: string; scopeHint: string; tone: string } {
  const key = normalizeRoleKey(role);
  if (key === "admin") {
    return { label: "系统管理员", scopeHint: "全局治理与诊断权限", tone: "is-admin" };
  }
  if (key === "expert") {
    return { label: "农艺专家", scopeHint: "农艺研判与复核角色", tone: "is-expert" };
  }
  if (key === "user") {
    return { label: "果园成员", scopeHint: "标准农事工作台成员", tone: "is-member" };
  }
  if (key === "guest") {
    return { label: "访客", scopeHint: "受限只读访客角色", tone: "is-guest" };
  }
  return { label: role || "未标记", scopeHint: "自定义角色", tone: "is-guest" };
}

function userMonogram(name: string): string {
  const clean = (name || "").trim();
  if (!clean) return "U";
  if (/^[a-zA-Z0-9._-]+$/.test(clean)) return clean.slice(0, 2).toUpperCase();
  return clean.slice(0, 1);
}

function classifyScalarTone(value: unknown): HealthTone {
  if (typeof value === "boolean") return value ? "ok" : "danger";
  if (typeof value !== "string") return "neutral";
  const upper = value.trim().toUpperCase();
  if (["OK", "READY", "HEALTHY", "UP", "ACTIVE", "AVAILABLE", "ENABLED", "ONLINE", "PASS", "TRUE"].includes(upper)) {
    return "ok";
  }
  if (["DEGRADED", "WARN", "WARNING", "PARTIAL", "LOADING", "PENDING", "FALLBACK"].includes(upper)) {
    return "warn";
  }
  if (["DOWN", "ERROR", "FAILED", "UNAVAILABLE", "OFFLINE", "DISABLED", "FALSE", "UNHEALTHY"].includes(upper)) {
    return "danger";
  }
  return "neutral";
}

function inspectObjectSummary(data: unknown, fallbackLabel: string): { text: string; tone: HealthTone } {
  if (data === null || data === undefined) {
    return { text: fallbackLabel, tone: "neutral" };
  }
  if (typeof data !== "object") {
    const str = String(data);
    return { text: str, tone: classifyScalarTone(data) };
  }
  if (Array.isArray(data)) {
    return {
      text: data.length > 0 ? `已返回 ${data.length} 项记录` : "列表为空",
      tone: data.length > 0 ? "ok" : "warn",
    };
  }
  const obj = data as Record<string, unknown>;
  const entries = Object.entries(obj);
  if (entries.length === 0) return { text: fallbackLabel, tone: "neutral" };

  // Extract real provider / status / model count if present
  const parts: string[] = [];
  if (typeof obj.provider === "string" && obj.provider.trim()) {
    parts.push(obj.provider.trim());
  }
  if (typeof obj.status === "string" && obj.status.trim()) {
    parts.push(obj.status.trim());
  }
  if (Array.isArray(obj.models)) {
    parts.push(`${obj.models.length} 个模型`);
  }

  // Count nested status indicators
  let okCount = 0;
  let warnCount = 0;
  let dangerCount = 0;
  let checkedSubItems = 0;
  for (const [, val] of entries) {
    if (val && typeof val === "object" && !Array.isArray(val)) {
      const sub = val as Record<string, unknown>;
      const probe = sub.status ?? sub.healthy ?? sub.available ?? sub.ready ?? sub.ok;
      if (probe !== undefined) {
        checkedSubItems += 1;
        const tone = classifyScalarTone(probe);
        if (tone === "ok") okCount += 1;
        else if (tone === "warn") warnCount += 1;
        else if (tone === "danger") dangerCount += 1;
      }
    } else if (typeof val === "boolean") {
      const tone = classifyScalarTone(val);
      if (tone === "danger") dangerCount += 1;
      else okCount += 1;
    }
  }

  let overallTone: HealthTone = "ok";
  if (dangerCount > 0 || classifyScalarTone(obj.status) === "danger") {
    overallTone = "danger";
  } else if (warnCount > 0 || classifyScalarTone(obj.status) === "warn") {
    overallTone = "warn";
  } else if (typeof obj.available === "boolean" && !obj.available) {
    overallTone = "danger";
  }

  if (parts.length > 0) {
    if (checkedSubItems > 0) parts.push(`${okCount}/${checkedSubItems} 项就绪`);
    return { text: parts.join(" · "), tone: overallTone };
  }
  if (checkedSubItems > 0) {
    return { text: `${okCount}/${checkedSubItems} 项诊断就绪`, tone: overallTone };
  }
  return { text: `已返回 ${entries.length} 项实时状态`, tone: overallTone };
}

function ScalarBadge({ value }: { value: unknown }) {
  if (value === null || value === undefined) {
    return <span className="fm-diag-scalar is-muted">未返回</span>;
  }
  const text = typeof value === "boolean" ? (value ? "true" : "false") : String(value);
  const tone = classifyScalarTone(value);
  if (tone !== "neutral") {
    return <span className={`fm-diag-pill is-${tone}`}>{text}</span>;
  }
  return <span className="fm-diag-scalar">{text}</span>;
}

function Details({ value, depth = 0 }: { value: unknown; depth?: number }) {
  if (value === null || value === undefined) {
    return <span className="fm-diag-scalar is-muted">未返回</span>;
  }
  if (typeof value !== "object") {
    return <ScalarBadge value={value} />;
  }
  if (Array.isArray(value)) {
    return value.length ? (
      <div className="fm-diag-list">
        {value.map((entry, i) => (
          <div className="fm-diag-list-item" key={i}>
            <span className="fm-diag-index">#{i + 1}</span>
            <div className="fm-diag-list-body">
              <Details value={entry} depth={depth + 1} />
            </div>
          </div>
        ))}
      </div>
    ) : (
      <span className="fm-diag-scalar is-muted">暂无数据</span>
    );
  }

  const entries = Object.entries(value as Record<string, unknown>);
  if (entries.length === 0) {
    return <span className="fm-diag-scalar is-muted">暂无字段</span>;
  }

  // Top-level object: render as structured Botanical diagnostic cards
  if (depth === 0) {
    const primitiveEntries = entries.filter(([, v]) => v === null || v === undefined || typeof v !== "object");
    const complexEntries = entries.filter(([, v]) => v !== null && v !== undefined && typeof v === "object");

    return (
      <div className="fm-diag-root">
        {primitiveEntries.length > 0 && (
          <div className="fm-diag-kv-grid">
            {primitiveEntries.map(([key, entry]) => (
              <div className="fm-diag-kv-cell" key={key}>
                <span className="fm-diag-key">{key}</span>
                <ScalarBadge value={entry} />
              </div>
            ))}
          </div>
        )}
        {complexEntries.length > 0 && (
          <div className="fm-diag-cards">
            {complexEntries.map(([key, entry]) => {
              const summary = inspectObjectSummary(entry, "已返回");
              return (
                <details key={key} className="fm-diag-card" open>
                  <summary className="fm-diag-card__summary">
                    <span className="fm-diag-card__title">
                      <i className={`fm-status-dot is-${summary.tone}`} aria-hidden="true" />
                      <span className="fm-diag-key">{key}</span>
                    </span>
                    <span className="fm-diag-card__meta">
                      {Array.isArray(entry) ? `${entry.length} 项` : summary.text}
                    </span>
                  </summary>
                  <div className="fm-diag-card__body">
                    <Details value={entry} depth={depth + 1} />
                  </div>
                </details>
              );
            })}
          </div>
        )}
      </div>
    );
  }

  // Nested object: compact definition rows + collapsible sub-objects
  return (
    <div className="fm-diag-nested">
      {entries.map(([key, entry]) => {
        const isObj = entry !== null && entry !== undefined && typeof entry === "object";
        if (!isObj) {
          return (
            <div className="fm-diag-row" key={key}>
              <span className="fm-diag-key">{key}</span>
              <ScalarBadge value={entry} />
            </div>
          );
        }
        return (
          <details key={key} className="fm-pro-admin-detail" open={depth < 2}>
            <summary>
              <span className="fm-diag-key">{key}</span>
              {Array.isArray(entry) && (
                <span className="fm-diag-count">{entry.length} 项</span>
              )}
            </summary>
            <div className="fm-pro-admin-detail__body">
              <Details value={entry} depth={depth + 1} />
            </div>
          </details>
        );
      })}
    </div>
  );
}

export default function AdminManagementWorkspace() {
  const [params, setParams] = useSearchParams();
  const [users, setUsers] = useState<Resource<User[]>>({ loading: true });
  const [models, setModels] = useState<Resource<unknown>>({ loading: true });
  const [system, setSystem] = useState<Resource<unknown>>({ loading: true });
  const [sourcesSummary, setSourcesSummary] = useState<Resource<KnowledgeSource[]>>({ loading: true });
  const [userNotice, setUserNotice] = useState<{ text: string; type: "success" | "error" }>();
  const [deleting, setDeleting] = useState<string>();
  const [userQuery, setUserQuery] = useState("");
  const [roleFilter, setRoleFilter] = useState<string>("all");
  const [hideSmokeAccounts, setHideSmokeAccounts] = useState(false);
  const [refreshTick, setRefreshTick] = useState(0);
  const searchInputRef = useRef<HTMLInputElement>(null);

  const currentUsername = permanence.user.useUserStore()?.username;

  const requested = params.get("view") || "users";
  const view: AdminTabKey = (TAB_KEYS as readonly string[]).includes(requested)
    ? (requested as AdminTabKey)
    : "users";

  const switchView = useCallback(
    (nextKey: AdminTabKey) => {
      const next = new URLSearchParams(params);
      next.set("view", nextKey);
      setParams(next);
    },
    [params, setParams],
  );

  useEffect(() => {
    let active = true;
    const headers = { Authorization: `Bearer ${permanence.token.useToken()}` };
    const failure = (e: unknown) => (e instanceof Error ? e.message : "服务暂不可用");

    setUsers((prev) => ({ ...prev, loading: true, error: undefined }));
    setModels((prev) => ({ ...prev, loading: true, error: undefined }));
    setSystem((prev) => ({ ...prev, loading: true, error: undefined }));
    setSourcesSummary((prev) => ({ ...prev, loading: true, error: undefined }));

    req
      .get<{ users?: User[]; message?: string }>("/user/all", headers)
      .then((r) => {
        if (active) {
          setUsers(
            Array.isArray(r.users)
              ? { loading: false, data: r.users }
              : { loading: false, error: r.message || "用户列表不可用" },
          );
        }
      })
      .catch((e: unknown) => {
        if (active) setUsers({ loading: false, error: failure(e) });
      });

    req
      .get<{ data?: unknown; msg?: string }>("/ai-model/availability", headers)
      .then((r) => {
        if (active) {
          setModels(
            r.data
              ? { loading: false, data: r.data }
              : { loading: false, error: r.msg || "模型状态不可用" },
          );
        }
      })
      .catch((e: unknown) => {
        if (active) setModels({ loading: false, error: failure(e) });
      });

    req
      .get<{ data?: unknown; msg?: string }>("/api/runtime/admin/health", headers)
      .then((r) => {
        if (active) {
          setSystem(
            r.data
              ? { loading: false, data: r.data }
              : { loading: false, error: r.msg || "系统状态不可用" },
          );
        }
      })
      .catch((e: unknown) => {
        if (active) setSystem({ loading: false, error: failure(e) });
      });

    listKnowledgeSources()
      .then((list) => {
        if (active) setSourcesSummary({ loading: false, data: list });
      })
      .catch((e: unknown) => {
        if (active) setSourcesSummary({ loading: false, error: failure(e) });
      });

    return () => {
      active = false;
    };
  }, [refreshTick]);

  // Desktop keyboard shortcuts: "/" focuses user search, 1-4 switch sub-tabs
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      const target = event.target as HTMLElement | null;
      const inEditable =
        target &&
        (target.tagName === "INPUT" ||
          target.tagName === "TEXTAREA" ||
          target.tagName === "SELECT" ||
          target.isContentEditable);
      if (inEditable || event.metaKey || event.ctrlKey || event.altKey) return;

      if (event.key === "/" && view === "users") {
        event.preventDefault();
        searchInputRef.current?.focus();
      } else if (event.key >= "1" && event.key <= "4") {
        const idx = Number(event.key) - 1;
        const targetTab = TAB_KEYS[idx];
        if (targetTab) switchView(targetTab);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [switchView, view]);

  const deleteUser = async (user: User) => {
    setDeleting(user.name);
    setUserNotice(undefined);
    try {
      const response = await fetch(new URL("/user/delete", req.host), {
        method: "DELETE",
        headers: {
          Authorization: `Bearer ${permanence.token.useToken()}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ targetUser: user.name }),
      });
      const result = (await response.json()) as {
        status?: number;
        message?: string;
      };
      if (!response.ok || result.status !== 0) {
        throw new Error(result.message || "删除失败");
      }
      setUsers((current) => ({
        ...current,
        data: current.data?.filter((item) => item.id !== user.id),
      }));
      setUserNotice({ text: result.message || "用户已删除", type: "success" });
    } catch (e) {
      setUserNotice({
        text: e instanceof Error ? e.message : "删除失败",
        type: "error",
      });
    } finally {
      setDeleting(undefined);
    }
  };

  const isAnyLoading =
    users.loading || models.loading || system.loading || sourcesSummary.loading;

  // Derived real telemetry for the 4 clickable status cards
  const telemetryCards = useMemo(() => {
    const userList = users.data ?? [];
    const expertCount = userList.filter((u) => normalizeRoleKey(u.role) === "expert").length;
    const memberCount = userList.filter((u) => normalizeRoleKey(u.role) === "user").length;
    const usersMeta: { text: string; tone: HealthTone } = users.loading
      ? { text: "正在加载账号清单…", tone: "warn" }
      : users.error
        ? { text: users.error, tone: "danger" }
        : {
            text:
              userList.length > 0
                ? `共 ${userList.length} 个账号${expertCount || memberCount ? ` · 专家 ${expertCount} / 成员 ${memberCount}` : ""}`
                : "暂无受管非管理员账号",
            tone: "ok",
          };

    const modelsMeta: { text: string; tone: HealthTone } = models.loading
      ? { text: "正在探测模型接口…", tone: "warn" }
      : models.error
        ? { text: models.error, tone: "danger" }
        : inspectObjectSummary(models.data, "模型状态已返回");

    const systemMeta: { text: string; tone: HealthTone } = system.loading
      ? { text: "正在检查运行与检索服务…", tone: "warn" }
      : system.error
        ? { text: system.error, tone: "danger" }
        : inspectObjectSummary(system.data, "运行探针已返回");

    const srcList = sourcesSummary.data ?? [];
    const activeSrcCount = srcList.filter((s) => s.status !== "DISABLED").length;
    const sourcesMeta: { text: string; tone: HealthTone } = sourcesSummary.loading
      ? { text: "正在读取知识来源…", tone: "warn" }
      : sourcesSummary.error
        ? { text: sourcesSummary.error, tone: "danger" }
        : {
            text:
              srcList.length > 0
                ? `${srcList.length} 个知识来源 · ${activeSrcCount} 个启用`
                : "当前无已配置来源",
            tone: srcList.length > 0 ? "ok" : "neutral",
          };

    return [
      {
        key: "users" as const,
        title: "受管账号台账",
        icon: Users,
        detail: usersMeta.text,
        tone: usersMeta.tone,
      },
      {
        key: "models" as const,
        title: "AI 模型可用性",
        icon: Cpu,
        detail: modelsMeta.text,
        tone: modelsMeta.tone,
      },
      {
        key: "system" as const,
        title: "系统与检索诊断",
        icon: Database,
        detail: systemMeta.text,
        tone: systemMeta.tone,
      },
      {
        key: "sources" as const,
        title: "知识来源基座",
        icon: BookOpen,
        detail: sourcesMeta.text,
        tone: sourcesMeta.tone,
      },
    ];
  }, [models, sourcesSummary, system, users]);

  const smokeCount = useMemo(
    () => (users.data ?? []).filter((u) => /^smoke/i.test(u.name)).length,
    [users.data],
  );

  const roleBuckets = useMemo(() => {
    const list = users.data ?? [];
    const counts = { all: list.length, expert: 0, user: 0, guest: 0, admin: 0 };
    for (const u of list) {
      const k = normalizeRoleKey(u.role);
      if (k in counts) counts[k as keyof typeof counts] += 1;
    }
    return counts;
  }, [users.data]);

  const filteredUsers = useMemo(() => {
    const list = users.data ?? [];
    const q = userQuery.trim().toLowerCase();
    return list.filter((u) => {
      if (hideSmokeAccounts && /^smoke/i.test(u.name)) return false;
      if (roleFilter !== "all" && normalizeRoleKey(u.role) !== roleFilter) return false;
      if (!q) return true;
      const meta = getRoleMeta(u.role);
      return (
        u.name.toLowerCase().includes(q) ||
        u.role.toLowerCase().includes(q) ||
        meta.label.toLowerCase().includes(q) ||
        String(u.id).includes(q)
      );
    });
  }, [hideSmokeAccounts, roleFilter, userQuery, users.data]);

  const renderResource = <T,>(
    resource: Resource<T>,
    content: (data: T) => React.ReactNode,
  ) =>
    resource.loading ? (
      <div className="fm-admin-loading">
        <Spin />
        <span>正在读取实时状态…</span>
      </div>
    ) : resource.error ? (
      <Alert type="error" showIcon title={resource.error} />
    ) : resource.data !== undefined ? (
      content(resource.data)
    ) : (
      <Empty />
    );

  const overallHealthy = telemetryCards.every((c) => c.tone === "ok" || c.tone === "neutral");

  return (
    <div className="fm-pro-workspace fm-admin-workspace">
      <header className="fm-pro-heading fm-admin-heading">
        <div>
          <span className="fm-admin-eyebrow">ADMINISTRATION</span>
          <h1>系统管理</h1>
          <p>查看受管账号清单、AI 模型状态、系统运行与检索诊断及知识来源版本。</p>
        </div>
        <div className="fm-admin-heading-actions">
          <span className={`fm-admin-health-pill ${isAnyLoading ? "is-warn" : overallHealthy ? "is-ok" : "is-danger"}`}>
            <i className={`fm-status-dot ${isAnyLoading ? "is-warn" : overallHealthy ? "is-ok" : "is-danger"}`} />
            {isAnyLoading ? "状态探测中…" : overallHealthy ? "接口探测正常" : "存在异常项"}
          </span>
          <Button
            className="fm-admin-refresh-btn"
            onClick={() => setRefreshTick((t) => t + 1)}
            disabled={isAnyLoading}
            icon={<RefreshCw size={14} className={isAnyLoading ? "fm-spin" : undefined} />}
          >
            刷新状态
          </Button>
        </div>
      </header>

      <Tabs
        className="fm-admin-tabs"
        activeKey={view}
        onChange={(key) => switchView(key as AdminTabKey)}
        items={[
          { key: "users", label: "用户管理" },
          { key: "models", label: "模型状态" },
          { key: "system", label: "系统与检索诊断" },
          { key: "sources", label: "知识来源与版本" },
        ]}
      />

      {/* 4-card real-data status anchor strip */}
      <section className="fm-admin-telemetry" aria-label="系统实时运行概览">
        {telemetryCards.map((card) => {
          const Icon = card.icon;
          const active = view === card.key;
          return (
            <button
              type="button"
              key={card.key}
              className={`fm-admin-tcard${active ? " is-active" : ""}`}
              onClick={() => switchView(card.key)}
            >
              <span className="fm-admin-tcard__icon" aria-hidden="true">
                <Icon size={18} strokeWidth={1.85} />
              </span>
              <span className="fm-admin-tcard__body">
                <strong>{card.title}</strong>
                <small title={card.detail}>{card.detail}</small>
              </span>
              <i className={`fm-status-dot is-${card.tone}`} aria-hidden="true" />
            </button>
          );
        })}
      </section>

      {/* Active tab surface */}
      {view === "users" && (
        <section className="fm-admin-panel" aria-label="受管用户台账">
          <div className="fm-admin-panel__head">
            <div>
              <div className="fm-admin-panel__title-row">
                <h2>非管理员用户</h2>
                {users.data && (
                  <span className="fm-admin-count-badge">{users.data.length} 用户</span>
                )}
              </div>
              <p>查看当前工作台受管账号与角色分布，并按需移除过期或测试账号。</p>
            </div>
            <div className="fm-admin-self-note">
              <ShieldCheck size={14} />
              <span>仅展示后端受管用户清单</span>
            </div>
          </div>

          {userNotice && (
            <Alert
              className="fm-admin-notice"
              type={userNotice.type}
              showIcon
              closable
              onClose={() => setUserNotice(undefined)}
              title={userNotice.text}
            />
          )}

          {users.data && users.data.length > 0 && (
            <div className="fm-admin-toolbar">
              <label className="fm-admin-search">
                <Search size={14} aria-hidden="true" />
                <input
                  ref={searchInputRef}
                  type="text"
                  value={userQuery}
                  onChange={(e) => setUserQuery(e.target.value)}
                  placeholder="搜索用户名或角色..."
                  aria-label="搜索用户名或角色"
                />
                {userQuery ? (
                  <button
                    type="button"
                    className="fm-admin-search__clear"
                    aria-label="清空搜索"
                    onClick={() => setUserQuery("")}
                  >
                    <X size={13} />
                  </button>
                ) : (
                  <kbd className="fm-admin-kbd">/</kbd>
                )}
              </label>

              <div className="fm-admin-filters" role="group" aria-label="按角色筛选">
                {[
                  { key: "all", label: "全部用户", count: roleBuckets.all },
                  ...(roleBuckets.expert > 0
                    ? [{ key: "expert", label: "农艺专家", count: roleBuckets.expert }]
                    : []),
                  ...(roleBuckets.user > 0
                    ? [{ key: "user", label: "果园成员", count: roleBuckets.user }]
                    : []),
                  ...(roleBuckets.guest > 0
                    ? [{ key: "guest", label: "访客", count: roleBuckets.guest }]
                    : []),
                  ...(roleBuckets.admin > 0
                    ? [{ key: "admin", label: "系统管理员", count: roleBuckets.admin }]
                    : []),
                ].map((chip) => (
                  <button
                    type="button"
                    key={chip.key}
                    className={`fm-admin-chip${roleFilter === chip.key ? " is-active" : ""}`}
                    onClick={() => setRoleFilter(chip.key)}
                  >
                    <span>{chip.label}</span>
                    <em>{chip.count}</em>
                  </button>
                ))}

                {smokeCount > 0 && (
                  <button
                    type="button"
                    className={`fm-admin-chip fm-admin-chip--toggle${hideSmokeAccounts ? " is-active" : ""}`}
                    onClick={() => setHideSmokeAccounts((v) => !v)}
                  >
                    <span>{hideSmokeAccounts ? "已隐藏测试号" : "隐藏测试账号"}</span>
                    <em>{smokeCount}</em>
                  </button>
                )}
              </div>
            </div>
          )}

          {renderResource(users, (data) =>
            data.length === 0 ? (
              <div className="fm-admin-empty">
                <Empty description="暂无非管理员用户" />
              </div>
            ) : filteredUsers.length === 0 ? (
              <div className="fm-admin-empty">
                <Empty description="当前筛选条件下无匹配用户" />
                <Button
                  size="small"
                  onClick={() => {
                    setUserQuery("");
                    setRoleFilter("all");
                    setHideSmokeAccounts(false);
                  }}
                >
                  重置筛选条件
                </Button>
              </div>
            ) : (
              <>
                <div className="fm-admin-table-wrap">
                  <table className="fm-admin-table">
                    <thead>
                      <tr>
                        <th>用户</th>
                        <th>角色权限</th>
                        <th>权限说明</th>
                        <th>角色标识</th>
                        <th className="is-right">操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {filteredUsers.map((user) => {
                        const meta = getRoleMeta(user.role);
                        const isSelf = Boolean(currentUsername && user.name === currentUsername);
                        return (
                          <tr key={user.id}>
                            <td>
                              <div className="fm-admin-user-cell">
                                <span className={`fm-admin-avatar ${meta.tone}`} aria-hidden="true">
                                  {userMonogram(user.name)}
                                </span>
                                <div className="fm-admin-user-meta">
                                  <b>{user.name}</b>
                                  <small>ID #{user.id}</small>
                                </div>
                              </div>
                            </td>
                            <td>
                              <span className={`fm-role-badge ${meta.tone}`}>
                                {meta.label}
                              </span>
                            </td>
                            <td className="fm-admin-scope-cell">{meta.scopeHint}</td>
                            <td>
                              <code className="fm-admin-code">{user.role}</code>
                            </td>
                            <td className="is-right">
                              {isSelf ? (
                                <Tooltip title="当前登录账号不可移除">
                                  <button type="button" className="fm-admin-danger-btn" disabled>
                                    删除
                                  </button>
                                </Tooltip>
                              ) : (
                                <Popconfirm
                                  title={`确认删除用户 ${user.name}？`}
                                  description="移除后该账号将无法继续登录工作台，请谨慎操作。"
                                  onConfirm={() => void deleteUser(user)}
                                  okText="删除"
                                  cancelText="取消"
                                  okButtonProps={{ danger: true }}
                                >
                                  <button
                                    type="button"
                                    className="fm-admin-danger-btn"
                                    disabled={deleting === user.name}
                                  >
                                    {deleting === user.name ? "删除中…" : "删除"}
                                  </button>
                                </Popconfirm>
                              )}
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
                <footer className="fm-admin-table-foot">
                  <span>
                    共显示 {filteredUsers.length} 条记录
                    {filteredUsers.length !== data.length ? `（筛选自 ${data.length} 个用户）` : ""}
                  </span>
                  {(userQuery || roleFilter !== "all" || hideSmokeAccounts) && (
                    <button
                      type="button"
                      className="fm-admin-reset-link"
                      onClick={() => {
                        setUserQuery("");
                        setRoleFilter("all");
                        setHideSmokeAccounts(false);
                      }}
                    >
                      显示全部用户
                    </button>
                  )}
                </footer>
              </>
            ),
          )}
        </section>
      )}

      {view === "models" && (
        <section className="fm-admin-panel" aria-label="模型状态诊断">
          <div className="fm-admin-panel__head">
            <div>
              <h2>模型可用性状态</h2>
              <p>实时展示模型网关与可用模型清单。</p>
            </div>
          </div>
          {renderResource(models, (data) => (
            <Details value={data} />
          ))}
        </section>
      )}

      {view === "system" && (
        <section className="fm-admin-panel" aria-label="系统与检索诊断">
          <div className="fm-admin-panel__head">
            <div>
              <h2>系统与检索诊断</h2>
              <p>实时展示运行时、向量检索与基础设施健康指标。</p>
            </div>
          </div>
          {renderResource(system, (data) => (
            <Details value={data} />
          ))}
        </section>
      )}

      {view === "sources" && (
        <section className="fm-admin-panel fm-admin-panel--transparent" aria-label="知识来源与版本治理">
          <AdminKnowledgeBrowser />
        </section>
      )}
    </div>
  );
}
