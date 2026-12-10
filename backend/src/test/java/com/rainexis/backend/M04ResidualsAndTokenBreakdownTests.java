package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.rainexis.backend.controller.api.AiReportApiController;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiStageResult;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiStageResultMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import com.rainexis.backend.service.business.AiScoringService;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M04-00 遗留项修复、M04-02 分组检查点持久化与 M04-03 统一 Token 细项核销专项测试。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_code_grading_m04;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "app.ai.enable-remote=false",
        "app.ai.queue-enabled=false",
        "app.ai.dispatcher-enabled=false",
        "app.ai.dispatch-interval-ms=3600000",
        "app.ai.max-recovery-count=3",
        "app.ai.max-cumulative-execution-minutes=10",
        "spring.data.redis.timeout=200ms",
        "APP_ENV_FILE=${java.io.tmpdir}/m04-test-empty.env"
})
class M04ResidualsAndTokenBreakdownTests {

    @Autowired private AiScoringService aiScoringService;
    @Autowired private AiReportApiController reportApiController;
    @Autowired private TAiTaskMapper taskMapper;
    @Autowired private TAiCallUsageMapper callUsageMapper;
    @Autowired private TAiStageResultMapper stageResultMapper;
    @Autowired private TSubmissionMapper submissionMapper;
    @Autowired private TAssignmentMapper assignmentMapper;
    @Autowired private TProjectStructureMapper structureMapper;
    @Autowired private TRubricMapper rubricMapper;
    @Autowired private TUserMapper userMapper;

    private TUser teacher;
    private TUser student;

