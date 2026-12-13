package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiDeadLetterMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.ScoringScopeService;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M03-R1 收尾加固专项单元测试（queued 丢失分类补偿、历史无租约任务保护、执行绝对期限、单次调用 Token 记账、存量重复活动任务阻断）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_code_grading_m03_r1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "app.ai.enable-remote=false",
        "app.ai.queue-enabled=false",
        "app.ai.dispatcher-enabled=true",
        "app.ai.dispatch-interval-ms=3600000",
        "app.ai.max-recovery-count=2",
        "app.ai.max-task-duration-seconds=60",
        "app.ai.queued-loss-grace-seconds=5",
        "app.ai.auto-recover-legacy-unleased=false",
        "APP_ENV_FILE=${java.io.tmpdir}/m03-r1-test-empty.env"
})
class M03R1HardeningTests {

    @Autowired private AiScoringService aiScoringService;
    @Autowired private TAiTaskMapper taskMapper;
    @Autowired private TAiCallUsageMapper callUsageMapper;
    @Autowired private TAiDeadLetterMapper deadLetterMapper;
    @Autowired private TSubmissionMapper submissionMapper;
    @Autowired private TAssignmentMapper assignmentMapper;
    @Autowired private TProjectStructureMapper structureMapper;
    @Autowired private TRubricMapper rubricMapper;
    @Autowired private TUserMapper userMapper;
    @Autowired private ObjectMapper objectMapper;

    private TUser teacher;
    private TUser student;

