package com.rainexis.backend.service.business;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TGradePublish;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TTeacherReview;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.security.AuthContext;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 学生只使用已发布的成绩和绑定报告，不跟随教师侧正在评分的版本。 */
@Service
public class StudentGradeService {
    private final TGradePublishMapper publishMapper;
    private final TTeacherReviewMapper reviewMapper;
    private final TAiReportMapper reportMapper;
    private final AccessControlService accessControlService;

    public StudentGradeService(TGradePublishMapper publishMapper, TTeacherReviewMapper reviewMapper,
                               TAiReportMapper reportMapper, AccessControlService accessControlService) {
        this.publishMapper = publishMapper;
        this.reviewMapper = reviewMapper;
        this.reportMapper = reportMapper;
        this.accessControlService = accessControlService;
    }

    public Map<Long, TGradePublish> publishedBySubmission() {
        Map<Long, TGradePublish> result = new LinkedHashMap<>();
        publishMapper.selectList(studentPublications()).forEach(publish -> result.putIfAbsent(publish.getSubmissionId(), publish));
        return result;
    }

    public PublishedGrade byAssignment(Long assignmentId) {
        TGradePublish publish = publishMapper.selectOne(studentPublications()
                .eq(TGradePublish::getAssignmentId, assignmentId).last("limit 1"));
        if (publish == null) throw BusinessException.notFound("成绩尚未发布");
        return resolve(accessControlService.requireStudentOwnSubmission(publish.getSubmissionId()), publish);
    }

    public PublishedGrade bySubmission(Long submissionId) {
        TSubmission submission = accessControlService.requireStudentOwnSubmission(submissionId);
        TGradePublish publish = publishMapper.selectOne(studentPublications()
                .eq(TGradePublish::getSubmissionId, submissionId).last("limit 1"));
        if (publish == null) throw BusinessException.notFound("成绩尚未发布");
        return resolve(submission, publish);
    }

    private LambdaQueryWrapper<TGradePublish> studentPublications() {
        AuthContext.requireStudent();
        return new LambdaQueryWrapper<TGradePublish>().eq(TGradePublish::getStudentId, AuthContext.get().id())
                .eq(TGradePublish::getIsPublished, (byte) 1)
                .orderByDesc(TGradePublish::getPublishedAt, TGradePublish::getId);
    }

    private PublishedGrade resolve(TSubmission submission, TGradePublish publish) {
        if (!Objects.equals(submission.getAssignmentId(), publish.getAssignmentId())) {
            throw BusinessException.notFound("成绩尚未发布");
        }
        if (publish.getReportId() == null) return new PublishedGrade(submission, publish, null, null);
        TTeacherReview review = reviewMapper.selectById(publish.getReportId());
        PublishedGrade reviewedGrade = null;
        if (review != null && submission.getId().equals(review.getSubmissionId())
                && existedAtPublication(review.getCreatedAt(), publish)) {
            TAiReport reviewed = linkedReport(submission.getId(), review.getAiReportId());
            if (reviewed == null || existedAtPublication(reviewed.getCreatedAt(), publish)) {
                reviewedGrade = new PublishedGrade(submission, publish, review, reviewed);
                // A legacy report and a newer review can share an ID, including in the same second.
                boolean ambiguousBinding = !Objects.equals(submission.getCurrentReportId(), review.getAiReportId())
                        && (Objects.equals(submission.getCurrentReportId(), publish.getReportId())
                            || review.getCreatedAt().isEqual(publish.getPublishedAt()));
                if (!ambiguousBinding) return reviewedGrade;
            }
        }
        TAiReport legacy = linkedReport(submission.getId(), publish.getReportId());
        if (legacy != null && existedAtPublication(legacy.getCreatedAt(), publish)) {
            return new PublishedGrade(submission, publish, null, legacy);
        }
        return reviewedGrade == null ? new PublishedGrade(submission, publish, null, null) : reviewedGrade;
    }

    private boolean existedAtPublication(LocalDateTime createdAt, TGradePublish publish) {
        return createdAt != null && publish.getPublishedAt() != null && !createdAt.isAfter(publish.getPublishedAt());
    }

    private TAiReport linkedReport(Long submissionId, Long reportId) {
        if (reportId == null) return null;
        TAiReport report = reportMapper.selectById(reportId);
        return report != null && submissionId.equals(report.getSubmissionId()) ? report : null;
    }

    public record PublishedGrade(TSubmission submission, TGradePublish publish,
                                 TTeacherReview review, TAiReport report) {}
}
