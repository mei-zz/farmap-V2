package com.mei.zhgy.service.copilot;

import com.mei.zhgy.service.CurrentWeatherService;
import com.mei.zhgy.service.field.FarmField;
import com.mei.zhgy.service.field.FarmFieldService;
import com.mei.zhgy.service.operations.OperationsTaskService;
import com.mei.zhgy.vo.CurrentWeatherResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 3-Layer Agent Proactive Due-Plan Reminder Engine:
 * 1) Authoritative server-side @Scheduled scan + DB unique idempotency lock (operations_reminder_log)
 * 2) Live weather-enriched Agent message persisted into both agent_proactive_notifications and the user's
 *    pinned dedicated conversation "农事日程提醒"
 * 3) Real-time user-scoped SSE push + offline unread sync API
 */
@Service
public class ProactiveReminderService {
    private static final Logger log = LoggerFactory.getLogger(ProactiveReminderService.class);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbc;
    private final OperationsTaskService operationsTaskService;
    private final CopilotConversationService conversationService;
    private final FarmFieldService farmFieldService;
    private final CurrentWeatherService currentWeatherService;

    private final Map<Long, CopyOnWriteArrayList<SseEmitter>> emittersByUser = new ConcurrentHashMap<>();
    private volatile boolean schemaReady;

    @Autowired
    public ProactiveReminderService(@Autowired(required = false) JdbcTemplate jdbc,
                                    OperationsTaskService operationsTaskService,
                                    CopilotConversationService conversationService,
                                    @Autowired(required = false) FarmFieldService farmFieldService,
                                    @Autowired(required = false) CurrentWeatherService currentWeatherService) {
        this.jdbc = jdbc;
        this.operationsTaskService = operationsTaskService;
        this.conversationService = conversationService;
        this.farmFieldService = farmFieldService;
        this.currentWeatherService = currentWeatherService;
    }

    @PostConstruct
    public void initSchema() {
        ensureSchema();
    }

    private void ensureSchema() {
        if (schemaReady || jdbc == null) return;
        synchronized (this) {
            if (schemaReady) return;
            try {
                jdbc.execute("""
                        CREATE TABLE IF NOT EXISTS operations_reminder_log (
                            id VARCHAR(80) PRIMARY KEY,
                            task_id VARCHAR(80) NOT NULL,
                            trigger_key VARCHAR(120) NOT NULL,
                            user_id BIGINT NOT NULL,
                            notification_id VARCHAR(80) NOT NULL,
                            triggered_at TIMESTAMP(3) NOT NULL,
                            UNIQUE KEY uk_ops_reminder_task_trigger (task_id, trigger_key),
                            INDEX idx_ops_reminder_user (user_id)
                        )
                        """);
                jdbc.execute("""
                        CREATE TABLE IF NOT EXISTS agent_proactive_notifications (
                            notification_id VARCHAR(80) PRIMARY KEY,
                            user_id BIGINT NOT NULL,
                            farm_id INT NULL,
                            field_id VARCHAR(100) NULL,
                            field_name VARCHAR(160) NULL,
                            task_id VARCHAR(80) NULL,
                            conversation_id VARCHAR(96) NOT NULL,
                            title VARCHAR(200) NOT NULL,
                            content TEXT NOT NULL,
                            weather_tip VARCHAR(300) NULL,
                            scheduled_for VARCHAR(40) NULL,
                            remind_at VARCHAR(40) NULL,
                            status VARCHAR(24) NOT NULL DEFAULT 'UNREAD',
                            created_at TIMESTAMP(3) NOT NULL,
                            read_at TIMESTAMP(3) NULL,
                            INDEX idx_proactive_notif_user_status (user_id, status, created_at)
                        )
                        """);
                schemaReady = true;
            } catch (Exception ex) {
                log.warn("Failed to ensure proactive reminder schema: {}", ex.getMessage());
            }
        }
    }

