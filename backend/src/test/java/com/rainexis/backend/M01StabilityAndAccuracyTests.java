package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.config.DatabaseMigrationConfig;
import com.rainexis.backend.controller.api.AiReportApiController;
import com.rainexis.backend.controller.api.GradePublishApiController;
import com.rainexis.backend.controller.api.TeacherReviewApiController;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiLog;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSemester;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiLogMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSemesterMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.RuntimeConfigService;
import com.rainexis.backend.service.business.ScoringScopeService;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_code_grading_m01;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.data.redis.password=",
        "app.storage.root=${java.io.tmpdir}/ai-code-grading-m01-uploads",
        "app.upload-dir=${java.io.tmpdir}/ai-code-grading-m01-uploads",
        "app.ai.enable-remote=false",
        "app.ai.dispatcher-enabled=false",
        "APP_ENV_FILE=${java.io.tmpdir}/ai-code-grading-m01-empty.env"
})
class M01StabilityAndAccuracyTests {

    @Autowired private AiScoringService aiScoringService;
    @Autowired private TAssignmentMapper assignmentMapper;
    @Autowired private TRubricMapper rubricMapper;
    @Autowired private TProjectStructureMapper structureMapper;
    @Autowired private TSubmissionMapper submissionMapper;
    @Autowired private TAiTaskMapper taskMapper;
    @Autowired private TAiReportMapper reportMapper;
    @Autowired private TAiLogMapper logMapper;
    @Autowired private TAiCallUsageMapper callUsageMapper;
    @Autowired private TSemesterMapper semesterMapper;
    @Autowired private TUserMapper userMapper;
    @Autowired private TeacherReviewApiController teacherReviewApiController;
    @Autowired private GradePublishApiController gradePublishApiController;
    @Autowired private AiReportApiController aiReportApiController;
    @Autowired private ObjectMapper objectMapper;

    @TempDir Path tempDir;

    private record Fixture(Long assignmentId, Long submissionId, Long taskId, String scopeId) {}

    private Fixture createScoringFixture(List<Map<String, Object>> dimensions) throws Exception {
        TAssignment assignment = new TAssignment();
        assignment.setTitle("M01 Test Assignment");
        assignment.setLanguage("java");
        assignment.setTeacherId(1L);
        assignment.setStatus("published");
        assignmentMapper.insert(assignment);

        Map<String, Object> rubricMap = new LinkedHashMap<>();
        rubricMap.put("dimensions", dimensions);
        rubricMap.put("assignment_context", Map.of("language", "java", "title", "M01 Test Assignment"));
        String rubricJson = objectMapper.writeValueAsString(rubricMap);

        TRubric rubric = new TRubric();
        rubric.setAssignmentId(assignment.getId());
        rubric.setRubricType("template_normalized");
        rubric.setRubricJson(rubricJson);
        rubric.setParsedJson(rubricJson);
        rubric.setRubricVersion(1);
        rubric.setIsActive((byte) 1);
        rubricMapper.insert(rubric);

        Map<String, Object> rawStructure = new LinkedHashMap<>();
        rawStructure.put("declared_language", "java");
        rawStructure.put("file_tree", List.of(
                Map.of("path", "src/Main.java", "language", "java", "content", "public class Main { public static void main(String[] args) { int x = 1; } }")
        ));
        Map<String, Object> prepared = ScoringScopeService.prepare(rawStructure, rubricMap, "java", Map.of(), "");
        String scopeId = String.valueOf(ScoringScopeService.map(prepared.get("scoring_scope")).get("scope_id"));

        TProjectStructure structure = new TProjectStructure();
        structure.setSubmissionId(0L);
        structure.setStructureJson(objectMapper.writeValueAsString(prepared));
        structure.setFileCount(1);
        structure.setLanguage("java");
        structureMapper.insert(structure);

        TSubmission submission = new TSubmission();
        submission.setAssignmentId(assignment.getId());
        submission.setStudentId(101L);
        submission.setFileName("m01_test.zip");
        submission.setFileUrl("/uploads/submission_zip/m01_test.zip");
        submission.setProjectStructureId(structure.getId());
        submission.setStatus("scoring");
        submission.setCurrent(true);
        submissionMapper.insert(submission);

        TAiTask task = new TAiTask();
        task.setAssignmentId(assignment.getId());
        task.setSubmissionId(submission.getId());
        task.setModelName("DeepSeek/DeepSeek-R1");
        task.setStatus("running");
        task.setRetryCount(0);
        task.setStartTime(LocalDateTime.now());
        taskMapper.insert(task);

        return new Fixture(assignment.getId(), submission.getId(), task.getId(), scopeId);
    }

