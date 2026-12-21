package com.datacollect.auth;

import java.util.List;
import com.datacollect.common.BusinessException;

public record AuthPrincipal(Long userId, String username, List<String> roles, List<String> permissions) {
    public static final AuthPrincipal SHARED_WORKSPACE =
            new AuthPrincipal(-1L, "shared-workspace", List.of("ADMIN", "WORKSPACE"), List.of());

    public boolean isAdmin() {
        return roles != null && (roles.contains("ADMIN") || roles.contains("WORKSPACE"));
    }

    public boolean hasRole(String role) {
        return roles != null && role != null && roles.contains(role);
    }

    public boolean hasPermission(String perm) {
        return permissions != null && perm != null && permissions.contains(perm);
    }

    public static AuthPrincipal requireAdmin(AuthPrincipal actor) {
        if (actor == null || actor.userId() == null) {
            throw new BusinessException(401, "请先登录");
        }
        if (!actor.isAdmin()) {
            throw new BusinessException(403, "仅系统管理员可执行该操作");
        }
        return actor;
    }

    public static Long requireReviewer(AuthPrincipal actor, Long assignedId) {
        if (actor == null || actor.userId() == null) throw new BusinessException(403, "请登录后审核");
        if (actor.roles() != null && (actor.roles().contains("ADMIN") || actor.roles().contains("AUDITOR"))
                || actor.userId().equals(assignedId)) return actor.userId();
        throw new BusinessException(403, assignedId == null ? "仅管理员或数据审核员可审核" : "仅任务指定审核人、管理员或数据审核员可审核");
    }
}
