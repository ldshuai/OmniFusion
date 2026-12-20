package com.datacollect.auth;

import com.datacollect.common.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
public class AuthController {
    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    public record LoginReq(@NotBlank String username, @NotBlank String password) {}
    public record CreateUserReq(@NotBlank String username, @NotBlank String password, String realName, String roleCode) {}

    @PostMapping("/api/auth/login")
    public Result<Map<String, Object>> login(@Valid @RequestBody LoginReq req) {
        return Result.ok(authService.login(req.username(), req.password()));
    }

    @GetMapping("/api/auth/me")
    public Result<AuthPrincipal> me(@AuthenticationPrincipal AuthPrincipal principal) {
        return Result.ok(principal);
    }

    @GetMapping("/api/admin/users")
    public Result<List<Map<String, Object>>> listUsers(@AuthenticationPrincipal AuthPrincipal principal) {
        AuthPrincipal.requireAdmin(principal);
        return Result.ok(authService.listUsers());
    }

    @PostMapping("/api/admin/users")
    public Result<Map<String, Long>> createUser(
            @AuthenticationPrincipal AuthPrincipal principal,
            @Valid @RequestBody CreateUserReq req
    ) {
        AuthPrincipal.requireAdmin(principal);
        Long id = authService.createUser(req.username(), req.password(), req.realName(), req.roleCode());
        return Result.ok(Map.of("id", id));
    }

    @GetMapping("/api/admin/roles")
    public Result<List<Map<String, Object>>> listRoles(@AuthenticationPrincipal AuthPrincipal principal) {
        AuthPrincipal.requireAdmin(principal);
        return Result.ok(authService.listRoles());
    }
}
