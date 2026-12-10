package com.rainexis.backend.controller;

import com.rainexis.backend.common.ApiResponse;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAiDeadLetter;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.service.business.AiScoringService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 内部AI服务控制面与回调控制器（M03：租约领取、心跳续约、阶段实时持久化检查点、带栅栏回调与死信上报）
 * 路径 /internal 对外不可访问（由网关/防火墙限制），所有接口统一校验 X-AI-Callback-Secret。
 */
@RestController
@RequestMapping("/internal")
public class InternalAiCallbackController {
    private final AiScoringService aiScoringService;
    private final byte[] callbackSecret;

    public InternalAiCallbackController(AiScoringService aiScoringService,
                                       @Value("${app.ai.callback-secret}") String callbackSecret) {
        this.aiScoringService = aiScoringService;
        this.callbackSecret = callbackSecret.getBytes(StandardCharsets.UTF_8);
    }

    private void requireSecret(String secret) {
        if (callbackSecret.length == 0 || secret == null
                || !MessageDigest.isEqual(callbackSecret, secret.getBytes(StandardCharsets.UTF_8))) {
            throw BusinessException.unauthorized("AI 回调身份校验失败");
        }
    }

    /** M03: Worker 原子领取执行租约（未获租约禁止调用模型） */
    @PostMapping("/ai-tasks/claim-lease")
    public ApiResponse<AiScoringService.LeaseClaimResult> claimLease(
            @RequestBody LeaseClaimRequest request,
            @RequestHeader(name = "X-AI-Callback-Secret", required = false) String secret) {
        requireSecret(secret);
        if (request == null || request.taskId() == null) {
            throw BusinessException.badRequest("taskId 不能为空");
        }
        return ApiResponse.ok(aiScoringService.claimLease(request.taskId(), request.workerId(), request.executionId(), request.streamMessageId()));
    }

    /** M03: Worker 执行期间异步刷新心跳与租约（校验 executionId + leaseVersion） */
    @PostMapping("/ai-tasks/heartbeat")
    public ApiResponse<AiScoringService.HeartbeatResult> heartbeat(
            @RequestBody HeartbeatRequest request,
            @RequestHeader(name = "X-AI-Callback-Secret", required = false) String secret) {
        requireSecret(secret);
        if (request == null || request.taskId() == null) {
            throw BusinessException.badRequest("taskId 不能为空");
        }
        return ApiResponse.ok(aiScoringService.refreshHeartbeat(
                request.taskId(), request.workerId(), request.executionId(), request.leaseVersion(), request.phase()));
    }

    /** M03: 阶段完成即时落库检查点（AST/source_llm 与 Token 用量尽早持久化） */
    @PostMapping("/ai-stage-checkpoint")
    public ApiResponse<AiScoringService.StageCheckpointResult> stageCheckpoint(
            @RequestBody StageCheckpointRequest request,
            @RequestHeader(name = "X-AI-Callback-Secret", required = false) String secret) {
        requireSecret(secret);
        if (request == null || request.taskId() == null) {
            throw BusinessException.badRequest("taskId 不能为空");
        }
        return ApiResponse.ok(aiScoringService.saveStageCheckpoint(
                request.taskId(),
                request.stage(),
                request.status(),
                request.executionId(),
                request.leaseVersion(),
                request.stageResult(),
                request.callUsages(),
                request.errorCode(),
                request.errorMessage(),
                Boolean.TRUE.equals(request.markCallbackPending())
        ));
    }

    /** 接收AI服务的评分结果回调（兼容旧请求格式，新增 executionId / leaseVersion 栅栏校验与提交确认） */
    @PostMapping("/ai-callback")
    public ApiResponse<Map<String, Object>> callback(
            @RequestBody CallbackRequest request,
            @RequestHeader(name = "X-AI-Callback-Secret", required = false) String secret) {
        requireSecret(secret);
        AiScoringService.CallbackAck ack = aiScoringService.handleCallbackWithFencing(
                request.taskId(),
                request.status(),
                request.result(),
                request.errorMessage(),
                request.executionId(),
                request.leaseVersion()
        );
        Map<String, Object> body = new LinkedHashMap<>();
        TAiTask task = ack.task();
        if (task != null) {
            body.put("id", task.getId());
            body.put("status", task.getStatus());
            body.put("submissionId", task.getSubmissionId());
            body.put("executionId", task.getExecutionId());
            body.put("leaseVersion", task.getLeaseVersion());
        }
        body.put("outcome", ack.outcome());
        body.put("committed", ack.committed());
        return ApiResponse.ok(body);
    }

    /** M03-R1-04: 单次模型调用返回后立即独立持久化 Token 用量（不等待整阶段结束，幂等且不覆盖已知实际用量） */
    @PostMapping("/ai-call-usage")
    public ApiResponse<Map<String, Object>> recordCallUsage(
            @RequestBody SingleCallUsageRequest request,
            @RequestHeader(name = "X-AI-Callback-Secret", required = false) String secret) {
        requireSecret(secret);
        if (request == null || request.taskId() == null) {
            throw BusinessException.badRequest("taskId 不能为空");
        }
        return ApiResponse.ok(aiScoringService.recordSingleCallUsage(request.taskId(), request.executionId(), request.callUsage()));
    }

    /** M03: 上报不可自动恢复/超过回调补偿上限的死信任务 */
    @PostMapping("/ai-dead-letter")
    public ApiResponse<TAiDeadLetter> deadLetter(
            @RequestBody DeadLetterRequest request,
            @RequestHeader(name = "X-AI-Callback-Secret", required = false) String secret) {
        requireSecret(secret);
        if (request == null || request.taskId() == null) {
            throw BusinessException.badRequest("taskId 不能为空");
        }
        return ApiResponse.ok(aiScoringService.recordDeadLetter(
                request.taskId(),
                request.executionId(),
                request.failureStage(),
                request.errorType(),
                request.errorMessage(),
                request.retryCount(),
                request.safeToRetry()
        ));
    }

    public record LeaseClaimRequest(Long taskId, String workerId, String executionId, String streamMessageId) {
        public LeaseClaimRequest(Long taskId, String workerId, String executionId) {
            this(taskId, workerId, executionId, null);
        }
    }

    public record HeartbeatRequest(Long taskId, String workerId, String executionId, Integer leaseVersion, String phase) {}

    public record StageCheckpointRequest(Long taskId, String stage, String status, String executionId,
                                         Integer leaseVersion, Map<String, Object> stageResult,
                                         List<Map<String, Object>> callUsages, String errorCode,
                                         String errorMessage, Boolean markCallbackPending) {}

    public record CallbackRequest(Long taskId, Long submissionId, String status, Map<String, Object> result,
                                  String errorMessage, String executionId, Integer leaseVersion) {}

    public record DeadLetterRequest(Long taskId, String executionId, String failureStage, String errorType,
                                    String errorMessage, Integer retryCount, Boolean safeToRetry) {}

    public record SingleCallUsageRequest(Long taskId, String executionId, Map<String, Object> callUsage) {}
}
