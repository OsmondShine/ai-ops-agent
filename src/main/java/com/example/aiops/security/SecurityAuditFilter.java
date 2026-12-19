package com.example.aiops.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

public class SecurityAuditFilter extends OncePerRequestFilter {
    private final SecurityAuditService audit;
    public SecurityAuditFilter(SecurityAuditService audit) { this.audit=audit; }

    @Override
    protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)
            throws ServletException,IOException {
        Authentication auth=SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwt && auth.isAuthenticated()) {
            Object tenant=jwt.getToken().getClaims().get("tenant_id");
            String subject=jwt.getToken().getSubject();
            if (tenant instanceof String tenantId && subject!=null) {
                audit.append(tenantId,subject,"AUTHENTICATED_REQUEST",request.getRequestURI(),
                        Map.of("method",request.getMethod()));
            }
        }
        chain.doFilter(request,response);
    }
}