    @Test
    void m01_01_incompleteCallbackDimensionsRejectedAndNeverMarkedScored() throws Exception {
        List<Map<String, Object>> dims = List.of(
                Map.of("dimension_id", "d1", "name", "基础语法", "max_score", 40, "scoring_method", "ai_semantic"),
                Map.of("dimension_id", "d2", "name", "流程控制", "max_score", 40, "scoring_method", "ai_semantic"),
                Map.of("dimension_id", "d3", "name", "系统交互性", "max_score", 20, "scoring_method", "manual")
        );
        Fixture fx = createScoringFixture(dims);

        // Model returns only 1/2 source dimensions (missing 流程控制)
        Map<String, Object> incompleteCallback = new LinkedHashMap<>();
        incompleteCallback.put("total_score", 35);
        incompleteCallback.put("dimension_scores", List.of(
                Map.of("dimension_id", "d1", "name", "基础语法", "score", 35, "max_score", 40, "comment", "ok")
        ));
        incompleteCallback.put("issues", List.of(Map.of("severity", "suggestion", "file", "src/Main.java", "line", 1, "description", "ok")));
        incompleteCallback.put("report_markdown", "partial");
        incompleteCallback.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fx.scopeId()));

        assertThatThrownBy(() -> aiScoringService.handleCallback(fx.taskId(), "success", incompleteCallback, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("AI 返回维度未覆盖评分标准");

        assertThat(taskMapper.selectById(fx.taskId()).getStatus()).isEqualTo("failed");
        assertThat(submissionMapper.selectById(fx.submissionId()).getStatus()).isNotEqualTo("scored");
        assertThat(submissionMapper.selectById(fx.submissionId()).getCurrentScore()).isNull();
    }

    @Test
    void m01_01_legitimateZeroScoreAndOutOfOrderAcceptedWhileInvalidScoresRejected() throws Exception {
        List<Map<String, Object>> dims = List.of(
                Map.of("dimension_id", "d1", "name", "基础语法", "max_score", 40, "scoring_method", "ai_semantic"),
                Map.of("dimension_id", "d2", "name", "流程控制", "max_score", 40, "scoring_method", "ai_semantic"),
                Map.of("dimension_id", "d3", "name", "系统交互性", "max_score", 20, "scoring_method", "manual")
        );
        Fixture fx = createScoringFixture(dims);

        // Out-of-order + legitimate 0 score + manual dimension NOT required from source LLM
        Map<String, Object> validCallback = new LinkedHashMap<>();
        validCallback.put("model_name", "Pro/deepseek-ai/DeepSeek-R1-Distill-Long-Name-Check");
        validCallback.put("model_source", "deepseek");
        validCallback.put("total_score", 99); // deliberately wrong; server recalculates to 30.00
        validCallback.put("dimension_scores", List.of(
                Map.of("dimension_id", "d2", "name", "流程控制", "score", 0, "max_score", 40, "comment", "无循环语句，合法0分"),
                Map.of("dimension_id", "d1", "name", "基础语法", "score", 30, "max_score", 40, "comment", "src/Main.java 第1行变量声明正确")
        ));
        validCallback.put("issues", List.of(Map.of("severity", "suggestion", "file", "src/Main.java", "line", 1, "description", "建议补充流程控制")));
        validCallback.put("report_markdown", "合法评分");
        validCallback.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fx.scopeId()));

        aiScoringService.handleCallback(fx.taskId(), "success", validCallback, null);

        TAiTask doneTask = taskMapper.selectById(fx.taskId());
        assertThat(doneTask.getStatus()).isEqualTo("success");
        assertThat(doneTask.getModelName()).isEqualTo("Pro/deepseek-ai/DeepSeek-R1-Distill-Long-Name-Check");
        TSubmission sub = submissionMapper.selectById(fx.submissionId());
        // M02-R1: 存在未完成的人工维度（系统交互性20分）时，自动评分任务正常 success，提交状态进入 pending_manual 且最终成绩为空；自动部分得分严格重算为 30.00（合法0分+30分）。
        assertThat(sub.getStatus()).isEqualTo("pending_manual");
        assertThat(sub.getCurrentScore()).isNull();
        TAiReport validReport = reportMapper.selectById(sub.getCurrentReportId());
        assertThat(validReport.getLlmScore()).isEqualByComparingTo("30.00");
        assertThat(validReport.getTotalScore()).isNull();

        // Negative or null score rejected
        Fixture fxBad = createScoringFixture(dims);
        Map<String, Object> badScoreCallback = new LinkedHashMap<>();
        Map<String, Object> badDim = new LinkedHashMap<>();
        badDim.put("name", "基础语法");
        badDim.put("score", -5);
        badDim.put("max_score", 40);
        badScoreCallback.put("dimension_scores", List.of(badDim, Map.of("name", "流程控制", "score", 20, "max_score", 40)));
        badScoreCallback.put("issues", List.of());
        badScoreCallback.put("report_markdown", "bad");
        badScoreCallback.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fxBad.scopeId()));

        assertThatThrownBy(() -> aiScoringService.handleCallback(fxBad.taskId(), "success", badScoreCallback, null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("INVALID_SCORE");
    }

    @Test
    void m01_06_and_m01_07_fallbackWithReviewRequiredPreservesReasonAndTokensWithoutDoubleCountingOnDuplicateCallback() throws Exception {
        List<Map<String, Object>> dims = List.of(
                Map.of("dimension_id", "d1", "name", "基础语法", "max_score", 100, "scoring_method", "ai_semantic")
        );
        Fixture fx = createScoringFixture(dims);

        Map<String, Object> fallbackCallback = new LinkedHashMap<>();
        fallbackCallback.put("model_name", "fallback-local");
        fallbackCallback.put("model_source", "fallback");
        fallbackCallback.put("review_required", true);
        fallbackCallback.put("review_reason", "模型不可用，已保留相同评分范围与 AST 证据");
        fallbackCallback.put("fallback_reason", "DeepSeek failed: [OUTPUT_LIMIT_EXCEEDED] finish_reason=length Bearer sk-secret12345678");
        fallbackCallback.put("error_code", "OUTPUT_LIMIT_EXCEEDED");
        fallbackCallback.put("failure_stage", "source");
        fallbackCallback.put("total_score", null);
        fallbackCallback.put("dimension_scores", List.of());
        fallbackCallback.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fx.scopeId()));
        fallbackCallback.put("token_usage", 21192);
        fallbackCallback.put("usage_summary", Map.of(
                "prompt_tokens", 10000,
                "completion_tokens", 11192,
                "total_tokens", 21192,
                "usage_source", "actual"
        ));
        fallbackCallback.put("call_usages", List.of(
                Map.ofEntries(
                        Map.entry("attempt_index", 1), Map.entry("stage", "source"), Map.entry("provider", "deepseek"),
                        Map.entry("model_name", "Pro/deepseek-ai/DeepSeek-R1"), Map.entry("status", "failed"),
                        Map.entry("error_code", "OUTPUT_LIMIT_EXCEEDED"), Map.entry("http_status", 200),
                        Map.entry("prompt_tokens", 5000), Map.entry("completion_tokens", 8192),
                        Map.entry("total_tokens", 13192), Map.entry("reasoning_tokens", 8192), Map.entry("usage_source", "actual")),
                Map.ofEntries(
                        Map.entry("attempt_index", 2), Map.entry("stage", "source"), Map.entry("provider", "deepseek"),
                        Map.entry("model_name", "Pro/deepseek-ai/DeepSeek-R1"), Map.entry("status", "failed"),
                        Map.entry("error_code", "OUTPUT_LIMIT_EXCEEDED"), Map.entry("http_status", 200),
                        Map.entry("prompt_tokens", 5000), Map.entry("completion_tokens", 3000),
                        Map.entry("total_tokens", 8000), Map.entry("reasoning_tokens", 3000), Map.entry("usage_source", "actual"))
        ));

        // Deliver the exact same callback TWICE to verify idempotency (no token double-counting!)
        aiScoringService.handleCallback(fx.taskId(), "success", fallbackCallback, null);
        aiScoringService.handleCallback(fx.taskId(), "success", fallbackCallback, null);

        TAiTask task = taskMapper.selectById(fx.taskId());
        assertThat(task.getStatus()).isEqualTo("failed");
        assertThat(task.getErrorMessage()).contains("OUTPUT_LIMIT_EXCEEDED");
        assertThat(task.getErrorMessage()).doesNotContain("sk-secret12345678");
        assertThat(task.getPromptTokens()).isEqualTo(10000);
        assertThat(task.getCompletionTokens()).isEqualTo(11192);
        assertThat(task.getTotalTokens()).isEqualTo(21192);

        List<TAiCallUsage> ledgerRows = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>()
                .eq(TAiCallUsage::getTaskId, fx.taskId()));
        assertThat(ledgerRows).hasSize(2);
        assertThat(ledgerRows.stream().mapToInt(TAiCallUsage::getTotalTokens).sum()).isEqualTo(21192);

        TAiReport report = reportMapper.selectOne(new LambdaQueryWrapper<TAiReport>()
                .eq(TAiReport::getSubmissionId, fx.submissionId())
                .orderByDesc(TAiReport::getId)
                .last("limit 1"));
        assertThat(report.getLlmStatus()).isEqualTo("failed");
        assertThat(report.getTotalScore()).isNull();
        assertThat(report.getTokenUsage()).isEqualTo(21192);

        List<TAiLog> logs = logMapper.selectList(new LambdaQueryWrapper<TAiLog>().eq(TAiLog::getTaskId, fx.taskId()));
        assertThat(logs).anyMatch(l -> l.getMessage() != null && l.getMessage().contains("OUTPUT_LIMIT_EXCEEDED"));
        assertThat(logs).noneMatch(l -> l.getMessage() != null && l.getMessage().contains("sk-secret12345678"));
    }

    @Test
    void m01_03_scoringScopePreservesCrossFileDependencyEdgesAndExcludesVendor() {
        Map<String, Object> structure = new LinkedHashMap<>();
        structure.put("declared_language", "java");
        structure.put("file_tree", List.of(
                Map.of("path", "src/Main.java", "language", "java", "content", "class Main { Service s = new Service(); }"),
                Map.of("path", "src/Service.java", "language", "java", "content", "class Service {}"),
                Map.of("path", "web/app.js", "language", "javascript", "content", "const a = 1;"),
                Map.of("path", "vendor/Lib.java", "language", "java", "content", "class Lib {}")
        ));
        structure.put("dependency_graph", Map.of(
                "nodes", List.of(
                        Map.of("id", "src/Main.java", "language", "java"),
                        Map.of("id", "src/Service.java", "language", "java"),
                        Map.of("id", "web/app.js", "language", "javascript"),
                        Map.of("id", "vendor/Lib.java", "language", "java")
                ),
                "edges", List.of(
                        Map.of("from", "src/Main.java", "to", "src/Service.java", "type", "object_creation"),
                        Map.of("from", "src/Main.java", "to", "web/app.js", "type", "reference"),
                        Map.of("from", "src/Main.java", "to", "vendor/Lib.java", "type", "import")
                )
        ));
        Map<String, Object> rubric = Map.of("dimensions", List.of(Map.of("name", "Java设计", "max_score", 100)));
        Map<String, Object> prepared = ScoringScopeService.prepare(structure, rubric, "java", Map.of(), "");
        Map<String, Object> narrowed = ScoringScopeService.forDimensions(prepared, ScoringScopeService.maps(rubric.get("dimensions")));
        Map<String, Object> graph = ScoringScopeService.map(narrowed.get("dependency_graph"));

        assertThat(ScoringScopeService.maps(graph.get("nodes"))).hasSize(2);
        List<Map<String, Object>> edges = ScoringScopeService.maps(graph.get("edges"));
        assertThat(edges).hasSize(1);
        assertThat(edges.get(0).get("from")).isEqualTo("src/Main.java");
        assertThat(edges.get(0).get("to")).isEqualTo("src/Service.java");
        assertThat(edges.get(0).get("target_role")).isEqualTo("scoring");
        List<Map<String, Object>> aux = ScoringScopeService.maps(graph.get("auxiliary_references"));
        assertThat(aux).hasSize(1);
        assertThat(aux.get(0).get("to")).isEqualTo("web/app.js");
        assertThat(aux.get(0).get("target_role")).isEqualTo("context");
    }

    @Test
    void m01_04_and_m01_07_runtimeConfigEmptyOverrideAndMigrationPreservesFallbackTokens() {
        Path envFile = tempDir.resolve(".env");
        RuntimeConfigService config = new RuntimeConfigService(envFile.toString());
        config.load();
        config.update(Map.of(
                "LOCAL_AI_BASE_URL", "",
                "AI_OUTPUT_TOKEN_PARAM", "max_tokens",
                "AI_MAX_COMPLETION_TOKENS_LIMIT", "16384",
                "LOCAL_AI_OUTPUT_TOKEN_PARAM", "omit"
        ));
        assertThat(config.getAllowEmpty("LOCAL_AI_BASE_URL", "http://old-env.invalid/v1")).isEqualTo("");
        assertThat(config.get("AI_OUTPUT_TOKEN_PARAM", "max_completion_tokens")).isEqualTo("max_tokens");
        assertThat(config.getAllowEmpty("LOCAL_AI_OUTPUT_TOKEN_PARAM", "max_tokens")).isEqualTo("omit");
        assertThatThrownBy(() -> config.update(Map.of("AI_OUTPUT_TOKEN_PARAM", "invalid_mode")))
                .isInstanceOf(BusinessException.class);

        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:m01_mig_check;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.update("INSERT INTO t_ai_report (id, submission_id, model_name, token_usage) VALUES (99, 1, 'fallback-local', 15000)");
        new DatabaseMigrationConfig(jdbc).migrate();
        // M01-07: Startup migration MUST NOT zero out real tokens consumed prior to fallback!
        assertThat(jdbc.queryForObject("SELECT token_usage FROM t_ai_report WHERE id = 99", Integer.class))
                .isEqualTo(15000);
        // M01-07: Long model name (>50 chars) fits after widening to VARCHAR(128)
        String longModel = "provider/org/very-long-upstream-deepseek-r1-model-identifier-exceeding-50-chars";
        jdbc.update("INSERT INTO t_ai_report (id, submission_id, model_name, token_usage) VALUES (100, 1, ?, 100)", longModel);
        assertThat(jdbc.queryForObject("SELECT model_name FROM t_ai_report WHERE id = 100", String.class))
                .isEqualTo(longModel);
        // M01-R1: Initial budget > max budget limit must be rejected
        assertThatThrownBy(() -> config.update(Map.of(
                "AI_MAX_COMPLETION_TOKENS", "20000",
                "AI_MAX_COMPLETION_TOKENS_LIMIT", "16384"
        ))).isInstanceOf(BusinessException.class).hasMessageContaining("不能大于");
    }

    @Test
    void m01r1_duplicateRedisDeliveryExecutionIdsAndConcurrentCallbacksAndMixedLedgerStats() throws Exception {
        List<Map<String, Object>> dims = List.of(
                Map.of("dimension_id", "d1", "name", "基础语法", "max_score", 80, "scoring_method", "ai_semantic"),
                Map.of("dimension_id", "d2", "name", "AI过程性应用", "max_score", 20, "scoring_method", "ai_only")
        );
        Fixture fx = createScoringFixture(dims);

        // 1) Same execution_id delivered concurrently by 2 threads -> MUST dedupe cleanly without rollback!
        Map<String, Object> cbExec1 = new LinkedHashMap<>();
        cbExec1.put("execution_id", "exec-aaa111");
        cbExec1.put("model_name", "deepseek-flash");
        cbExec1.put("model_source", "deepseek");
        cbExec1.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fx.scopeId()));
        cbExec1.put("source_llm_result", Map.of(
                "model_name", "deepseek-flash", "model_source", "deepseek", "total_score", 70,
                "scoring_scope", Map.of("version", "scope-v1", "scope_id", fx.scopeId()),
                "dimension_scores", List.of(Map.of("dimension_id", "d1", "name", "基础语法", "score", 70, "max_score", 80, "comment", "ok")),
                "issues", List.of(Map.of("severity", "suggestion", "file", "src/Main.java", "line", 1, "description", "ok")),
                "report_markdown", "ok"
        ));
        cbExec1.put("ai_process_result", Map.of(
                "model_name", "deepseek-flash", "model_source", "deepseek", "total_score", 18,
                "dimension_scores", List.of(Map.of("dimension_id", "d2", "name", "AI过程性应用", "score", 18, "max_score", 20, "comment", "ok")),
                "issues", List.of(), "report_markdown", "ok", "token_usage", 500
        ));
        cbExec1.put("call_usages", List.of(
                Map.ofEntries(Map.entry("execution_id", "exec-aaa111"), Map.entry("attempt_index", 1), Map.entry("stage", "source"),
                        Map.entry("provider", "deepseek"), Map.entry("model_name", "deepseek-flash"), Map.entry("status", "failed"),
                        Map.entry("error_code", "OUTPUT_LIMIT_EXCEEDED"), Map.entry("http_status", 200),
                        Map.entry("prompt_tokens", 1000), Map.entry("completion_tokens", 8192), Map.entry("total_tokens", 9192), Map.entry("usage_source", "actual")),
                Map.ofEntries(Map.entry("execution_id", "exec-aaa111"), Map.entry("attempt_index", 2), Map.entry("stage", "source"),
                        Map.entry("provider", "deepseek"), Map.entry("model_name", "deepseek-flash"), Map.entry("status", "success"),
                        Map.entry("http_status", 200),
                        Map.entry("prompt_tokens", 1000), Map.entry("completion_tokens", 2000), Map.entry("total_tokens", 3000), Map.entry("usage_source", "actual")),
                Map.ofEntries(Map.entry("execution_id", "exec-aaa111"), Map.entry("attempt_index", 3), Map.entry("stage", "ai_process"),
                        Map.entry("provider", "deepseek"), Map.entry("model_name", "deepseek-flash"), Map.entry("status", "success"),
                        Map.entry("http_status", 200),
                        Map.entry("prompt_tokens", 300), Map.entry("completion_tokens", 200), Map.entry("total_tokens", 500), Map.entry("usage_source", "actual"))
        ));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Future<?> f1 = pool.submit(() -> { ready.countDown(); try { go.await(); aiScoringService.handleCallback(fx.taskId(), "success", cbExec1, null); } catch (Exception e) { throw new RuntimeException(e); } });
        Future<?> f2 = pool.submit(() -> { ready.countDown(); try { go.await(); aiScoringService.handleCallback(fx.taskId(), "success", cbExec1, null); } catch (Exception e) { throw new RuntimeException(e); } });
        ready.await();
        go.countDown();
        f1.get();
        f2.get();
        pool.shutdownNow();

        List<TAiCallUsage> afterConcurrent = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, fx.taskId()));
        assertThat(afterConcurrent).hasSize(3);
        assertThat(afterConcurrent.stream().mapToInt(TAiCallUsage::getTotalTokens).sum()).isEqualTo(12692);

        // 2) Duplicate Redis delivery causes a genuinely distinct second execution (different execution_id) -> BOTH spends recorded!
        Map<String, Object> cbExec2 = new LinkedHashMap<>(cbExec1);
        cbExec2.put("execution_id", "exec-bbb222");
        cbExec2.put("call_usages", List.of(
                Map.ofEntries(Map.entry("execution_id", "exec-bbb222"), Map.entry("attempt_index", 1), Map.entry("stage", "source"),
                        Map.entry("provider", "local"), Map.entry("model_name", "Qwen2.5-Coder-7B-Instruct"), Map.entry("status", "success"),
                        Map.entry("http_status", 200),
                        Map.entry("prompt_tokens", 900), Map.entry("completion_tokens", 600), Map.entry("total_tokens", 1500), Map.entry("usage_source", "actual")),
                Map.ofEntries(Map.entry("execution_id", "exec-bbb222"), Map.entry("attempt_index", 2), Map.entry("stage", "ai_process"),
                        Map.entry("provider", "local"), Map.entry("model_name", "Qwen2.5-Coder-7B-Instruct"), Map.entry("status", "failed"),
                        Map.entry("error_code", "UPSTREAM_ERROR"), Map.entry("http_status", 503),
                        Map.entry("usage_source", "unknown"))
        ));
        aiScoringService.handleCallback(fx.taskId(), "success", cbExec2, null);

        List<TAiCallUsage> afterRedelivery = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, fx.taskId()));
        assertThat(afterRedelivery).hasSize(5);
        assertThat(afterRedelivery.stream().filter(u -> "deepseek".equals(u.getProvider())).mapToInt(TAiCallUsage::getTotalTokens).sum()).isEqualTo(12692);
        assertThat(afterRedelivery.stream().filter(u -> "local".equals(u.getProvider()) && u.getTotalTokens() != null).mapToInt(TAiCallUsage::getTotalTokens).sum()).isEqualTo(1500);
        assertThat(afterRedelivery.stream().filter(u -> "unknown".equals(u.getUsageSource())).count()).isEqualTo(1);

        // 3) Mixed legacy report (no ledger rows) + re-scored ledger task (old report deleted) -> no double count & no loss!
        Fixture fxLegacy = createScoringFixture(dims);
        TAiReport legacyReport = new TAiReport();
        legacyReport.setSubmissionId(fxLegacy.submissionId());
        legacyReport.setTaskId(fxLegacy.taskId());
        legacyReport.setModelName("DeepSeek/DeepSeek-R1");
        legacyReport.setTokenUsage(333);
        legacyReport.setReportMarkdown("legacy");
        reportMapper.insert(legacyReport);
        // Simulate re-scoring deleting fx's old t_ai_report: ledger rows for fx.taskId() MUST still be counted!
        reportMapper.delete(new LambdaQueryWrapper<TAiReport>().eq(TAiReport::getSubmissionId, fx.submissionId()));

        TUser statsAdmin = userMapper.selectOne(new LambdaQueryWrapper<TUser>().eq(TUser::getUsername, "m01r1_stats_admin").last("limit 1"));
        if (statsAdmin == null) {
            statsAdmin = new TUser();
            statsAdmin.setUsername("m01r1_stats_admin");
            statsAdmin.setPassword("unused");
            statsAdmin.setRole("admin");
            statsAdmin.setRealName("StatsAdmin");
            userMapper.insert(statsAdmin);
        }
        AuthContext.set(new AuthUser(statsAdmin.getId(), statsAdmin.getUsername(), "admin", "StatsAdmin", "", 0, "csrf"));
        try {
            Map<String, Object> stats = aiReportApiController.tokenStats().getData();
            long usageCalls = ((Number) stats.get("usageCallCount")).longValue();
            long knownCalls = ((Number) stats.get("knownUsageCalls")).longValue();
            long unknownCalls = ((Number) stats.get("unknownUsageCalls")).longValue();
            assertThat(usageCalls).isGreaterThanOrEqualTo(5L);
            assertThat(knownCalls).isGreaterThanOrEqualTo(4L);
            assertThat(unknownCalls).isGreaterThanOrEqualTo(1L);
            // Total tokens includes BOTH the deleted-report ledger task (12692 + 1500) AND legacy report (333)
            assertThat(((Number) stats.get("totalTokens")).longValue()).isGreaterThanOrEqualTo(14525L);
            // DeepSeek quota includes 12692 (ledger) + 333 (legacy) and EXCLUDES local 1500
            long dsUsed = ((Number) aiReportApiController.tokenQuota().getData().get("usedTokens")).longValue();
            assertThat(dsUsed).isGreaterThanOrEqualTo(13025L);
        } finally {
            AuthContext.clear();
        }
    }

    @Test
    void m01r1_gradePublishAndTeacherReviewSecurityDistinguishesFallbackVsLegitimateZeroAndManual() throws Exception {
        TSemester activeSemester = semesterMapper.selectOne(new LambdaQueryWrapper<TSemester>().eq(TSemester::getStatus, "active").last("limit 1"));
        if (activeSemester == null) {
            activeSemester = new TSemester();
            activeSemester.setName("M01R1 Semester");
            activeSemester.setStatus("active");
            semesterMapper.insert(activeSemester);
        }
        TUser admin = new TUser();
        admin.setUsername("m01r1_admin");
        admin.setPassword("unused");
        admin.setRole("admin");
        admin.setRealName("Admin");
        userMapper.insert(admin);

        List<Map<String, Object>> dims = List.of(
                Map.of("dimension_id", "d1", "name", "基础语法", "max_score", 100, "scoring_method", "ai_semantic")
        );
        Fixture fxFallback = createScoringFixture(dims);
        Fixture fxZero = createScoringFixture(dims);
        // Attach active semester to both assignments
        for (Long aid : List.of(fxFallback.assignmentId(), fxZero.assignmentId())) {
            TAssignment a = assignmentMapper.selectById(aid);
            a.setSemesterId(activeSemester.getId());
            assignmentMapper.updateById(a);
        }

        // 1) Fallback callback -> llm_status=failed, total_score=null
        Map<String, Object> fb = new LinkedHashMap<>();
        fb.put("model_name", "fallback-local");
        fb.put("model_source", "fallback");
        fb.put("review_required", true);
        fb.put("fallback_reason", "[OUTPUT_LIMIT_EXCEEDED] truncated");
        fb.put("error_code", "OUTPUT_LIMIT_EXCEEDED");
        fb.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fxFallback.scopeId()));
        aiScoringService.handleCallback(fxFallback.taskId(), "success", fb, null);

        // 2) Legitimate 0-score AI callback -> llm_status=success, total_score=0.00
        Map<String, Object> zeroCb = new LinkedHashMap<>();
        zeroCb.put("model_name", "deepseek-flash");
        zeroCb.put("model_source", "deepseek");
        zeroCb.put("total_score", 0);
        zeroCb.put("dimension_scores", List.of(Map.of("dimension_id", "d1", "name", "基础语法", "score", 0, "max_score", 100, "comment", "空实现，合法0分")));
        zeroCb.put("issues", List.of(Map.of("severity", "warning", "file", "src/Main.java", "line", 1, "description", "未实现功能")));
        zeroCb.put("report_markdown", "合法 0 分报告");
        zeroCb.put("scoring_scope", Map.of("version", "scope-v1", "scope_id", fxZero.scopeId()));
        aiScoringService.handleCallback(fxZero.taskId(), "success", zeroCb, null);

        AuthContext.set(new AuthUser(admin.getId(), admin.getUsername(), "admin", "Admin", "", 0, "csrf"));
        try {
            // Fallback cannot be batch reviewed
            var batchFb = teacherReviewApiController.batch(new TeacherReviewApiController.BatchReviewRequest(
                    fxFallback.assignmentId(), List.of(fxFallback.submissionId()), "批量采用")).getData();
            assertThat(batchFb.reviewed()).isEmpty();
            assertThat(batchFb.skipped()).hasSize(1);

            // Fallback cannot be accidentally saved as 0.00 when modifiedJson is empty "[]" and finalScore is null
            assertThatThrownBy(() -> teacherReviewApiController.save(
                    fxFallback.submissionId(),
                    new TeacherReviewApiController.ReviewRequest(null, "空提交", "[]", null)))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("0-100");

            // Fallback cannot be published without teacher review
            assertThatThrownBy(() -> gradePublishApiController.push(new GradePublishApiController.PushRequest(List.of(fxFallback.submissionId()))))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("教师复核");

            // Legitimate teacher manual grading on fallback submission STILL works and can be published!
            var manualRev = teacherReviewApiController.save(
                    fxFallback.submissionId(),
                    new TeacherReviewApiController.ReviewRequest(new BigDecimal("82.50"), "教师人工批改", null, "人工复核报告")).getData();
            assertThat(manualRev.getFinalScore()).isEqualByComparingTo("82.50");
            var publishedManual = gradePublishApiController.push(new GradePublishApiController.PushRequest(List.of(fxFallback.submissionId()))).getData();
            assertThat(publishedManual).hasSize(1);
            assertThat(publishedManual.get(0).getFinalScore()).isEqualByComparingTo("82.50");

            // Legitimate 0-score AI report CAN be batch reviewed and published!
            var batchZero = teacherReviewApiController.batch(new TeacherReviewApiController.BatchReviewRequest(
                    fxZero.assignmentId(), List.of(fxZero.submissionId()), "确认合法零分")).getData();
            assertThat(batchZero.reviewed()).hasSize(1);
            assertThat(batchZero.reviewed().get(0).finalScore()).isEqualByComparingTo("0.00");
            var publishedZero = gradePublishApiController.push(new GradePublishApiController.PushRequest(List.of(fxZero.submissionId()))).getData();
            assertThat(publishedZero).hasSize(1);
            assertThat(publishedZero.get(0).getFinalScore()).isEqualByComparingTo("0.00");
        } finally {
            AuthContext.clear();
        }
    }
}
