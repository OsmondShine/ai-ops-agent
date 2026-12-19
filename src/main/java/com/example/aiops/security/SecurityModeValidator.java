package com.example.aiops.security;

import java.util.Arrays;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class SecurityModeValidator implements ApplicationRunner {
    private final Environment environment;
    private final String authMode;
    public SecurityModeValidator(Environment environment,
            @Value("${ops.agent.security.auth-mode:local}") String authMode) {
        this.environment=environment; this.authMode=authMode;
    }
    @Override
    public void run(ApplicationArguments args) {
        boolean production=Arrays.stream(environment.getActiveProfiles()).anyMatch(p -> p.equals("production") || p.equals("prod"));
        if (production && !"jwt".equalsIgnoreCase(authMode)) {
            throw new IllegalStateException("Production profile requires ops.agent.security.auth-mode=jwt");
        }
        if (!production && !"jwt".equalsIgnoreCase(authMode) && !"local".equalsIgnoreCase(authMode)) {
            throw new IllegalStateException("Unsupported security auth-mode: " + authMode);
        }
    }
}
