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
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.service.business.AccessControlService;
import com.rainexis.backend.service.business.RubricScoringPolicy;
import com.rainexis.backend.service.business.StudentGradeService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.annotation.Transactional;

/**
 * 成绩发布 API 控制器
 * 教师发布/撤回成绩，学生查看自己的成绩
 * 发布时会计算迟交扣分（allow_penalty 策略下）
 */
@RestController
@RequestMapping("/api/v1/grade-publish")
public class GradePublishApiController {
    private final TGradePublishMapper publishMapper;
    private final TSubmissionMapper submissionMapper;
    private final TAssignmentMapper assignmentMapper;
    private final TTeacherReviewMapper reviewMapper;
    private final TAiReportMapper reportMapper;
    private final AccessControlService accessControlService;
    private final StudentGradeService studentGradeService;
    @Autowired(required = false)
    private ObjectMapper objectMapper;
    @Autowired(required = false)
    private TRubricMapper rubricMapper;

    public GradePublishApiController(TGradePublishMapper publishMapper,
                                     TSubmissionMapper submissionMapper,
                                     TAssignmentMapper assignmentMapper,
                                     TTeacherReviewMapper reviewMapper,
                                     TAiReportMapper reportMapper,
                                     AccessControlService accessControlService,
                                     StudentGradeService studentGradeService) {
        this.publishMapper = publishMapper;
        this.submissionMapper = submissionMapper;
        this.assignmentMapper = assignmentMapper;
        this.reviewMapper = reviewMapper;
        this.reportMapper = reportMapper;
        this.accessControlService = accessControlService;
        this.studentGradeService = studentGradeService;
    }

    /** 批量发布成绩（需先完成教师复核，需 CSRF Token） */
    @PostMapping("/push")
    @Transactional
    public ApiResponse<List<TGradePublish>> push(@RequestBody PushRequest request) {
        AuthContext.requireTeacher();
        if (request == null || request.submissionIds() == null || request.submissionIds().isEmpty()) {
            throw BusinessException.badRequest("请选择待推送成绩");
        }
        List<TGradePublish> result = new ArrayList<>();
        for (Long submissionId : request.submissionIds()) {
            TSubmission submission = accessControlService.requireTeacherSubmissionAccess(submissionId);
            TTeacherReview review = latestReview(submissionId);
            if (review == null) {
                throw BusinessException.conflict("请先完成教师复核后再发布成绩");
            }
            result.add(publishSubmission(submission, review));
        }
        return ApiResponse.ok(result);
    }

    /** 按当前作业一键推送所有已复核成绩（教师班级/作业维度，需 CSRF Token） */
    @PostMapping("/push-all")
    @Transactional
    public ApiResponse<List<TGradePublish>> pushAll(@RequestBody PushAllRequest request) {
        AuthContext.requireTeacher();
        if (request == null || request.assignmentId() == null) {
            throw BusinessException.badRequest("请选择作业");
        }
        accessControlService.requireAssignmentAccess(request.assignmentId());
        List<TSubmission> submissions = submissionMapper.selectList(new LambdaQueryWrapper<TSubmission>()
                .eq(TSubmission::getAssignmentId, request.assignmentId())
                .eq(TSubmission::getCurrent, true)
                .orderByAsc(TSubmission::getStudentId));
        List<TGradePublish> result = new ArrayList<>();
        for (TSubmission submission : submissions.stream().filter(accessControlService::canTeacherAccessSubmission).toList()) {
            TTeacherReview review = latestReview(submission.getId());
            if (review != null) {
                result.add(publishSubmission(submission, review));
            }
        }
        if (result.isEmpty()) {
            throw BusinessException.conflict("当前作业没有可推送的已复核成绩");
        }
        return ApiResponse.ok(result);
    }

