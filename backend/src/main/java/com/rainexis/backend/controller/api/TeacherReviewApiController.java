package com.rainexis.backend.controller.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.ApiResponse;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TGradePublish;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TTeacherReview;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.service.business.AccessControlService;
import com.rainexis.backend.service.business.RubricScoringPolicy;
import com.rainexis.backend.service.business.SemesterService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 教师复核 API 控制器
 * 教师在 AI 评分的基础上进行人工复核：修改分数、评语、评分报告
 * 复核完成后才能发布成绩
 */
@RestController
@RequestMapping("/api/v1/teacher-reviews")
public class TeacherReviewApiController {
    // 兼容旧前端求和产生的极小浮点尾差；不能放过真实的百分之一分超限。
    private static final BigDecimal SCORE_TOLERANCE = new BigDecimal("0.000000001");
    private final TTeacherReviewMapper reviewMapper;
    private final TAiReportMapper reportMapper;
    private final TSubmissionMapper submissionMapper;
    private final TGradePublishMapper publishMapper;
    private final ObjectMapper objectMapper;
    private final AccessControlService accessControlService;
    private final SemesterService semesterService;

    public TeacherReviewApiController(TTeacherReviewMapper reviewMapper,
                                      TAiReportMapper reportMapper,
                                      TSubmissionMapper submissionMapper,
                                      TGradePublishMapper publishMapper,
                                      ObjectMapper objectMapper,
                                      AccessControlService accessControlService,
                                      SemesterService semesterService) {
        this.reviewMapper = reviewMapper;
        this.reportMapper = reportMapper;
        this.submissionMapper = submissionMapper;
        this.publishMapper = publishMapper;
        this.objectMapper = objectMapper;
        this.accessControlService = accessControlService;
        this.semesterService = semesterService;
    }

