package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.controller.api.AiTaskApiController;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiDeadLetter;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAiStageResult;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TGradePublish;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiDeadLetterMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TAiStageResultMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.AiTaskDispatcherService;
import com.rainexis.backend.service.business.RuntimeConfigService;
import com.rainexis.backend.service.business.ScoringScopeService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StringRecord;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M03 异步任务可靠性、租约心跳、栅栏防重、回调补偿、死信与重启恢复专项测试（Java 后端 R01-R32）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_code_grading_m03;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "app.ai.enable-remote=false",
        "app.ai.queue-enabled=false",
        "app.ai.dispatcher-enabled=true",
        "app.ai.dispatch-interval-ms=3600000",
        "app.ai.max-recovery-count=3",
        "app.ai.lease-ttl-seconds=120",
        "app.ai.max-queued-tasks=2",
        "APP_ENV_FILE=${java.io.tmpdir}/m03-test-empty.env"
})
class M03AsyncReliabilityTests {

    @Autowired private AiScoringService aiScoringService;
    @Autowired private AiTaskDispatcherService dispatcherService;
    @Autowired private AiTaskApiController taskApiController;
    @Autowired private RuntimeConfigService runtimeConfigService;
    @Autowired private TAiTaskMapper taskMapper;
    @Autowired private TAiReportMapper reportMapper;
    @Autowired private TAiStageResultMapper stageResultMapper;
    @Autowired private TAiCallUsageMapper callUsageMapper;
    @Autowired private TAiDeadLetterMapper deadLetterMapper;
    @Autowired private TSubmissionMapper submissionMapper;
    @Autowired private TAssignmentMapper assignmentMapper;
    @Autowired private TProjectStructureMapper structureMapper;
    @Autowired private TRubricMapper rubricMapper;
    @Autowired private TGradePublishMapper publishMapper;
    @Autowired private TUserMapper userMapper;
    @Autowired private ObjectMapper objectMapper;

    private TUser teacher;
    private TUser student;

