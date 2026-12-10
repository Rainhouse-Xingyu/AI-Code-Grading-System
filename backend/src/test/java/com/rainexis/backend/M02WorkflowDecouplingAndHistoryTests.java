package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.config.DatabaseMigrationConfig;
import com.rainexis.backend.controller.api.AiReportApiController;
import com.rainexis.backend.controller.api.AiTaskApiController;
import com.rainexis.backend.controller.api.GradePublishApiController;
import com.rainexis.backend.controller.api.TeacherReviewApiController;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAiStageResult;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TGradePublish;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TTeacherReview;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TAiStageResultMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.ScoringScopeService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M02 专项回归测试（R01-R03, R08-R17, R20-R26）
 * 覆盖：三阶段独立持久化与异常隔离、失败阶段重试与快照失效检测、非破坏性历史报告版本管理与模型对比、
 * 已发布成绩防覆盖保护、旧轮次与取消任务迟到回调防护、并发重试限流与幂等、Token台账不重复累计、V1.17重复迁移。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_code_grading_m02;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "app.ai.enable-remote=false",
        "app.ai.queue-enabled=false",
        "app.ai.dispatcher-enabled=true",
        "app.ai.dispatch-interval-ms=3600000",
        "APP_ENV_FILE=${java.io.tmpdir}/m02-test-empty.env"
})
class M02WorkflowDecouplingAndHistoryTests {

    @Autowired private AiScoringService aiScoringService;
    @Autowired private AiReportApiController reportApiController;
    @Autowired private AiTaskApiController taskApiController;
    @Autowired private TeacherReviewApiController reviewApiController;
    @Autowired private GradePublishApiController publishApiController;
    @Autowired private DatabaseMigrationConfig migrationConfig;
    @Autowired private TAiTaskMapper taskMapper;
    @Autowired private TAiReportMapper reportMapper;
    @Autowired private TAiStageResultMapper stageResultMapper;
    @Autowired private TAiCallUsageMapper callUsageMapper;
    @Autowired private TSubmissionMapper submissionMapper;
    @Autowired private TAssignmentMapper assignmentMapper;
    @Autowired private TProjectStructureMapper structureMapper;
    @Autowired private TRubricMapper rubricMapper;
    @Autowired private TTeacherReviewMapper reviewMapper;
    @Autowired private TGradePublishMapper publishMapper;
    @Autowired private TUserMapper userMapper;
    @Autowired private ObjectMapper objectMapper;

    private TUser teacher;
    private TUser student;

    @BeforeEach
    void setUp() {
        AuthContext.clear();
        teacher = ensureUser("m02_teacher", "teacher", "M02 Teacher", "CS-M02");
        student = ensureUser("m02_student", "student", "M02 Student", "CS-M02");
    }