    @BeforeEach
    void setUp() {
        teacher = ensureUser("m03r1_teacher", "teacher", "CS-R1");
        student = ensureUser("m03r1_student", "student", "CS-R1");
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", null);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", false);
    }

    @AfterEach
    void tearDown() {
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

    private TSubmission createSubmission(String title) throws Exception {
        String rubricJson = """
                {"dimensions":[{"name":"核心功能","max_score":100,"criteria":"ok"}]}
                """;
        TAssignment a = new TAssignment();
        a.setTitle(title);
        a.setCourseName("Java");
        a.setLanguage("java");
        a.setClassName("CS-R1");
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
        s.setFileUrl("uploads/r1.zip");
        s.setLanguage("java");
        s.setStatus("parsed");
        s.setCurrent(true);
        s.setSubmissionVersion(1);
        s.setUploadTime(LocalDateTime.now());
        submissionMapper.insert(s);

        String structJson = """
                {"total_files":1,"file_tree":[{"path":"src/Main.java","content":"public class Main {}"}],"dependency_graph":{"nodes":[],"edges":[]}}
                """;
        TProjectStructure st = new TProjectStructure();
        st.setSubmissionId(s.getId());
        st.setStructureJson(structJson);
        st.setCreatedAt(LocalDateTime.now());
        structureMapper.insert(st);
        s.setProjectStructureId(st.getId());
        submissionMapper.updateById(s);
        return s;
    }

    @Test
    void m03r1_01_queuedLostMessageRecoveredBoundedWhileWaitingAndPelProtected() throws Exception {
        TSubmission sLost = createSubmission("R1-01-Lost");
        TSubmission sWait = createSubmission("R1-01-Wait");
        TAiTask lostTask = aiScoringService.createBatchTasks(sLost.getAssignmentId(), List.of(sLost.getId())).get(0);
        lostTask.setStatus("queued");
        lostTask.setQueuedAt(LocalDateTime.now().minusSeconds(60));
        lostTask.setStreamMessageId("1700000001000-0");
        taskMapper.updateById(lostTask);

        TAiTask waitTask = aiScoringService.createBatchTasks(sWait.getAssignmentId(), List.of(sWait.getId())).get(0);
        waitTask.setStatus("queued");
        waitTask.setQueuedAt(LocalDateTime.now().minusHours(2));
        waitTask.setStreamMessageId("1700000002000-0");
        taskMapper.updateById(waitTask);

        StringRedisTemplate mockRedis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(mockRedis.opsForStream()).thenReturn(streamOps);
        when(mockRedis.hasKey("ai:grading:tasks:stream")).thenReturn(true);
        // lostTask: NOT in PEL, XRANGE empty -> STREAM_OR_MESSAGE_MISSING
        when(streamOps.pending(eq("ai:grading:tasks:stream"), eq("ai-grading-workers"), eq(Range.closed("1700000001000-0", "1700000001000-0")), anyLong()))
                .thenReturn(null);
        when(streamOps.range(eq("ai:grading:tasks:stream"), eq(Range.closed("1700000001000-0", "1700000001000-0"))))
                .thenReturn(List.of());
        // waitTask: exists in XRANGE & no delivered-id -> WAITING_IN_STREAM (MUST NOT be re-dispatched!)
        when(streamOps.pending(eq("ai:grading:tasks:stream"), eq("ai-grading-workers"), eq(Range.closed("1700000002000-0", "1700000002000-0")), anyLong()))
                .thenReturn(null);
        MapRecord<String, Object, Object> waitRec = MapRecord.create("ai:grading:tasks:stream", Map.<Object, Object>of("payload", "{}")).withId(RecordId.of("1700000002000-0"));
        when(streamOps.range(eq("ai:grading:tasks:stream"), eq(Range.closed("1700000002000-0", "1700000002000-0"))))
                .thenReturn(List.of(waitRec));
        when(streamOps.groups("ai:grading:tasks:stream")).thenReturn(null);

        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", mockRedis);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", true);

        Map<String, Object> stats = aiScoringService.recoverStaleTasks();
        assertThat(stats.get("queuedMissingRecovered")).isEqualTo(1);
        assertThat(stats.get("queueWaitWarned")).isEqualTo(1);
        TAiTask afterLost = taskMapper.selectById(lostTask.getId());
        assertThat(afterLost.getStatus()).isEqualTo("pending");
        assertThat(afterLost.getDispatchStatus()).isEqualTo("not_dispatched");
        assertThat(afterLost.getRecoveryCount()).isEqualTo(1);
        assertThat(afterLost.getStreamMessageId()).isNull();
        // Long-waiting task STILL genuinely in Stream is NOT touched!
        assertThat(taskMapper.selectById(waitTask.getId()).getStatus()).isEqualTo("queued");
    }

    @Test
    void m03r1_04_05_07_perCallUsageExecutionDeadlineLegacyProtectionAndDuplicateSubmissionGuard() throws Exception {
        // M03-R1-05 #4: Active heartbeat still denied once absolute execution deadline (60s) exceeded!
        TSubmission sDead = createSubmission("R1-05-Deadline");
        TAiTask tDead = aiScoringService.createBatchTasks(sDead.getAssignmentId(), List.of(sDead.getId())).get(0);
        tDead.setStatus("queued");
        taskMapper.updateById(tDead);
        AiScoringService.LeaseClaimResult lDead = aiScoringService.claimLease(tDead.getId(), "w-slow", "exec-slow");
        assertThat(lDead.granted()).isTrue();
        TAiTask slowRow = taskMapper.selectById(tDead.getId());
        slowRow.setStartTime(LocalDateTime.now().minusMinutes(130)); // exceeds absolute task execution deadline (120m)!
        slowRow.setLeaseExpiresAt(LocalDateTime.now().plusSeconds(90)); // lease still fresh!
        taskMapper.updateById(slowRow);

        AiScoringService.HeartbeatResult hbDenied = aiScoringService.refreshHeartbeat(tDead.getId(), "w-slow", "exec-slow", lDead.leaseVersion(), "running");
        assertThat(hbDenied.valid()).isFalse();
        assertThat(hbDenied.superseded()).isTrue();
        assertThat(hbDenied.reason()).isEqualTo("execution_deadline_exceeded");

        Map<String, Object> deadlineRec = aiScoringService.recoverStaleTasks();
        assertThat(deadlineRec.get("leaseRecovered")).isEqualTo(1);
        assertThat(taskMapper.selectById(tDead.getId()).getStatus()).isEqualTo("pending");

        // Both automatic stages record individual calls immediately and deduplicate their replays.
        Map<String, Object> u1 = new LinkedHashMap<>();
        u1.put("attempt_index", 1);
        u1.put("stage", "source");
        u1.put("provider", "deepseek");
        u1.put("model_name", "DeepSeek/DeepSeek-R1");
        u1.put("status", "failed");
        u1.put("error_code", "OUTPUT_LIMIT_EXCEEDED");
        u1.put("prompt_tokens", 5000);
        u1.put("completion_tokens", 8192);
        u1.put("total_tokens", 13192);
        u1.put("usage_source", "actual");
        Map<String, Object> r1 = aiScoringService.recordSingleCallUsage(tDead.getId(), "exec-slow", u1);
        assertThat(r1.get("recorded")).isEqualTo(true);

        Map<String, Object> aiProcUsage = Map.of("attempt_index", 2, "stage", "ai_process", "total_tokens", 100);
        Map<String, Object> rAi = aiScoringService.recordSingleCallUsage(tDead.getId(), "exec-slow", aiProcUsage);
        assertThat(rAi.get("recorded")).isEqualTo(true);
        aiScoringService.recordSingleCallUsage(tDead.getId(), "exec-slow", aiProcUsage);
        assertThat(callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, tDead.getId()))).isEqualTo(2L);

        // M03-R1-07 #7: Legacy unleased running task (639-643 pattern) MUST NOT be auto-recovered by scheduled recoverStaleTasks!
        TSubmission sLegacy = createSubmission("R1-07-Legacy639");
        TAiTask legacy639 = new TAiTask();
        legacy639.setAssignmentId(sLegacy.getAssignmentId());
        legacy639.setSubmissionId(sLegacy.getId());
        legacy639.setStatus("running");
        legacy639.setStartTime(LocalDateTime.now().minusHours(5));
        legacy639.setLeaseExpiresAt(null);
        legacy639.setCreatedAt(LocalDateTime.now().minusHours(5));
        taskMapper.insert(legacy639);

        Map<String, Object> legacyRec = aiScoringService.recoverStaleTasks();
        assertThat(legacyRec.get("legacyStaleRunningSkipped")).isEqualTo(1);
        assertThat(taskMapper.selectById(legacy639.getId()).getStatus()).isEqualTo("running");

        // M03-R1-07 #5/#6: Duplicate dirty active tasks for same submission blocked from uncontrolled dispatch & flagged in diagnostics!
        TSubmission sDup = createSubmission("R1-07-DupDirty");
        TAiTask dup1 = new TAiTask();
        dup1.setAssignmentId(sDup.getAssignmentId());
        dup1.setSubmissionId(sDup.getId());
        dup1.setStatus("pending");
        dup1.setActiveLockKey(null);
        dup1.setCreatedAt(LocalDateTime.now().minusMinutes(5));
        taskMapper.insert(dup1);
        TAiTask dup2 = new TAiTask();
        dup2.setAssignmentId(sDup.getAssignmentId());
        dup2.setSubmissionId(sDup.getId());
        dup2.setStatus("pending");
        dup2.setActiveLockKey(null);
        dup2.setCreatedAt(LocalDateTime.now().minusMinutes(4));
        taskMapper.insert(dup2);

        assertThat(aiScoringService.canSafelyDispatchTask(dup1)).isFalse();
        assertThat(aiScoringService.canSafelyDispatchTask(dup2)).isFalse();
        List<Map<String, Object>> diag = aiScoringService.diagnoseStaleTasks(sDup.getAssignmentId());
        assertThat(diag).anySatisfy(item -> assertThat(String.valueOf(item.get("diagnosis"))).contains("存量重复活动任务"));
    }

    @Test
    void m03r1_realDockerBugRegressions_callbackExecutionIdAndCallbackPendingLeaseExpiry() throws Exception {
        // Bug #1 caught in real MySQL 8 Docker test: top-level CallbackRequest.executionId must propagate into
        // persistCallbackCallUsages so replaying callbacks without nested result.execution_id never falls back to :retry:0:!
        TSubmission sCb = createSubmission("R1-Docker-CbIdem");
        TAiTask tCb = aiScoringService.createBatchTasks(sCb.getAssignmentId(), List.of(sCb.getId())).get(0);
        tCb.setStatus("queued");
        taskMapper.updateById(tCb);
        AiScoringService.LeaseClaimResult lease = aiScoringService.claimLease(tCb.getId(), "w1", "exec-top-123");
        assertThat(lease.granted()).isTrue();

        Map<String, Object> callRow = Map.of(
                "attempt_index", 1, "stage", "source", "provider", "deepseek",
                "model_name", "DeepSeek/DeepSeek-R1", "status", "success",
                "prompt_tokens", 500, "completion_tokens", 200, "total_tokens", 700, "usage_source", "actual"
        );
        // First recorded via per-call endpoint (with executionId)
        aiScoringService.recordSingleCallUsage(tCb.getId(), "exec-top-123", callRow);
        // Then replayed via final callback where result map does NOT embed execution_id, only top-level executionId!
        Map<String, Object> callbackResult = new LinkedHashMap<>();
        callbackResult.put("model_name", "DeepSeek/DeepSeek-R1");
        callbackResult.put("total_score", 90);
        callbackResult.put("dimension_scores", List.of(Map.of("name", "核心功能", "score", 90, "max_score", 100, "comment", "ok")));
        callbackResult.put("issues", List.of());
        callbackResult.put("report_markdown", "# 报告");
        callbackResult.put("call_usages", List.of(callRow));
        aiScoringService.handleCallbackWithFencing(tCb.getId(), "success", callbackResult, null, "exec-top-123", lease.leaseVersion());
        aiScoringService.handleCallbackWithFencing(tCb.getId(), "success", callbackResult, null, "exec-top-123", lease.leaseVersion());

        List<TAiCallUsage> rows = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, tCb.getId()));
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getIdempotencyKey()).isEqualTo("task:" + tCb.getId() + ":exec:exec-top-123:attempt:1:source");

        // Bug #2 caught in real Docker kill test: callback_pending with expired lease MUST be claimable and recoverable!
        TSubmission sPend = createSubmission("R1-Docker-CbPending");
        TAiTask tPend = aiScoringService.createBatchTasks(sPend.getAssignmentId(), List.of(sPend.getId())).get(0);
        tPend.setStatus("queued");
        taskMapper.updateById(tPend);
        AiScoringService.LeaseClaimResult lPend = aiScoringService.claimLease(tPend.getId(), "w-dead", "exec-dead");
        assertThat(lPend.granted()).isTrue();
        TAiTask rowPend = taskMapper.selectById(tPend.getId());
        rowPend.setStatus("callback_pending");
        rowPend.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(30));
        taskMapper.updateById(rowPend);

        AiScoringService.LeaseClaimResult reclaim = aiScoringService.claimLease(tPend.getId(), "w-new", "exec-new");
        assertThat(reclaim.granted()).isTrue();
        assertThat(reclaim.leaseVersion()).isEqualTo(lPend.leaseVersion() + 1);
    }
}