    @BeforeEach
    void setUp() {
        AuthContext.clear();
        teacher = ensureUser("m03_teacher", "teacher", "M03 Teacher", "CS-M03");
        student = ensureUser("m03_student", "student", "M03 Student", "CS-M03");
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", null);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", false);
    }

    @AfterEach
    void tearDown() {
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", null);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", false);
        AuthContext.clear();
    }

    private TUser ensureUser(String username, String role, String realName, String className) {
        TUser existing = userMapper.selectOne(new LambdaQueryWrapper<TUser>().eq(TUser::getUsername, username).last("limit 1"));
        if (existing != null) return existing;
        TUser u = new TUser();
        u.setUsername(username);
        u.setPassword("$2a$10$dummy");
        u.setRole(role);
        u.setRealName(realName);
        u.setClassName(className);
        u.setTeachingClass(className);
        u.setNeedPasswordChange(false);
        u.setTokenVersion(0);
        userMapper.insert(u);
        return u;
    }

    private void asTeacher() {
        AuthContext.set(new AuthUser(teacher.getId(), teacher.getUsername(), "teacher", teacher.getRealName(), teacher.getClassName(), 0, "csrf"));
    }

    private record Fixture(TAssignment assignment, TRubric rubric, TSubmission submission, TProjectStructure structure, Map<String, Object> scope) {}

    private Fixture createFixture(String title, String rubricJson, String structureJson) throws Exception {
        TAssignment a = new TAssignment();
        a.setTitle(title);
        a.setCourseName("Java Programming");
        a.setDescription("M03 reliability test");
        a.setLanguage("java");
        a.setClassName("CS-M03");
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
        s.setFileUrl("uploads/m03-hw.zip");
        s.setLanguage("java");
        s.setStatus("parsed");
        s.setCurrent(true);
        s.setSubmissionVersion(1);
        s.setUploadTime(LocalDateTime.now());
        submissionMapper.insert(s);

        String defaultStructure = """
                {"total_files":1,"file_tree":[{"path":"src/Main.java","content":"public class Main { public static void main(String[] args) { System.out.println(1); } }"}],"dependency_graph":{"nodes":[],"edges":[]}}
                """;
        TProjectStructure st = new TProjectStructure();
        st.setSubmissionId(s.getId());
        st.setStructureJson(structureJson != null ? structureJson : defaultStructure);
        st.setCreatedAt(LocalDateTime.now());
        structureMapper.insert(st);
        s.setProjectStructureId(st.getId());
        submissionMapper.updateById(s);

        Map<String, Object> codeMap = objectMapper.readValue(st.getStructureJson(), Map.class);
        Map<String, Object> rubMap = objectMapper.readValue(rubricJson, Map.class);
        Map<String, Object> prepared = ScoringScopeService.prepare(codeMap, rubMap, "java", Map.of(), title);
        Map<String, Object> scope = ScoringScopeService.map(prepared.get("scoring_scope"));
        return new Fixture(a, r, s, st, scope);
    }

    private Map<String, Object> validCallbackPayload(Fixture f, String execId, int maxScore, int scoreVal) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("model_name", "DeepSeek/DeepSeek-R1");
        source.put("model_source", "deepseek");
        source.put("total_score", scoreVal);
        source.put("dimension_scores", List.of(Map.of("name", "核心功能", "score", scoreVal, "max_score", maxScore, "comment", "ok")));
        source.put("issues", List.of());
        source.put("file_analysis", List.of());
        source.put("report_markdown", "得分 " + scoreVal);
        source.put("token_usage", 420);
        source.put("scoring_scope", f.scope());

        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("execution_id", execId);
        usage.put("attempt_index", 1);
        usage.put("stage", "source");
        usage.put("provider", "deepseek");
        usage.put("requested_model", "DeepSeek/DeepSeek-R1");
        usage.put("model_name", "DeepSeek/DeepSeek-R1");
        usage.put("status", "success");
        usage.put("prompt_tokens", 300);
        usage.put("completion_tokens", 120);
        usage.put("total_tokens", 420);
        usage.put("usage_source", "actual");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("execution_id", execId);
        payload.put("model_name", "DeepSeek/DeepSeek-R1");
        payload.put("model_source", "deepseek");
        payload.put("total_score", scoreVal);
        payload.put("dimension_scores", source.get("dimension_scores"));
        payload.put("scoring_scope", f.scope());
        payload.put("source_llm_result", source);
        payload.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "skipped"));
        payload.put("call_usages", List.of(usage));
        payload.put("token_usage", 420);
        return payload;
    }

    @Test
    void r01_r02_r03_streamDispatchEnqueueFailureBoundedCompensationAndMidDispatchCrash() throws Exception {
        String rubric = """
                {"dimensions":[{"name":"核心功能","max_score":100,"criteria":"代码可运行"}]}
                """;
        Fixture f = createFixture("M03-R01-R03", rubric, null);
        StringRedisTemplate mockRedis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(mockRedis.opsForStream()).thenReturn(streamOps);
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", mockRedis);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", true);

        List<TAiTask> tasks = aiScoringService.createBatchTasks(f.assignment().getId(), List.of(f.submission().getId()));
        Long taskId = tasks.get(0).getId();

        // R02: First enqueue attempt fails -> dispatch_failed + recovery_count=1, still pending for safe compensation
        when(streamOps.add(any(StringRecord.class))).thenThrow(new RuntimeException("Redis connection refused"));
        TAiTask failedEnqueue = aiScoringService.processTask(taskId);
        assertThat(failedEnqueue.getStatus()).isEqualTo("pending");
        assertThat(failedEnqueue.getDispatchStatus()).isEqualTo("dispatch_failed");
        assertThat(failedEnqueue.getRecoveryCount()).isEqualTo(1);

        // Next compensation attempt succeeds -> status='queued', start_time=NULL, stream_message_id recorded!
        when(streamOps.add(any(StringRecord.class))).thenReturn(RecordId.of("1700000001000-0"));
        TAiTask queued = aiScoringService.processTask(taskId);
        assertThat(queued.getStatus()).isEqualTo("queued");
        assertThat(queued.getDispatchStatus()).isEqualTo("dispatched");
        assertThat(queued.getStartTime()).isNull();
        assertThat(queued.getQueuedAt()).isNotNull();
        assertThat(queued.getStreamMessageId()).isEqualTo("1700000001000-0");

        // R01: Lease claim -> running -> heartbeat -> callback commit -> success + active_lock_key cleared
        AiScoringService.LeaseClaimResult lease = aiScoringService.claimLease(taskId, "worker-a", "exec-r01");
        assertThat(lease.granted()).isTrue();
        assertThat(lease.leaseVersion()).isEqualTo(1);
        AiScoringService.HeartbeatResult hb = aiScoringService.refreshHeartbeat(taskId, "worker-a", "exec-r01", 1, "llm_calling");
        assertThat(hb.valid()).isTrue();
        AiScoringService.CallbackAck ack = aiScoringService.handleCallbackWithFencing(
                taskId, "success", validCallbackPayload(f, "exec-r01", 100, 92), null, "exec-r01", 1);
        assertThat(ack.committed()).isTrue();
        assertThat(ack.outcome()).isEqualTo("committed");
        TAiTask done = taskMapper.selectById(taskId);
        assertThat(done.getStatus()).isEqualTo("success");
        assertThat(done.getActiveLockKey()).isNull();

        // R03: Backend crashed after XADD while task still pending+dispatching -> fast worker claimLease succeeds & recoverStaleTasks won't double dispatch!
        TAiTask t2 = aiScoringService.createBatchTasks(f.assignment().getId(), List.of(f.submission().getId()), false, "full").get(0);
        t2.setStatus("pending");
        t2.setDispatchStatus("dispatching");
        t2.setDispatchStartedAt(LocalDateTime.now().minusMinutes(5));
        taskMapper.updateById(t2);
        AiScoringService.LeaseClaimResult fastClaim = aiScoringService.claimLease(t2.getId(), "worker-fast", "exec-fast");
        assertThat(fastClaim.granted()).isTrue();
        Map<String, Object> recoveryStats = aiScoringService.recoverStaleTasks();
        assertThat(recoveryStats.get("dispatchRecovered")).isEqualTo(0);
        assertThat(taskMapper.selectById(t2.getId()).getStatus()).isEqualTo("running");
    }

    @Test
    void r05_r06_r08_r09_r24_r25_inFlightCrashCheckpointFinalizationIdempotentCallbackAndDeadLetter() throws Exception {
        String rubric = """
                {"dimensions":[{"name":"核心功能","max_score":100,"criteria":"代码可运行"}]}
                """;
        Fixture f = createFixture("M03-R05-R09", rubric, null);
        TAiTask task = aiScoringService.createBatchTasks(f.assignment().getId(), List.of(f.submission().getId())).get(0);
        task.setStatus("queued");
        taskMapper.updateById(task);

        // R05: Claim lease -> enter llm_calling -> lease expires (crash mid-LLM) -> unknown usage diagnostic recorded + recovered!
        AiScoringService.LeaseClaimResult l1 = aiScoringService.claimLease(task.getId(), "worker-crashed", "exec-crash-1");
        assertThat(l1.granted()).isTrue();
        aiScoringService.refreshHeartbeat(task.getId(), "worker-crashed", "exec-crash-1", l1.leaseVersion(), "llm_calling");
        TAiTask expired = taskMapper.selectById(task.getId());
        expired.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(10));
        taskMapper.updateById(expired);

        Map<String, Object> r05Stats = aiScoringService.recoverStaleTasks();
        assertThat(r05Stats.get("leaseRecovered")).isEqualTo(1);
        TAiTask afterR05 = taskMapper.selectById(task.getId());
        assertThat(afterR05.getStatus()).isEqualTo("pending");
        assertThat(afterR05.getStartTime()).isNull(); // Historical updateById(null) bug FIXED!
        assertThat(afterR05.getWorkerId()).isNull();
        assertThat(afterR05.getExecutionId()).isNull();
        assertThat(afterR05.getLeaseVersion()).isEqualTo(l1.leaseVersion() + 1);
        List<TAiCallUsage> unknownUsages = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>()
                .eq(TAiCallUsage::getTaskId, task.getId())
                .eq(TAiCallUsage::getStatus, "unknown_interrupted"));
        assertThat(unknownUsages).hasSize(1);
        assertThat(unknownUsages.get(0).getUsageSource()).isEqualTo("unknown");

        // R06 & R25: Next worker claims lease, persists AST + source_llm checkpoint -> callback never arrives -> lease expires -> recoverStaleTasks finalizes report with 0 LLM calls!
        afterR05.setStatus("queued");
        taskMapper.updateById(afterR05);
        AiScoringService.LeaseClaimResult l2 = aiScoringService.claimLease(task.getId(), "worker-2", "exec-ok-2");
        assertThat(l2.granted()).isTrue();
        Map<String, Object> cbPayload = validCallbackPayload(f, "exec-ok-2", 100, 88);
        aiScoringService.saveStageCheckpoint(
                task.getId(), "source_llm", "success", "exec-ok-2", l2.leaseVersion(),
                (Map<String, Object>) cbPayload.get("source_llm_result"),
                (List<Map<String, Object>>) cbPayload.get("call_usages"),
                null, null, true);
        TAiTask cbPending = taskMapper.selectById(task.getId());
        assertThat(cbPending.getStatus()).isEqualTo("callback_pending");
        cbPending.setHeartbeatAt(LocalDateTime.now().minusMinutes(20));
        cbPending.setLeaseExpiresAt(LocalDateTime.now().minusMinutes(10));
        taskMapper.updateById(cbPending);

        Map<String, Object> r06Stats = aiScoringService.recoverStaleTasks();
        assertThat(r06Stats.get("finalizedFromStages")).isEqualTo(1);
        assertThat(taskMapper.selectById(task.getId()).getStatus()).isEqualTo("success");
        assertThat(submissionMapper.selectById(f.submission().getId()).getCurrentScore()).isEqualByComparingTo("88");

        // R08 & R24: Replaying same callback executionId 3 times is idempotent and does NOT duplicate token ledger!
        long usageBeforeReplay = callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>()
                .eq(TAiCallUsage::getTaskId, task.getId())
                .eq(TAiCallUsage::getUsageSource, "actual"));
        assertThat(usageBeforeReplay).isEqualTo(1L);
        AiScoringService.CallbackAck replay1 = aiScoringService.handleCallbackWithFencing(
                task.getId(), "success", cbPayload, null, "exec-ok-2", l2.leaseVersion());
        AiScoringService.CallbackAck replay2 = aiScoringService.handleCallbackWithFencing(
                task.getId(), "success", cbPayload, null, "exec-ok-2", l2.leaseVersion());
        assertThat(replay1.outcome()).isEqualTo("already_applied");
        assertThat(replay2.outcome()).isEqualTo("already_applied");
        long usageAfterReplay = callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>()
                .eq(TAiCallUsage::getTaskId, task.getId())
                .eq(TAiCallUsage::getUsageSource, "actual"));
        assertThat(usageAfterReplay).isEqualTo(1L);

        // R09: Dead-letter stores metadata + sanitized error (NO API key / NO raw code) & controlled reprocess finalizes from stages with 0 LLM calls
        TAiDeadLetter dl = aiScoringService.recordDeadLetter(
                task.getId(), "exec-dl-1", "callback", "CALLBACK_RETRIES_EXHAUSTED",
                "Bearer secret-token sk-1234567890abcdef failed", 5, true);
        assertThat(dl.getErrorMessage()).doesNotContain("sk-1234567890abcdef", "secret-token");
        assertThat(dl.getStageResultIds()).isNotBlank();
        assertThat(dl.getUsageRecordIds()).isNotBlank();
        Map<String, Object> reprocessed = aiScoringService.reprocessDeadLetter(dl.getId(), "admin verified");
        assertThat(reprocessed.get("action")).isEqualTo("finalized_from_stages");
        assertThat(reprocessed.get("modelCalls")).isEqualTo(0);
        assertThat(deadLetterMapper.selectById(dl.getId()).getStatus()).isEqualTo("reprocessed");
    }

    @Test
    void r10_r11_r12_r13_r14_r17_timeoutsLeaseFencingDuplicateDeliveryAndMaxRecoveryCap() throws Exception {
        String rubric = """
                {"dimensions":[{"name":"核心功能","max_score":100,"criteria":"代码可运行"}]}
                """;
        Fixture f1 = createFixture("M03-R10", rubric, null);
        Fixture f2 = createFixture("M03-R11-R14", rubric, null);
        Fixture f3 = createFixture("M03-R17", rubric, null);

        // R10: Queued task waiting 180 minutes (> runningTimeoutMinutes) MUST NOT be recycled!
        TAiTask longQueued = aiScoringService.createBatchTasks(f1.assignment().getId(), List.of(f1.submission().getId())).get(0);
        longQueued.setStatus("queued");
        longQueued.setQueuedAt(LocalDateTime.now().minusMinutes(180));
        longQueued.setStartTime(null);
        taskMapper.updateById(longQueued);

        // R11: Long-running task (started 90m ago) WITH active heartbeat (leaseExpiresAt in future) MUST NOT be recycled!
        TAiTask healthyRunning = aiScoringService.createBatchTasks(f2.assignment().getId(), List.of(f2.submission().getId())).get(0);
        healthyRunning.setStatus("queued");
        taskMapper.updateById(healthyRunning);
        AiScoringService.LeaseClaimResult lease1 = aiScoringService.claimLease(healthyRunning.getId(), "worker-healthy", "exec-w1");
        assertThat(lease1.granted()).isTrue();
        TAiTask hrRow = taskMapper.selectById(healthyRunning.getId());
        hrRow.setStartTime(LocalDateTime.now().minusMinutes(90));
        hrRow.setLeaseExpiresAt(LocalDateTime.now().plusSeconds(90));
        taskMapper.updateById(hrRow);

        // R14: Duplicate Redis delivery hits Worker 2 while Worker 1 holds active lease -> DENIED!
        AiScoringService.LeaseClaimResult dupClaim = aiScoringService.claimLease(healthyRunning.getId(), "worker-dup", "exec-dup");
        assertThat(dupClaim.granted()).isFalse();
        assertThat(dupClaim.reason()).isEqualTo("lease_held_by_other_worker");

        // R17: Task already at maxRecoveryCount (3) with expired lease -> permanently terminated in failed + dead-letter!
        TAiTask exhausted = aiScoringService.createBatchTasks(f3.assignment().getId(), List.of(f3.submission().getId())).get(0);
        exhausted.setStatus("running");
        exhausted.setRecoveryCount(3);
        exhausted.setLeaseVersion(4);
        exhausted.setExecutionId("exec-exh");
        exhausted.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(30));
        taskMapper.updateById(exhausted);

        Map<String, Object> rec = aiScoringService.recoverStaleTasks();
        assertThat(rec.get("queueWaitWarned")).isEqualTo(1);
        assertThat(rec.get("deadLettered")).isEqualTo(1);
        assertThat(taskMapper.selectById(longQueued.getId()).getStatus()).isEqualTo("queued");
        assertThat(taskMapper.selectById(healthyRunning.getId()).getStatus()).isEqualTo("running");
        assertThat(taskMapper.selectById(exhausted.getId()).getStatus()).isEqualTo("failed");
        assertThat(taskMapper.selectById(exhausted.getId()).getActiveLockKey()).isNull();
        // Second recovery pass is a clean no-op (zero infinite loop!)
        Map<String, Object> rec2 = aiScoringService.recoverStaleTasks();
        assertThat(rec2.get("deadLettered")).isEqualTo(0);
        assertThat(rec2.get("leaseRecovered")).isEqualTo(0);

        // R12 & R13: Worker 1 lease expires -> Worker 2 claims leaseVersion=2 -> Worker 1 late callback fenced while preserving real token usage!
        TAiTask expireW1 = taskMapper.selectById(healthyRunning.getId());
        expireW1.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(5));
        taskMapper.updateById(expireW1);
        AiScoringService.LeaseClaimResult lease2 = aiScoringService.claimLease(healthyRunning.getId(), "worker-2", "exec-w2");
        assertThat(lease2.granted()).isTrue();
        assertThat(lease2.leaseVersion()).isEqualTo(2);

        // Old worker heartbeat MUST be rejected with superseded=true
        AiScoringService.HeartbeatResult staleHb = aiScoringService.refreshHeartbeat(healthyRunning.getId(), "worker-healthy", "exec-w1", 1, "running");
        assertThat(staleHb.valid()).isFalse();
        assertThat(staleHb.superseded()).isTrue();

        // Worker 2 commits score=95
        AiScoringService.CallbackAck w2Ack = aiScoringService.handleCallbackWithFencing(
                healthyRunning.getId(), "success", validCallbackPayload(f2, "exec-w2", 100, 95), null, "exec-w2", 2);
        assertThat(w2Ack.outcome()).isEqualTo("committed");
        assertThat(submissionMapper.selectById(f2.submission().getId()).getCurrentScore()).isEqualByComparingTo("95");

        // Worker 1 late callback with score=60 and leaseVersion=1 -> fenced (ignored_stale_lease), score stays 95, BOTH real usages preserved!
        AiScoringService.CallbackAck staleAck = aiScoringService.handleCallbackWithFencing(
                healthyRunning.getId(), "success", validCallbackPayload(f2, "exec-w1", 100, 60), null, "exec-w1", 1);
        assertThat(staleAck.outcome()).isEqualTo("ignored_stale_lease");
        assertThat(submissionMapper.selectById(f2.submission().getId()).getCurrentScore()).isEqualByComparingTo("95");
        long totalUsageRows = callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>()
                .eq(TAiCallUsage::getTaskId, healthyRunning.getId()));
        assertThat(totalUsageRows).isEqualTo(2L);
    }

    @Test
    void r15_r18_crossInstanceUniqueActiveLockKeyConcurrencyAndBackendRestartBackpressure() throws Exception {
        String rubric = """
                {"dimensions":[{"name":"核心功能","max_score":100,"criteria":"代码可运行"}]}
                """;
        Fixture f = createFixture("M03-R15-R18", rubric, null);

        // R15: 8 concurrent callers attempt to create batch tasks simultaneously -> strictly 1 succeeds!
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch ready = new CountDownLatch(8);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    aiScoringService.createBatchTasks(f.assignment().getId(), List.of(f.submission().getId()));
                    created.incrementAndGet();
                } catch (BusinessException ex) {
                    rejected.incrementAndGet();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        ready.await();
        go.countDown();
        for (Future<?> fut : futures) fut.get();
        pool.shutdownNow();
        assertThat(created.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(7);

        // Direct DB UNIQUE(active_lock_key) enforcement simulating two separate JVM backend instances bypassing JVM synchronized lock!
        TAiTask secondInstanceDup = new TAiTask();
        secondInstanceDup.setAssignmentId(f.assignment().getId());
        secondInstanceDup.setSubmissionId(f.submission().getId());
        secondInstanceDup.setStatus("pending");
        secondInstanceDup.setActiveLockKey("sub:" + f.submission().getId());
        secondInstanceDup.setCreatedAt(LocalDateTime.now());
        assertThatThrownBy(() -> taskMapper.insert(secondInstanceDup))
                .isInstanceOf(DataIntegrityViolationException.class);

        // R18: Simulate backend restart — fresh dispatcher instance resumes from DB and enforces maxQueuedTasks=2 backpressure
        Fixture f2 = createFixture("M03-R18-BP2", rubric, null);
        Fixture f3 = createFixture("M03-R18-BP3", rubric, null);
        TAiTask q1 = aiScoringService.createBatchTasks(f2.assignment().getId(), List.of(f2.submission().getId())).get(0);
        TAiTask q2 = aiScoringService.createBatchTasks(f3.assignment().getId(), List.of(f3.submission().getId())).get(0);
        q1.setStatus("queued");
        q2.setStatus("queued");
        taskMapper.updateById(q1);
        taskMapper.updateById(q2);

        StringRedisTemplate mockRedis = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(mockRedis.opsForStream()).thenReturn(streamOps);
        when(streamOps.add(any(StringRecord.class))).thenReturn(RecordId.of("1700000002000-0"));
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", mockRedis);
        ReflectionTestUtils.setField(aiScoringService, "queueEnabled", true);

        AiTaskDispatcherService restartedDispatcher = new AiTaskDispatcherService(
                taskMapper, submissionMapper, aiScoringService, true, 5, 30, runtimeConfigService);
        // Because 2 tasks are already queued (== maxQueuedTasks=2), dispatcher backpressure pauses new enqueueing!
        restartedDispatcher.dispatchPendingTasks();
        List<TAiTask> fTasks = taskMapper.selectList(new LambdaQueryWrapper<TAiTask>().eq(TAiTask::getSubmissionId, f.submission().getId()));
        assertThat(fTasks.get(0).getStatus()).isEqualTo("pending");
    }

    @Test
    void r22_r23_r26_r27_r28_r29_r30_r31_r32_andHistorical639ReadOnlyDiagnostics() throws Exception {
        // R22 & R23: Cancel queued & running tasks
        String rubric8020 = """
                {"dimensions":[
                  {"name":"核心功能","max_score":80,"criteria":"Java核心实现"},
                  {"name":"AI过程性应用","max_score":20,"scoring_method":"manual","criteria":"教师人工评价"}
                ]}
                """;
        Fixture fCancel = createFixture("M03-R22-R23", rubric8020, null);
        TAiTask queuedTask = aiScoringService.createBatchTasks(fCancel.assignment().getId(), List.of(fCancel.submission().getId())).get(0);
        queuedTask.setStatus("queued");
        taskMapper.updateById(queuedTask);
        aiScoringService.cancelCurrentBatch(fCancel.assignment().getId());
        assertThat(taskMapper.selectById(queuedTask.getId()).getStatus()).isEqualTo("cancelled");
        assertThat(taskMapper.selectById(queuedTask.getId()).getActiveLockKey()).isNull();
        // Worker trying to claim cancelled queued task is rejected immediately
        AiScoringService.LeaseClaimResult cancelClaim = aiScoringService.claimLease(queuedTask.getId(), "w-1", "exec-c1");
        assertThat(cancelClaim.granted()).isFalse();
        assertThat(cancelClaim.reason()).isEqualTo("terminal_cancelled");

        // R23: Cancel running task -> late callback ignored for grade, real token usage preserved!
        TAiTask runTask = aiScoringService.createBatchTasks(fCancel.assignment().getId(), List.of(fCancel.submission().getId())).get(0);
        runTask.setStatus("queued");
        taskMapper.updateById(runTask);
        AiScoringService.LeaseClaimResult runLease = aiScoringService.claimLease(runTask.getId(), "w-run", "exec-run");
        assertThat(runLease.granted()).isTrue();
        aiScoringService.cancelCurrentBatch(fCancel.assignment().getId());
        AiScoringService.CallbackAck lateCancelAck = aiScoringService.handleCallbackWithFencing(
                runTask.getId(), "success", validCallbackPayload(fCancel, "exec-run", 80, 72), null, "exec-run", runLease.leaseVersion());
        assertThat(lateCancelAck.outcome()).isEqualTo("ignored_cancelled");
        assertThat(submissionMapper.selectById(fCancel.submission().getId()).getCurrentScore()).isNull();
        assertThat(callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, runTask.getId()))).isEqualTo(1L);

        // R26: All-manual rubric completes immediately with 0 model calls
        String allManualRubric = """
                {"dimensions":[{"name":"AI过程性应用","max_score":100,"scoring_method":"manual"}]}
                """;
        Fixture fManual = createFixture("M03-R26", allManualRubric, null);
        TAiTask manualTask = aiScoringService.createBatchTasks(fManual.assignment().getId(), List.of(fManual.submission().getId())).get(0);
        TAiTask manualDone = aiScoringService.processTask(manualTask.getId());
        assertThat(manualDone.getStatus()).isEqualTo("success");
        assertThat(callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, manualTask.getId()))).isZero();

        // R27, R28, R29, R30: 80/20 with corrupted AI JSON, batch progress with 1 success + 1 failed, published grade protected
        String corruptedAiStruct = """
                {"total_files":2,"file_tree":[
                  {"path":"src/Main.java","content":"public class Main { public static void main(String[] args) {} }"},
                  {"path":"web/ui.js","content":"const x = 1;"}
                ],"ai_process":{"parse_error":"invalid json","raw_text":"{broken"},"dependency_graph":{"nodes":[],"edges":[]}}
                """;
        Fixture fMix = createFixture("M03-R27-R30-R32", rubric8020, corruptedAiStruct);
        TAiTask tOk = aiScoringService.createBatchTasks(fMix.assignment().getId(), List.of(fMix.submission().getId())).get(0);
        tOk.setStatus("queued");
        taskMapper.updateById(tOk);
        AiScoringService.LeaseClaimResult okLease = aiScoringService.claimLease(tOk.getId(), "w-ok", "exec-ok");
        aiScoringService.handleCallbackWithFencing(tOk.getId(), "success", validCallbackPayload(fMix, "exec-ok", 80, 72), null, "exec-ok", okLease.leaseVersion());
        assertThat(taskMapper.selectById(tOk.getId()).getStatus()).isEqualTo("success");
        assertThat(submissionMapper.selectById(fMix.submission().getId()).getStatus()).isEqualTo("pending_manual");

        // Create a second task in the SAME batch marked failed -> verify R29 batch progress distinguishes completionRate=100 vs successRate=50!
        TAiTask tFail = new TAiTask();
        tFail.setAssignmentId(fMix.assignment().getId());
        tFail.setSubmissionId(fMix.submission().getId());
        tFail.setBatchId(tOk.getBatchId());
        tFail.setStatus("failed");
        tFail.setRoundNo(2);
        tFail.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(tFail);

        asTeacher();
        Map<String, Object> progress = taskApiController.progress(fMix.assignment().getId()).getData();
        assertThat(progress.get("autoCompletionRate")).isEqualTo(100.0);
        assertThat(progress.get("autoSuccessRate")).isEqualTo(50.0);
        assertThat(progress.get("pendingManualSubmissions")).isEqualTo(1L);

        // R30: Mark submission published at 89.00 -> re-scoring full round MUST NOT overwrite published score!
        TSubmission subMix = submissionMapper.selectById(fMix.submission().getId());
        subMix.setStatus("published");
        subMix.setCurrentScore(new BigDecimal("89.00"));
        submissionMapper.updateById(subMix);
        TGradePublish pub = new TGradePublish();
        pub.setAssignmentId(fMix.assignment().getId());
        pub.setSubmissionId(subMix.getId());
        pub.setStudentId(student.getId());
        pub.setFinalScore(new BigDecimal("89.00"));
        pub.setIsPublished((byte) 1);
        pub.setPublishedAt(LocalDateTime.now());
        publishMapper.insert(pub);

        TAiTask reScoreTask = aiScoringService.createBatchTasks(fMix.assignment().getId(), List.of(subMix.getId())).get(0);
        reScoreTask.setStatus("queued");
        taskMapper.updateById(reScoreTask);
        AiScoringService.LeaseClaimResult reLease = aiScoringService.claimLease(reScoreTask.getId(), "w-re", "exec-re");
        aiScoringService.handleCallbackWithFencing(reScoreTask.getId(), "success", validCallbackPayload(fMix, "exec-re", 80, 65), null, "exec-re", reLease.leaseVersion());
        TSubmission afterRescore = submissionMapper.selectById(subMix.getId());
        assertThat(afterRescore.getStatus()).isEqualTo("published");
        assertThat(afterRescore.getCurrentScore()).isEqualByComparingTo("89.00");

        // R31: Legacy Redis List -> Stream migration (dryRun & real, skipping terminal/duplicate tasks)
        StringRedisTemplate mockRedis = mock(StringRedisTemplate.class);
        ListOperations<String, String> listOps = mock(ListOperations.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(mockRedis.opsForList()).thenReturn(listOps);
        when(mockRedis.opsForStream()).thenReturn(streamOps);
        when(streamOps.add(any(StringRecord.class))).thenReturn(RecordId.of("1700000099000-0"));
        TAiTask legacyPending = new TAiTask();
        legacyPending.setAssignmentId(fMix.assignment().getId());
        legacyPending.setSubmissionId(subMix.getId());
        legacyPending.setStatus("pending");
        legacyPending.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(legacyPending);
        String activePayload = "{\"task_id\":" + legacyPending.getId() + ",\"round_no\":1}";
        String terminalPayload = "{\"task_id\":" + tOk.getId() + ",\"round_no\":1}";
        when(listOps.size("ai:grading:tasks")).thenReturn(3L);
        when(listOps.range("ai:grading:tasks", 0, -1)).thenReturn(List.of(activePayload, activePayload, terminalPayload));
        ReflectionTestUtils.setField(aiScoringService, "redisTemplate", mockRedis);

        Map<String, Object> dryRes = aiScoringService.migrateLegacyRedisList(true);
        assertThat(dryRes.get("legacyCount")).isEqualTo(3);
        assertThat(dryRes.get("eligible")).isEqualTo(1);
        assertThat(dryRes.get("migrated")).isEqualTo(0);
        assertThat(dryRes.get("skippedDuplicate")).isEqualTo(1);
        assertThat(dryRes.get("skippedTerminal")).isEqualTo(1);
        assertThat(taskMapper.selectById(legacyPending.getId()).getStatus()).isEqualTo("pending"); // dryRun did not mutate!

        Map<String, Object> liveRes = aiScoringService.migrateLegacyRedisList(false);
        assertThat(liveRes.get("migrated")).isEqualTo(1);
        assertThat(taskMapper.selectById(legacyPending.getId()).getStatus()).isEqualTo("queued");

        // Historical 639-643 pattern read-only diagnostic (strictly non-mutating!)
        TAiTask stuck639 = new TAiTask();
        stuck639.setAssignmentId(fMix.assignment().getId());
        stuck639.setSubmissionId(subMix.getId());
        stuck639.setStatus("running");
        stuck639.setStartTime(LocalDateTime.now().minusMinutes(135));
        stuck639.setLeaseExpiresAt(null);
        stuck639.setCreatedAt(LocalDateTime.now().minusMinutes(136));
        taskMapper.insert(stuck639);

        List<Map<String, Object>> staleItems = aiScoringService.diagnoseStaleTasks(fMix.assignment().getId());
        assertThat(staleItems).anySatisfy(item -> {
            assertThat(item.get("taskId")).isEqualTo(stuck639.getId());
            assertThat(String.valueOf(item.get("diagnosis"))).contains("639-643");
        });
        // Confirm strictly read-only: task row NOT modified!
        assertThat(taskMapper.selectById(stuck639.getId()).getStatus()).isEqualTo("running");
    }
}