    public SseEmitter subscribe(Long userId) {
        SseEmitter emitter = new SseEmitter(30 * 60 * 1000L);
        CopyOnWriteArrayList<SseEmitter> list = emittersByUser.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        Runnable cleanup = () -> {
            list.remove(emitter);
            if (list.isEmpty()) emittersByUser.remove(userId, list);
        };
        emitter.onCompletion(cleanup);
        emitter.onTimeout(() -> { cleanup.run(); emitter.complete(); });
        emitter.onError(ignored -> cleanup.run());
        try {
            String reminderConvId = conversationService.ensureProactiveReminderConversation(userId);
            emitter.send(SseEmitter.event().name("connected").data(Map.of(
                    "status", "READY",
                    "reminderConversationId", reminderConvId,
                    "serverTime", Instant.now().toString()
            ), MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            cleanup.run();
        }
        return emitter;
    }

    @Scheduled(fixedRate = 25_000)
    public void sendHeartbeats() {
        if (emittersByUser.isEmpty()) return;
        String now = Instant.now().toString();
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : emittersByUser.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().name("heartbeat").data(Map.of("at", now), MediaType.APPLICATION_JSON));
                } catch (Exception ex) {
                    entry.getValue().remove(emitter);
                }
            }
        }
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 12_000)
    public void scheduledScan() {
        scanAndDispatchDueReminders(null);
    }

    public int scanAndDispatchDueReminders(Long onlyUserId) {
        if (jdbc == null || operationsTaskService == null || conversationService == null) return 0;
        ensureSchema();
        List<Map<String, Object>> dueTasks = operationsTaskService.listDueReminderTasks(LocalDateTime.now(SHANGHAI));
        int fired = 0;
        for (Map<String, Object> task : dueTasks) {
            Long userId = toLong(task.get("ownerUserId"));
            if (userId == null) continue;
            if (onlyUserId != null && !onlyUserId.equals(userId)) continue;
            String taskId = str(task.get("taskId"));
            String effectiveRemindAt = str(task.get("effectiveRemindAt"));
            if (taskId == null || effectiveRemindAt == null) continue;
            String triggerKey = "REMIND:" + effectiveRemindAt;
            String notificationId = "notif-" + UUID.randomUUID();
            if (!claimIdempotencyLock(taskId, triggerKey, userId, notificationId)) {
                continue;
            }
            try {
                Map<String, Object> notification = dispatchReminderForTask(userId, task, effectiveRemindAt, notificationId);
                pushToUser(userId, "proactive.reminder", notification);
                fired++;
                log.info("Proactive Agent reminder dispatched: userId={}, taskId={}, title='{}', remindAt={}",
                        userId, taskId, task.get("title"), effectiveRemindAt);
            } catch (Exception ex) {
                log.warn("Failed to dispatch proactive reminder for taskId={}: {}", taskId, ex.getMessage());
            }
        }
        return fired;
    }

    private boolean claimIdempotencyLock(String taskId, String triggerKey, Long userId, String notificationId) {
        try {
            int inserted = jdbc.update(
                    "INSERT IGNORE INTO operations_reminder_log (id, task_id, trigger_key, user_id, notification_id, triggered_at) VALUES (?,?,?,?,?,?)",
                    "rl-" + UUID.randomUUID(), taskId, triggerKey, userId, notificationId, Timestamp.from(Instant.now()));
            return inserted == 1;
        } catch (Exception ex) {
            log.debug("Idempotency lock claim skipped for taskId={}: {}", taskId, ex.getMessage());
            return false;
        }
    }

    private Map<String, Object> dispatchReminderForTask(Long userId, Map<String, Object> task,
                                                        String effectiveRemindAt, String notificationId) {
        String taskId = str(task.get("taskId"));
        String title = str(task.get("title"));
        String fieldId = str(task.get("fieldId"));
        String scheduledFor = str(task.get("scheduledFor"));
        String goal = str(task.get("goal"));
        String priority = str(task.get("priority"));

        Integer farmId = null;
        String fieldName = fieldId;
        if (farmFieldService != null && fieldId != null) {
            try {
                FarmField f = farmFieldService.get(fieldId, userId);
                if (f != null) {
                    farmId = f.getFarmId();
                    if (f.getName() != null && !f.getName().isBlank()) fieldName = f.getName();
                }
            } catch (Exception ignored) {}
        }

        String weatherTip = buildWeatherTip(farmId, userId, title);
        String priorityCn = "HIGH".equalsIgnoreCase(priority) ? "高优先级" : "LOW".equalsIgnoreCase(priority) ? "低优先级" : "常规计划";

        StringBuilder md = new StringBuilder();
        md.append("### 农事日程到期提醒：").append(title == null ? "待执行计划" : title).append("\n\n");
        md.append("您有一项已排期的农事计划已到达提醒时间（**").append(effectiveRemindAt).append("**），请及时安排执行：\n\n");
        md.append("- **计划事项**：").append(title).append("（").append(priorityCn).append("）\n");
        if (fieldName != null) md.append("- **关联地块**：").append(fieldName).append("\n");
        if (scheduledFor != null) md.append("- **计划日期**：").append(scheduledFor).append("\n");
        if (goal != null && !goal.isBlank() && !goal.equals(title)) {
            md.append("- **作业说明**：").append(goal.replace("\n", " ")).append("\n");
        }
        if (weatherTip != null && !weatherTip.isBlank()) {
            md.append("- **实时气象参考**：").append(weatherTip).append("\n");
        }
        md.append("\n您可以直接在这里回复我：**“标记开始执行”**、**“改到明天上午”** 或 **“删除这个计划”**，我会立即为您同步更新任务日历。");

        Map<String, Object> uiBlock = null;
        if (farmId != null) {
            Map<String, Object> blockData = new LinkedHashMap<>();
            blockData.put("farmId", farmId);
            if (fieldId != null) blockData.put("fieldId", fieldId);
            blockData.put("taskView", "calendar");
            if (scheduledFor != null) {
                blockData.put("from", scheduledFor);
                blockData.put("to", scheduledFor);
            }
            uiBlock = new LinkedHashMap<>();
            uiBlock.put("blockId", "proactive-block-" + notificationId);
            uiBlock.put("runId", "proactive-" + notificationId);
            uiBlock.put("blockKey", "proactive:task:" + taskId);
            uiBlock.put("componentType", "OperationsQueryCard");
            uiBlock.put("schemaVersion", 1);
            uiBlock.put("title", "相关农事日历 · " + (title == null ? "今日计划" : title));
            uiBlock.put("summary", "点击卡片可查看或直接编辑计划排期");
            uiBlock.put("status", "ready");
            uiBlock.put("data", blockData);
            uiBlock.put("actions", List.of());
            uiBlock.put("evidenceIds", List.of());
            uiBlock.put("provenance", List.of());
            String nowIso = Instant.now().toString();
            uiBlock.put("createdAt", nowIso);
            uiBlock.put("updatedAt", nowIso);
        }

        String conversationId = conversationService.appendProactiveReminderTurn(
                userId, "proactive-" + notificationId, md.toString(), uiBlock);

        Instant now = Instant.now();
        String shortContent = (fieldName != null ? fieldName + " · " : "")
                + (title == null ? "农事计划" : title)
                + (weatherTip != null ? "｜" + weatherTip : "");
        if (shortContent.length() > 380) shortContent = shortContent.substring(0, 380) + "…";

        jdbc.update("""
                INSERT INTO agent_proactive_notifications
                (notification_id, user_id, farm_id, field_id, field_name, task_id, conversation_id, title, content, weather_tip, scheduled_for, remind_at, status, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                notificationId, userId, farmId, fieldId, fieldName, taskId, conversationId,
                "到期提醒：" + (title == null ? "农事计划" : title),
                shortContent, weatherTip, scheduledFor, effectiveRemindAt, "UNREAD", Timestamp.from(now));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("notificationId", notificationId);
        payload.put("userId", userId);
        payload.put("farmId", farmId);
        payload.put("fieldId", fieldId);
        payload.put("fieldName", fieldName);
        payload.put("taskId", taskId);
        payload.put("conversationId", conversationId);
        payload.put("title", "到期提醒：" + (title == null ? "农事计划" : title));
        payload.put("taskTitle", title);
        payload.put("content", shortContent);
        payload.put("weatherTip", weatherTip);
        payload.put("scheduledFor", scheduledFor);
        payload.put("remindAt", effectiveRemindAt);
        payload.put("status", "UNREAD");
        payload.put("createdAt", now.toString());
        return payload;
    }

    private String buildWeatherTip(Integer farmId, Long userId, String taskTitle) {
        if (currentWeatherService == null || farmId == null) return null;
        try {
            CurrentWeatherResponse w = currentWeatherService.get(farmId, userId);
            if (w == null || !"READY".equalsIgnoreCase(w.status())) return null;
            String cond = w.condition() == null ? "未知" : w.condition();
            String temp = w.temperature() == null ? "" : w.temperature() + "°C";
            boolean rainRisk = cond.contains("雨") || (w.rainfallForecast24h() != null && w.rainfallForecast24h() >= 1.0);
            boolean sprayTask = taskTitle != null && (taskTitle.contains("药") || taskTitle.contains("喷") || taskTitle.contains("硫合剂") || taskTitle.contains("清园"));
            String base = "当前天气 " + cond + (temp.isEmpty() ? "" : " " + temp);
            if (rainRisk && sprayTask) {
                return base + "（有降雨风险，施药作业建议避开降水窗口或顺延）";
            }
            if (rainRisk) {
                return base + "（未来24h有降水，请注意田间防滑与排水）";
            }
            return base + "，气象条件基本适宜田间作业";
        } catch (Exception ignored) {
            return null;
        }
    }

    public Map<String, Object> listNotifications(Long userId, boolean unreadOnly, int limit) {
        ensureSchema();
        String convId = conversationService.ensureProactiveReminderConversation(userId);
        int safeLimit = Math.max(1, Math.min(limit, 50));
        if (jdbc == null) {
            return Map.of("items", List.of(), "unreadCount", 0, "reminderConversationId", convId);
        }
        String where = unreadOnly ? "WHERE user_id=? AND status='UNREAD'" : "WHERE user_id=?";
        List<Map<String, Object>> items = jdbc.query(
                "SELECT notification_id,farm_id,field_id,field_name,task_id,conversation_id,title,content,weather_tip,scheduled_for,remind_at,status,created_at,read_at "
                        + "FROM agent_proactive_notifications " + where + " ORDER BY created_at DESC LIMIT " + safeLimit,
                (rs, rowNum) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("notificationId", rs.getString("notification_id"));
                    m.put("farmId", rs.getObject("farm_id"));
                    m.put("fieldId", rs.getString("field_id"));
                    m.put("fieldName", rs.getString("field_name"));
                    m.put("taskId", rs.getString("task_id"));
                    m.put("conversationId", rs.getString("conversation_id"));
                    m.put("title", rs.getString("title"));
                    m.put("content", rs.getString("content"));
                    m.put("weatherTip", rs.getString("weather_tip"));
                    m.put("scheduledFor", rs.getString("scheduled_for"));
                    m.put("remindAt", rs.getString("remind_at"));
                    m.put("status", rs.getString("status"));
                    Timestamp created = rs.getTimestamp("created_at");
                    m.put("createdAt", created == null ? null : created.toInstant().toString());
                    Timestamp read = rs.getTimestamp("read_at");
                    m.put("readAt", read == null ? null : read.toInstant().toString());
                    return m;
                }, userId);
        Integer unreadCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agent_proactive_notifications WHERE user_id=? AND status='UNREAD'",
                Integer.class, userId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("unreadCount", unreadCount == null ? 0 : unreadCount);
        out.put("reminderConversationId", convId);
        return out;
    }

    public void markRead(String notificationId, Long userId) {
        if (jdbc == null || notificationId == null) return;
        ensureSchema();
        jdbc.update("UPDATE agent_proactive_notifications SET status='READ', read_at=? WHERE notification_id=? AND user_id=? AND status='UNREAD'",
                Timestamp.from(Instant.now()), notificationId, userId);
    }

    public void markAllRead(Long userId) {
        if (jdbc == null) return;
        ensureSchema();
        jdbc.update("UPDATE agent_proactive_notifications SET status='READ', read_at=? WHERE user_id=? AND status='UNREAD'",
                Timestamp.from(Instant.now()), userId);
    }

    public Map<String, Object> snoozeOneDay(String notificationId, Long userId) {
        ensureSchema();
        if (jdbc == null) return Map.of("snoozed", false);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT task_id, scheduled_for, title FROM agent_proactive_notifications WHERE notification_id=? AND user_id=?",
                notificationId, userId);
        if (rows.isEmpty()) return Map.of("snoozed", false);
        String taskId = str(rows.get(0).get("task_id"));
        String currentDateStr = str(rows.get(0).get("scheduled_for"));
        LocalDate base = LocalDate.now(SHANGHAI);
        if (currentDateStr != null && currentDateStr.length() >= 10) {
            try {
                LocalDate parsed = LocalDate.parse(currentDateStr.substring(0, 10));
                if (parsed.isAfter(base)) base = parsed;
            } catch (Exception ignored) {}
        }
        String nextDate = base.plusDays(1).toString();
        String nextRemindAt = nextDate + " 08:00";
        if (taskId != null) {
            try {
                operationsTaskService.updateTaskDetails(taskId, new OperationsTaskService.UpdateTaskCommand(
                        null, null, null, null, nextDate, nextRemindAt, true, null), userId);
            } catch (Exception ex) {
                log.warn("Snooze task update skipped for taskId={}: {}", taskId, ex.getMessage());
            }
        }
        jdbc.update("UPDATE agent_proactive_notifications SET status='SNOOZED', read_at=? WHERE notification_id=? AND user_id=?",
                Timestamp.from(Instant.now()), notificationId, userId);
        return Map.of("snoozed", true, "taskId", taskId == null ? "" : taskId, "scheduledFor", nextDate, "remindAt", nextRemindAt);
    }

    private void pushToUser(Long userId, String eventName, Object data) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByUser.get(userId);
        if (list == null || list.isEmpty()) return;
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(data, MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                list.remove(emitter);
            }
        }
    }

    private Long toLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v == null) return null;
        try { return Long.valueOf(String.valueOf(v)); } catch (Exception ignored) { return null; }
    }

    private String str(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }
}
