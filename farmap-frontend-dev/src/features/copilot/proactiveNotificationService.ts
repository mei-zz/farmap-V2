import { permanence } from "@/utils/permanence";
import { req } from "@/utils/reqeust";
import { readServerSentEvents, requestUrl } from "@/utils/sse";

export type ProactiveNotificationItem = {
  notificationId: string;
  farmId?: number;
  fieldId?: string;
  fieldName?: string;
  taskId?: string;
  conversationId: string;
  title: string;
  taskTitle?: string;
  content: string;
  weatherTip?: string;
  scheduledFor?: string;
  remindAt?: string;
  status: "UNREAD" | "READ" | "SNOOZED" | string;
  createdAt?: string;
  readAt?: string;
};

export type ProactiveNotificationListResponse = {
  items: ProactiveNotificationItem[];
  unreadCount: number;
  reminderConversationId: string;
};

type ApiEnvelope<T> = {
  code?: number;
  msg?: string;
  data?: T;
};

export const OPEN_CONVERSATION_EVENT = "farmap:open-conversation";
export const PENDING_CONVERSATION_KEY = "farmap.pending-open-conversation";

export function dispatchOpenConversation(conversationId: string): void {
  if (typeof window === "undefined" || !conversationId) return;
  window.sessionStorage.setItem(PENDING_CONVERSATION_KEY, conversationId);
  window.dispatchEvent(new CustomEvent(OPEN_CONVERSATION_EVENT, { detail: { conversationId } }));
}

export function consumePendingConversationId(): string | undefined {
  if (typeof window === "undefined") return undefined;
  const id = window.sessionStorage.getItem(PENDING_CONVERSATION_KEY);
  if (id) window.sessionStorage.removeItem(PENDING_CONVERSATION_KEY);
  return id || undefined;
}

function authHeader() {
  return { Authorization: `Bearer ${permanence.token.useToken()}` };
}

export async function listProactiveNotifications(unreadOnly = false, limit = 20): Promise<ProactiveNotificationListResponse> {
  const res = await req.get<ApiEnvelope<ProactiveNotificationListResponse>>(
    `/api/copilot/notifications?unreadOnly=${unreadOnly ? "true" : "false"}&limit=${limit}`,
    authHeader(),
  );
  return res.data ?? { items: [], unreadCount: 0, reminderConversationId: "" };
}

export async function markProactiveNotificationRead(notificationId: string): Promise<void> {
  await req.post(`/api/copilot/notifications/${encodeURIComponent(notificationId)}/read`, {}, authHeader());
}

export async function markAllProactiveNotificationsRead(): Promise<void> {
  await req.post("/api/copilot/notifications/read-all", {}, authHeader());
}

export async function snoozeProactiveNotification(notificationId: string): Promise<{ scheduledFor?: string; remindAt?: string }> {
  const res = await req.post<Record<string, never>, ApiEnvelope<{ scheduledFor?: string; remindAt?: string }>>(
    `/api/copilot/notifications/${encodeURIComponent(notificationId)}/snooze`,
    {},
    authHeader(),
  );
  return res.data ?? {};
}

export async function startReminderTask(taskId: string): Promise<void> {
  await req.post(`/api/operations/tasks/${encodeURIComponent(taskId)}/start`, {}, authHeader());
}

export async function subscribeProactiveNotifications(
  onReminder: (item: ProactiveNotificationItem) => void,
  signal: AbortSignal,
): Promise<void> {
  const token = permanence.token.useToken();
  if (!token || token === "NO_TOKEN_STORED") return;
  const response = await fetch(requestUrl("/api/copilot/notifications/stream"), {
    method: "GET",
    headers: {
      Accept: "text/event-stream",
      Authorization: `Bearer ${token}`,
    },
    signal,
  });
  if (!response.ok || !response.body) return;
  await readServerSentEvents(response, (evt) => {
    if (evt.event === "proactive.reminder" && evt.data && typeof evt.data === "object") {
      onReminder(evt.data as ProactiveNotificationItem);
    }
  });
}
