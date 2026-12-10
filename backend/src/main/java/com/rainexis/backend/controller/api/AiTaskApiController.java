package com.rainexis.backend.controller.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.rainexis.backend.common.ApiResponse;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAiDeadLetter;
import com.rainexis.backend.entity.TAiLog;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAiStageResult;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiDeadLetterMapper;
import com.rainexis.backend.mapper.TAiLogMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TAiStageResultMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import org.springframework.beans.factory.annotation.Autowired;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.service.business.AccessControlService;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.AiTaskDispatcherService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 评分任务 API 控制器
 * 教师可以发起批量评分、查看任务列表、重试失败任务和查看评分日志
 */
@RestController
@RequestMapping("/api/v1/ai-tasks")
public class AiTaskApiController {
    private final AiScoringService aiScoringService;
    private final TAiTaskMapper taskMapper;
    private final TAiReportMapper reportMapper;
    private final TAiLogMapper logMapper;
    private final TSubmissionMapper submissionMapper;
    private final TUserMapper userMapper;
    private final AccessControlService accessControlService;
    private final AiTaskDispatcherService dispatcherService;
    @Autowired(required = false)
    private TAiStageResultMapper stageResultMapper;
    @Autowired(required = false)
    private TAiDeadLetterMapper deadLetterMapper;

    public AiTaskApiController(AiScoringService aiScoringService,
                               TAiTaskMapper taskMapper,
                               TAiReportMapper reportMapper,
                               TAiLogMapper logMapper,
                               TSubmissionMapper submissionMapper,
                               TUserMapper userMapper,
                               AccessControlService accessControlService,
                               AiTaskDispatcherService dispatcherService) {
        this.aiScoringService = aiScoringService;
        this.taskMapper = taskMapper;
        this.reportMapper = reportMapper;
        this.logMapper = logMapper;
        this.submissionMapper = submissionMapper;
        this.userMapper = userMapper;
        this.accessControlService = accessControlService;
        this.dispatcherService = dispatcherService;
    }

    /** 批量发起AI评分任务（单次最多200个，需CSRF Token） */
    @PostMapping("/batch-score")
    public ApiResponse<List<TAiTask>> batchScore(@RequestBody BatchScoreRequest request) {
        AuthContext.requireTeacher();
        if (request == null || request.assignmentId() == null || request.submissionIds() == null || request.submissionIds().isEmpty()) {
            throw BusinessException.badRequest("请选择待评分提交");
        }
        if (request.submissionIds().size() > 200) {
            throw BusinessException.badRequest("单次最多发起 200 个评分任务");
        }
        accessControlService.requireAssignmentAccess(request.assignmentId());
        request.submissionIds().forEach(accessControlService::requireTeacherSubmissionAccess);
        return ApiResponse.ok(aiScoringService.createBatchTasks(
                request.assignmentId(),
                request.submissionIds(),
                Boolean.TRUE.equals(request.jointReview()),
                request.retryMode()));
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(name = "assignment_id") Long assignmentId) {
        AuthContext.requireTeacher();
        accessControlService.requireAssignmentAccess(assignmentId);
        List<TAiTask> tasks = taskMapper.selectList(new LambdaQueryWrapper<TAiTask>()
                .eq(TAiTask::getAssignmentId, assignmentId)
                .orderByDesc(TAiTask::getCreatedAt))
                .stream()
                .filter(task -> task.getSubmissionId() == null || accessControlService.canTeacherAccessSubmission(task.getSubmissionId()))
                .toList();
        return ApiResponse.ok(taskPayloads(tasks));
    }

