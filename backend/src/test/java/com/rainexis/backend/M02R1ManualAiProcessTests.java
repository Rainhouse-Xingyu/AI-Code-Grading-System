package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.controller.api.AiReportApiController;
import com.rainexis.backend.controller.api.AiTaskApiController;
import com.rainexis.backend.controller.api.GradePublishApiController;
import com.rainexis.backend.controller.api.TeacherReviewApiController;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TGradePublish;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TTeacherReview;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import com.rainexis.backend.service.business.AiScoringService;
import com.rainexis.backend.service.business.RubricScoringPolicy;
import com.rainexis.backend.service.business.ScoringScopeService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M02-R1 专项回归测试（R01-R20）
 * 覆盖：AI过程性应用评分人工化、动态满分拆分、全人工零模型调用、任务成功与待人工状态分离、批次进度100%、
 * 教师合法0分与越界拦截、后端重算总分(72+17=89)、参考材料接口、同轮次重试保留人工分且新轮次不静默复制、
 * 历史报告旧版AI过程结果只读保留、已发布成绩保护、批量复核/发布拦截、Token台账0次AI过程调用。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ai_code_grading_m02_r1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "app.ai.enable-remote=false",
        "app.ai.queue-enabled=false",
        "app.ai.dispatcher-enabled=true",
        "app.ai.dispatch-interval-ms=3600000",
        "APP_ENV_FILE=${java.io.tmpdir}/m02-r1-test-empty.env"
})
class M02R1ManualAiProcessTests {

    @Autowired private AiScoringService aiScoringService;
    @Autowired private AiReportApiController reportApiController;
    @Autowired private AiTaskApiController taskApiController;
    @Autowired private TeacherReviewApiController reviewApiController;
    @Autowired private GradePublishApiController publishApiController;
    @Autowired private TAiTaskMapper taskMapper;
    @Autowired private TAiReportMapper reportMapper;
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
        teacher = ensureUser("m02r1_teacher", "teacher", "M02-R1 Teacher", "CS-M02R1");
        student = ensureUser("m02r1_student", "student", "M02-R1 Student", "CS-M02R1");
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

    private record Fixture(TAssignment assignment, TRubric rubric, TSubmission submission, TProjectStructure structure, Map<String, Object> scope) {}

    private Fixture createFixture(String title, String rubricJson, Map<String, Object> aiProcessMap) throws Exception {
        TAssignment assignment = new TAssignment();
        assignment.setTitle(title);
        assignment.setCourseName("Java Programming");
        assignment.setClassName("CS-M02R1");
        assignment.setLanguage("java");
        assignment.setTeacherId(teacher.getId());
        assignment.setSemesterId(1L);
        assignment.setStatus("published");
        assignment.setNormalizedRubricJson(rubricJson);
        assignment.setCreatedAt(LocalDateTime.now());
        assignmentMapper.insert(assignment);

        TRubric rubric = new TRubric();
        rubric.setAssignmentId(assignment.getId());
        rubric.setRubricType("template_normalized");
        rubric.setRubricVersion(1);
        rubric.setRubricJson(rubricJson);
        rubric.setParsedJson(rubricJson);
        rubric.setIsActive((byte) 1);
        rubric.setCreatedAt(LocalDateTime.now());
        rubricMapper.insert(rubric);

        Map<String, Object> rawStructure = new LinkedHashMap<>();
        rawStructure.put("language", "java");
        rawStructure.put("declared_language", "java");
        rawStructure.put("file_tree", List.of(Map.of("path", "src/Main.java", "content", "public class Main { public static void main(String[] args) { int x = 1; } }\n", "lines", 1)));
        rawStructure.put("ai_process", aiProcessMap);
        Map<String, Object> rubricMap = objectMapper.readValue(rubricJson, new TypeReference<>() {});
        Map<String, Object> prepared = ScoringScopeService.prepare(rawStructure, rubricMap, "java", Map.of(), title);
        Map<String, Object> scope = ScoringScopeService.map(prepared.get("scoring_scope"));

        TSubmission submission = new TSubmission();
        submission.setAssignmentId(assignment.getId());
        submission.setStudentId(student.getId());
        submission.setFileName("homework.zip");
        submission.setFileUrl("uploads/m02r1.zip");
        submission.setLanguage("java");
        submission.setStatus("parsed");
        submission.setCurrent(true);
        submission.setSubmissionVersion(1);
        submission.setUploadTime(LocalDateTime.now());
        submissionMapper.insert(submission);

        TProjectStructure st = new TProjectStructure();
        st.setSubmissionId(submission.getId());
        st.setLanguage("java");
        st.setFileCount(1);
        st.setStructureJson(objectMapper.writeValueAsString(prepared));
        st.setCreatedAt(LocalDateTime.now());
        structureMapper.insert(st);
        submission.setProjectStructureId(st.getId());
        submissionMapper.updateById(submission);

        return new Fixture(assignment, rubric, submission, st, scope);
    }