    /** 撤回已发布的成绩 */
    @PostMapping("/retract/{id}")
    @Transactional
    public ApiResponse<TGradePublish> retract(@PathVariable Long id) {
        AuthContext.requireTeacher();
        TGradePublish publish = publishMapper.selectById(id);
        if (publish == null) {
            throw BusinessException.notFound("发布记录不存在");
        }
        accessControlService.requireTeacherSubmissionAccess(publish.getSubmissionId());
        publish.setIsPublished((byte) 2);
        publishMapper.updateById(publish);
        TSubmission submission = submissionMapper.selectById(publish.getSubmissionId());
        if (submission != null) {
            submission.setStatus("reviewed");
            submissionMapper.updateById(submission);
        }
        return ApiResponse.ok(publish);
    }

    /** 学生查看自己在某次作业中的已发布成绩 */
    @GetMapping("/my-grade/{assignmentId}")
    public ApiResponse<Map<String, Object>> myGrade(@PathVariable Long assignmentId) {
        StudentGradeService.PublishedGrade grade = studentGradeService.byAssignment(assignmentId);
        TSubmission submission = grade.submission();
        Map<String, Object> studentSubmission = new LinkedHashMap<>();
        studentSubmission.put("id", submission.getId());
        studentSubmission.put("assignmentId", submission.getAssignmentId());
        studentSubmission.put("studentId", submission.getStudentId());
        studentSubmission.put("fileName", submission.getFileName());
        studentSubmission.put("submissionVersion", submission.getSubmissionVersion());
        studentSubmission.put("uploadTime", submission.getUploadTime());
        studentSubmission.put("late", submission.getLate());
        studentSubmission.put("status", "published");
        studentSubmission.put("currentScore", grade.publish().getFinalScore());
        studentSubmission.put("currentReportId", grade.report() == null ? null : grade.report().getId());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("publish", grade.publish());
        payload.put("submission", studentSubmission);
        payload.put("teacherReview", grade.review() == null ? "" : grade.review());
        payload.put("aiReport", grade.report());
        return ApiResponse.ok(payload);
    }

    private TTeacherReview latestReview(Long submissionId) {
        return reviewMapper.selectOne(new LambdaQueryWrapper<TTeacherReview>()
                .eq(TTeacherReview::getSubmissionId, submissionId)
                .orderByDesc(TTeacherReview::getCreatedAt)
                .orderByDesc(TTeacherReview::getId)
                .last("limit 1"));
    }

    private TAiReport resolvePublishedReport(TSubmission submission, TTeacherReview review) {
        Long submissionId = submission.getId();
        if (review != null && review.getAiReportId() != null) {
            TAiReport reviewed = reportMapper.selectById(review.getAiReportId());
            if (reviewed != null && submissionId.equals(reviewed.getSubmissionId())) {
                return reviewed;
            }
        }
        return currentReport(submission);
    }

    private TAiReport currentReport(TSubmission submission) {
        Long submissionId = submission.getId();
        if (submission.getCurrentReportId() != null) {
            TAiReport current = reportMapper.selectById(submission.getCurrentReportId());
            if (current != null && submissionId.equals(current.getSubmissionId())) {
                return current;
            }
        }
        TAiReport report = reportMapper.selectOne(new LambdaQueryWrapper<TAiReport>()
                .eq(TAiReport::getSubmissionId, submissionId)
                .orderByDesc(TAiReport::getCurrent)
                .orderByDesc(TAiReport::getRoundNo)
                .orderByDesc(TAiReport::getId)
                .last("limit 1"));
        if (report == null) {
            throw BusinessException.notFound("AI 报告不存在");
        }
        return report;
    }

    private TGradePublish publishSubmission(TSubmission submission, TTeacherReview review) {
        TAiReport report = resolvePublishedReport(submission, review);
        ensureManualDimensionsCompleted(submission, report, review);
        BigDecimal score = finalPublishedScore(review.getFinalScore(), submission);
        TGradePublish publish = publishMapper.selectOne(new LambdaQueryWrapper<TGradePublish>()
                .eq(TGradePublish::getSubmissionId, submission.getId())
                .last("limit 1"));
        if (publish == null) {
            publish = new TGradePublish();
            publish.setSubmissionId(submission.getId());
            publish.setAssignmentId(submission.getAssignmentId());
            publish.setStudentId(submission.getStudentId());
        }
        publish.setFinalScore(score);
        publish.setReportId(review.getId());
        publish.setIsPublished((byte) 1);
        publish.setPublishedAt(LocalDateTime.now());
        if (publish.getId() == null) {
            publishMapper.insert(publish);
        } else {
            publishMapper.updateById(publish);
        }
        submission.setStatus("published");
        submissionMapper.updateById(submission);
        return publish;
    }

