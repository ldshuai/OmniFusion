package com.datacollect.message;

import com.datacollect.auth.AuthPrincipal;
import com.datacollect.common.Result;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/messages")
public class MessageController {
    private final MessageService messageService;

    public MessageController(MessageService messageService) {
        this.messageService = messageService;
    }

    @GetMapping
    public Result<Map<String, Object>> list(
            @AuthenticationPrincipal AuthPrincipal user,
            @RequestParam(required = false) String category) {
        List<Map<String, Object>> items = messageService.listByUser(user.userId(), category);
        long unread = messageService.unreadCount(user.userId());
        return Result.ok(Map.of("items", items, "unreadCount", unread));
    }

    @PostMapping("/{id}/read")
    public Result<Void> markRead(@AuthenticationPrincipal AuthPrincipal user, @PathVariable Long id) {
        messageService.markRead(user.userId(), id);
        return Result.ok();
    }

    @PostMapping("/read-all")
    public Result<Void> markAllRead(@AuthenticationPrincipal AuthPrincipal user) {
        messageService.markRead(user.userId(), null);
        return Result.ok();
    }
}
