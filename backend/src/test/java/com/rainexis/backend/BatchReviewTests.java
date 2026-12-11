package com.rainexis.backend;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.entity.*;
import com.rainexis.backend.mapper.*;
import com.rainexis.backend.security.JwtService;
import com.rainexis.backend.service.business.SemesterService;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(useMainMethod = SpringBootTest.UseMainMethod.ALWAYS, properties = {
        "spring.datasource.url=jdbc:h2:mem:batch_review;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
        "app.ai.dispatcher-enabled=false", "APP_ENV_FILE=${java.io.tmpdir}/batch-review-empty.env"
})
class BatchReviewTests {
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired TUserMapper users;
    @Autowired TAssignmentMapper assignments;
    @Autowired TSubmissionMapper submissions;
    @Autowired TAiReportMapper reports;
    @Autowired TTeacherReviewMapper reviews;
    @Autowired TGradePublishMapper publishes;
    @Autowired TSemesterMapper semesters;
    @Autowired SemesterService semesterService;
    @Autowired JwtService jwt;
    MockMvc mvc;
    TUser teacher, student;
    TAssignment assignment;
    String className;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        className = "批量复核-" + UUID.randomUUID();
        teacher = user("teacher", className);
        student = user("student", className);
        assignment = assignment(className);
    }

    TUser user(String role, String clazz) {
        TUser u = new TUser();
        u.setUsername(UUID.randomUUID().toString()); u.setPassword("unused"); u.setRole(role);
        u.setRealName("测试用户"); u.setClassName(clazz); u.setTeachingClass(clazz); u.setTokenVersion(0);
        users.insert(u); return u;
    }

    TAssignment assignment(String clazz) {
        TAssignment a = new TAssignment();
        a.setTeacherId(teacher.getId()); a.setClassName(clazz); a.setTitle("批量复核测试");
        a.setStatus("published"); a.setTeacherReleaseRequired(false); a.setSemesterId(semesterService.current().getId());
        a.setNormalizedRubricJson("{\"dimensions\":[{\"name\":\"自动评分\",\"scoring_method\":\"ai_only\",\"max_score\":100}]}");
        a.setCreatedAt(LocalDateTime.now()); assignments.insert(a); return a;
    }

    TSubmission submission(String score) { return submission(assignment, user("student", className), score); }
    TSubmission submission(TAssignment a, TUser u, String score) {
        TSubmission s = new TSubmission(); s.setAssignmentId(a.getId()); s.setStudentId(u.getId());
        s.setFileUrl("fixture.zip"); s.setFileName("fixture.zip"); s.setSubmissionVersion(1);
        s.setCurrent(true); s.setUploadTime(LocalDateTime.now()); s.setLate(false); s.setStatus(score == null ? "parsed" : "scored");
        submissions.insert(s);
        if (score != null) {
            TAiReport r = new TAiReport(); r.setSubmissionId(s.getId()); r.setModelName("test-ai");
            r.setTotalScore(new BigDecimal(score)); r.setScoreDetailJson("[{\"name\":\"自动评分\",\"score\":" + score + ",\"max_score\":100,\"scoring_method\":\"ai_only\"}]");
            r.setScoreJson(r.getScoreDetailJson()); r.setReportMarkdown("# 测试报告\n总分 " + score);
            r.setCreatedAt(LocalDateTime.now()); reports.insert(r);
            s.setCurrentReportId(r.getId()); s.setCurrentScore(r.getTotalScore()); submissions.updateById(s);
        }
        return s;
    }

    MvcResult postAs(String path, TUser actor, Object body, boolean csrf) throws Exception {
        var request = post(path).header("Authorization", "Bearer " + jwt.createToken(actor))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        if (csrf) request.header("X-CSRF-Token", jwt.csrfToken(actor));
        return mvc.perform(request).andReturn();
    }
    MvcResult batch(List<Long> ids) throws Exception {
        return postAs("/api/v1/teacher-reviews/batch", teacher, Map.of("assignmentId", assignment.getId(), "submissionIds", ids, "finalComment", "统一复核意见"), true);
    }
    JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).withFailMessage(result.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(result.getResponse().getContentAsString()).path("data");
    }
    List<TTeacherReview> history(TSubmission s) {
        return reviews.selectList(new LambdaQueryWrapper<TTeacherReview>().eq(TTeacherReview::getSubmissionId, s.getId()));
    }

    @Test void reviewsMultipleScoresAndPublishesOnlyAfterExplicitPush() throws Exception {
        TSubmission a = submission(assignment, student, "100");
        TSubmission b = submission("82.35");
        JsonNode result = data(batch(List.of(b.getId(), a.getId(), a.getId())));
        assertThat(result.path("reviewed")).hasSize(2); assertThat(result.path("skipped")).isEmpty();
        for (TSubmission s : List.of(a, b)) {
            assertThat(history(s)).hasSize(1);
            var review = history(s).get(0);
            var report = reports.selectById(s.getCurrentReportId());
            assertThat(review.getFinalScore()).isEqualByComparingTo(report.getTotalScore());
            assertThat(review.getFinalComment()).isEqualTo("统一复核意见");
            assertThat(review.getModifiedJson()).isEqualTo(report.getScoreDetailJson());
            assertThat(review.getModifiedMarkdown()).isEqualTo(report.getReportMarkdown());
            assertThat(review.getTeacherId()).isEqualTo(teacher.getId());
        }
        mvc.perform(get("/api/v1/grade-publish/my-grade/" + assignment.getId()).header("Authorization", "Bearer " + jwt.createToken(student))).andExpect(status().isNotFound());
        assertThat(data(batch(List.of(a.getId(), b.getId()))).path("skipped")).hasSize(2);
        assertThat(history(a)).hasSize(1);
        assertThat(data(postAs("/api/v1/grade-publish/push-all", teacher, Map.of("assignmentId", assignment.getId()), true))).hasSize(2);
        mvc.perform(get("/api/v1/grade-publish/my-grade/" + assignment.getId()).header("Authorization", "Bearer " + jwt.createToken(student)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.publish.finalScore").value(100));
        assertThat(data(batch(List.of(a.getId()))).path("skipped").get(0).path("reason").asText()).contains("已发布");
    }

    @Test void skipsUnsafeRowsAndPreservesExistingHumanReview() throws Exception {
        TSubmission valid = submission("100");
        TSubmission existing = submission("90");
        TTeacherReview review = new TTeacherReview(); review.setSubmissionId(existing.getId()); review.setAiReportId(existing.getCurrentReportId());
        review.setTeacherId(teacher.getId()); review.setFinalScore(new BigDecimal("88")); review.setFinalComment("保留人工意见"); review.setCreatedAt(LocalDateTime.now()); reviews.insert(review);
        TSubmission pending = submission(null);
        TSubmission historical = submission("70");
        submissions.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<TSubmission>()
                .eq(TSubmission::getId, historical.getId()).set(TSubmission::getCurrent, false));
        TSubmission noReport = submission(null); noReport.setStatus("scored"); submissions.updateById(noReport);
        TSubmission invalidScore = submission("100.01");
        TSubmission malformed = submission("50"); var badReport = reports.selectById(malformed.getCurrentReportId()); badReport.setScoreDetailJson("invalid-json"); reports.updateById(badReport);
        TSubmission manual = submission("75"); var manualReport = reports.selectById(manual.getCurrentReportId());
        manualReport.setScoreDetailJson("[{\"name\":\"系统交互\",\"score\":0,\"manual_review_required\":true}]"); reports.updateById(manualReport);
        var rows = List.of(valid, existing, pending, historical, noReport, invalidScore, malformed, manual);
        JsonNode result = data(batch(rows.stream().map(TSubmission::getId).toList()));
        assertThat(result.path("reviewed")).hasSize(1); assertThat(result.path("skipped")).hasSize(7);
        assertThat(history(existing)).hasSize(1); assertThat(history(existing).get(0).getFinalComment()).isEqualTo("保留人工意见");
        assertThat(history(existing).get(0).getFinalScore()).isEqualByComparingTo("88");
        for (TSubmission s : rows.subList(2, rows.size())) assertThat(history(s)).isEmpty();
    }

    @Test void detectsManualCriteriaFromAssignmentEvenWhenReportOmitsFlags() throws Exception {
        assignment.setNormalizedRubricJson("{\"dimensions\":[{\"name\":\"系统交互\",\"scoring_method\":\"manual\",\"max_score\":100}]}"); assignments.updateById(assignment);
        TSubmission missing = submission("90"), completed = submission("80"), manual = submission("100");
        var report = reports.selectById(completed.getCurrentReportId()); report.setScoreDetailJson("[{\"name\":\"系统交互\",\"score\":80,\"scoring_method\":\"manual\",\"manual_review_status\":\"completed\"}]"); reports.updateById(report);
        var manualReport = reports.selectById(manual.getCurrentReportId()); manualReport.setModelName("manual"); reports.updateById(manualReport);
        JsonNode result = data(batch(List.of(missing.getId(), completed.getId(), manual.getId())));
        assertThat(result.path("reviewed")).hasSize(2); assertThat(result.path("skipped")).hasSize(1);
        assertThat(result.path("skipped").get(0).path("reason").asText()).contains("待人工评分");
    }

    @Test void rejectsMixedAssignmentsAndUnauthorizedRowsWithoutAnyWrites() throws Exception {
        TSubmission valid = submission("100");
        TSubmission other = submission(assignment(className), student, "90");
        assertThat(batch(List.of(valid.getId(), other.getId())).getResponse().getStatus()).isEqualTo(400);
        assertThat(history(valid)).isEmpty();
        TSubmission foreign = submission(assignment("其他班级"), user("student", "其他班级"), "80");
        assertThat(batch(List.of(valid.getId(), foreign.getId())).getResponse().getStatus()).isEqualTo(403);
        assertThat(history(valid)).isEmpty();
        var body = Map.of("assignmentId", assignment.getId(), "submissionIds", List.of(valid.getId()));
        assertThat(postAs("/api/v1/teacher-reviews/batch", teacher, body, false).getResponse().getStatus()).isEqualTo(403);
        assertThat(postAs("/api/v1/teacher-reviews/batch", student, body, true).getResponse().getStatus()).isEqualTo(403);
        assertThat(history(valid)).isEmpty();
        assertThat(batch(List.of(valid.getId(), Long.MAX_VALUE)).getResponse().getStatus()).isEqualTo(404);
        assertThat(history(valid)).isEmpty();
    }

    @Test void rejectsInvalidRequestsAndArchivedSemester() throws Exception {
        TSubmission valid = submission("100");
        assertThat(batch(List.of()).getResponse().getStatus()).isEqualTo(400);
        assertThat(batch(List.of(-1L)).getResponse().getStatus()).isEqualTo(400);
        assertThat(batch(Collections.nCopies(201, valid.getId())).getResponse().getStatus()).isEqualTo(400);
        assertThat(batch(Arrays.asList(valid.getId(), null)).getResponse().getStatus()).isEqualTo(400);
        TSemester archived = new TSemester(); archived.setName("已归档-" + UUID.randomUUID()); archived.setStatus("archived"); archived.setCreatedAt(LocalDateTime.now()); semesters.insert(archived);
        assignment.setSemesterId(archived.getId()); assignments.updateById(assignment);
        assertThat(batch(List.of(valid.getId())).getResponse().getStatus()).isEqualTo(409);
        mvc.perform(put("/api/v1/teacher-reviews/" + valid.getId()).header("Authorization", "Bearer " + jwt.createToken(teacher))
                .contentType(MediaType.APPLICATION_JSON).content("{\"finalScore\":100}")).andExpect(status().isConflict());
        assertThat(history(valid)).isEmpty();
    }

    @Test void concurrentRetriesDoNotCreateDuplicateReviews() throws Exception {
        TSubmission a = submission("100"), b = submission("85.5");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> batch(List.of(a.getId(), b.getId())));
            var second = pool.submit(() -> batch(List.of(b.getId(), a.getId())));
            JsonNode x = data(first.get(20, TimeUnit.SECONDS)), y = data(second.get(20, TimeUnit.SECONDS));
            assertThat(x.path("reviewed").size() + y.path("reviewed").size()).isEqualTo(2);
            assertThat(x.path("skipped").size() + y.path("skipped").size()).isEqualTo(2);
            assertThat(history(a)).hasSize(1); assertThat(history(b)).hasSize(1);
        } finally { pool.shutdownNow(); }
    }

    @Test void failedMixedPublishRollsBackEntireBatch() throws Exception {
        TSubmission reviewed = submission("100"), pending = submission(null);
        data(batch(List.of(reviewed.getId())));
        var response = postAs("/api/v1/grade-publish/push", teacher, Map.of("submissionIds", List.of(reviewed.getId(), pending.getId())), true);
        assertThat(response.getResponse().getStatus()).isEqualTo(409);
        assertThat(submissions.selectById(reviewed.getId()).getStatus()).isEqualTo("reviewed");
        assertThat(publishes.selectCount(new LambdaQueryWrapper<TGradePublish>().eq(TGradePublish::getSubmissionId, reviewed.getId()))).isZero();
    }

    @Test void supportsZeroAndLegacyReportWhileRejectingForeignReportPointer() throws Exception {
        TSubmission zero = submission("0"), legacy = submission("78.9"), foreign = submission("60");
        var legacyReport = reports.selectById(legacy.getCurrentReportId()); legacyReport.setScoreDetailJson(""); reports.updateById(legacyReport);
        // 旧数据没有 current_report_id 时仍按本提交的最新报告复核。
        submissions.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<TSubmission>()
                .eq(TSubmission::getId, legacy.getId()).set(TSubmission::getCurrentReportId, null));
        foreign.setCurrentReportId(zero.getCurrentReportId()); submissions.updateById(foreign);
        var result = data(postAs("/api/v1/teacher-reviews/batch", teacher, Map.of("assignmentId", assignment.getId(),
                "submissionIds", List.of(zero.getId(), legacy.getId(), foreign.getId())), true));
        assertThat(result.path("reviewed")).hasSize(2); assertThat(result.path("skipped")).hasSize(1);
        assertThat(history(zero).get(0).getFinalScore()).isEqualByComparingTo("0");
        assertThat(history(zero).get(0).getFinalComment()).isEqualTo("已批量复核评分报告。");
        assertThat(history(legacy).get(0).getModifiedJson()).isEqualTo(legacyReport.getScoreJson());
        assertThat(history(legacy).get(0).getFinalScore()).isEqualByComparingTo("78.9");
        assertThat(history(foreign)).isEmpty();
    }
}