    @GetMapping("/progress")
    public ApiResponse<Map<String, Object>> progress(@RequestParam(name = "assignment_id") Long assignmentId) {
        AuthContext.requireTeacher();
        accessControlService.requireAssignmentAccess(assignmentId);
        List<TAiTask> tasks = taskMapper.selectList(new LambdaQueryWrapper<TAiTask>()
                        .eq(TAiTask::getAssignmentId, assignmentId)
                        .orderByDesc(TAiTask::getCreatedAt))
                .stream()
                .filter(task -> task.getSubmissionId() == null || accessControlService.canTeacherAccessSubmission(task.getSubmissionId()))
                .toList();
        List<String> trackedStatuses = List.of("pending", "queued", "running", "callback_pending", "success", "failed", "cancelled");
        Map<String, Long> statusCounts = new LinkedHashMap<>();
        for (String status : trackedStatuses) {
            statusCounts.put(status, tasks.stream().filter(task -> status.equals(task.getStatus())).count());
        }
        String latestBatchId = tasks.stream()
                .map(TAiTask::getBatchId)
                .filter(value -> value != null && !value.isBlank())
                .findFirst()
                .orElse("");
        List<TAiTask> latestBatchTasks = latestBatchId.isBlank()
                ? List.of()
                : tasks.stream().filter(task -> latestBatchId.equals(task.getBatchId())).toList();
        Map<String, Long> latestBatchCounts = new LinkedHashMap<>();
        for (String status : trackedStatuses) {
            latestBatchCounts.put(status, latestBatchTasks.stream().filter(task -> status.equals(task.getStatus())).count());
        }
        long batchTotal = latestBatchTasks.size();
        long batchSuccess = latestBatchCounts.getOrDefault("success", 0L);
        long batchFailed = latestBatchCounts.getOrDefault("failed", 0L);
        long batchCancelled = latestBatchCounts.getOrDefault("cancelled", 0L);
        long batchTerminal = batchSuccess + batchFailed + batchCancelled;
        long batchNonCancelled = Math.max(0L, batchTotal - batchCancelled);
        double autoCompletionRate = batchTotal == 0 ? 0.0 : Math.round((batchTerminal * 10000.0) / batchTotal) / 100.0;
        double autoSuccessRate = batchNonCancelled == 0 ? 0.0 : Math.round((batchSuccess * 10000.0) / batchNonCancelled) / 100.0;

        long pendingManualSubmissions = submissionMapper.selectList(new LambdaQueryWrapper<TSubmission>()
                        .eq(TSubmission::getAssignmentId, assignmentId)
                        .eq(TSubmission::getCurrent, true)
                        .eq(TSubmission::getStatus, "pending_manual"))
                .stream()
                .filter(accessControlService::canTeacherAccessSubmission)
                .count();
        long openDeadLetters = deadLetterMapper == null ? 0L : deadLetterMapper.selectCount(new LambdaQueryWrapper<TAiDeadLetter>()
                .eq(TAiDeadLetter::getAssignmentId, assignmentId)
                .eq(TAiDeadLetter::getStatus, "open"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("assignmentId", assignmentId);
        payload.put("total", tasks.size());
        payload.put("statusCounts", statusCounts);
        payload.put("activeTasks", dispatcherService.activeTasks());
        payload.put("maxConcurrentTasks", dispatcherService.maxConcurrentTasks());
        payload.put("maxQueuedTasks", dispatcherService.maxQueuedTasks());
        payload.put("latestBatchId", latestBatchId);
        payload.put("latestBatchTotal", latestBatchTasks.size());
        payload.put("latestBatchCounts", latestBatchCounts);
        payload.put("autoCompletionRate", autoCompletionRate);
        payload.put("autoSuccessRate", autoSuccessRate);
        payload.put("callbackPendingCount", statusCounts.getOrDefault("callback_pending", 0L));
        payload.put("pendingManualSubmissions", pendingManualSubmissions);
        payload.put("openDeadLetterCount", openDeadLetters);
        return ApiResponse.ok(payload);
    }

    /** M03-06: 查询死信任务列表 */
    @GetMapping("/dead-letters")
    public ApiResponse<List<TAiDeadLetter>> deadLetters(
            @RequestParam(name = "assignment_id", required = false) Long assignmentId,
            @RequestParam(name = "status", required = false) String status) {
        AuthContext.requireTeacher();
        if (assignmentId != null) {
            accessControlService.requireAssignmentAccess(assignmentId);
        } else {
            AuthContext.requireAdmin();
        }
        return ApiResponse.ok(aiScoringService.listDeadLetters(assignmentId, status));
    }

    /** M03-06: 受控重处理死信任务（仅回调失败时直接复用已保存阶段，0次重调模型） */
    @PostMapping("/dead-letters/{id}/reprocess")
    public ApiResponse<Map<String, Object>> reprocessDeadLetter(
            @PathVariable Long id,
            @RequestBody(required = false) DeadLetterReprocessRequest request) {
        AuthContext.requireTeacher();
        if (deadLetterMapper != null) {
            TAiDeadLetter dl = deadLetterMapper.selectById(id);
            if (dl != null && dl.getAssignmentId() != null) {
                accessControlService.requireAssignmentAccess(dl.getAssignmentId());
            }
        }
        return ApiResponse.ok(aiScoringService.reprocessDeadLetter(id, request == null ? null : request.note()));
    }

    /** M03-07 #10.4: 历史卡死任务（639-643 模式）只读诊断接口，不修改任何数据库记录 */
    @GetMapping("/diagnostics/stale")
    public ApiResponse<List<Map<String, Object>>> diagnoseStale(
            @RequestParam(name = "assignment_id", required = false) Long assignmentId) {
        AuthContext.requireTeacher();
        if (assignmentId != null) {
            accessControlService.requireAssignmentAccess(assignmentId);
        } else {
            AuthContext.requireAdmin();
        }
        return ApiResponse.ok(aiScoringService.diagnoseStaleTasks(assignmentId));
    }

    /** M03-02 / R31: 管理员安全校验/迁移旧版 Redis List 队列消息至 Redis Stream（默认 dryRun=true） */
    @PostMapping("/diagnostics/migrate-legacy-queue")
    public ApiResponse<Map<String, Object>> migrateLegacyQueue(
            @RequestParam(name = "dry_run", defaultValue = "true") boolean dryRun) {
        AuthContext.requireAdmin();
        return ApiResponse.ok(aiScoringService.migrateLegacyRedisList(dryRun));
    }

    /** M03-R1-06: 管理员安全清理已确认的 Redis Stream 历史消息（绝不删除 PEL 未确认条目） */
    @PostMapping("/diagnostics/prune-stream")
    public ApiResponse<Map<String, Object>> pruneStream() {
        AuthContext.requireAdmin();
        return ApiResponse.ok(aiScoringService.pruneAckedRedisStreamSafely());
    }

    /** 结束当前作业最近一批仍在等待或执行中的 AI 评分任务 */
    @PostMapping("/cancel-current")
    public ApiResponse<List<TAiTask>> cancelCurrent(@RequestParam(name = "assignment_id") Long assignmentId) {
        AuthContext.requireTeacher();
        accessControlService.requireAssignmentAccess(assignmentId);
        return ApiResponse.ok(aiScoringService.cancelCurrentBatch(assignmentId));
    }

    /** 重试失败的AI评分任务（M02 默认仅重试失败阶段，可显式传 mode="full" 发起新轮次全量重评） */
    @PostMapping("/{taskId}/retry")
    public ApiResponse<TAiTask> retry(@PathVariable Long taskId, @RequestBody(required = false) RetryTaskRequest request) {
        AuthContext.requireTeacher();
        TAiTask task = taskMapper.selectById(taskId);
        if (task != null) {
            requireTaskAccess(task);
        }
        String mode = request == null ? null : request.mode();
        return ApiResponse.ok(aiScoringService.retryTask(taskId, mode));
    }

    /** M02: 查询任务各评分阶段（ast_evidence / source_llm / ai_process）的独立持久化状态与结果 */
    @GetMapping("/{taskId}/stages")
    public ApiResponse<List<TAiStageResult>> stages(@PathVariable Long taskId) {
        AuthContext.requireTeacher();
        TAiTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw BusinessException.notFound("AI 任务不存在");
        }
        requireTaskAccess(task);
        return ApiResponse.ok(aiScoringService.getTaskStageResults(taskId));
    }

    /** 查看某个任务的评分日志 */
    @GetMapping("/{taskId}/logs")
    public ApiResponse<List<TAiLog>> logs(@PathVariable Long taskId) {
        AuthContext.requireTeacher();
        TAiTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw BusinessException.notFound("AI 任务不存在");
        }
        requireTaskAccess(task);
        return ApiResponse.ok(logMapper.selectList(new LambdaQueryWrapper<TAiLog>()
                .eq(TAiLog::getTaskId, taskId)
                .orderByAsc(TAiLog::getCreatedAt)));
    }

