package com.example.aiops.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.aiops.context.ToolExecutionContext;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@JdbcTest
@AutoConfigureTestDatabase(replace=AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker=true)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import({RbacService.class,SecurityAuditService.class,RbacAndAuditIntegrationTest.JacksonConfiguration.class})
class RbacAndAuditIntegrationTest {
    @Container
    static final MySQLContainer MYSQL=new MySQLContainer("mysql:8.4")
            .withDatabaseName("ai_ops_iam_test").withUsername("ai_ops_agent").withPassword("test-password");
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url",MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username",MYSQL::getUsername);
        registry.add("spring.datasource.password",MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name",MYSQL::getDriverClassName);
        registry.add("spring.flyway.enabled",()->true);
        registry.add("spring.flyway.locations",()->"classpath:db/migration");
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired RbacService rbac;
    @Autowired SecurityAuditService audit;

    @Test
    void permissionsAndResourceScopesComeOnlyFromTenantDatabase() {
        seedUser("tenant-a","alice","OPS_AGENT_EXECUTE","OPS_RUN_READ");
        ToolExecutionContext context=rbac.currentContext("tenant-a","alice");
        assertThat(context.permissions()).containsExactlyInAnyOrder("OPS_AGENT_EXECUTE","OPS_RUN_READ");
        assertThat(context.allowedServices()).containsExactly("gateway");
        assertThat(context.allowedNamespaces()).containsExactly("ops");
        assertThat(context.environment()).isEqualTo("staging");
        assertThatThrownBy(()->rbac.currentContext("tenant-b","alice"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void roleRevocationTakesEffectOnNextContextResolution() {
        seedUser("tenant-a","carol","OPS_AGENT_EXECUTE","OPS_RUN_READ");
        assertThat(rbac.currentContext("tenant-a","carol").permissions()).contains("OPS_AGENT_EXECUTE");
        jdbc.update("""
                DELETE rp FROM agent_iam_role_permission rp
                JOIN agent_iam_role r ON r.role_id=rp.role_id AND r.tenant_id=rp.tenant_id
                WHERE r.tenant_id='tenant-a' AND r.role_key='TEST_ROLE'
                  AND rp.permission_key='OPS_AGENT_EXECUTE'
                """);
        assertThat(rbac.currentContext("tenant-a","carol").permissions()).doesNotContain("OPS_AGENT_EXECUTE");
    }

    @Test
    void missingEnvironmentScopeFailsClosed() {
        jdbc.update("INSERT INTO agent_iam_user(tenant_id,user_id) VALUES('tenant-a','bob')");
        assertThatThrownBy(()->rbac.currentContext("tenant-a","bob"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("environment scope");
    }

    @Test
    void tenantAdminCannotGrantPrivilegedPermissionWithoutSuperAdmin() {
        seedUser("tenant-a","admin","OPS_IAM_ADMIN");
        ToolExecutionContext admin=rbac.currentContext("tenant-a","admin");
        rbac.createRole(admin,"OPS_VIEWER","Viewer","Read-only operations");
        assertThatThrownBy(()->rbac.replacePermissions(admin,"OPS_VIEWER",Set.of("OPS_IAM_SUPER_ADMIN")))
                .isInstanceOf(SecurityException.class);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_iam_role_permission rp
                JOIN agent_iam_role r ON r.role_id=rp.role_id AND r.tenant_id=rp.tenant_id
                WHERE r.tenant_id='tenant-a' AND r.role_key='OPS_VIEWER'
                """,Integer.class)).isZero();
    }

    @Test
    void securityAuditHashChainDetectsTampering() {
        audit.append("tenant-a","alice","LOGIN","/api/ops/agent",Map.of("method","GET"));
        audit.append("tenant-a","alice","ROLE_GRANTED","bob",Map.of("role","OPS_VIEWER"));
        assertThat(audit.verify("tenant-a").get("valid")).isEqualTo(true);
        jdbc.update("UPDATE agent_security_audit SET event_hash=REPEAT('f',64) WHERE tenant_id='tenant-a' ORDER BY audit_id LIMIT 1");
        assertThat(audit.verify("tenant-a").get("valid")).isEqualTo(false);
    }

    private void seedUser(String tenant,String user,String... permissions) {
        jdbc.update("INSERT INTO agent_iam_user(tenant_id,user_id) VALUES(?,?)",tenant,user);
        jdbc.update("""
                INSERT INTO agent_iam_role(tenant_id,role_key,display_name,created_by)
                VALUES(?,'TEST_ROLE','Test role','bootstrap')
                """,tenant);
        Long role=jdbc.queryForObject("SELECT role_id FROM agent_iam_role WHERE tenant_id=? AND role_key='TEST_ROLE'",
                Long.class,tenant);
        for(String permission:permissions) jdbc.update("""
                INSERT INTO agent_iam_role_permission(tenant_id,role_id,permission_key,granted_by)
                VALUES(?,?,?,'bootstrap')
                """,tenant,role,permission);
        jdbc.update("""
                INSERT INTO agent_iam_user_role(tenant_id,user_id,role_id,granted_by)
                VALUES(?,?,?,'bootstrap')
                """,tenant,user,role);
        jdbc.update("""
                INSERT INTO agent_iam_user_scope(tenant_id,user_id,scope_type,scope_value,granted_by)
                VALUES(?,?,'ENVIRONMENT','staging','bootstrap'),
                      (?,?,'SERVICE','gateway','bootstrap'),
                      (?,?,'NAMESPACE','ops','bootstrap')
                """,tenant,user,tenant,user,tenant,user);
    }

    @TestConfiguration(proxyBeanMethods=false)
    static class JacksonConfiguration {
        @Bean JsonMapper testJsonMapper(){return JsonMapper.builder().build();}
    }
}
