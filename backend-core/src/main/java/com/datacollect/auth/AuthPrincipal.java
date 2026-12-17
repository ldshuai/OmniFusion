package com.datacollect.auth;

import java.util.List;
import com.datacollect.common.BusinessException;

public record AuthPrincipal(Long userId, String username, List<String> roles, List<String> permissions) {
    public static Long requireReviewer(AuthPrincipal actor, Long assignedId) {
        if (actor == null || actor.userId() == null) throw new BusinessException(403, "请登录后审核");
        if (actor.roles() != null && (actor.roles().contains("ADMIN") || actor.roles().contains("AUDITOR"))
                || actor.userId().equals(assignedId)) return actor.userId();
        throw new BusinessException(403, assignedId == null ? "仅管理员或数据审核员可审核" : "仅任务指定审核人、管理员或数据审核员可审核");
    }
}
