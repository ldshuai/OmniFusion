package com.datacollect.auth;

import java.util.List;

public record AuthPrincipal(Long userId, String username, List<String> roles, List<String> permissions) {
}
