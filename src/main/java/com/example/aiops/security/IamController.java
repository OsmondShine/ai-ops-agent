package com.example.aiops.security;

import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ops/iam")
public class IamController {
    private final RbacService rbac;
    private final OpsCallerContextProvider callers;
    public IamController(RbacService rbac,OpsCallerContextProvider callers) {
        this.rbac=rbac; this.callers=callers;
    }
    @GetMapping("/permissions")
    public List<Map<String,Object>> permissions() { return rbac.permissions(callers.current()); }
    @GetMapping("/roles")
    public List<Map<String,Object>> roles() { return rbac.roles(callers.current()); }
    @PostMapping("/roles")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String,String> createRole(@Valid @RequestBody CreateRoleRequest request) {
        ToolExecutionContext caller=callers.current();
        rbac.createRole(caller,request.roleKey(),request.displayName(),request.description());
        return Map.of("roleKey",request.roleKey(),"status","CREATED");
    }
    @PutMapping("/roles/{roleKey}/permissions")
    public Map<String,String> replacePermissions(@PathVariable String roleKey,
            @Valid @RequestBody ReplacePermissionsRequest request) {
        rbac.replacePermissions(callers.current(),roleKey,request.permissions());
        return Map.of("roleKey",roleKey,"status","UPDATED");
    }
    @GetMapping("/users/{userId}/roles")
    public List<Map<String,Object>> userRoles(@PathVariable String userId) {
        return rbac.userRoles(callers.current(),userId);
    }
    @PostMapping("/users/{userId}/roles")
    public Map<String,String> grantRole(@PathVariable String userId,@Valid @RequestBody GrantRoleRequest request) {
        rbac.grantRole(callers.current(),userId,request.roleKey(),request.expiresAt());
        return Map.of("userId",userId,"roleKey",request.roleKey(),"status","GRANTED");
    }
    @DeleteMapping("/users/{userId}/roles/{roleKey}")
    public Map<String,String> revokeRole(@PathVariable String userId,@PathVariable String roleKey) {
        rbac.revokeRole(callers.current(),userId,roleKey);
        return Map.of("userId",userId,"roleKey",roleKey,"status","REVOKED");
    }
    @PutMapping("/users/{userId}/scopes")
    public Map<String,String> replaceScopes(@PathVariable String userId,
            @Valid @RequestBody ReplaceScopesRequest request) {
        rbac.replaceScopes(callers.current(),userId,request.scopes().stream()
                .map(scope -> new RbacService.ScopeGrant(scope.scopeType(),scope.scopeValue())).toList());
        return Map.of("userId",userId,"status","UPDATED");
    }

    public record CreateRoleRequest(@NotBlank @Pattern(regexp="[A-Z][A-Z0-9_]{2,63}") String roleKey,
            @NotBlank @Size(max=128) String displayName,@Size(max=512) String description) {}
    public record ReplacePermissionsRequest(@Size(max=100) Set<@NotBlank String> permissions) {}
    public record GrantRoleRequest(@NotBlank String roleKey, Instant expiresAt) {}
    public record ReplaceScopesRequest(@Size(max=100) List<@Valid ScopeRequest> scopes) {}
    public record ScopeRequest(@NotBlank String scopeType,@NotBlank @Size(max=128) String scopeValue) {}
}