    @Test
    void legacyPublicationKeepsItsReportWhenTheReviewIdOverlaps() throws Exception {
        Fixture fixture = createFixture("旧版发布绑定", "{\"dimensions\":[]}", Map.of());
        LocalDateTime publishedAt = LocalDateTime.now().minusMinutes(1).withNano(0);
        TAiReport oldReport = new TAiReport();
        oldReport.setId(2000000L);
        oldReport.setSubmissionId(fixture.submission.getId());
        oldReport.setCreatedAt(publishedAt.minusSeconds(1));
        oldReport.setTotalScore(new BigDecimal("80.00"));
        reportMapper.insert(oldReport);
        fixture.submission.setStatus("published");
        submissionMapper.updateById(fixture.submission);

        TGradePublish publication = new TGradePublish();
        publication.setAssignmentId(fixture.assignment.getId());
        publication.setSubmissionId(fixture.submission.getId());
        publication.setStudentId(student.getId());
        publication.setReportId(oldReport.getId());
        publication.setIsPublished((byte) 1);
        publication.setFinalScore(oldReport.getTotalScore());
        publication.setPublishedAt(publishedAt);
        publishMapper.insert(publication);

        for (LocalDateTime reviewTime : List.of(publishedAt.plusSeconds(1), publishedAt)) {
            TAiReport draft = new TAiReport();
            draft.setSubmissionId(fixture.submission.getId());
            draft.setCreatedAt(reviewTime);
            draft.setTotalScore(new BigDecimal("90.00"));
            reportMapper.insert(draft);
            TTeacherReview review = new TTeacherReview();
            review.setId(oldReport.getId());
            review.setSubmissionId(fixture.submission.getId());
            review.setTeacherId(teacher.getId());
            review.setAiReportId(draft.getId());
            review.setFinalScore(draft.getTotalScore());
            review.setCreatedAt(reviewTime);
            reviewMapper.insert(review);

            asStudent();
            Map<String, Object> visible = publishApiController.myGrade(fixture.assignment.getId()).getData();
            assertThat(visible.get("teacherReview")).isEqualTo("");
            assertThat(((TGradePublish) visible.get("publish")).getFinalScore()).isEqualByComparingTo("80.00");
            assertThat(((TAiReport) visible.get("aiReport")).getId()).isEqualTo(oldReport.getId());
            reviewMapper.deleteById(review.getId());
        }
    }

    private TAiTask insertTask(Fixture f, int roundNo, String retryMode, String batchId) {
        TAiTask task = new TAiTask();
        task.setAssignmentId(f.assignment.getId());
        task.setSubmissionId(f.submission.getId());
        task.setBatchId(batchId);
        task.setModelName("DeepSeek-R1");
        task.setStatus("running");
        task.setRoundNo(roundNo);
        task.setRetryMode(retryMode);
        task.setStartTime(LocalDateTime.now());
        task.setCreatedAt(LocalDateTime.now());
        taskMapper.insert(task);
        return task;
    }

