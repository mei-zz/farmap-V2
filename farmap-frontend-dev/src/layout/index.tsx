import { useEffect, useState } from "react";
import { Avatar, Button, Dropdown, Flex, Layout as AntLayout, Select, Tooltip } from "antd";
import { LogoutOutlined, UserOutlined } from "@ant-design/icons";
import { Calendar, LogOut, MessageSquare, Sprout } from "lucide-react";
import { NavLink, Outlet, useLoaderData, useLocation, useNavigate, useRevalidator } from "react-router";
import { loadCurrentWeather } from "@/features/agricultural/context";
import { clearCopilotConversation } from "@/features/copilot/service";
import { primaryNavigation, settingsNavigation, type UserRole } from "@/routes/navigation";
import { useAIContextStore } from "@/store/aiContext";
import { useCopilotStore } from "@/store/copilot";
import { useUserStore, type UserStoreState } from "@/store/user";
import { formatCurrentLocalDate } from "@/utils/currentDate";
import { clearDemoSession } from "@/utils/demoSession";
import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import AccountLogin from "@/views/login";
import { ProactiveReminderHost } from "@/components/copilot/ProactiveReminderHost";
import type { WorkspaceSession } from "./session";
import "./shell.css";
import "./design-system.css";

const { Header, Content } = AntLayout;
const farmStorageKey = "farmap.selected-farm-id";
const localOnlyKeys = ["user", "token", "accessToken", "farm", farmStorageKey];
type FarmField = { fieldId: string; name: string; crop?: string; area?: number; growthStage?: string };
export type SessionLoaderResult = { checkedToken: string; isExpired: boolean };

const ROLE_LABELS: Record<UserRole, string> = {
  admin: "管理员",
  expert: "农艺专家",
  user: "果园成员",
  viewer: "只读访客",
  guest: "访客",
};

function userInitials(name?: string): string {
  const clean = (name || "").trim();
  if (!clean) return "FM";
  if (/^[a-zA-Z0-9._-]+$/.test(clean)) return clean.slice(0, 2).toUpperCase();
  return clean.slice(0, 1);
}

export async function loadWorkspaceSession(): Promise<SessionLoaderResult> {
  const checkedToken = permanence.token.useToken();
  if (checkedToken === "NO_TOKEN_STORED" || !permanence.user.useUserStore()) return { checkedToken, isExpired: true };
  try {
    const response = await req.get<{ data?: { isExpired?: boolean; isValid?: boolean } }>("/user/validate-token", { Authorization: `Bearer ${checkedToken}` });
    return { checkedToken, isExpired: response.data?.isExpired !== false || response.data?.isValid === false };
  } catch { return { checkedToken, isExpired: true }; }
}