    @AfterEach
    void tearDown() {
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

    private void asStudent() {
        AuthContext.set(new AuthUser(student.getId(), student.getUsername(), "student", student.getRealName(), student.getClassName(), 0, "csrf"));
    }

    private Fixture createFixture(String title, String javaCode, String rubricJson, boolean validAiSubmitted) throws Exception {
        TAssignment assignment = new TAssignment();
        assignment.setTitle(title);
        assignment.setCourseName("Java Programming");
        assignment.setClassName("CS-M02");
        assignment.setLanguage("java");
        assignment.setTeacherId(teacher.getId());
        assignment.setSemesterId(1L);
        assignment.setStatus("published");
        assignment.setNormalizedRubricJson(rubricJson);
        assignmentMapper.insert(assignment);

        TRubric rubric = new TRubric();
        rubric.setAssignmentId(assignment.getId());
        rubric.setRubricVersion(1);
        rubric.setIsActive((byte) 1);
        rubric.setRubricType("template_normalized");
        rubric.setRubricJson(rubricJson);
        rubric.setParsedJson(rubricJson);
        rubricMapper.insert(rubric);

        TSubmission submission = new TSubmission();
        submission.setAssignmentId(assignment.getId());
        submission.setStudentId(student.getId());
        submission.setFileName("Main.zip");
        submission.setFileUrl("/tmp/m02/Main.zip");
        submission.setSubmissionVersion(1);
        submission.setCurrent(true);
        submission.setLate(false);
        submission.setLanguage("java");
        submission.setStatus("parsed");
        submission.setUploadTime(LocalDateTime.now());
        submissionMapper.insert(submission);

        Map<String, Object> aiProcess = validAiSubmitted
                ? Map.of("submitted", true, "total_json_files", 1, "valid_json_files", 1, "message_count", 4,
                        "files", List.of(Map.of("path", "ai.json", "messages", List.of(Map.of("role", "user", "content", "help")))))
                : Map.of("submitted", false, "total_json_files", 0, "valid_json_files", 0, "message_count", 0, "files", List.of());
        Map<String, Object> structureObj = new LinkedHashMap<>();
        structureObj.put("declared_language", "java");
        structureObj.put("total_files", 1);
        structureObj.put("file_tree", List.of(Map.of("path", "src/Main.java", "language", "java", "content", javaCode)));
        structureObj.put("dependency_graph", Map.of("nodes", List.of(), "edges", List.of()));
        structureObj.put("ai_process", aiProcess);

        TProjectStructure structure = new TProjectStructure();
        structure.setSubmissionId(submission.getId());
        structure.setLanguage("java");
        structure.setFileCount(1);
        structure.setStructureJson(objectMapper.writeValueAsString(structureObj));
        structure.setCreatedAt(LocalDateTime.now());
        structureMapper.insert(structure);

        submission.setProjectStructureId(structure.getId());
        submissionMapper.updateById(submission);

        Map<String, Object> rubricMap = objectMapper.readValue(rubricJson, Map.class);
        Map<String, Object> scoped = ScoringScopeService.prepare(structureObj, rubricMap, "java", Map.of(), title);
        Map<String, Object> scope = ScoringScopeService.map(scoped.get("scoring_scope"));
        return new Fixture(assignment, rubric, submission, structure, scope);
    }

    private String standardRubricWithAiProcess() {
        return """
                {
                  "dimensions": [
                    {"dimension_id":"d_src","name":"基础语法","max_score":80,"criteria":"Java 类与方法","scoring_method":"ai_semantic"},
                    {"dimension_id":"d_ai","name":"AI过程性应用","max_score":20,"criteria":"有效使用 AI","scoring_method":"ai_semantic"}
                  ]
                }
                """;
    }

    private TAiTask insertTask(Fixture f, int roundNo, String retryMode) {
        TAiTask task = new TAiTask();
        task.setAssignmentId(f.assignment.getId());
        task.setSubmissionId(f.submission.getId());
        task.setBatchId("batch-m02-" + roundNo + "-" + System.nanoTime());
        task.setModelName("DeepSeek-R1");
        task.setStatus("running");
        task.setRoundNo(roundNo);
        task.setRetryMode(retryMode);
        task.setRetryCount(0);
        task.setStartTime(LocalDateTime.now());
        task.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(task);
        return task;
    }

    private Map<String, Object> sourceOkPayload(Map<String, Object> scope, String modelName, String modelSource, double score) {
        Map<String, Object> src = new LinkedHashMap<>();
        src.put("model_name", modelName);
        src.put("model_source", modelSource);
        src.put("total_score", score);
        src.put("dimension_scores", List.of(Map.of("dimension_id", "d_src", "name", "基础语法", "score", score, "max_score", 80, "comment", "src/Main.java 正确")));
        src.put("issues", List.of(Map.of("severity", "suggestion", "file", "src/Main.java", "line", 1, "description", "良好")));
        src.put("file_analysis", List.of(Map.of("file", "src/Main.java", "summary", "主类", "risk", "无")));
        src.put("report_markdown", "源码评分 " + score);
        src.put("token_usage", 1200);
        src.put("scoring_scope", scope);
        return src;
    }

    private Map<String, Object> aiOkPayload(String modelName, double score) {
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("model_name", modelName);
        ai.put("model_source", "deepseek");
        ai.put("total_score", score);
        ai.put("dimension_scores", List.of(Map.of("name", "AI过程性应用", "score", score, "max_score", 20, "comment", "过程清晰")));
        ai.put("issues", List.of());
        ai.put("file_analysis", List.of());
        ai.put("report_markdown", "AI过程 " + score);
        ai.put("token_usage", 400);
        return ai;
    }

    @Test
    void r02AndR03_stageFailurePreservesOtherSucceededStageAndPersistsStageRecords() throws Exception {
        Fixture f = createFixture("R02-R03", "public class Main { public static void main(String[] args) {} }", standardRubricWithAiProcess(), true);

        // R02: Source fails, AI process succeeds -> AI process result is preserved!
        TAiTask taskR02 = insertTask(f, 1, "full");
        Map<String, Object> r02Callback = new LinkedHashMap<>();
        r02Callback.put("execution_id", "exec_r02_1");
        r02Callback.put("model_name", "fallback-local");
        r02Callback.put("model_source", "fallback");
        r02Callback.put("review_required", true);
        r02Callback.put("total_score", null);
        r02Callback.put("scoring_scope", f.scope);
        r02Callback.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "failed", "ai_process", "success"));
        r02Callback.put("stages", Map.of(
                "source_llm", Map.of("status", "failed", "error_code", "OUTPUT_LIMIT_EXCEEDED", "error_message", "source limit exceeded"),
                "ai_process", Map.of("status", "success", "model_name", "DeepSeek-R1")
        ));
        r02Callback.put("source_llm_result", Map.of("model_name", "fallback-local", "model_source", "fallback", "total_score", "", "scoring_scope", f.scope, "fallback_reason", "source limit exceeded"));
        r02Callback.put("ai_process_result", aiOkPayload("DeepSeek-R1", 17.0));
        r02Callback.put("call_usages", List.of(
                Map.ofEntries(
                        Map.entry("execution_id", "exec_r02_1"),
                        Map.entry("attempt_index", 1),
                        Map.entry("stage", "source"),
                        Map.entry("provider", "deepseek"),
                        Map.entry("model_name", "DeepSeek-R1"),
                        Map.entry("status", "failed"),
                        Map.entry("error_code", "OUTPUT_LIMIT_EXCEEDED"),
                        Map.entry("prompt_tokens", 1000),
                        Map.entry("completion_tokens", 8192),
                        Map.entry("total_tokens", 9192),
                        Map.entry("usage_source", "actual")
                ),
                Map.ofEntries(
                        Map.entry("execution_id", "exec_r02_1"),
                        Map.entry("attempt_index", 2),
                        Map.entry("stage", "ai_process"),
                        Map.entry("provider", "deepseek"),
                        Map.entry("model_name", "DeepSeek-R1"),
                        Map.entry("status", "success"),
                        Map.entry("prompt_tokens", 300),
                        Map.entry("completion_tokens", 100),
                        Map.entry("total_tokens", 400),
                        Map.entry("usage_source", "actual")
                )
        ));