    private void requireTaskAccess(TAiTask task) {
        if (task.getSubmissionId() != null) {
            accessControlService.requireTeacherSubmissionAccess(task.getSubmissionId());
            return;
        }
        accessControlService.requireAssignmentAccess(task.getAssignmentId());
    }

    /** 为任务列表补充提交学生与文件名，便于按批次追踪每位学生的评分进度。 */
    private List<Map<String, Object>> taskPayloads(List<TAiTask> tasks) {
        Set<Long> submissionIds = tasks.stream()
                .map(TAiTask::getSubmissionId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());
        Map<Long, TSubmission> submissions = submissionIds.isEmpty() ? Map.of() : submissionMapper.selectBatchIds(submissionIds)
                .stream()
                .collect(Collectors.toMap(TSubmission::getId, Function.identity()));
        Set<Long> studentIds = submissions.values().stream()
                .map(TSubmission::getStudentId)
                .filter(id -> id != null)
                .collect(Collectors.toSet());
        Map<Long, TUser> students = studentIds.isEmpty() ? Map.of() : userMapper.selectBatchIds(studentIds)
                .stream()
                .collect(Collectors.toMap(TUser::getId, Function.identity()));
        Set<Long> taskIds = tasks.stream().map(TAiTask::getId).filter(id -> id != null).collect(Collectors.toSet());
        List<TAiReport> allReports = submissionIds.isEmpty() ? List.of() : reportMapper.selectList(new LambdaQueryWrapper<TAiReport>()
                .in(TAiReport::getSubmissionId, submissionIds)
                .orderByDesc(TAiReport::getRoundNo)
                .orderByDesc(TAiReport::getId));
        Map<Long, TAiReport> reportsByTask = new LinkedHashMap<>();
        Map<Long, TAiReport> reportsBySubmission = new LinkedHashMap<>();
        for (TAiReport r : allReports) {
            if (r.getTaskId() != null) {
                reportsByTask.putIfAbsent(r.getTaskId(), r);
            }
            if (r.getSubmissionId() != null) {
                reportsBySubmission.putIfAbsent(r.getSubmissionId(), r);
            }
        }
        Map<Long, List<TAiStageResult>> stagesByTask = (stageResultMapper == null || taskIds.isEmpty())
                ? Map.of()
                : stageResultMapper.selectList(new LambdaQueryWrapper<TAiStageResult>()
                                .in(TAiStageResult::getTaskId, taskIds)
                                .orderByAsc(TAiStageResult::getId))
                        .stream()
                        .collect(Collectors.groupingBy(TAiStageResult::getTaskId));
        return tasks.stream().map(task -> {
            TAiReport report = reportsByTask.getOrDefault(task.getId(), reportsBySubmission.get(task.getSubmissionId()));
            return taskPayload(task, submissions.get(task.getSubmissionId()), students, report, stagesByTask.getOrDefault(task.getId(), List.of()));
        }).toList();
    }