    @Test
    void r01_r06_r07_r08_r16_r17_r18_r19_auto80Manual20EndToEndWithStrictValidationAndBatchProgress100() throws Exception {
        // R01: 自动 80 分 + 人工 AI过程性应用 20 分（已明确保存为 manual 的历史快照）
        String rubricJson = """
                {
                  "dimensions": [
                    {"dimension_id":"d_core","name":"核心功能","max_score":50,"criteria":"面向对象实现","scoring_method":"ai_semantic"},
                    {"dimension_id":"d_qual","name":"代码质量","max_score":30,"criteria":"代码规范与异常","scoring_method":"ai_semantic"},
                    {"dimension_id":"d_ai","name":"AI过程性应用","max_score":20,"criteria":"有效记录 AI 协作与调试过程","scoring_method":"manual","scoring_bands":[{"label":"优秀","min":16,"max":20,"criteria":"高质量协作"}]}
                  ]
                }
                """;
        Map<String, Object> validAiRef = Map.of(
                "submitted", true, "total_json_files", 1, "valid_json_files", 1, "message_count", 6,
                "files", List.of(Map.of(
                        "path", "ai_chat.json", "valid_json", true, "message_count", 6,
                        "conversation_preview", List.of(Map.of("role", "user", "content", "如何优化封装？"))
                ))
        );
        Fixture f = createFixture("M02-R1 80/20", rubricJson, validAiRef);
        assertThat(RubricScoringPolicy.method("manual", "AI过程性应用")).isEqualTo(RubricScoringPolicy.MANUAL);

        TAiTask task = insertTask(f, 1, "full", "batch-r19");
        Map<String, Object> cb = new LinkedHashMap<>();
        cb.put("execution_id", "exec_r01_1");
        cb.put("scoring_scope", f.scope);
        cb.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "skipped"));
        cb.put("source_llm_result", Map.of(
                "model_name", "DeepSeek-R1",
                "model_source", "deepseek",
                "total_score", 72.0,
                "dimension_scores", List.of(
                        Map.of("dimension_id", "d_core", "name", "核心功能", "score", 45, "max_score", 50, "comment", "实现完整"),
                        Map.of("dimension_id", "d_qual", "name", "代码质量", "score", 27, "max_score", 30, "comment", "规范清晰")
                ),
                "issues", List.of(Map.of("severity", "suggestion", "file", "src/Main.java", "line", 1, "description", "良好")),
                "file_analysis", List.of(),
                "report_markdown", "自动评分 72/80",
                "scoring_scope", f.scope
        ));
        cb.put("call_usages", List.of(Map.of(
                "execution_id", "exec_r01_1", "attempt_index", 1, "stage", "source", "provider", "deepseek",
                "model_name", "DeepSeek-R1", "status", "success", "prompt_tokens", 800, "completion_tokens", 200, "total_tokens", 1000, "usage_source", "actual"
        )));

        aiScoringService.handleCallback(task.getId(), "success", cb, null);

        // R06: 自动评分任务正常 success，ai_process=skipped，人工待评 -> totalScore=null, submission=pending_manual
        TAiTask doneTask = taskMapper.selectById(task.getId());
        assertThat(doneTask.getStatus()).isEqualTo("success");
        TSubmission sub = submissionMapper.selectById(f.submission.getId());
        assertThat(sub.getStatus()).isEqualTo("pending_manual");
        assertThat(sub.getCurrentScore()).isNull();

        TAiReport report = reportMapper.selectById(sub.getCurrentReportId());
        assertThat(report.getReportStatus()).isEqualTo("pending_manual");
        assertThat(report.getLlmScore()).isEqualByComparingTo("72.00");
        assertThat(report.getAiProcessStatus()).isEqualTo("skipped");
        assertThat(report.getAiProcessScore()).isNull();
        assertThat(report.getTotalScore()).isNull();

        JsonNode suggestion = objectMapper.readTree(report.getSuggestion());
        assertThat(suggestion.path("auto_score").decimalValue()).isEqualByComparingTo("72.00");
        assertThat(suggestion.path("auto_max_score").decimalValue()).isEqualByComparingTo("80.00");
        assertThat(suggestion.path("manual_max_score").decimalValue()).isEqualByComparingTo("20.00");
        assertThat(suggestion.path("manual_review_status").asText()).isEqualTo("pending");

        JsonNode detailRows = objectMapper.readTree(report.getScoreDetailJson());
        JsonNode manualRow = detailRows.get(2);
        assertThat(manualRow.path("name").asText()).isEqualTo("AI过程性应用");
        assertThat(manualRow.path("score").isNull()).isTrue(); // 禁止自动补 0
        assertThat(manualRow.path("manual_review_status").asText()).isEqualTo("pending");

        // R18: Token 台账无任何 ai_process 阶段模型调用记录
        List<TAiCallUsage> usages = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, task.getId()));
        assertThat(usages).hasSize(1);
        assertThat(usages).noneMatch(u -> "ai_process".equals(u.getStage()));

        // R19: 批次进度达到 100%（不因等待教师人工评分卡在 0%/running）
        asTeacher();
        Map<String, Object> progress = taskApiController.progress(f.assignment.getId()).getData();
        Map<?, ?> latestCounts = (Map<?, ?>) progress.get("latestBatchCounts");
        assertThat(((Number) progress.get("latestBatchTotal")).intValue()).isEqualTo(1);
        assertThat(((Number) latestCounts.get("success")).intValue()).isEqualTo(1);

        // 参考材料接口完整返回 AI 交互预览与人工维度评分标准
        Map<String, Object> refData = reportApiController.referenceMaterials(f.submission.getId()).getData();
        assertThat(((Map<?, ?>) refData.get("aiInteraction")).get("status")).isEqualTo("valid");
        assertThat((BigDecimal) refData.get("autoMaxScore")).isEqualByComparingTo("80.00");
        assertThat((BigDecimal) refData.get("manualMaxScore")).isEqualByComparingTo("20.00");

        // R16: 人工评分未完成时，批量复核必须跳过，且禁止直接发布成绩，且不能通过省略 modifiedJson 绕过
        var batchRes = reviewApiController.batch(new TeacherReviewApiController.BatchReviewRequest(
                f.assignment.getId(), List.of(f.submission.getId()), "尝试批量采用")).getData();
        assertThat(batchRes.reviewed()).isEmpty();
        assertThat(batchRes.skipped()).hasSize(1);
        assertThat(batchRes.skipped().get(0).reason()).contains("人工");

        assertThatThrownBy(() -> reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(new BigDecimal("72.00"), "绕过人工项", null, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未完成的人工评分项");

        assertThatThrownBy(() -> publishApiController.push(new GradePublishApiController.PushRequest(List.of(f.submission.getId()))))
                .isInstanceOf(BusinessException.class);

        // R08: 教师输入超出满分(25 > 20)或负数(-1)均被拒绝
        String overMaxJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "核心功能", "score", 45, "max_score", 50, "scoring_method", "ai_semantic"),
                Map.of("name", "代码质量", "score", 27, "max_score", 30, "scoring_method", "ai_semantic"),
                Map.of("name", "AI过程性应用", "score", 25, "max_score", 20, "scoring_method", "manual")
        ));
        assertThatThrownBy(() -> reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(new BigDecimal("97.00"), "超分", overMaxJson, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("超出满分");

        String negativeJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "核心功能", "score", 45, "max_score", 50, "scoring_method", "ai_semantic"),
                Map.of("name", "代码质量", "score", 27, "max_score", 30, "scoring_method", "ai_semantic"),
                Map.of("name", "AI过程性应用", "score", -1, "max_score", 20, "scoring_method", "manual")
        ));
        assertThatThrownBy(() -> reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(new BigDecimal("71.00"), "负分", negativeJson, null)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("不能为负数");

        // R07: 教师显式输入合法 0 分正常保存（72 + 0 = 72）
        String explicitZeroJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "核心功能", "score", 45, "max_score", 50, "scoring_method", "ai_semantic"),
                Map.of("name", "代码质量", "score", 27, "max_score", 30, "scoring_method", "ai_semantic"),
                Map.of("name", "AI过程性应用", "score", 0, "max_score", 20, "scoring_method", "manual", "comment", "确认未使用 AI，合法 0 分")
        ));
        TTeacherReview zeroRev = reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(new BigDecimal("99.00"), "合法0分测试", explicitZeroJson, null)).getData();
        assertThat(zeroRev.getFinalScore()).isEqualByComparingTo("72.00"); // 后端重算，不信任篡改的 99.00

        // R17: 自动评分 72 + 教师人工评分 17 = 89（即使前端提交虚假 finalScore=100 仍由后端重算为 89.00）
        String manual17Json = objectMapper.writeValueAsString(List.of(
                Map.of("name", "核心功能", "score", 45, "max_score", 50, "scoring_method", "ai_semantic"),
                Map.of("name", "代码质量", "score", 27, "max_score", 30, "scoring_method", "ai_semantic"),
                Map.of("name", "AI过程性应用", "score", 17, "max_score", 20, "scoring_method", "manual", "comment", "AI协作详实")
        ));
        TTeacherReview finalRev = reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(new BigDecimal("100.00"), "人工完成17分", manual17Json, null)).getData();
        assertThat(finalRev.getFinalScore()).isEqualByComparingTo("89.00");

        // 正常发布给学生
        var published = publishApiController.push(new GradePublishApiController.PushRequest(List.of(f.submission.getId()))).getData();
        assertThat(published).hasSize(1);
        assertThat(published.get(0).getFinalScore()).isEqualByComparingTo("89.00");
    }

    @Test
    void r05_allManualRubricSkipsModelCallsCompletelyAndEntersPendingManual() throws Exception {
        String allManualRubric = """
                {
                  "dimensions": [
                    {"dimension_id":"d_ai","name":"AI过程性应用","max_score":60,"criteria":"过程记录","scoring_method":"manual"},
                    {"dimension_id":"d_ui","name":"系统交互性","max_score":40,"criteria":"演示交互","scoring_method":"manual"}
                  ]
                }
                """;
        Fixture f = createFixture("All-Manual", allManualRubric, Map.of("submitted", false, "total_json_files", 0, "valid_json_files", 0, "message_count", 0, "files", List.of()));
        TAiTask task = insertTask(f, 1, "full", "batch-manual");

        TAiTask processed = aiScoringService.processTask(task.getId());
        assertThat(processed.getStatus()).isEqualTo("success");
        assertThat(processed.getTargetStages()).doesNotContain("source_llm");
        assertThat(processed.getTargetStages()).doesNotContain("ai_process");
        assertThat(callUsageMapper.selectCount(new LambdaQueryWrapper<TAiCallUsage>().eq(TAiCallUsage::getTaskId, task.getId()))).isZero();

        TSubmission sub = submissionMapper.selectById(f.submission.getId());
        assertThat(sub.getStatus()).isEqualTo("pending_manual");
        assertThat(sub.getCurrentScore()).isNull();
        TAiReport report = reportMapper.selectById(sub.getCurrentReportId());
        assertThat(report.getLlmStatus()).isEqualTo("skipped");
        assertThat(report.getAiProcessStatus()).isEqualTo("skipped");
        assertThat(report.getTotalScore()).isNull();
    }

    @Test
    void r13_r14_r15_sameRoundRetryPreservesManualScoreNewRoundDoesNotSilentlyCopyAndHistoryAndPublishedProtected() throws Exception {
        String rubricJson = """
                {
                  "dimensions": [
                    {"dimension_id":"d_src","name":"基础语法","max_score":80,"criteria":"Java 语法","scoring_method":"ai_semantic"},
                    {"dimension_id":"d_ai","name":"AI过程性应用","max_score":20,"criteria":"AI 交互","scoring_method":"manual"}
                  ]
                }
                """;
        Fixture f = createFixture("R13-R14-R15", rubricJson, Map.of("submitted", true, "total_json_files", 1, "valid_json_files", 0, "message_count", 0, "files", List.of()));

        // R14: 预先插入一条历史旧版报告（带有旧版 AI 过程自动评分 16.00），验证新轮次后仍原样只读留存
        TAiReport legacyReport = new TAiReport();
        legacyReport.setSubmissionId(f.submission.getId());
        legacyReport.setRoundNo(1);
        legacyReport.setCurrent(false);
        legacyReport.setReportStatus("completed");
        legacyReport.setModelName("DeepSeek-R1");
        legacyReport.setLlmStatus("success");
        legacyReport.setLlmScore(new BigDecimal("70.00"));
        legacyReport.setAiProcessStatus("success");
        legacyReport.setAiProcessScore(new BigDecimal("16.00"));
        legacyReport.setTotalScore(new BigDecimal("86.00"));
        legacyReport.setScoreJson("[]");
        legacyReport.setScoreDetailJson("[]");
        legacyReport.setCreatedAt(LocalDateTime.now().minusDays(1));
        reportMapper.insert(legacyReport);

        // Round 2: 先完成一次自动评分（70/80），教师完成同轮次人工评分（18/20 -> 88.00），再模拟同轮次自动阶段回调更新（75/80）-> 同轮次人工分 18 保留，自动重算 93.00！
        TAiTask round2 = insertTask(f, 2, "failed_stages", "batch-r13");
        Map<String, Object> cb2First = new LinkedHashMap<>();
        cb2First.put("execution_id", "exec_r13_1");
        cb2First.put("scoring_scope", f.scope);
        cb2First.put("stage_statuses", Map.of("ast_evidence", "success", "source_llm", "success", "ai_process", "skipped"));
        cb2First.put("source_llm_result", Map.of(
                "model_name", "DeepSeek-R1", "model_source", "deepseek", "total_score", 70.0,
                "dimension_scores", List.of(Map.of("dimension_id", "d_src", "name", "基础语法", "score", 70, "max_score", 80, "comment", "ok")),
                "issues", List.of(), "file_analysis", List.of(), "report_markdown", "ok", "scoring_scope", f.scope
        ));
        aiScoringService.handleCallback(round2.getId(), "success", cb2First, null);

        asTeacher();
        // R10 损坏的 AI 交互 JSON 在参考材料接口提示 corrupted，但完全不阻断源码评分
        Map<String, Object> refData = reportApiController.referenceMaterials(f.submission.getId()).getData();
        assertThat(((Map<?, ?>) refData.get("aiInteraction")).get("status")).isEqualTo("corrupted");

        String round2ManualJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "基础语法", "score", 70, "max_score", 80, "scoring_method", "ai_semantic"),
                Map.of("name", "AI过程性应用", "score", 18, "max_score", 20, "scoring_method", "manual", "comment", "同轮次人工评分18")
        ));
        TTeacherReview r2Review = reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(new BigDecimal("88.00"), "第2轮人工评分", round2ManualJson, null)).getData();
        assertThat(r2Review.getFinalScore()).isEqualByComparingTo("88.00");

        // R13: 同轮次自动重评（同一 roundNo=2, retryMode=failed_stages）-> 必须保留教师已确认的同轮次人工分 18！
        Map<String, Object> cb2Retry = new LinkedHashMap<>(cb2First);
        cb2Retry.put("execution_id", "exec_r13_2");
        cb2Retry.put("source_llm_result", Map.of(
                "model_name", "DeepSeek-R1", "model_source", "deepseek", "total_score", 75.0,
                "dimension_scores", List.of(Map.of("dimension_id", "d_src", "name", "基础语法", "score", 75, "max_score", 80, "comment", "retry ok")),
                "issues", List.of(), "file_analysis", List.of(), "report_markdown", "retry ok", "scoring_scope", f.scope
        ));
        aiScoringService.handleCallback(round2.getId(), "success", cb2Retry, null);
        TAiReport r2AfterRetry = reportMapper.selectById(submissionMapper.selectById(f.submission.getId()).getCurrentReportId());
        JsonNode r2Rows = objectMapper.readTree(r2AfterRetry.getScoreDetailJson());
        assertThat(r2Rows.get(1).path("manual_review_status").asText()).isEqualTo("completed");
        assertThat(r2Rows.get(1).path("score").decimalValue()).isEqualByComparingTo("18.00");
        // 同轮次重评源码更新为 75 + 保留同轮次人工分 18 = 93.00；教师复核确认并发布第 2 轮成绩 (93.00)
        assertThat(r2AfterRetry.getTotalScore()).isEqualByComparingTo("93.00");
        reviewApiController.save(f.submission.getId(),
                new TeacherReviewApiController.ReviewRequest(null, "确认第2轮重评93分", r2AfterRetry.getScoreDetailJson(), null));
        publishApiController.push(new GradePublishApiController.PushRequest(List.of(f.submission.getId())));

        // R15 + 新轮次不静默复制旧轮次人工评分: 发起 Round 3 (full) -> 新报告人工项为 null/pending，且已发布成绩保持 93.00 不变！
        TAiTask round3 = aiScoringService.retryTask(round2.getId(), "full");
        assertThat(round3.getRoundNo()).isEqualTo(3);
        Map<String, Object> cb3 = new LinkedHashMap<>(cb2First);
        cb3.put("execution_id", "exec_r13_3");
        cb3.put("source_llm_result", Map.of(
                "model_name", "DeepSeek-R1", "model_source", "deepseek", "total_score", 60.0,
                "dimension_scores", List.of(Map.of("dimension_id", "d_src", "name", "基础语法", "score", 60, "max_score", 80, "comment", "round3")),
                "issues", List.of(), "file_analysis", List.of(), "report_markdown", "round3", "scoring_scope", f.scope
        ));
        aiScoringService.handleCallback(round3.getId(), "success", cb3, null);

        TAiReport r3Report = reportMapper.selectOne(new LambdaQueryWrapper<TAiReport>().eq(TAiReport::getTaskId, round3.getId()));
        JsonNode r3Rows = objectMapper.readTree(r3Report.getScoreDetailJson());
        assertThat(r3Rows.get(1).path("score").isNull()).isTrue(); // 新轮次绝不静默复制旧轮次人工分 18
        assertThat(r3Rows.get(1).path("manual_review_status").asText()).isEqualTo("pending");
        assertThat(r3Report.getTotalScore()).isNull();

        // 已发布成绩与学生端视图保持 93.00 不受 Round 3 影响
        TSubmission subPublished = submissionMapper.selectById(f.submission.getId());
        assertThat(subPublished.getStatus()).isEqualTo("published");
        assertThat(subPublished.getCurrentScore()).isEqualByComparingTo("93.00");

        // R14: 历史报告列表中，旧版 Round 1 的 AI 过程自动得分 16.00 原样保留！
        List<TAiReport> history = reportApiController.teacherReportHistory(f.submission.getId(), null, null).getData();
        assertThat(history).hasSize(3);
        assertThat(history).anyMatch(r -> r.getRoundNo() == 1
                && "success".equals(r.getAiProcessStatus())
                && new BigDecimal("16.00").compareTo(r.getAiProcessScore()) == 0
                && new BigDecimal("86.00").compareTo(r.getTotalScore()) == 0);

        asStudent();
        Map<String, Object> myGrade = publishApiController.myGrade(f.assignment.getId()).getData();
        assertThat(((com.rainexis.backend.entity.TGradePublish) myGrade.get("publish")).getFinalScore()).isEqualByComparingTo("93.00");

        asTeacher();
        var republish = new GradePublishApiController.PushRequest(List.of(f.submission.getId()), r3Report.getId());
        assertThatThrownBy(() -> publishApiController.push(republish)).isInstanceOf(BusinessException.class);
        String round3Manual = objectMapper.writeValueAsString(List.of(
                Map.of("name", "基础语法", "score", 60, "max_score", 80, "scoring_method", "ai_semantic"),
                Map.of("name", "AI过程性应用", "score", 15, "max_score", 20, "scoring_method", "manual")
        ));
        reviewApiController.save(f.submission.getId(), new TeacherReviewApiController.ReviewRequest(
                null, "确认第3轮", round3Manual, null, r3Report.getId()));
        // A generic publish request cannot promote the draft re-review.
        publishApiController.push(new GradePublishApiController.PushRequest(List.of(f.submission.getId())));
        asStudent();
        assertThat(((TAiReport) publishApiController.myGrade(f.assignment.getId()).getData().get("aiReport")).getId())
                .isEqualTo(r2AfterRetry.getId());

        asTeacher();
        publishApiController.push(republish);
        assertThat(reviewApiController.history(f.submission.getId()).getData())
                .anyMatch(review -> r2AfterRetry.getId().equals(review.getAiReportId()));
        asStudent();
        Map<String, Object> newGrade = publishApiController.myGrade(f.assignment.getId()).getData();
        assertThat(((TAiReport) newGrade.get("aiReport")).getId()).isEqualTo(r3Report.getId());
        assertThat(((com.rainexis.backend.entity.TGradePublish) newGrade.get("publish")).getFinalScore())
                .isEqualByComparingTo("75.00");
    }
}