        aiScoringService.handleCallback(taskR02.getId(), "success", r02Callback, null);

        TAiReport r02Report = reportMapper.selectById(submissionMapper.selectById(f.submission.getId()).getCurrentReportId());
        // M02-R1 需求变更：AI过程性应用改由教师人工完成，ai_process 阶段恒为 skipped（不写入自动得分），AST 证据阶段仍独立成功保留。
        assertThat(r02Report.getLlmStatus()).isEqualTo("failed");
        assertThat(r02Report.getKeywordStatus()).isEqualTo("success");
        assertThat(r02Report.getAiProcessStatus()).isEqualTo("skipped");
        assertThat(r02Report.getAiProcessScore()).isNull();
        assertThat(r02Report.getTotalScore()).isNull(); // Incomplete -> totalScore MUST be null!
        assertThat(r02Report.getReportStatus()).isEqualTo("partial");
        assertThat(submissionMapper.selectById(f.submission.getId()).getStatus()).isEqualTo("partial_scored");

        List<TAiStageResult> stages = aiScoringService.getTaskStageResults(taskR02.getId());
        assertThat(stages).hasSize(3);
        assertThat(stages).anyMatch(s -> "ast_evidence".equals(s.getStage()) && "success".equals(s.getStatus()));
        assertThat(stages).anyMatch(s -> "source_llm".equals(s.getStage()) && "failed".equals(s.getStatus()));
        assertThat(stages).anyMatch(s -> "ai_process".equals(s.getStage()) && "skipped".equals(s.getStatus()));