    private Map<String, Object> taskPayload(TAiTask task, TSubmission submission, Map<Long, TUser> students, TAiReport report, List<TAiStageResult> stages) {
        TUser student = submission == null ? null : students.get(submission.getStudentId());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", task.getId());
        payload.put("submissionId", task.getSubmissionId());
        payload.put("assignmentId", task.getAssignmentId());
        payload.put("batchId", task.getBatchId());
        payload.put("roundNo", task.getRoundNo() == null ? 1 : task.getRoundNo());
        payload.put("retryMode", task.getRetryMode() == null ? "full" : task.getRetryMode());
        payload.put("targetStages", task.getTargetStages());
        payload.put("modelName", task.getModelName());
        payload.put("status", task.getStatus());
        payload.put("promptTokens", task.getPromptTokens());
        payload.put("completionTokens", task.getCompletionTokens());
        payload.put("totalTokens", task.getTotalTokens());
        payload.put("errorMessage", task.getErrorMessage());
        payload.put("retryCount", task.getRetryCount());
        payload.put("startTime", task.getStartTime());
        payload.put("queuedAt", task.getQueuedAt());
        payload.put("heartbeatAt", task.getHeartbeatAt());
        payload.put("leaseExpiresAt", task.getLeaseExpiresAt());
        payload.put("workerId", task.getWorkerId());
        payload.put("executionId", task.getExecutionId());
        payload.put("leaseVersion", task.getLeaseVersion());
        payload.put("recoveryCount", task.getRecoveryCount());
        payload.put("dispatchStatus", task.getDispatchStatus());
        payload.put("currentPhase", task.getCurrentPhase());
        payload.put("endTime", task.getEndTime());
        payload.put("createdAt", task.getCreatedAt());
        payload.put("studentId", submission == null ? null : submission.getStudentId());
        payload.put("studentUsername", student == null ? "" : student.getUsername());
        payload.put("studentRealName", student == null ? "" : student.getRealName());
        payload.put("submissionFileName", submission == null ? "" : submission.getFileName());
        payload.put("llmStatus", report == null ? "" : report.getLlmStatus());
        payload.put("keywordStatus", report == null ? "" : report.getKeywordStatus());
        payload.put("aiProcessStatus", report == null ? "" : report.getAiProcessStatus());
        payload.put("reportStatus", report == null ? "" : report.getReportStatus());
        payload.put("llmScore", report == null ? null : report.getLlmScore());
        payload.put("keywordScore", report == null ? null : report.getKeywordScore());
        payload.put("aiProcessScore", report == null ? null : report.getAiProcessScore());
        payload.put("averageScore", report == null ? null : report.getAverageScore());
        payload.put("stages", stages.stream().map(s -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stage", s.getStage());
            item.put("status", s.getStatus());
            item.put("modelName", s.getModelName());
            item.put("errorCode", s.getErrorCode());
            item.put("errorMessage", s.getErrorMessage());
            item.put("score", s.getScore());
            item.put("tokenUsage", s.getTokenUsage());
            return item;
        }).toList());
        return payload;
    }

    public record BatchScoreRequest(Long assignmentId, List<Long> submissionIds, Boolean jointReview, String retryMode) {
    }

    public record RetryTaskRequest(String mode) {
    }

    public record DeadLetterReprocessRequest(String note) {
    }
}