    @BeforeEach
    void setUp() {
        teacher = ensureUser("m04_teacher", "teacher", "CS-M04");
        student = ensureUser("m04_student", "student", "CS-M04");
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", null);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", false);
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", null);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", false);
    }

    private TUser ensureUser(String username, String role, String cls) {
        TUser existing = userMapper.selectOne(new LambdaQueryWrapper<TUser>().eq(TUser::getUsername, username).last("limit 1"));
        if (existing != null) return existing;
        TUser u = new TUser();
        u.setUsername(username);
        u.setPassword("$2a$10$dummy");
        u.setRole(role);
        u.setRealName(username);
        u.setClassName(cls);
        u.setTeachingClass(cls);
        u.setNeedPasswordChange(false);
        u.setTokenVersion(0);
        userMapper.insert(u);
        return u;
    }

    private TSubmission createSubmission(String title) {
        String rubricJson = """
                {"dimensions":[{"name":"核心算法","max_score":50,"criteria":"ok"},{"name":"异常处理","max_score":50,"criteria":"ok"}]}
                """;
        TAssignment a = new TAssignment();
        a.setTitle(title);
        a.setCourseName("Java");
        a.setLanguage("java");
        a.setClassName("CS-M04");
        a.setTeacherId(teacher.getId());
        a.setSemesterId(1L);
        a.setStatus("published");
        a.setNormalizedRubricJson(rubricJson);
        a.setCreatedAt(LocalDateTime.now());
        assignmentMapper.insert(a);

        TRubric r = new TRubric();
        r.setAssignmentId(a.getId());
        r.setRubricType("template");
        r.setRubricJson(rubricJson);
        r.setParsedJson(rubricJson);
        r.setRubricVersion(1);
        r.setIsActive((byte) 1);
        r.setCreatedAt(LocalDateTime.now());
        rubricMapper.insert(r);

        TSubmission s = new TSubmission();
        s.setAssignmentId(a.getId());
        s.setStudentId(student.getId());
        s.setFileName("hw.zip");
        s.setFileUrl("uploads/m04.zip");
        s.setLanguage("java");
        s.setStatus("parsed");
        s.setCurrent(true);
        s.setSubmissionVersion(1);
        s.setUploadTime(LocalDateTime.now());
        submissionMapper.insert(s);

        TProjectStructure st = new TProjectStructure();
        st.setSubmissionId(s.getId());
        st.setStructureJson("{\"total_files\":1,\"file_tree\":[{\"path\":\"src/Main.java\",\"content\":\"public class Main {}\"}],\"dependency_graph\":{\"nodes\":[],\"edges\":[]}}");
        st.setCreatedAt(LocalDateTime.now());
        structureMapper.insert(st);
        s.setProjectStructureId(st.getId());
        submissionMapper.updateById(s);
        return s;
    }

    @Test
    void m04_00_pruneStreamProtectsUndeliveredMessagesWhenPelEmpty() {
        StringRedisTemplate mockRedis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(mockRedis.hasKey("ai:grading:tasks:stream")).thenReturn(true);
        when(mockRedis.opsForStream()).thenReturn(streamOps);

        // Case 1: Group exists with PEL=0, but lastDeliveredId="0-0" (no messages delivered yet!) -> MUST NOT TRIM!
        StreamInfo.XInfoGroup unstarted = mock(StreamInfo.XInfoGroup.class);
        when(unstarted.groupName()).thenReturn("ai-grading-workers");
        when(unstarted.lastDeliveredId()).thenReturn("0-0");
        when(unstarted.pendingCount()).thenReturn(0L);
        StreamInfo.XInfoGroups groups0 = mock(StreamInfo.XInfoGroups.class);
        when(groups0.iterator()).thenReturn(List.of(unstarted).iterator());
        when(streamOps.groups("ai:grading:tasks:stream")).thenReturn(groups0);

        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", mockRedis);
        Map<String, Object> res0 = aiScoringService.pruneAckedRedisStreamSafely();
        assertThat(res0.get("trimmed")).isEqualTo(0L);
        assertThat(String.valueOf(res0.get("skipped"))).startsWith("group_not_started");
        verify(mockRedis, never()).execute(any(RedisCallback.class));

        // Case 2: Group delivered up to 1700000000000-0 (older than retentionCutoff!), PEL=0 -> trimMinId MUST be bounded by lastDeliveredId!
        StreamInfo.XInfoGroup lagging = mock(StreamInfo.XInfoGroup.class);
        when(lagging.groupName()).thenReturn("ai-grading-workers");
        when(lagging.lastDeliveredId()).thenReturn("1700000000000-0");
        when(lagging.pendingCount()).thenReturn(0L);
        StreamInfo.XInfoGroups groups1 = mock(StreamInfo.XInfoGroups.class);
        when(groups1.iterator()).thenReturn(List.of(lagging).iterator());
        when(streamOps.groups("ai:grading:tasks:stream")).thenReturn(groups1);
        when(mockRedis.execute(any(RedisCallback.class))).thenReturn(5L);

        Map<String, Object> res1 = aiScoringService.pruneAckedRedisStreamSafely();
        assertThat(res1.get("minLastDeliveredId")).isEqualTo("1700000000000-0");
        assertThat(res1.get("trimMinId")).isEqualTo("1700000000000-0");
        assertThat(res1.get("trimmed")).isEqualTo(5L);
    }

    @Test
    void m04_00_02_03_cumulativeDeadlineUnknownReconciliationAndGroupCheckpointReuse() {
        // 1) Cumulative execution budget anchored at first_started_at (never reset across recoveries!)
        TSubmission sCum = createSubmission("M04-CumBudget");
        TAiTask tCum = aiScoringService.createBatchTasks(sCum.getAssignmentId(), List.of(sCum.getId())).get(0);
        tCum.setStatus("queued");
        taskMapper.updateById(tCum);
        AiScoringService.LeaseClaimResult l1 = aiScoringService.claimLease(tCum.getId(), "w1", "exec-c1", "1700000099999-0");
        assertThat(l1.granted()).isTrue();
        assertThat(l1.streamMessageId()).isEqualTo("1700000099999-0");
        TAiTask row = taskMapper.selectById(tCum.getId());
        assertThat(row.getFirstStartedAt()).isNotNull();

        // Simulate 15 minutes since first_started_at (> 10m cumulative cap), even though start_time & lease are brand new!
        row.setFirstStartedAt(LocalDateTime.now().minusMinutes(15));
        row.setStartTime(LocalDateTime.now().minusSeconds(10));
        row.setLeaseExpiresAt(LocalDateTime.now().plusSeconds(100));
        taskMapper.updateById(row);

        AiScoringService.HeartbeatResult hb = aiScoringService.refreshHeartbeat(tCum.getId(), "w1", "exec-c1", l1.leaseVersion(), "running");
        assertThat(hb.valid()).isFalse();
        assertThat(hb.reason()).isEqualTo("cumulative_execution_budget_exceeded");

        Map<String, Object> rec = aiScoringService.recoverStaleTasks();
        assertThat(rec.get("deadLettered")).isEqualTo(1);
        assertThat(taskMapper.selectById(tCum.getId()).getStatus()).isEqualTo("failed");

        // 2) Unknown interrupted placeholder reconciled when late actual usage arrives for same (taskId, execId) + M04-03 Token breakdown!
        TSubmission sTok = createSubmission("M04-TokenReconcile");
        TAiTask tTok = aiScoringService.createBatchTasks(sTok.getAssignmentId(), List.of(sTok.getId())).get(0);
        TAiCallUsage unknownPlaceholder = new TAiCallUsage();
        unknownPlaceholder.setTaskId(tTok.getId());
        unknownPlaceholder.setSubmissionId(sTok.getId());
        unknownPlaceholder.setAssignmentId(sTok.getAssignmentId());
        unknownPlaceholder.setIdempotencyKey("task:" + tTok.getId() + ":exec:exec-late-1:uncertain");
        unknownPlaceholder.setAttemptIndex(0);
        unknownPlaceholder.setStage("source");
        unknownPlaceholder.setProvider("deepseek");
        unknownPlaceholder.setModelName("DeepSeek/DeepSeek-R1");
        unknownPlaceholder.setStatus("unknown_interrupted");
        unknownPlaceholder.setUsageSource("unknown");
        unknownPlaceholder.setCreatedAt(LocalDateTime.now());
        callUsageMapper.insert(unknownPlaceholder);

        Map<String, Object> actualCall = new LinkedHashMap<>();
        actualCall.put("attempt_index", 1);
        actualCall.put("stage", "source");
        actualCall.put("provider", "deepseek");
        actualCall.put("model_name", "DeepSeek/DeepSeek-R1");
        actualCall.put("status", "success");
        actualCall.put("prompt_tokens", 2000);
        actualCall.put("completion_tokens", 1200);
        actualCall.put("total_tokens", 3200);
        actualCall.put("reasoning_tokens", 900);
        actualCall.put("cached_prompt_tokens", 1500);
        actualCall.put("cache_miss_tokens", 500);
        actualCall.put("group_id", "g1_abcdef");
        actualCall.put("usage_source", "actual");
        aiScoringService.recordSingleCallUsage(tTok.getId(), "exec-late-1", actualCall);

        TAiCallUsage reconciled = callUsageMapper.selectById(unknownPlaceholder.getId());
        assertThat(reconciled.getUsageSource()).isEqualTo("reconciled_unknown");
        assertThat(reconciled.getStatus()).isEqualTo("reconciled");

        AuthContext.set(new AuthUser(teacher.getId(), teacher.getUsername(), "teacher", teacher.getRealName(), teacher.getClassName(), 1, "csrf"));
        Map<String, Object> stats = reportApiController.tokenStats().getData();
        assertThat(stats.get("promptTokens")).isEqualTo(2000L);
        assertThat(stats.get("completionTokens")).isEqualTo(1200L);
        assertThat(stats.get("reasoningTokens")).isEqualTo(900L);
        assertThat(stats.get("nonReasoningTokens")).isEqualTo(300L);
        assertThat(stats.get("cachedPromptTokens")).isEqualTo(1500L);
        assertThat(stats.get("cacheMissTokens")).isEqualTo(500L);
        assertThat(stats.get("unknownUsageCalls")).isEqualTo(0L);
        assertThat(stats.get("reconciledUnknownCalls")).isEqualTo(1L);

        // 3) M04-02 per-group stage checkpoint (source_llm_g:g1_abcdef) persisted & returned on subsequent lease claim!
        tTok.setStatus("queued");
        taskMapper.updateById(tTok);
        AiScoringService.LeaseClaimResult lTok1 = aiScoringService.claimLease(tTok.getId(), "w-g1", "exec-g1");
        assertThat(lTok1.granted()).isTrue();
        Map<String, Object> g1Payload = Map.of(
                "group_id", "g1_abcdef",
                "group_plan_hash", "abcdef1234567890",
                "dimension_names", List.of("核心算法"),
                "dimension_scores", List.of(Map.of("name", "核心算法", "score", 45, "max_score", 50, "comment", "ok"))
        );
        AiScoringService.StageCheckpointResult cp = aiScoringService.saveStageCheckpoint(
                tTok.getId(), "source_llm_g:g1_abcdef", "success", "exec-g1", lTok1.leaseVersion(),
                g1Payload, List.of(), null, null, false);
        assertThat(cp.accepted()).isTrue();

        TAiStageResult savedRow = stageResultMapper.selectOne(new LambdaQueryWrapper<TAiStageResult>()
                .eq(TAiStageResult::getTaskId, tTok.getId())
                .eq(TAiStageResult::getStage, "source_llm_g:g1_abcdef"));
        assertThat(savedRow).isNotNull();
        assertThat(savedRow.getStatus()).isEqualTo("success");

        // Expire lease & reclaim on Worker 2 -> existingStages MUST include verified group checkpoint source_llm_g:g1_abcdef!
        TAiTask tokRow = taskMapper.selectById(tTok.getId());
        tokRow.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(30));
        taskMapper.updateById(tokRow);
        AiScoringService.LeaseClaimResult lTok2 = aiScoringService.claimLease(tTok.getId(), "w-g2", "exec-g2");
        assertThat(lTok2.granted()).isTrue();
        assertThat(lTok2.existingStages()).containsKey("source_llm_g:g1_abcdef");

        // 4) FINAL real-API fix: After a failed task exhausts maxTaskRequests, explicit teacher manual retryTask(failed_only)
        // resets firstStartedAt so a fresh request budget is granted while preserving the verified group checkpoint!
        TAiTask failedTask = taskMapper.selectById(tTok.getId());
        failedTask.setStatus("failed");
        failedTask.setFirstStartedAt(LocalDateTime.now().minusMinutes(5));
        failedTask.setRecoveryCount(2);
        failedTask.setActiveLockKey(null);
        taskMapper.updateById(failedTask);
        for (int attempt = 1; attempt <= 4; attempt++) {
            Map<String, Object> prevCall = new LinkedHashMap<>();
            prevCall.put("attempt_index", 10 + attempt);
            prevCall.put("stage", "source");
            prevCall.put("provider", "deepseek");
            prevCall.put("model_name", "deepseek-reasoner");
            prevCall.put("status", "failed");
            prevCall.put("usage_source", "unknown");
            aiScoringService.recordSingleCallUsage(tTok.getId(), "exec-prev-exhaust", prevCall);
        }

        TAiTask retried = aiScoringService.retryTask(tTok.getId(), "failed_only");
        assertThat(retried.getFirstStartedAt()).isNull();
        assertThat(retried.getRecoveryCount()).isEqualTo(0);
        retried.setStatus("queued");
        taskMapper.updateById(retried);

        AiScoringService.LeaseClaimResult lRetry = aiScoringService.claimLease(tTok.getId(), "w-manual-retry", "exec-manual-retry");
        assertThat(lRetry.granted()).isTrue();
        assertThat(lRetry.priorCallCount()).isEqualTo(0);
        assertThat(lRetry.existingStages()).containsKey("source_llm_g:g1_abcdef");
    }
}
