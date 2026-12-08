package com.mei.zhgy.controller;

import com.mei.zhgy.context.BaseContext;
import com.mei.zhgy.result.Result;
import com.mei.zhgy.service.agent.AgentAccessException;
import com.mei.zhgy.service.copilot.ProactiveReminderService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

@RestController
@RequestMapping("/api/copilot/notifications")
public class ProactiveNotificationController {
    private final ProactiveReminderService reminders;

    public ProactiveNotificationController(ProactiveReminderService reminders) {
        this.reminders = reminders;
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return reminders.subscribe(actor());
    }

    @GetMapping
    public Result<Map<String, Object>> list(@RequestParam(defaultValue = "false") boolean unreadOnly,
                                            @RequestParam(defaultValue = "20") int limit) {
        return Result.success(reminders.listNotifications(actor(), unreadOnly, limit));
    }

    @PostMapping("/{notificationId}/read")
    public Result<Map<String, Object>> markRead(@PathVariable String notificationId) {
        reminders.markRead(notificationId, actor());
        return Result.success(Map.of("notificationId", notificationId, "status", "READ"));
    }

    @PostMapping("/{notificationId}/snooze")
    public Result<Map<String, Object>> snooze(@PathVariable String notificationId) {
        return Result.success(reminders.snoozeOneDay(notificationId, actor()));
    }

    @PostMapping("/read-all")
    public Result<Map<String, Object>> markAllRead() {
        reminders.markAllRead(actor());
        return Result.success(Map.of("status", "ALL_READ"));
    }

    @PostMapping("/check-now")
    public Result<Map<String, Object>> checkNow() {
        Long userId = actor();
        int fired = reminders.scanAndDispatchDueReminders(userId);
        return Result.success(Map.of("fired", fired));
    }

    private Long actor() {
        Long id = BaseContext.getCurrentId();
        if (id == null) throw AgentAccessException.unauthenticated();
        return id;
    }
}
