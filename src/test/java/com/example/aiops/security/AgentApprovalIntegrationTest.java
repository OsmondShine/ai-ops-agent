package com.example.aiops.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.distributed.AgentRunLeaseService;
import com.example.aiops.distributed.AgentRunSubmitService;
import com.example.aiops.distributed.WorkerLeaseContext;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.json.JsonMapper;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@TestPropertySource(properties = {
        "ops.agent.security.write-tools-enabled=true",
        "ops.agent.security.production-write-enabled=true",
        "ops.agent.security.destructive-tools-enabled=true",
        "ops.agent.security.policy-version=test-v1",
        "ops.agent.distributed.enabled=true"
})
@Import({AgentRunSubmitService.class, AgentRunLeaseService.class, ToolRiskPolicy.class,
        ApprovalService.class, SecurityAuditService.class, AgentApprovalIntegrationTest.JacksonTestConfiguration.class})
class AgentApprovalIntegrationTest {
    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("ai_ops_approval_test")
            .withUsername("ai_ops_agent")
            .withPassword("test-password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
    }

    @Autowired private ApprovalService approvals;
    @Autowired private AgentRunSubmitService submit;
    @Autowired private AgentRunLeaseService leases;
    @Autowired private JdbcTemplate jdbc;

    @Test
    void approvalBindsExactToolCallAndRequeuesRunOnlyAfterApproval() {
        ToolExecutionContext requester = caller("tenant-a", "requester", "dev", Set.of("OPS_DEPLOY_WRITE"));
        String runId = runningRun(requester);
        ToolDescriptor tool = descriptor(ToolRiskLevel.WRITE);
        Map<String, Object> args = Map.of("serviceName", "gateway", "replicas", 4);

        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "call-1", tool, args))
                .isInstanceOf(ApprovalRequiredException.class);
        String approvalId = jdbc.queryForObject(
                "SELECT approval_id FROM agent_approval_request WHERE run_id=?", String.class, runId);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("WAITING_APPROVAL");

        ToolExecutionContext approver = caller("tenant-a", "approver", "dev", Set.of("OPS_APPROVAL_APPROVE"));
        assertThat(approvals.decide(approvalId, approver, true, "Reviewed deployment plan"))
                .isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_outbox WHERE aggregate_id=?",
                String.class, runId)).isEqualTo("PENDING");
        jdbc.update("UPDATE agent_run SET lease_owner=NULL,lease_until=NULL,tenant_slot_acquired=0 WHERE run_id=?", runId);
        jdbc.update("UPDATE agent_tenant_runtime_limit SET running_count=0 WHERE tenant_id=?", requester.tenantId());

        Long newToken = leases.claim(runId, "worker-after-approval", Duration.ofSeconds(30));
        assertThat(newToken).isNotNull();
        WorkerLeaseContext.bind(runId, "worker-after-approval", newToken);
        ApprovalGrant grant = approvals.authorizeOrRequest(runId, requester, "call-1", tool, args);
        assertThat(grant.matches(runId, "call-1", tool.name())).isTrue();
        assertThat(grant.matches(runId, "different-call", tool.name())).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM agent_approval_request WHERE approval_id=?",
                String.class, approvalId)).isEqualTo("CONSUMED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_security_audit WHERE resource_id=?",
                Integer.class, approvalId)).isGreaterThanOrEqualTo(3);
    }

    @Test
    void expiredWorkerLeaseReleasesSlotWithoutReplayingPendingApproval() {
        ToolExecutionContext requester = caller("tenant-lease", "requester", "dev", Set.of("OPS_DEPLOY_WRITE"));
        String runId = runningRun(requester);
        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "call-lease",
                descriptor(ToolRiskLevel.WRITE), Map.of("serviceName", "gateway")))
                .isInstanceOf(ApprovalRequiredException.class);
        jdbc.update("UPDATE agent_run SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE run_id=?", runId);

        new com.example.aiops.distributed.AgentRunLeaseRecovery(jdbc).recoverExpiredLeases();

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("WAITING_APPROVAL");
        assertThat(jdbc.queryForObject("SELECT lease_owner FROM agent_run WHERE run_id=?", String.class, runId))
                .isNull();
        assertThat(jdbc.queryForObject("SELECT running_count FROM agent_tenant_runtime_limit WHERE tenant_id=?",
                Integer.class, requester.tenantId())).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM agent_approval_request WHERE run_id=?",
                String.class, runId)).isEqualTo("PENDING");
    }

    @Test
    void approvedRunWithExpiredWorkerLeaseCanBeClaimedAfterRecovery() {
        ToolExecutionContext requester = caller("tenant-approved-lease", "requester", "dev",
                Set.of("OPS_DEPLOY_WRITE"));
        String runId = runningRun(requester);
        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "stable-call",
                descriptor(ToolRiskLevel.WRITE), Map.of("serviceName", "gateway")))
                .isInstanceOf(ApprovalRequiredException.class);
        String approvalId = jdbc.queryForObject(
                "SELECT approval_id FROM agent_approval_request WHERE run_id=?", String.class, runId);
        jdbc.update("UPDATE agent_run SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE run_id=?", runId);
        ToolExecutionContext approver = caller("tenant-approved-lease", "approver", "dev",
                Set.of("OPS_APPROVAL_APPROVE"));
        assertThat(approvals.decide(approvalId, approver, true, "Approved")).isEqualTo("APPROVED");

        new com.example.aiops.distributed.AgentRunLeaseRecovery(jdbc).recoverExpiredLeases();

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT tenant_slot_acquired FROM agent_run WHERE run_id=?",
                Integer.class, runId)).isZero();
        assertThat(leases.claim(runId, "worker-after-stale-lease", Duration.ofSeconds(30))).isNotNull();
    }

    @Test
    void destructiveOperationRequiresTwoDistinctApprovers() {
        ToolExecutionContext requester = caller("tenant-b", "requester", "prod", Set.of("OPS_CLUSTER_DELETE"));
        String runId = runningRun(requester);
        ToolDescriptor tool = descriptor(ToolRiskLevel.DESTRUCTIVE);
        Map<String, Object> args = Map.of("namespace", "payments", "resource", "deployment/worker");

        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "delete-1", tool, args))
                .isInstanceOf(ApprovalRequiredException.class);
        String approvalId = jdbc.queryForObject(
                "SELECT approval_id FROM agent_approval_request WHERE run_id=?", String.class, runId);

        Set<String> perms = Set.of("OPS_APPROVAL_APPROVE", "OPS_APPROVAL_PROD_APPROVE",
                "OPS_APPROVAL_DESTRUCTIVE_APPROVE");
        ToolExecutionContext first = caller("tenant-b", "approver-1", "prod", perms);
        ToolExecutionContext second = caller("tenant-b", "approver-2", "prod", perms);
        assertThat(approvals.decide(approvalId, first, true, "Reviewed blast radius")).isEqualTo("PENDING");
        assertThat(approvals.decide(approvalId, first, true, "Duplicate vote")).isEqualTo("PENDING");
        assertThat(approvals.decide(approvalId, second, true, "Independent approval")).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT approval_count FROM agent_approval_request WHERE approval_id=?",
                Integer.class, approvalId)).isEqualTo(2);
    }

    @Test
    void productionEnvironmentAliasRequiresDedicatedApprovalPermission() {
        ToolExecutionContext requester = caller("tenant-prod-alias", "requester", "production",
                Set.of("OPS_DEPLOY_WRITE"));
        String runId = runningRun(requester);
        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "prod-alias",
                descriptor(ToolRiskLevel.WRITE), Map.of("serviceName", "gateway")))
                .isInstanceOf(ApprovalRequiredException.class);
        String approvalId = jdbc.queryForObject(
                "SELECT approval_id FROM agent_approval_request WHERE run_id=?", String.class, runId);
        ToolExecutionContext incomplete = caller("tenant-prod-alias", "approver", "production",
                Set.of("OPS_APPROVAL_APPROVE"));
        assertThatThrownBy(() -> approvals.decide(approvalId, incomplete, true, "Missing production grant"))
                .isInstanceOf(SecurityException.class);
        ToolExecutionContext complete = caller("tenant-prod-alias", "approver", "production",
                Set.of("OPS_APPROVAL_APPROVE", "OPS_APPROVAL_PROD_APPROVE"));
        assertThat(approvals.decide(approvalId, complete, true, "Production grant checked"))
                .isEqualTo("APPROVED");
    }

    @Test
    void requesterCannotApproveOwnRequestAndRejectFailsRun() {
        ToolExecutionContext requester = caller("tenant-c", "requester", "dev", Set.of("OPS_DEPLOY_WRITE"));
        String runId = runningRun(requester);
        ToolDescriptor tool = descriptor(ToolRiskLevel.WRITE);
        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "call-r", tool,
                Map.of("serviceName", "gateway")))
                .isInstanceOf(ApprovalRequiredException.class);
        String approvalId = jdbc.queryForObject(
                "SELECT approval_id FROM agent_approval_request WHERE run_id=?", String.class, runId);

        ToolExecutionContext self = caller("tenant-c", "requester", "dev", Set.of("OPS_APPROVAL_APPROVE"));
        assertThatThrownBy(() -> approvals.decide(approvalId, self, true, "self approval"))
                .isInstanceOf(SecurityException.class);
        ToolExecutionContext rejector = caller("tenant-c", "security-reviewer", "dev",
                Set.of("OPS_APPROVAL_REJECT"));
        assertThat(approvals.decide(approvalId, rejector, false, "Unsafe change"))
                .isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("FAILED");
    }

    private String runningRun(ToolExecutionContext caller) {
        String runId = submit.submit(caller, "gateway", "Change request", 30,
                Instant.now().plusSeconds(600), null).runId();
        String owner = "worker-" + UUID.randomUUID();
        Long token = leases.claim(runId, owner, Duration.ofSeconds(30));
        assertThat(token).isNotNull();
        WorkerLeaseContext.bind(runId, owner, token);
        return runId;
    }

    @AfterEach
    void clearWorkerLeaseContext() {
        WorkerLeaseContext.clear();
    }

    @Test
    void synchronousExecutionCannotCreateHumanApprovalRequest() {
        ToolExecutionContext requester = caller("tenant-sync", "requester", "dev", Set.of("OPS_DEPLOY_WRITE"));
        String runId = runningRun(requester);
        WorkerLeaseContext.clear();

        assertThatThrownBy(() -> approvals.authorizeOrRequest(runId, requester, "sync-call",
                descriptor(ToolRiskLevel.WRITE), Map.of("serviceName", "gateway")))
                .isInstanceOf(SecurityException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_approval_request WHERE run_id=?",
                Integer.class, runId)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("RUNNING");
    }

    private ToolDescriptor descriptor(ToolRiskLevel risk) {
        return new ToolDescriptor(risk == ToolRiskLevel.WRITE ? "scale_service" : "delete_resource",
                "Test operation", risk, Set.of(risk == ToolRiskLevel.WRITE ? "OPS_DEPLOY_WRITE" : "OPS_CLUSTER_DELETE"),
                Duration.ofSeconds(10));
    }

    private ToolExecutionContext caller(String tenant, String user, String environment, Set<String> permissions) {
        return new ToolExecutionContext(tenant, user, environment, permissions,
                Set.of("payments"), Set.of("gateway"), 30, "approval-test");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {
        @Bean JsonMapper testJsonMapper() { return JsonMapper.builder().build(); }
    }
}