        // R03 + R08: Source succeeds with manual AI process skipped -> task completes to pending_manual, AST & source_llm persisted independently.
        Fixture f2 = createFixture("R03", "public class Main { int x = 1; }", standardRubricWithAiProcess(), true);
        TAiTask taskR03 = insertTask(f2, 1, "full");
        Map<String, Object> r03Callback = new LinkedHashMap<>();
        r03Callback.put("execution_id", "exec_r03_1");
        r03Callback.put("model_name", "DeepSeek-R1");
        r03Callback.put("model_source", "deepseek");
        r03Callback.put("total_score", null);
        r03Callback.put("scoring_scope", f2.scope);
        r03Callback.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "skipped"));
        r03Callback.put("stages", Map.of(
                "source_llm", Map.of("status", "success", "model_name", "DeepSeek-R1"),
                "ai_process", Map.of("status", "skipped", "model_name", "ai-process-manual-only")
        ));
        r03Callback.put("source_llm_result", sourceOkPayload(f2.scope, "DeepSeek-R1", "deepseek", 74.0));

        aiScoringService.handleCallback(taskR03.getId(), "success", r03Callback, null);

        assertThat(taskMapper.selectById(taskR03.getId()).getStatus()).isEqualTo("success");
        TAiReport r03Report = reportMapper.selectById(submissionMapper.selectById(f2.submission.getId()).getCurrentReportId());
        assertThat(r03Report.getLlmStatus()).isEqualTo("success");
        assertThat(r03Report.getLlmScore()).isEqualByComparingTo("74.00");
        assertThat(r03Report.getAiProcessStatus()).isEqualTo("skipped");
        assertThat(r03Report.getTotalScore()).isNull();
        assertThat(r03Report.getReportStatus()).isEqualTo("pending_manual");
        assertThat(submissionMapper.selectById(f2.submission.getId()).getStatus()).isEqualTo("pending_manual");

        // R08: Retry failed stages ONLY on taskR02 (where AST succeeded and source_llm failed) -> AST is reused (not in targetStages)!
        TAiTask retried = aiScoringService.retryTask(taskR02.getId(), "failed_stages");
        assertThat(retried.getId()).isEqualTo(taskR02.getId());
        assertThat(retried.getRetryMode()).isEqualTo("failed_stages");
        TAiTask processed = aiScoringService.processTask(retried.getId());
        assertThat(processed.getTargetStages()).doesNotContain("ast_evidence");
        assertThat(processed.getTargetStages()).doesNotContain("ai_process");
        assertThat(processed.getTargetStages()).contains("source_llm");
    }

    @Test
    void r10AndR11_rubricChangeOrSourceChangeInvalidatesCachedStageReuse() throws Exception {
        // M02-R1: AI过程改由人工跳过，此处以 AST 成功 + source_llm 失败构造失败任务，验证 Rubric 或源码变化时失效缓存并重新执行 AST 与 source_llm。
        Fixture f = createFixture("R10-R11", "public class Main { int a = 1; }", standardRubricWithAiProcess(), true);
        TAiTask task = insertTask(f, 1, "full");
        Map<String, Object> cb = new LinkedHashMap<>();
        cb.put("execution_id", "exec_r10_1");
        cb.put("scoring_scope", f.scope);
        cb.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "failed", "ai_process", "skipped"));
        cb.put("stages", Map.of("source_llm", Map.of("status", "failed", "error_message", "timeout")));
        cb.put("source_llm_result", Map.of("model_name", "fallback-local", "model_source", "fallback", "review_required", true, "scoring_scope", f.scope));
        aiScoringService.handleCallback(task.getId(), "success", cb, null);
        assertThat(taskMapper.selectById(task.getId()).getStatus()).isEqualTo("failed");

        // R10: Mutate active Rubric -> retry failed_stages MUST NOT reuse old AST or source_llm!
        f.rubric.setRubricJson("""
                {
                  "dimensions": [
                    {"dimension_id":"d_src","name":"基础语法","max_score":80,"criteria":"更新后的严格评分要求","scoring_method":"ai_semantic"},
                    {"dimension_id":"d_ai","name":"AI过程性应用","max_score":20,"criteria":"有效使用 AI","scoring_method":"manual"}
                  ]
                }
                """);
        rubricMapper.updateById(f.rubric);
        aiScoringService.retryTask(task.getId(), "failed_stages");
        TAiTask afterRubricChange = aiScoringService.processTask(task.getId());
        assertThat(afterRubricChange.getTargetStages()).contains("source_llm");
        assertThat(afterRubricChange.getRubricHash()).isNotEqualTo(f.scope.get("scope_id"));

        // R11: Mutate student source code -> retry failed_stages MUST NOT reuse old cached stage!
        Fixture f2 = createFixture("R11", "public class Main { int b = 1; }", standardRubricWithAiProcess(), true);
        TAiTask task2 = insertTask(f2, 1, "full");
        Map<String, Object> cb2 = new LinkedHashMap<>(cb);
        cb2.put("execution_id", "exec_r11_1");
        cb2.put("scoring_scope", f2.scope);
        cb2.put("source_llm_result", Map.of("model_name", "fallback-local", "model_source", "fallback", "review_required", true, "scoring_scope", f2.scope));
        aiScoringService.handleCallback(task2.getId(), "success", cb2, null);
        assertThat(taskMapper.selectById(task2.getId()).getStatus()).isEqualTo("failed");

        String oldSourceHash = taskMapper.selectById(task2.getId()).getSourceHash();
        f2.structure.setStructureJson(f2.structure.getStructureJson().replace("int b = 1;", "int b = 999;"));
        structureMapper.updateById(f2.structure);
        aiScoringService.retryTask(task2.getId(), "failed_stages");
        TAiTask afterSourceChange = aiScoringService.processTask(task2.getId());
        assertThat(afterSourceChange.getTargetStages()).contains("source_llm");
        assertThat(afterSourceChange.getSourceHash()).isNotEqualTo(oldSourceHash);
    }

    @Test
    void r09_r12_r13_r14_r15_r16_r24_r26_historyRetentionComparePublishedProtectionAndLateCallbacks() throws Exception {
        Fixture f = createFixture("History-And-Publish", "public class Main { int v = 1; }", standardRubricWithAiProcess(), true);

        // Round 1: DeepSeek-R1 scores 75 + 15 = 90
        TAiTask round1Task = insertTask(f, 1, "full");
        Map<String, Object> cb1 = new LinkedHashMap<>();
        cb1.put("execution_id", "exec_round1");
        cb1.put("scoring_scope", f.scope);
        cb1.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "success"));
        cb1.put("source_llm_result", sourceOkPayload(f.scope, "DeepSeek-R1", "deepseek", 75.0));
        cb1.put("ai_process_result", aiOkPayload("DeepSeek-R1", 15.0));
        cb1.put("call_usages", List.of(
                Map.of("execution_id", "exec_round1", "attempt_index", 1, "stage", "source", "provider", "deepseek", "model_name", "DeepSeek-R1", "status", "success", "prompt_tokens", 900, "completion_tokens", 300, "total_tokens", 1200, "usage_source", "actual")
        ));
        aiScoringService.handleCallback(round1Task.getId(), "success", cb1, null);
        // R15: Duplicate callback replay is strictly idempotent on reports, stages, and token ledger
        aiScoringService.handleCallback(round1Task.getId(), "success", cb1, null);
        assertThat(callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, round1Task.getId()))).isEqualTo(1);
        Long round1ReportId = submissionMapper.selectById(f.submission.getId()).getCurrentReportId();

        // R09 + R12 + R13: Forced full rescore creates Round 2 with a different model (local/Qwen2.5) and RETAINS Round 1!
        TAiTask round2Task = aiScoringService.retryTask(round1Task.getId(), "full");
        assertThat(round2Task.getId()).isNotEqualTo(round1Task.getId());
        assertThat(round2Task.getRoundNo()).isEqualTo(2);

        Map<String, Object> cb2 = new LinkedHashMap<>();
        cb2.put("execution_id", "exec_round2");
        cb2.put("scoring_scope", f.scope);
        cb2.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "success"));
        cb2.put("source_llm_result", sourceOkPayload(f.scope, "Qwen2.5-Coder-7B-Instruct", "local", 70.0));
        cb2.put("ai_process_result", aiOkPayload("Qwen2.5-Coder-7B-Instruct", 12.0));
        cb2.put("call_usages", List.of(
                Map.of("execution_id", "exec_round2", "attempt_index", 1, "stage", "source", "provider", "local", "model_name", "Qwen2.5-Coder-7B-Instruct", "status", "success", "prompt_tokens", 800, "completion_tokens", 200, "total_tokens", 1000, "usage_source", "actual")
        ));
        aiScoringService.handleCallback(round2Task.getId(), "success", cb2, null);

        Long round2ReportId = submissionMapper.selectById(f.submission.getId()).getCurrentReportId();
        assertThat(round2ReportId).isNotEqualTo(round1ReportId);

        asTeacher();
        List<TAiReport> history = reportApiController.teacherReportHistory(f.submission.getId(), null, null).getData();
        assertThat(history).hasSize(2);
        assertThat(history.get(0).getRoundNo()).isEqualTo(2);
        assertThat(history.get(0).getModelName()).isEqualTo("local/Qwen2.5-Coder-7B-Instruct");
        assertThat(history.get(0).getCurrent()).isTrue();
        assertThat(history.get(1).getRoundNo()).isEqualTo(1);
        assertThat(history.get(1).getModelName()).isEqualTo("DeepSeek-R1");
        assertThat(history.get(1).getCurrent()).isFalse();

        // R16: Late callback from Round 1 MUST be ignored and NEVER overwrite Round 2!
        Map<String, Object> staleCb1 = new LinkedHashMap<>(cb1);
        staleCb1.put("execution_id", "exec_round1_late");
        staleCb1.put("source_llm_result", sourceOkPayload(f.scope, "DeepSeek-R1", "deepseek", 50.0));
        aiScoringService.handleCallback(round1Task.getId(), "success", staleCb1, null);
        assertThat(submissionMapper.selectById(f.submission.getId()).getCurrentReportId()).isEqualTo(round2ReportId);
        // M02-R1: AI过程性应用待教师人工评分，Round 2 自动得分保留 70.00、总分待人工补齐。
        assertThat(reportMapper.selectById(round2ReportId).getLlmScore()).isEqualByComparingTo("70.00");
        assertThat(reportMapper.selectById(round2ReportId).getTotalScore()).isNull();

        // R14: Teacher completes manual AI过程性应用 (12/20) + auto (70/80) = 82.00 and publishes, then rescored in Round 3 -> published grade MUST NOT change!
        String reviewScoresJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "基础语法", "score", 70, "max_score", 80, "scoring_method", "ai_semantic", "comment", "ok"),
                Map.of("name", "AI过程性应用", "score", 12, "max_score", 20, "scoring_method", "manual", "manual_review_required", true, "manual_review_status", "completed", "comment", "教师人工评定12分")
        ));
        reviewApiController.save(f.submission.getId(), new TeacherReviewApiController.ReviewRequest(
                new BigDecimal("82.00"), "确认发布82分", reviewScoresJson, null));
        publishApiController.push(new GradePublishApiController.PushRequest(List.of(f.submission.getId())));

        TAiTask round3Task = aiScoringService.createBatchTasks(f.assignment.getId(), List.of(f.submission.getId()), false, "full").get(0);
        assertThat(round3Task.getRoundNo()).isEqualTo(3);
        Map<String, Object> cb3 = new LinkedHashMap<>();
        cb3.put("execution_id", "exec_round3");
        cb3.put("scoring_scope", f.scope);
        cb3.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "success"));
        cb3.put("source_llm_result", sourceOkPayload(f.scope, "DeepSeek-R1", "deepseek", 60.0));
        cb3.put("ai_process_result", aiOkPayload("DeepSeek-R1", 5.0));
        aiScoringService.handleCallback(round3Task.getId(), "success", cb3, null);

        // Published submission & student grade remain 100% untouched at 82.00 and Round 2 report!
        TSubmission subAfterR3 = submissionMapper.selectById(f.submission.getId());
        assertThat(subAfterR3.getStatus()).isEqualTo("published");
        assertThat(subAfterR3.getCurrentScore()).isEqualByComparingTo("82.00");
        assertThat(subAfterR3.getCurrentReportId()).isEqualTo(round2ReportId);

        asStudent();
        Map<String, Object> myGrade = publishApiController.myGrade(f.assignment.getId()).getData();
        assertThat(((TGradePublish) myGrade.get("publish")).getFinalScore()).isEqualByComparingTo("82.00");
        assertThat(((TAiReport) myGrade.get("aiReport")).getId()).isEqualTo(round2ReportId);
        assertThat(reportApiController.myReport(f.submission.getId()).getData().getId()).isEqualTo(round2ReportId);

        // History retains ALL 3 rounds!
        asTeacher();
        assertThat(reportApiController.teacherReportHistory(f.submission.getId(), null, null).getData()).hasSize(3);

        // R24: Token stats mixes legacy report + retained multi-round reports without double-counting ledger tasks
        TAiReport legacyReport = new TAiReport();
        legacyReport.setSubmissionId(f.submission.getId());
        legacyReport.setTaskId(null);
        legacyReport.setModelName("DeepSeek/DeepSeek-R1");
        legacyReport.setTokenUsage(555);
        legacyReport.setCreatedAt(LocalDateTime.now().minusDays(5));
        reportMapper.insert(legacyReport);
        Map<String, Object> stats = reportApiController.tokenStats().getData();
        assertThat(((Number) stats.get("totalTokens")).longValue()).isGreaterThanOrEqualTo(1200 + 1000 + 555);

        // R26: Cancelled task receiving late callback MUST NOT write a formal score!
        Fixture fCancel = createFixture("R26-Cancel", "public class Main {}", standardRubricWithAiProcess(), false);
        TAiTask cancelTask = aiScoringService.createBatchTasks(fCancel.assignment.getId(), List.of(fCancel.submission.getId()), false, "full").get(0);
        aiScoringService.cancelCurrentBatch(fCancel.assignment.getId());
        Map<String, Object> lateCancelCb = new LinkedHashMap<>();
        lateCancelCb.put("execution_id", "exec_cancel_late");
        lateCancelCb.put("scoring_scope", fCancel.scope);
        lateCancelCb.put("source_llm_result", sourceOkPayload(fCancel.scope, "DeepSeek-R1", "deepseek", 78.0));
        lateCancelCb.put("ai_process_result", aiOkPayload("DeepSeek-R1", 10.0));
        aiScoringService.handleCallback(cancelTask.getId(), "success", lateCancelCb, null);
        assertThat(submissionMapper.selectById(fCancel.submission.getId()).getCurrentScore()).isNull();
        assertThat(reportMapper.selectCount(new LambdaQueryWrapper<TAiReport>().eq(TAiReport::getSubmissionId, fCancel.submission.getId()))).isZero();
    }

    @Test
    void r17_r22_r25_concurrentRetryGuardReviewRequiredBatchBlockAndIdempotentMigration() throws Exception {
        // R17: Concurrent teacher batch-score / retry clicks create AT MOST ONE active task
        Fixture f = createFixture("R17-Concurrent", "public class Main {}", standardRubricWithAiProcess(), false);
        CountDownLatch ready = new CountDownLatch(4);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger(0);
        AtomicInteger rejected = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    aiScoringService.createBatchTasks(f.assignment.getId(), List.of(f.submission.getId()), false, "full");
                    succeeded.incrementAndGet();
                } catch (BusinessException ex) {
                    rejected.incrementAndGet();
                } catch (Exception ignored) {
                }
            }));
        }
        ready.await();
        go.countDown();
        for (Future<?> fut : futures) fut.get();
        pool.shutdownNow();
        assertThat(succeeded.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(3);
        assertThat(taskMapper.selectCount(new LambdaQueryWrapper<TAiTask>()
                .eq(TAiTask::getSubmissionId, f.submission.getId())
                .in(TAiTask::getStatus, "pending", "running"))).isEqualTo(1);

        // R22: evidence_review_required report is skipped by batch auto-review
        Fixture fRev = createFixture("R22-ReviewRequired", "public class Main {", standardRubricWithAiProcess(), false);
        TAiReport evReviewReport = new TAiReport();
        evReviewReport.setSubmissionId(fRev.submission.getId());
        evReviewReport.setModelName("DeepSeek-R1");
        evReviewReport.setTotalScore(new BigDecimal("80.00"));
        evReviewReport.setLlmStatus("success");
        evReviewReport.setKeywordStatus("review_required");
        evReviewReport.setAiProcessStatus("success");
        evReviewReport.setReportStatus("review_required");
        evReviewReport.setScoreJson("[{\"name\":\"基础语法\",\"score\":80,\"max_score\":80}]");
        evReviewReport.setScoreDetailJson(evReviewReport.getScoreJson());
        evReviewReport.setCreatedAt(LocalDateTime.now());
        reportMapper.insert(evReviewReport);
        fRev.submission.setStatus("scored");
        fRev.submission.setCurrentReportId(evReviewReport.getId());
        fRev.submission.setCurrentScore(new BigDecimal("80.00"));
        submissionMapper.updateById(fRev.submission);

        asTeacher();
        var batchRes = reviewApiController.batch(new TeacherReviewApiController.BatchReviewRequest(
                fRev.assignment.getId(), List.of(fRev.submission.getId()), "批量采用")).getData();
        assertThat(batchRes.reviewed()).isEmpty();
        assertThat(batchRes.skipped()).hasSize(1);
        assertThat(batchRes.skipped().get(0).reason()).contains("待复核");

        // R25: Repeated migration execution is idempotent and preserves existing reports & reviews
        long reportsBefore = reportMapper.selectCount(null);
        migrationConfig.migrate();
        migrationConfig.migrate();
        assertThat(reportMapper.selectCount(null)).isEqualTo(reportsBefore);
    }

    private record Fixture(TAssignment assignment, TRubric rubric, TSubmission submission,
                           TProjectStructure structure, Map<String, Object> scope) {}
}