    private void ensureManualDimensionsCompleted(TSubmission submission, TAiReport report, TTeacherReview review) {
        if (review == null || review.getFinalScore() == null) {
            throw BusinessException.conflict("教师复核总分缺失，不能发布成绩");
        }
        ObjectMapper mapper = this.objectMapper != null ? this.objectMapper : new ObjectMapper();
        TAssignment assignment = assignmentMapper.selectById(submission.getAssignmentId());
        Set<String> requiredManual = new LinkedHashSet<>();
        String rubricJson = assignment == null ? null : assignment.getNormalizedRubricJson();
        if ((rubricJson == null || rubricJson.isBlank()) && rubricMapper != null && assignment != null) {
            TRubric active = rubricMapper.selectOne(new LambdaQueryWrapper<TRubric>()
                    .eq(TRubric::getAssignmentId, assignment.getId())
                    .eq(TRubric::getIsActive, (byte) 1)
                    .orderByDesc(TRubric::getRubricVersion)
                    .last("limit 1"));
            if (active != null) {
                rubricJson = active.getRubricJson();
            }
        }
        if (rubricJson != null && !rubricJson.isBlank()) {
            try {
                Map<String, Object> rubric = mapper.readValue(rubricJson, new TypeReference<>() {});
                List<Map<String, Object>> dims = mapper.convertValue(rubric.getOrDefault("dimensions", List.of()), new TypeReference<>() {});
                for (Map<String, Object> dim : dims) {
                    if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(dim))) {
                        String name = String.valueOf(dim.getOrDefault("name", "")).trim();
                        if (!name.isBlank()) requiredManual.add(name);
                    }
                }
            } catch (Exception ignored) {}
        }
        if (requiredManual.isEmpty()) {
            return;
        }
        if (report != null && "manual".equals(report.getModelName())) {
            return;
        }
        String scoreJson = review.getModifiedJson();
        if (scoreJson == null || scoreJson.isBlank()) {
            throw BusinessException.conflict("存在未完成的人工评分项，不能发布成绩");
        }
        try {
            List<Map<String, Object>> rows = mapper.readValue(scoreJson, new TypeReference<>() {});
            for (String requiredName : requiredManual) {
                boolean completed = rows.stream().anyMatch(row -> requiredName.equals(String.valueOf(row.getOrDefault("name", "")).trim())
                        && "completed".equals(row.get("manual_review_status"))
                        && row.get("score") != null
                        && !row.get("score").toString().isBlank());
                if (!completed) {
                    throw BusinessException.conflict("存在未完成的人工评分项 [" + requiredName + "]，不能发布成绩");
                }
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BusinessException.conflict("教师复核评分明细格式异常，不能发布成绩");
        }
    }

    private BigDecimal finalPublishedScore(BigDecimal reviewScore, TSubmission submission) {
        if (reviewScore == null) {
            throw BusinessException.conflict("教师复核总分缺失，不能发布成绩");
        }
        if (!Boolean.TRUE.equals(submission.getLate())) {
            return reviewScore;
        }
        TAssignment assignment = assignmentMapper.selectById(submission.getAssignmentId());
        if (assignment == null || !"allow_penalty".equals(assignment.getLatePolicy())) {
            return reviewScore;
        }
        int percent = assignment.getLatePenaltyPercent() == null ? 0 : assignment.getLatePenaltyPercent();
        if (percent <= 0) {
            return reviewScore;
        }
        BigDecimal multiplier = BigDecimal.valueOf(100 - Math.min(percent, 100))
                .divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP);
        return reviewScore.multiply(multiplier).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
    }

    public record PushRequest(List<Long> submissionIds) {
    }

    public record PushAllRequest(Long assignmentId) {
    }
}
