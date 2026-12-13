package com.rainexis.backend.controller.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.ApiResponse;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TGradePublish;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TTeacherReview;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.service.business.AccessControlService;
import com.rainexis.backend.service.business.RubricScoringPolicy;
import com.rainexis.backend.service.business.SemesterService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.transaction.annotation.Isolation;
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
    @Autowired(required = false)
    private TRubricMapper rubricMapper;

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

    /** 保存/更新教师复核结果（M02-R1: 严格校验人工评分范围、禁止未完成人工项保存、后端重算最终总分） */
    @PutMapping("/{submissionId}")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApiResponse<TTeacherReview> save(@PathVariable Long submissionId, @RequestBody ReviewRequest request) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        TSubmission submission = lockSubmission(submissionId);
        TAssignment assignment = accessControlService.requireAssignmentAccess(submission.getAssignmentId());
        semesterService.requireActive(assignment.getSemesterId());
        TGradePublish publication = activePublication(submissionId);
        boolean published = publication != null || "published".equals(submission.getStatus());
        TAiReport report;
        if (published) {
            if (request.aiReportId() == null || request.aiReportId().equals(submission.getCurrentReportId())) {
                throw BusinessException.conflict("成绩已发布，需撤回后才能修改复核");
            }
            report = reportMapper.latestRound(submissionId);
            if (!Boolean.TRUE.equals(submission.getCurrent()) || publication == null
                    || report == null || !request.aiReportId().equals(report.getId())
                    || report.getCreatedAt() == null || publication.getPublishedAt() == null
                    || report.getCreatedAt().isBefore(publication.getPublishedAt())
                    || !report.hasCompletedAutomaticStages()) {
                throw BusinessException.conflict("已发布成绩仅允许复核已完成自动评分的新一轮报告");
            }
            TTeacherReview publishedReview = publication.getReportId() == null ? null : reviewMapper.selectById(publication.getReportId());
            Long pinnedReportId = publishedReview != null && submissionId.equals(publishedReview.getSubmissionId())
                    && publishedReview.getCreatedAt() != null && !publishedReview.getCreatedAt().isAfter(publication.getPublishedAt())
                    && !publication.getReportId().equals(submission.getCurrentReportId())
                    ? publishedReview.getAiReportId() : publication.getReportId();
            if (report.getId().equals(pinnedReportId)) {
                throw BusinessException.conflict("已发布报告仅供查看");
            }
        } else {
            report = reportForReview(submission);
        }
        if (report == null) throw BusinessException.notFound("AI 报告不存在");
        if ("failed".equals(report.getAiProcessStatus())) {
            throw BusinessException.conflict("请先重试失败的 AI 过程性应用评分");
        }
        if (report.getAiProcessStatus() != null && !Set.of("success", "skipped").contains(report.getAiProcessStatus())) {
            throw BusinessException.conflict("AI 过程性应用尚未评分完成，暂不能保存复核");
        }
        if (request.aiReportId() != null && !request.aiReportId().equals(report.getId())) {
            throw BusinessException.conflict("评分报告已更新，请刷新后复核");
        }
        TTeacherReview previous = latestReview(submissionId, report.getId());
        String normalizedModifiedJson = request.modifiedJson();
        BigDecimal finalScore;
        boolean hasNonEmptyModifiedRows = hasNonEmptyJsonArray(request.modifiedJson());
        if (hasNonEmptyModifiedRows) {
            ValidatedScores validated = validateAndRecalculateModifiedScores(assignment, report, request.modifiedJson());
            finalScore = normalizeScore(validated.recalculatedTotal());
            normalizedModifiedJson = validated.normalizedJson();
        } else {
            String baseScores = report.getScoreDetailJson() == null || report.getScoreDetailJson().isBlank()
                    ? report.getScoreJson() : report.getScoreDetailJson();
            try {
                if (hasPendingManualScores(assignment, report, baseScores)) {
                    throw BusinessException.badRequest("存在未完成的人工评分项，请逐项填写人工评分后再保存");
                }
            } catch (BusinessException ex) {
                throw ex;
            } catch (Exception ex) {
                throw BusinessException.badRequest("评分明细或评分标准格式异常");
            }
            finalScore = normalizeScore(request.finalScore() == null ? report.getTotalScore() : request.finalScore());
            normalizedModifiedJson = (request.modifiedJson() != null && !request.modifiedJson().isBlank()) ? request.modifiedJson() : baseScores;
        }
        return ApiResponse.ok(persistReview(submission, report, finalScore, request.finalComment(),
                normalizedModifiedJson, finalMarkdown(request.modifiedMarkdown(),
                        previous == null ? null : previous.getModifiedMarkdown(), report.getReportMarkdown()), published));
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
            else if ("pending_manual".equals(submission.getStatus())) reason = "存在待人工评分项，请先完成手动评分";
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
            boolean isManualReport = "manual".equals(report.getModelName());
            boolean llmBlocked = report.getLlmStatus() != null && !"success".equals(report.getLlmStatus()) && !"skipped".equals(report.getLlmStatus()) && !isManualReport;
            boolean aiProcessBlocked = report.getAiProcessStatus() != null && !"success".equals(report.getAiProcessStatus()) && !"skipped".equals(report.getAiProcessStatus()) && !isManualReport;
            boolean reviewFlagged = "review_required".equals(report.getKeywordStatus()) || "review_required".equals(report.getReportStatus());
            if ("fallback-local".equalsIgnoreCase(report.getModelName()) || llmBlocked || aiProcessBlocked) {
                skipped.add(new BatchSkippedItem(submission.getId(), "模型评分未完成或为兜底结果，禁止批量采用"));
                continue;
            }
            if (reviewFlagged && !isManualReport) {
                skipped.add(new BatchSkippedItem(submission.getId(), "存在 AST 证据或评分范围待复核风险，请人工复核"));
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
            TTeacherReview review = persistReview(submission, report, score, comment, scores, report.getReportMarkdown(), false);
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
                                        String comment, String scores, String markdown, boolean published) {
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
        if (!published) {
            submission.setStatus("reviewed");
            submission.setCurrentScore(finalScore);
            submissionMapper.updateById(submission);
        }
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
        Set<String> required = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(row))) required.add(String.valueOf(row.get("name")).trim());
        }
        for (Map<String, Object> dimension : authoritativeRubricDimensions(assignment)) {
            if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(dimension))) {
                required.add(String.valueOf(dimension.get("name")).trim());
            }
        }
        return required.stream().anyMatch(name -> rows.stream().noneMatch(row -> name.equals(String.valueOf(row.get("name")).trim())
                && "completed".equals(row.get("manual_review_status"))
                && row.get("score") != null
                && !row.get("score").toString().isBlank()));
    }

    private List<Map<String, Object>> authoritativeRubricDimensions(TAssignment assignment) {
        String rubricJson = assignment == null ? null : assignment.getNormalizedRubricJson();
        if ((rubricJson == null || rubricJson.isBlank()) && rubricMapper != null && assignment != null && assignment.getId() != null) {
            TRubric active = rubricMapper.selectOne(new LambdaQueryWrapper<TRubric>()
                    .eq(TRubric::getAssignmentId, assignment.getId())
                    .eq(TRubric::getIsActive, (byte) 1)
                    .orderByDesc(TRubric::getRubricVersion)
                    .last("limit 1"));
            if (active != null) {
                rubricJson = active.getRubricJson();
            }
        }
        if (rubricJson == null || rubricJson.isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> rubric = objectMapper.readValue(rubricJson, new TypeReference<>() {});
            return objectMapper.convertValue(rubric.getOrDefault("dimensions", List.of()), new TypeReference<>() {});
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private ValidatedScores validateAndRecalculateModifiedScores(TAssignment assignment, TAiReport report, String modifiedJson) {
        List<Map<String, Object>> items;
        try {
            items = objectMapper.readValue(modifiedJson, new TypeReference<>() {});
        } catch (Exception ex) {
            throw BusinessException.badRequest("复核分项 JSON 格式无效");
        }
        if (items == null || items.isEmpty()) {
            throw BusinessException.badRequest("复核分项不能为空");
        }
        Map<String, BigDecimal> maxByName = new LinkedHashMap<>();
        Set<String> requiredManualNames = new LinkedHashSet<>();
        for (Map<String, Object> dim : authoritativeRubricDimensions(assignment)) {
            String name = String.valueOf(dim.getOrDefault("name", "")).trim();
            if (name.isBlank()) continue;
            BigDecimal max = parseOptionalDecimal(dim.getOrDefault("max_score", dim.get("weight")));
            if (max != null) maxByName.put(name, max);
            if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(dim))) {
                requiredManualNames.add(name);
            }
        }
        // Supplement from current report detail if assignment rubric was absent
        String reportDetail = report.getScoreDetailJson() == null || report.getScoreDetailJson().isBlank()
                ? report.getScoreJson() : report.getScoreDetailJson();
        if (reportDetail != null && !reportDetail.isBlank()) {
            try {
                List<Map<String, Object>> reportRows = objectMapper.readValue(reportDetail, new TypeReference<>() {});
                for (Map<String, Object> row : reportRows) {
                    String name = String.valueOf(row.getOrDefault("name", "")).trim();
                    if (name.isBlank()) continue;
                    maxByName.putIfAbsent(name, parseOptionalDecimal(row.getOrDefault("max_score", row.get("weight"))));
                    if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(row))) {
                        requiredManualNames.add(name);
                    }
                }
            } catch (Exception ignored) {}
        }

        List<Map<String, Object>> normalizedRows = new ArrayList<>();
        Set<String> scoredNames = new HashSet<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (Map<String, Object> raw : items) {
            Map<String, Object> row = new LinkedHashMap<>(raw);
            String name = String.valueOf(row.getOrDefault("name", "")).trim();
            String label = name.isBlank() ? "未命名维度" : name;
            Object scoreValue = row.get("score");
            if (scoreValue == null || scoreValue instanceof Boolean || scoreValue.toString().isBlank()) {
                throw BusinessException.badRequest("维度 [" + label + "] 缺少合法分值（未评分项不能留空）");
            }
            BigDecimal score;
            try {
                score = new BigDecimal(scoreValue.toString().trim());
            } catch (NumberFormatException ex) {
                throw BusinessException.badRequest("维度 [" + label + "] 分值必须是合法数字");
            }
            if (score.compareTo(BigDecimal.ZERO) < 0) {
                throw BusinessException.badRequest("维度 [" + label + "] 评分不能为负数");
            }
            BigDecimal maxScore = maxByName.get(name);
            if (maxScore == null) {
                maxScore = parseOptionalDecimal(row.getOrDefault("max_score", row.get("weight")));
            }
            if (maxScore != null && score.compareTo(maxScore.add(SCORE_TOLERANCE)) > 0) {
                throw BusinessException.badRequest("维度 [" + label + "] 评分 " + score + " 超出满分 " + maxScore);
            }
            BigDecimal quantized = score.setScale(2, RoundingMode.HALF_UP);
            row.put("score", quantized);
            if (maxScore != null) {
                row.put("max_score", maxScore.setScale(2, RoundingMode.HALF_UP));
            }
            boolean isManual = requiredManualNames.contains(name) || RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(row));
            if (isManual) {
                row.put("scoring_method", RubricScoringPolicy.MANUAL);
                row.put("manual_review_required", true);
                row.put("manual_review_status", "completed");
            }
            if (!name.isBlank()) {
                scoredNames.add(name);
            }
            sum = sum.add(quantized);
            normalizedRows.add(row);
        }
        List<String> missingManual = requiredManualNames.stream().filter(name -> !scoredNames.contains(name)).toList();
        if (!missingManual.isEmpty()) {
            throw BusinessException.badRequest("存在未完成的人工评分项: " + String.join("、", missingManual));
        }
        try {
            return new ValidatedScores(sum.setScale(2, RoundingMode.HALF_UP), objectMapper.writeValueAsString(normalizedRows));
        } catch (Exception ex) {
            throw new BusinessException(500, "复核分项序列化失败: " + ex.getMessage());
        }
    }

    private boolean hasNonEmptyJsonArray(String json) {
        if (json == null || json.isBlank()) return false;
        try {
            List<?> list = objectMapper.readValue(json, new TypeReference<>() {});
            return list != null && !list.isEmpty();
        } catch (Exception ex) {
            return true; // Let validateAndRecalculateModifiedScores report malformed JSON explicitly
        }
    }

    private BigDecimal parseOptionalDecimal(Object value) {
        if (value == null || value instanceof Boolean || value.toString().isBlank()) return null;
        try {
            return new BigDecimal(value.toString().trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private record ValidatedScores(BigDecimal recalculatedTotal, String normalizedJson) {}

    /** 获取教师对某提交的最新复核记录 */
    @GetMapping("/{submissionId}")
    public ApiResponse<TTeacherReview> get(@PathVariable Long submissionId, @RequestParam(required = false) Long aiReportId) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        TTeacherReview review = latestReview(submissionId, aiReportId);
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
                .orderByDesc(TAiReport::getCurrent)
                .orderByDesc(TAiReport::getRoundNo)
                .orderByDesc(TAiReport::getId)
                .last("limit 1"));
        return report;
    }

    private TTeacherReview latestReview(Long submissionId) {
        return latestReview(submissionId, null);
    }

    private TTeacherReview latestReview(Long submissionId, Long reportId) {
        return reviewMapper.selectOne(new LambdaQueryWrapper<TTeacherReview>()
                .eq(TTeacherReview::getSubmissionId, submissionId)
                .eq(reportId != null, TTeacherReview::getAiReportId, reportId)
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
            if (items == null || items.isEmpty()) {
                return fallback;
            }
            BigDecimal sum = BigDecimal.ZERO;
            for (Map<String, Object> item : items) {
                Object scoreValue = item.get("score");
                if (scoreValue == null || scoreValue instanceof Boolean || scoreValue.toString().isBlank()) {
                    throw BusinessException.badRequest("复核分项缺少合法分值");
                }
                sum = sum.add(new BigDecimal(scoreValue.toString().trim()));
            }
            return sum;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            return fallback;
        }
    }

    private boolean isPublished(Long submissionId) {
        return activePublication(submissionId) != null;
    }

    private TGradePublish activePublication(Long submissionId) {
        return publishMapper.selectOne(new LambdaQueryWrapper<TGradePublish>()
                .eq(TGradePublish::getSubmissionId, submissionId)
                .eq(TGradePublish::getIsPublished, (byte) 1)
                .orderByDesc(TGradePublish::getPublishedAt, TGradePublish::getId)
                .last("limit 1"));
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

    public record ReviewRequest(BigDecimal finalScore, String finalComment, String modifiedJson, String modifiedMarkdown,
                                Long aiReportId) {
        public ReviewRequest(BigDecimal finalScore, String finalComment, String modifiedJson, String modifiedMarkdown) {
            this(finalScore, finalComment, modifiedJson, modifiedMarkdown, null);
        }
    }

    public record BatchReviewRequest(Long assignmentId, List<Long> submissionIds, String finalComment) {}
    public record BatchReviewedItem(Long submissionId, Long reviewId, BigDecimal finalScore) {}
    public record BatchSkippedItem(Long submissionId, String reason) {}
    public record BatchReviewResult(List<BatchReviewedItem> reviewed, List<BatchSkippedItem> skipped) {}
}