    /** 保存/更新教师复核结果 */
    @PutMapping("/{submissionId}")
    @Transactional
    public ApiResponse<TTeacherReview> save(@PathVariable Long submissionId, @RequestBody ReviewRequest request) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        TSubmission submission = lockSubmission(submissionId);
        semesterService.requireActive(accessControlService.requireAssignmentAccess(submission.getAssignmentId()).getSemesterId());
        if ("published".equals(submission.getStatus()) || isPublished(submissionId)) {
            throw BusinessException.conflict("成绩已发布，需撤回后才能修改复核");
        }
        TAiReport report = reportForReview(submission);
        if (report == null) throw BusinessException.notFound("AI 报告不存在");
        TTeacherReview previous = latestReview(submissionId);
        BigDecimal finalScore = request.finalScore() == null ? scoreFromModifiedJson(request.modifiedJson(), report.getTotalScore()) : request.finalScore();
        return ApiResponse.ok(persistReview(submission, report, normalizeScore(finalScore), request.finalComment(),
                request.modifiedJson(), finalMarkdown(request.modifiedMarkdown(),
                        previous == null ? null : previous.getModifiedMarkdown(), report.getReportMarkdown())));
    }

    /** 批量采用已保存的评分；不覆盖人工复核，也不自动发布成绩。 */
    @PostMapping("/batch")
    @Transactional
    public ApiResponse<BatchReviewResult> batch(@RequestBody BatchReviewRequest request) {
        AuthContext.requireTeacher();
        if (request == null || request.assignmentId() == null || request.submissionIds() == null
                || request.submissionIds().isEmpty() || request.submissionIds().size() > 200
                || request.submissionIds().stream().anyMatch(id -> id == null || id <= 0)) {
            throw BusinessException.badRequest("请选择作业及 1-200 份有效提交");
        }
        TAssignment assignment = accessControlService.requireAssignmentAccess(request.assignmentId());
        semesterService.requireActive(assignment.getSemesterId());
        List<TSubmission> locked = new ArrayList<>();
        // 先验证整批权限并按固定顺序加锁；越权/混入其他作业时不写入任何复核。
        for (Long id : request.submissionIds().stream().distinct().sorted().toList()) {
            accessControlService.requireTeacherSubmissionAccess(id);
            TSubmission submission = lockSubmission(id);
            if (!request.assignmentId().equals(submission.getAssignmentId())) {
                throw BusinessException.badRequest("批量复核只能包含当前作业的提交");
            }
            locked.add(submission);
        }
        List<BatchReviewedItem> reviewed = new ArrayList<>();
        List<BatchSkippedItem> skipped = new ArrayList<>();
        for (TSubmission submission : locked) {
            String reason = null;
            if (!Boolean.TRUE.equals(submission.getCurrent())) reason = "历史版本，不能批量复核";
            else if ("published".equals(submission.getStatus()) || isPublished(submission.getId())) reason = "成绩已发布";
            else if ("reviewed".equals(submission.getStatus()) || latestReview(submission.getId()) != null) reason = "已有教师复核，保留原结果";
            else if (!"scored".equals(submission.getStatus())) reason = "尚未完成评分";
            if (reason != null) {
                skipped.add(new BatchSkippedItem(submission.getId(), reason));
                continue;
            }
            TAiReport report = reportForReview(submission);
            if (report == null) {
                skipped.add(new BatchSkippedItem(submission.getId(), "评分报告不存在"));
                continue;
            }
            String scores = report.getScoreDetailJson() == null || report.getScoreDetailJson().isBlank()
                    ? report.getScoreJson() : report.getScoreDetailJson();
            try {
                if (hasPendingManualScores(assignment, report, scores)) {
                    skipped.add(new BatchSkippedItem(submission.getId(), "存在待人工评分项，请先完成手动评分"));
                    continue;
                }
            } catch (Exception ex) {
                skipped.add(new BatchSkippedItem(submission.getId(), "评分明细或评分标准格式异常"));
                continue;
            }
            BigDecimal score;
            try { score = normalizeScore(report.getTotalScore()); }
            catch (BusinessException ex) {
                skipped.add(new BatchSkippedItem(submission.getId(), ex.getMessage()));
                continue;
            }
            String comment = request.finalComment() == null || request.finalComment().isBlank()
                    ? "已批量复核评分报告。" : request.finalComment().trim();
            TTeacherReview review = persistReview(submission, report, score, comment, scores, report.getReportMarkdown());
            reviewed.add(new BatchReviewedItem(submission.getId(), review.getId(), score));
        }
        return ApiResponse.ok(new BatchReviewResult(reviewed, skipped));
    }

    private BigDecimal normalizeScore(BigDecimal finalScore) {
        if (finalScore == null || finalScore.compareTo(SCORE_TOLERANCE.negate()) < 0
                || finalScore.compareTo(BigDecimal.valueOf(100).add(SCORE_TOLERANCE)) > 0) {
            throw BusinessException.badRequest("复核总分必须在 0-100 之间");
        }
        return finalScore.setScale(2, RoundingMode.HALF_UP);
    }

    private TTeacherReview persistReview(TSubmission submission, TAiReport report, BigDecimal finalScore,
                                        String comment, String scores, String markdown) {
        TTeacherReview review = new TTeacherReview();
        review.setSubmissionId(submission.getId());
        review.setAiReportId(report.getId());
        review.setTeacherId(AuthContext.get().id());
        review.setCreatedAt(LocalDateTime.now());
        review.setFinalScore(finalScore);
        review.setFinalComment(comment);
        review.setModifiedJson(scores);
        review.setModifiedMarkdown(markdown);
        reviewMapper.insert(review);
        submission.setStatus("reviewed");
        submission.setCurrentScore(finalScore);
        submissionMapper.updateById(submission);
        return review;
    }

    private TSubmission lockSubmission(Long id) {
        TSubmission submission = submissionMapper.selectOne(new LambdaQueryWrapper<TSubmission>()
                .eq(TSubmission::getId, id).last("FOR UPDATE"));
        if (submission == null) throw BusinessException.notFound("提交不存在");
        return submission;
    }

    private boolean hasPendingManualScores(TAssignment assignment, TAiReport report, String scores) throws Exception {
        List<Map<String, Object>> rows = scores == null || scores.isBlank() ? List.of()
                : objectMapper.readValue(scores, new TypeReference<>() {});
        if ("manual".equals(report.getModelName())) return false;
        Set<String> required = new HashSet<>();
        for (Map<String, Object> row : rows) {
            if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(row))) required.add(String.valueOf(row.get("name")));
        }
        if (assignment.getNormalizedRubricJson() != null && !assignment.getNormalizedRubricJson().isBlank()) {
            Map<String, Object> rubric = objectMapper.readValue(assignment.getNormalizedRubricJson(), new TypeReference<>() {});
            List<Map<String, Object>> dimensions = objectMapper.convertValue(rubric.getOrDefault("dimensions", List.of()), new TypeReference<>() {});
            for (Map<String, Object> dimension : dimensions) {
                if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(dimension))) required.add(String.valueOf(dimension.get("name")));
            }
        }
        return required.stream().anyMatch(name -> rows.stream().noneMatch(row -> name.equals(String.valueOf(row.get("name")))
                && "completed".equals(row.get("manual_review_status"))));
    }

    /** 获取教师对某提交的最新复核记录 */
    @GetMapping("/{submissionId}")
    public ApiResponse<TTeacherReview> get(@PathVariable Long submissionId) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        TTeacherReview review = latestReview(submissionId);
        if (review == null) {
            throw BusinessException.notFound("教师批改记录不存在");
        }
        return ApiResponse.ok(review);
    }

    /** 查看某提交的全部教师复核历史，用于追溯谁在何时修改了分数、评语和报告 */
    @GetMapping("/{submissionId}/history")
    public ApiResponse<List<TTeacherReview>> history(@PathVariable Long submissionId) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        return ApiResponse.ok(reviewMapper.selectList(new LambdaQueryWrapper<TTeacherReview>()
                .eq(TTeacherReview::getSubmissionId, submissionId)
                .orderByDesc(TTeacherReview::getCreatedAt)
                .orderByDesc(TTeacherReview::getId)));
    }

    private TAiReport reportForReview(TSubmission submission) {
        if (submission.getCurrentReportId() != null) {
            TAiReport report = reportMapper.selectById(submission.getCurrentReportId());
            return report != null && submission.getId().equals(report.getSubmissionId()) ? report : null;
        }
        TAiReport report = reportMapper.selectOne(new LambdaQueryWrapper<TAiReport>()
                .eq(TAiReport::getSubmissionId, submission.getId())
                .orderByDesc(TAiReport::getCreatedAt)
                .orderByDesc(TAiReport::getId)
                .last("limit 1"));
        return report;
    }

    private TTeacherReview latestReview(Long submissionId) {
        return reviewMapper.selectOne(new LambdaQueryWrapper<TTeacherReview>()
                .eq(TTeacherReview::getSubmissionId, submissionId)
                .orderByDesc(TTeacherReview::getCreatedAt)
                .orderByDesc(TTeacherReview::getId)
                .last("limit 1"));
    }

    private BigDecimal scoreFromModifiedJson(String modifiedJson, BigDecimal fallback) {
        if (modifiedJson == null || modifiedJson.isBlank()) {
            return fallback;
        }
        try {
            List<Map<String, Object>> items = objectMapper.readValue(modifiedJson, new TypeReference<>() {
            });
            return items.stream()
                    .map(item -> new BigDecimal(item.getOrDefault("score", "0").toString()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        } catch (Exception ex) {
            return fallback;
        }
    }

    private boolean isPublished(Long submissionId) {
        TGradePublish publish = publishMapper.selectOne(new LambdaQueryWrapper<TGradePublish>()
                .eq(TGradePublish::getSubmissionId, submissionId)
                .eq(TGradePublish::getIsPublished, (byte) 1)
                .last("limit 1"));
        return publish != null;
    }

    private String finalMarkdown(String requested, String existing, String fallback) {
        if (requested != null) {
            return requested;
        }
        if (existing != null) {
            return existing;
        }
        return fallback;
    }

    public record ReviewRequest(BigDecimal finalScore, String finalComment, String modifiedJson, String modifiedMarkdown) {
    }

    public record BatchReviewRequest(Long assignmentId, List<Long> submissionIds, String finalComment) {}
    public record BatchReviewedItem(Long submissionId, Long reviewId, BigDecimal finalScore) {}
    public record BatchSkippedItem(Long submissionId, String reason) {}
    public record BatchReviewResult(List<BatchReviewedItem> reviewed, List<BatchSkippedItem> skipped) {}
}
