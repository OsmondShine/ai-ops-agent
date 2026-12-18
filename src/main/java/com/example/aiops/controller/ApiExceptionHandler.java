package com.example.aiops.controller;

import com.example.aiops.persistence.AgentRunNotFoundException;
import com.example.aiops.persistence.AgentRunConflictException;
import com.example.aiops.persistence.AgentRunAlreadySubmittedException;
import com.example.aiops.persistence.RunCancelledException;
import com.example.aiops.persistence.RunTimedOutException;
import com.example.aiops.tool.ToolExecutionException;
import java.time.Instant;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Map<String, Object>> validation(MethodArgumentNotValidException ex) {
        log.warn("Request validation failed: {}", ex.getMessage());
        return response(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "Request validation failed");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException ex) {
        log.warn("Invalid request: {}", ex.getMessage());
        return response(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", ex.getMessage());
    }

    @ExceptionHandler(SecurityException.class)
    ResponseEntity<Map<String, Object>> forbidden(SecurityException ex) {
        log.warn("Access denied: {}", ex.getMessage());
        return response(HttpStatus.FORBIDDEN, "ACCESS_DENIED", ex.getMessage());
    }

    @ExceptionHandler(AgentRunAlreadySubmittedException.class)
    ResponseEntity<Map<String, Object>> duplicateSubmission(AgentRunAlreadySubmittedException ex) {
        return response(HttpStatus.CONFLICT, "DUPLICATE_SUBMISSION",
                "Request already has a Run: " + ex.runId());
    }

    @ExceptionHandler(AgentRunConflictException.class)
    ResponseEntity<Map<String, Object>> runConflict(AgentRunConflictException ex) {
        return response(HttpStatus.CONFLICT, "RUN_STATE_CONFLICT", ex.getMessage());
    }

    @ExceptionHandler(RunCancelledException.class)
    ResponseEntity<Map<String, Object>> runCancelled(RunCancelledException ex) {
        return response(HttpStatus.CONFLICT, "RUN_CANCELLED", "Agent run was cancelled");
    }

    @ExceptionHandler(RunTimedOutException.class)
    ResponseEntity<Map<String, Object>> runTimedOut(RunTimedOutException ex) {
        return response(HttpStatus.GATEWAY_TIMEOUT, "RUN_TIMED_OUT", "Agent run exceeded its deadline");
    }

    @ExceptionHandler(AgentRunNotFoundException.class)
    ResponseEntity<Map<String, Object>> agentRunNotFound(AgentRunNotFoundException ex) {
        // Same response for nonexistent and not-owned task IDs avoids leaking task existence.
        return response(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "Agent task was not found");
    }

    @ExceptionHandler({ToolExecutionException.class,
            org.springframework.ai.tool.execution.ToolExecutionException.class})
    ResponseEntity<Map<String, Object>> toolFailure(RuntimeException ex) {
        log.error("Monitoring tool failed", ex);
        return response(HttpStatus.BAD_GATEWAY, "UPSTREAM_TOOL_FAILURE",
                "An upstream monitoring tool failed or timed out");
    }

    @ExceptionHandler(RestClientException.class)
    ResponseEntity<Map<String, Object>> upstream(RestClientException ex) {
        log.error("Upstream monitoring call failed", ex);
        return response(HttpStatus.BAD_GATEWAY, "UPSTREAM_TOOL_FAILURE",
                "An upstream monitoring tool failed or timed out");
    }

    /**
     * 模型网关不可用：网络不可达、TLS 中断、鉴权失败、限流等。
     * 这类异常来自 openai-java SDK，不是 RestClientException，之前会直接冒成无日志的 500。
     */
    @ExceptionHandler(com.openai.errors.OpenAIException.class)
    ResponseEntity<Map<String, Object>> modelGatewayFailure(com.openai.errors.OpenAIException ex) {
        log.error("LLM gateway call failed: type={}, message={}",
                ex.getClass().getSimpleName(), ex.getMessage(), ex);
        return response(HttpStatus.BAD_GATEWAY, "LLM_GATEWAY_FAILURE",
                "LLM gateway is unreachable or rejected the request: "
                        + ex.getClass().getSimpleName());
    }

    /** 兜底：任何未预期异常都必须留下 ERROR 日志，避免出现无日志的裸 500。 */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> unexpected(Exception ex) {
        log.error("Unhandled exception while processing ops request", ex);
        return response(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR",
                "Unexpected server error");
    }

    private ResponseEntity<Map<String, Object>> response(
            HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of(
                "timestamp", Instant.now().toString(),
                "status", status.value(),
                "code", code,
                "message", message == null ? "Request failed" : message
        ));
    }
}
