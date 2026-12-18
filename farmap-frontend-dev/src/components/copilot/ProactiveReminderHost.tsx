import { useCallback, useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router";
import { Bell, CalendarClock, CheckCheck, Clock, MessageSquareText, Play, X } from "lucide-react";
import {
  dispatchOpenConversation,
  listProactiveNotifications,
  markAllProactiveNotificationsRead,
  markProactiveNotificationRead,
  snoozeProactiveNotification,
  startReminderTask,
  subscribeProactiveNotifications,
  type ProactiveNotificationItem,
} from "@/features/copilot/proactiveNotificationService";
import "./proactive-reminder-host.css";

export type ProactiveReminderHostProps = {
  signedIn: boolean;
};

export function ProactiveReminderHost({ signedIn }: ProactiveReminderHostProps) {
  const navigate = useNavigate();
  const location = useLocation();
  const [items, setItems] = useState<ProactiveNotificationItem[]>([]);
  const [unreadCount, setUnreadCount] = useState(0);
  const [reminderConvId, setReminderConvId] = useState("");
  const [popoverOpen, setPopoverOpen] = useState(false);
  const [activeToast, setActiveToast] = useState<ProactiveNotificationItem | null>(null);
  const [busyId, setBusyId] = useState("");
  const [actionHint, setActionHint] = useState("");
  const rootRef = useRef<HTMLDivElement | null>(null);
  const itemsRef = useRef<ProactiveNotificationItem[]>([]);

  useEffect(() => {
    itemsRef.current = items;
  }, [items]);

  const syncNotifications = useCallback(async () => {
    if (!signedIn) return;
    try {
      const res = await listProactiveNotifications(false, 20);
      setItems(res.items ?? []);
      setUnreadCount(res.unreadCount ?? 0);
      if (res.reminderConversationId) setReminderConvId(res.reminderConversationId);
    } catch {
      // Non-fatal background sync
    }
  }, [signedIn]);

  useEffect(() => {
    if (!signedIn) {
      setItems([]);
      setUnreadCount(0);
      setActiveToast(null);
      return;
    }
    void syncNotifications();

    let cancelled = false;
    let controller = new AbortController();
    let reconnectTimer: number | undefined;

    const connect = async () => {
      while (!cancelled) {
        controller = new AbortController();
        try {
          await subscribeProactiveNotifications((incoming) => {
            const alreadyKnown = itemsRef.current.some((row) => row.notificationId === incoming.notificationId);
            setItems((prev) => {
              const next = [
                incoming,
                ...prev.filter((row) => row.notificationId !== incoming.notificationId),
              ].slice(0, 25);
              itemsRef.current = next;
              return next;
            });
            // Re-sync the authoritative unread count instead of blindly
            // incrementing on duplicate SSE deliveries.
            if (!alreadyKnown && incoming.status === "UNREAD") {
              setUnreadCount((prev) => prev + 1);
            }
            void syncNotifications();
            if (incoming.conversationId) setReminderConvId(incoming.conversationId);
            setActiveToast(incoming);
            setActionHint("");
            // Notify workspace if the user is currently viewing the pinned reminder thread
            window.dispatchEvent(new CustomEvent("farmap:proactive-reminder-received", { detail: incoming }));
          }, controller.signal);
        } catch {
          // Reconnect cleanly after brief delay
        }
        if (cancelled) break;
        await new Promise<void>((resolve) => {
          reconnectTimer = window.setTimeout(resolve, 5000);
        });
      }
    };

    void connect();
    return () => {
      cancelled = true;
      controller.abort();
      if (reconnectTimer !== undefined) window.clearTimeout(reconnectTimer);
    };
  }, [signedIn, syncNotifications]);

  useEffect(() => {
    if (!popoverOpen && !activeToast) return;
    const onPointerDown = (event: MouseEvent) => {
      if (popoverOpen && rootRef.current && !rootRef.current.contains(event.target as Node)) {
        setPopoverOpen(false);
      }
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === "Escape") {
        setPopoverOpen(false);
        setActiveToast(null);
      }
    };
    window.addEventListener("mousedown", onPointerDown);
    window.addEventListener("keydown", onKeyDown);
    return () => {
      window.removeEventListener("mousedown", onPointerDown);
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [popoverOpen, activeToast]);

  if (!signedIn) return null;

  const openReminderConversation = async (item?: ProactiveNotificationItem) => {
    const targetId = item?.conversationId || reminderConvId;
    if (item && item.status === "UNREAD") {
      try {
        await markProactiveNotificationRead(item.notificationId);
        setItems((prev) => {
          const next = prev.map((row) => row.notificationId === item.notificationId ? { ...row, status: "READ" } : row);
          itemsRef.current = next;
          return next;
        });
        setUnreadCount((prev) => Math.max(0, prev - 1));
        void syncNotifications();
      } catch { /* ignore */ }
    }
    setPopoverOpen(false);
    setActiveToast(null);
    if (targetId) {
      dispatchOpenConversation(targetId);
    }
    if (location.pathname !== "/workspace") {
      navigate("/workspace");
    }
  };

  const handleMarkAllRead = async () => {
    try {
      await markAllProactiveNotificationsRead();
      setItems((prev) => {
        const next = prev.map((row) => ({ ...row, status: row.status === "UNREAD" ? "READ" : row.status }));
        itemsRef.current = next;
        return next;
      });
      setUnreadCount(0);
    } catch { /* ignore */ }
  };

  const handleStartTask = async (item: ProactiveNotificationItem) => {
    if (!item.taskId || busyId) return;
    setBusyId(item.notificationId);
    try {
      await startReminderTask(item.taskId);
      await markProactiveNotificationRead(item.notificationId);
      setItems((prev) => {
        const next = prev.map((row) => row.notificationId === item.notificationId ? { ...row, status: "READ" } : row);
        itemsRef.current = next;
        return next;
      });
      setUnreadCount((prev) => Math.max(0, prev - 1));
      void syncNotifications();
      setActionHint("已将该计划标记为执行中。");
      window.setTimeout(() => setActiveToast(null), 1600);
    } catch {
      setActionHint("该计划可能已在执行或已结束，请进入对话查看。");
    } finally {
      setBusyId("");
    }
  };

  const handleSnooze = async (item: ProactiveNotificationItem) => {
    if (busyId) return;
    setBusyId(item.notificationId);
    try {
      const res = await snoozeProactiveNotification(item.notificationId);
      setItems((prev) => {
        const next = prev.map((row) => row.notificationId === item.notificationId ? { ...row, status: "SNOOZED" } : row);
        itemsRef.current = next;
        return next;
      });
      setUnreadCount((prev) => Math.max(0, prev - 1));
      void syncNotifications();
      setActionHint(`已顺延至 ${res.remindAt || "明天 08:00"} 提醒。`);
      window.setTimeout(() => setActiveToast(null), 1800);
    } catch {
      setActionHint("顺延操作暂未成功，请进入对话调整。");
    } finally {
      setBusyId("");
    }
  };

  return (
    <div className="fm-proactive-root" ref={rootRef}>
      <button
        type="button"
        className={`fm-proactive-bell${unreadCount > 0 ? " has-unread" : ""}`}
        aria-label={`农事日程提醒${unreadCount > 0 ? `，${unreadCount} 条未读` : ""}`}
        aria-expanded={popoverOpen}
        title="农事日程提醒"
        onClick={() => {
          setPopoverOpen((prev) => !prev);
          if (!popoverOpen) void syncNotifications();
        }}
      >
        <Bell size={16} aria-hidden="true" />
        {unreadCount > 0 && <span className="fm-proactive-bell__badge">{unreadCount > 99 ? "99+" : unreadCount}</span>}
      </button>

      {popoverOpen && (
        <section className="fm-proactive-popover" role="dialog" aria-label="农事日程提醒中心">
          <header className="fm-proactive-popover__head">
            <div>
              <CalendarClock size={15} aria-hidden="true" />
              <strong>农事日程提醒</strong>
              {unreadCount > 0 && <span className="fm-proactive-popover__pill">{unreadCount} 未读</span>}
            </div>
            <div className="fm-proactive-popover__head-actions">
              {unreadCount > 0 && (
                <button type="button" onClick={() => void handleMarkAllRead()}>
                  <CheckCheck size={13} aria-hidden="true" /> 全部已读
                </button>
              )}
              <button type="button" className="is-primary" onClick={() => void openReminderConversation()}>
                打开专属对话
              </button>
            </div>
          </header>

          <div className="fm-proactive-popover__list">
            {items.length === 0 ? (
              <div className="fm-proactive-popover__empty">
                <p>暂无到期农事提醒</p>
                <span>未来计划到期（默认当天 08:00）时，Agent 将主动推送消息至专属会话「农事日程提醒」。</span>
              </div>
            ) : (
              items.map((item) => (
                <article
                  key={item.notificationId}
                  className={`fm-proactive-item${item.status === "UNREAD" ? " is-unread" : ""}`}
                >
                  <div className="fm-proactive-item__top">
                    <strong>{item.title}</strong>
                    {item.remindAt && <small><Clock size={11} aria-hidden="true" /> {item.remindAt}</small>}
                  </div>
                  <p>{item.content}</p>
                  <div className="fm-proactive-item__actions">
                    <button type="button" className="is-primary" onClick={() => void openReminderConversation(item)}>
                      <MessageSquareText size={12} aria-hidden="true" /> 去对话处理
                    </button>
                    {item.taskId && item.status === "UNREAD" && (
                      <button type="button" disabled={busyId === item.notificationId} onClick={() => void handleStartTask(item)}>
                        <Play size={12} aria-hidden="true" /> 开始执行
                      </button>
                    )}
                    {item.status === "UNREAD" && (
                      <button type="button" disabled={busyId === item.notificationId} onClick={() => void handleSnooze(item)}>
                        顺延至明早 08:00
                      </button>
                    )}
                  </div>
                </article>
              ))
            )}
          </div>
        </section>
      )}

      {activeToast && (
        <aside className="fm-proactive-toast" role="status" aria-live="polite" aria-label="Agent 主动提醒">
          <div className="fm-proactive-toast__head">
            <span className="fm-proactive-toast__tag">
              <Bell size={13} aria-hidden="true" />
              Agent 日程提醒
            </span>
            <button
              type="button"
              className="fm-proactive-toast__close"
              aria-label="关闭提醒"
              onClick={() => setActiveToast(null)}
            >
              <X size={14} aria-hidden="true" />
            </button>
          </div>
          <h4>{activeToast.title}</h4>
          <p>{activeToast.content}</p>
          {actionHint && <small className="fm-proactive-toast__hint">{actionHint}</small>}
          <div className="fm-proactive-toast__actions">
            <button type="button" className="is-primary" onClick={() => void openReminderConversation(activeToast)}>
              进入「农事日程提醒」
            </button>
            {activeToast.taskId && (
              <button
                type="button"
                disabled={busyId === activeToast.notificationId}
                onClick={() => void handleStartTask(activeToast)}
              >
                标记开始
              </button>
            )}
            <button
              type="button"
              disabled={busyId === activeToast.notificationId}
              onClick={() => void handleSnooze(activeToast)}
            >
              顺延 1 天
            </button>
          </div>
        </aside>
      )}
    </div>
  );
}
