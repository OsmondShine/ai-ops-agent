package com.example.aiops.config;

import com.example.aiops.security.SecurityAuditFilter;
import com.example.aiops.security.SecurityAuditService;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;

@Configuration
@EnableWebSecurity
@ConditionalOnProperty(name="ops.agent.security.auth-mode",havingValue="jwt")
public class JwtSecurityConfiguration {
    @Bean
    SecurityFilterChain jwtSecurityFilterChain(HttpSecurity http, SecurityAuditService audit) throws Exception {
        http.csrf(csrf->csrf.disable())
            .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a->a.requestMatchers("/actuator/health","/actuator/health/**",
                    "/swagger-ui.html","/swagger-ui/**","/v3/api-docs","/v3/api-docs.yaml","/v3/api-docs/**").permitAll()
                    .anyRequest().authenticated())
            .oauth2ResourceServer(o->o.jwt(Customizer.withDefaults()))
            .addFilterAfter(new SecurityAuditFilter(audit),BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    JwtDecoder jwtDecoder(@Value("${ops.agent.security.oidc.issuer-uri}") String issuer,
                          @Value("${ops.agent.security.oidc.audiences}") String audienceConfig) {
        if (issuer==null || issuer.isBlank()) throw new IllegalStateException("OIDC issuer-uri is required in jwt mode");
        Set<String> audiences=Arrays.stream(audienceConfig.split(",")).map(String::trim)
                .filter(s->!s.isBlank()).collect(Collectors.toUnmodifiableSet());
        if (audiences.isEmpty()) throw new IllegalStateException("At least one OIDC audience is required");
        NimbusJwtDecoder decoder=NimbusJwtDecoder.withIssuerLocation(issuer).build();
        OAuth2TokenValidator<Jwt> issuerValidator=JwtValidators.createDefaultWithIssuer(issuer);
        OAuth2TokenValidator<Jwt> audienceValidator=jwt->jwt.getAudience().stream().anyMatch(audiences::contains)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new org.springframework.security.oauth2.core.OAuth2Error(
                        "invalid_token","Required audience is missing",""));
        decoder.setJwtValidator(jwt->{
            OAuth2TokenValidatorResult issuerResult=issuerValidator.validate(jwt);
            return issuerResult.hasErrors()?issuerResult:audienceValidator.validate(jwt);
        });
        return decoder;
    }
}