export default function Layout() {
  const loader = useLoaderData<SessionLoaderResult>();
  const [signedInToken, setSignedInToken] = useState("");
  const [loginOpen, setLoginOpen] = useState(false);
  const [date, setDate] = useState(() => new Date());
  const [loadedFields, setLoadedFields] = useState<{ farmId: number; items: FarmField[] }>();
  const revalidator = useRevalidator();
  const navigate = useNavigate();
  const location = useLocation();
  const token = permanence.token.useToken();
  const storedUser = permanence.user.useUserStore();
  const signedIn = Boolean(storedUser && token !== "NO_TOKEN_STORED" &&
    (loader.checkedToken === token ? !loader.isExpired : signedInToken === token));
  const role: UserRole = signedIn && storedUser ? storedUser.role : "guest";
  const farms = signedIn ? storedUser?.farms ?? [] : [];
  const username = signedIn ? storedUser?.username : undefined;
  const context = useAIContextStore((state) => state.context);
  const setContext = useAIContextStore((state) => state.setContext);
  const isCopilotOpen = useCopilotStore((state) => state.isOpen);
  const farmId = farms.find((farm) => farm.id === context.currentFarm.id)?.id
    ?? farms.find((farm) => farm.id === Number(localStorage.getItem(farmStorageKey)))?.id
    ?? farms[0]?.id;
  const fields = loadedFields?.farmId === farmId ? loadedFields?.items ?? [] : [];

  useEffect(() => {
    clearDemoSession();
    const timer = window.setInterval(() => setDate(new Date()), 60_000);
    return () => window.clearInterval(timer);
  }, []);

  useEffect(() => {
    if (location.pathname !== "/workspace") setContext({ currentPage: location.pathname, pageKey: location.pathname });
  }, [location.pathname, setContext]);

  const today = new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai", year: "numeric", month: "2-digit", day: "2-digit" }).format(date);
  const referenceDate = context.referenceDate?.slice(0, 10) || today;
  useEffect(() => {
    if (signedIn && !useAIContextStore.getState().context.referenceDate) setContext({ referenceDate: today });
  }, [today, setContext, signedIn]);

  useEffect(() => {
    if (!isCopilotOpen || !signedIn) return;
    if (location.pathname !== "/workspace") navigate("/workspace");
    useCopilotStore.getState().close();
  }, [isCopilotOpen, location.pathname, navigate, signedIn]);

  useEffect(() => {
    if (!signedIn || farmId === undefined) return;
    const farm = farms.find((item) => item.id === farmId);
    if (!farm || farm.id === useAIContextStore.getState().context.currentFarm.id) return;
    setContext({ ...clearFieldContext, currentFarm: { id: farm.id, name: farm.name, address: "" }, currentWeather: undefined });
  }, [farmId, farms, setContext, signedIn]);

  useEffect(() => {
    if (!signedIn || farmId === undefined) return;
    let live = true;
    setContext({ currentWeather: undefined });
    void loadCurrentWeather(farmId, token).then((weather) => {
      if (!live) return;
      setContext({ currentWeather: {
        summary: weather.condition ?? "暂无气象观测",
        temperature: weather.status === "READY" && weather.temperature ? `${weather.temperature}°C` : "—",
        precipitation: weather.rainfallForecast24h !== undefined ? `未来24小时 ${weather.rainfallForecast24h.toFixed(1)} mm` : "暂无降雨信息",
        updatedAt: weather.observedAt ?? weather.retrievedAt ?? new Date().toISOString(),
        rainfall14d: weather.rainfall14d,
        rainfallForecast24h: weather.rainfallForecast24h,
        rainfallProbability24h: weather.rainfallProbability24h,
        rainfallForecast: weather.rainfallForecast,
        rainfallForecastDays: weather.rainfallForecastDays,
        forecast: weather.forecast,
      } });
    }).catch(() => undefined);
    void req.get<{ data?: FarmField[] }>(`/api/farms/${farmId}/fields`, { Authorization: `Bearer ${token}` }).then((response) => {
      if (!live) return;
      setLoadedFields({ farmId, items: (response.data ?? []).filter((field) => field.fieldId && field.name) });
    }).catch(() => { if (live) setLoadedFields({ farmId, items: [] }); });
    return () => { live = false; };
  }, [farmId, setContext, signedIn, token]);

  function chooseFarm(id: number) {
    const farm = farms.find((item) => item.id === id);
    if (!farm) return;
    localStorage.setItem(farmStorageKey, String(id));
    setContext({ ...clearFieldContext, currentFarm: { id, name: farm.name, address: "" }, currentWeather: undefined });
    useCopilotStore.getState().setContext(undefined);
  }

  function chooseField(id: string | undefined) {
    const field = fields.find((item) => item.fieldId === id);
    setContext({ ...clearFieldContext,
      currentField: field ? { id: field.fieldId, name: field.name, area: field.area ?? 0, crop: field.crop ?? "" } : undefined,
      currentCrop: field?.crop ? { name: field.crop, growthStage: field.growthStage } : undefined,
      currentPhenology: field?.growthStage ? { stage: field.growthStage, progress: 0 } : undefined,
    });
    useCopilotStore.getState().setContext(undefined);
  }

  function acceptAccount(nextToken: string, user: UserStoreState) {
    resetWorkspaceIdentity();
    // A fresh login must start from the account's default farm, not a stale selection from a previous session.
    localStorage.removeItem(farmStorageKey);
    permanence.token.setToken(nextToken);
    permanence.user.setUserStore(user);
    useUserStore.getState().login(user);
    setLoadedFields(undefined);
    setSignedInToken(nextToken);
    setLoginOpen(false);
    void revalidator.revalidate();
  }

  function signOut() {
    resetWorkspaceIdentity();
    localOnlyKeys.forEach((key) => localStorage.removeItem(key));
    useUserStore.getState().logout();
    setLoadedFields(undefined);
    setSignedInToken("");
    navigate("/workspace", { replace: true });
  }

  const session: WorkspaceSession = { signedIn, role, openLogin: () => setLoginOpen(true) };
  const nav = [...primaryNavigation, settingsNavigation].filter((item) => item.roles.includes(role) && (signedIn || item.key === "agent"));
  const inWorkspace = location.pathname === "/workspace";
  const routeRoot = location.pathname.split("/")[1];
  const activeKey = ["workspace", "planning", "diagnosis", "analysis"].includes(routeRoot) ? "agent" : routeRoot === "admin" ? "settings" : routeRoot;
  const rawWeatherBrief = context.currentWeather
    ? [
        context.currentWeather.summary && context.currentWeather.summary !== "暂无气象观测"
          ? context.currentWeather.summary
          : undefined,
        context.currentWeather.temperature && context.currentWeather.temperature !== "—"
          ? context.currentWeather.temperature
          : undefined,
      ].filter(Boolean).join(" ")
    : "";
  const weatherBrief = rawWeatherBrief && rawWeatherBrief !== "—" ? rawWeatherBrief : "";

  return <AntLayout className={`farmap-shell agent-shell${signedIn ? " has-account" : ""}`}>
    {signedIn && <aside className="agent-shell__rail" aria-label="主导航">
      <NavLink to="/workspace" className="agent-shell__rail-mark" aria-label="FarMap 工作台">
        <span className="agent-shell__rail-emblem" aria-hidden="true">
          <Sprout size={19} strokeWidth={1.85} />
        </span>
        <span className="agent-shell__rail-brand">FarMap</span>
      </NavLink>
      <nav className="agent-shell__nav">{nav.map((item) => {
        const Icon = item.icon;
        const isActive = activeKey === item.key || (item.key === "agent" && inWorkspace);
        return <Tooltip key={item.key} title={item.label} placement="right">
          <NavLink to={item.path} aria-label={item.label}
            className={`agent-shell__nav-link${isActive ? " is-active" : ""}`}>
            <Icon size={18} strokeWidth={1.75} />
            <span className="agent-shell__nav-label">{item.shortLabel ?? item.label}</span>
          </NavLink>
        </Tooltip>;
      })}</nav>
      <div className="agent-shell__rail-footer">
        <div className="agent-shell__rail-profile" title={`${username || ""}（${ROLE_LABELS[role]}）`}>
          <span className="agent-shell__rail-avatar" aria-hidden="true">{userInitials(username)}</span>
          <span className="agent-shell__rail-user">{username}</span>
          <small className="agent-shell__rail-role">{ROLE_LABELS[role]}</small>
        </div>
        <Tooltip title="退出登录" placement="right">
          <button type="button" className="agent-shell__rail-action" aria-label="快捷退出登录" onClick={signOut}>
            <LogOut size={16} strokeWidth={1.75} />
          </button>
        </Tooltip>
      </div>
    </aside>}
    <AntLayout className="farmap-main agent-shell__main">
      <Header className="farmap-header agent-shell__header">
        <div className="agent-shell__header-left">
          <NavLink to="/workspace" className="agent-shell__brand">
            FarMap{!signedIn && <span>农事智能工作台</span>}
          </NavLink>
          {signedIn && <div className="agent-shell__scope" aria-label="共享农场上下文">
            <span className="agent-shell__scope-dot" aria-hidden="true">·</span>
            <Select aria-label="当前农场" className="agent-shell__farm-select" value={farmId} placeholder="暂无农场"
              options={farms.map(({ id, name }) => ({ value: id, label: name }))} onChange={chooseFarm} />
            <span className="agent-shell__scope-dot" aria-hidden="true">·</span>
            <Select aria-label="当前地块" className="agent-shell__field-select" placeholder="全部地块" allowClear
              value={context.currentField?.id}
              options={fields.length > 0
                ? fields.map(({ fieldId, name }) => ({ value: fieldId, label: name }))
                : context.currentField?.id
                  ? [{ value: context.currentField.id, label: context.currentField.name || "当前地块" }]
                  : []}
              onChange={chooseField} />
            {context.currentCrop?.name && <span className="agent-shell__scope-label">{context.currentCrop.name}</span>}
          </div>}
        </div>
        <Flex align="center" gap={10} className="agent-shell__header-right">
          <div className="agent-shell__status-capsule">
            {signedIn && weatherBrief && <span className="agent-shell__weather" title={context.currentWeather?.precipitation || undefined}>
              <i className="agent-shell__live-dot" aria-hidden="true" />
              <span>{weatherBrief}</span>
            </span>}
            {signedIn && weatherBrief && <span className="agent-shell__capsule-sep" aria-hidden="true">·</span>}
            {signedIn ? <label className="agent-shell__date agent-shell__date-picker">
              <Calendar size={13} strokeWidth={1.8} aria-hidden="true" />
              <input type="date" aria-label="参考日期" value={referenceDate}
                onChange={(event) => setContext({ referenceDate: event.target.value || today })} />
            </label> : <span className="agent-shell__date">
              <Calendar size={13} strokeWidth={1.8} aria-hidden="true" /> {formatCurrentLocalDate(date)}
            </span>}
          </div>
          {signedIn && !inWorkspace && <Button className="agent-shell__takeover" aria-label="让 Agent 接管当前上下文"
            icon={<MessageSquare size={14} strokeWidth={1.8} />}
            onClick={() => useCopilotStore.getState().open()}><span className="agent-shell__takeover-text">询问 Agent</span></Button>}
          <ProactiveReminderHost signedIn={signedIn} />
          {signedIn ? <Dropdown trigger={["click"]} menu={{ items: [
            { key: "user", label: `${username}（${ROLE_LABELS[role]}）`, disabled: true },
            { key: "logout", icon: <LogoutOutlined />, label: "退出登录", onClick: signOut },
          ] }}><Button type="text" aria-label="账号菜单" className="agent-shell__user">
            <span className="agent-shell__user-avatar" aria-hidden="true">{userInitials(username)}</span>
            <span className="agent-shell__user-name">{username}</span>
          </Button></Dropdown>
            : <Button type="text" className="agent-shell__login-entry" aria-label="登录" onClick={session.openLogin}>
              <Avatar size={28} icon={<UserOutlined />} />登录
            </Button>}
        </Flex>
      </Header>
      <Content className={`farmap-content agent-shell__content ${inWorkspace ? "is-workspace" : ""}`}>
        <Outlet key={signedIn ? `account-${username}` : "guest"} context={session} />
      </Content>
    </AntLayout>
    {loginOpen && !signedIn && <AccountLogin onClose={() => setLoginOpen(false)} onLogin={acceptAccount} />}
  </AntLayout>;
}

const clearFieldContext = {
  currentField: undefined, currentCrop: undefined, currentLocation: undefined, currentPhenology: undefined,
  selectedImages: [], selectedDevice: undefined, selectedDiagnosis: undefined, agentRunId: undefined, taskId: undefined,
};

function resetWorkspaceIdentity() {
  clearDemoSession();
  clearCopilotConversation();
  useAIContextStore.getState().resetContext();
  const copilot = useCopilotStore.getState();
  copilot.clearMessages();
  copilot.setDraft("");
  copilot.setContext(undefined);
  copilot.close();
}
