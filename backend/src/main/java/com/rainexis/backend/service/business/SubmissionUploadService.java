package com.rainexis.backend.service.business;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TFile;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TUserMapper;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class SubmissionUploadService {
    private static final Set<String> LOCKED_STATUSES = Set.of(
            "scoring", "partial_scored", "pending_manual", "scored", "reviewed", "published", "failed");

    private final TSubmissionMapper submissionMapper;
    private final TProjectStructureMapper structureMapper;
    private final TUserMapper userMapper;
    private final FileStorageService fileStorageService;
    private final ZipStructureService zipStructureService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transaction;

    public SubmissionUploadService(TSubmissionMapper submissionMapper,
                                   TProjectStructureMapper structureMapper,
                                   TUserMapper userMapper,
                                   FileStorageService fileStorageService,
                                   ZipStructureService zipStructureService,
                                   ObjectMapper objectMapper,
                                   PlatformTransactionManager transactionManager) {
        this.submissionMapper = submissionMapper;
        this.structureMapper = structureMapper;
        this.userMapper = userMapper;
        this.fileStorageService = fileStorageService;
        this.zipStructureService = zipStructureService;
        this.objectMapper = objectMapper;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public TSubmission upload(TAssignment assignment, Long studentId, MultipartFile file,
                              LocalDateTime uploadTime, boolean late) {
        ensureSubmissionStillOpen(submissionMapper.selectList(submissions(assignment.getId(), studentId)
                .eq(TSubmission::getCurrent, true)));
        TUser student = userMapper.selectById(studentId);
        if (student == null) {
            throw BusinessException.notFound("学生账号不存在");
        }
        TFile staged = fileStorageService.stageSubmissionZip(file, studentId, student.getUsername(), student.getRealName());
        AtomicBoolean cleanupRegistered = new AtomicBoolean();
        try {
            ZipStructureService.StructureResult structure = null;
            BusinessException parseFailure = null;
            try {
                structure = zipStructureService.analyze(Path.of(staged.getFileUrl()), assignment.getLanguage(),
                        readConfig(assignment.getNormalizedRubricJson()), readConfig(assignment.getScoringScopeJson()),
                        assignment.getTitle() + " " + assignment.getCourseName() + " " + assignment.getDescription());
            } catch (BusinessException ex) {
                parseFailure = ex;
            } catch (Exception ex) {
                String message = ex.getMessage() == null || ex.getMessage().isBlank()
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                parseFailure = new BusinessException(500, "ZIP 解析失败: " + message);
            }

            ZipStructureService.StructureResult parsed = structure;
            TSubmission saved = transaction.execute(status -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) {
                            fileStorageService.discardSubmissionZip(staged);
                        }
                    }
                });
                cleanupRegistered.set(true);
                return saveAttempt(assignment, staged, uploadTime, late, parsed);
            });
            if (parseFailure != null) {
                throw parseFailure;
            }
            return saved;
        } finally {
            if (!cleanupRegistered.get()) {
                fileStorageService.discardSubmissionZip(staged);
            }
        }
    }

    private TSubmission saveAttempt(TAssignment assignment, TFile file, LocalDateTime uploadTime, boolean late,
                                    ZipStructureService.StructureResult parsed) {
        Long assignmentId = assignment.getId();
        Long studentId = file.getUploaderId();
        // Lock a row that already exists even when the student has never submitted this assignment.
        TUser student = userMapper.selectOne(new LambdaQueryWrapper<TUser>().select(TUser::getId)
                .eq(TUser::getId, studentId).last("FOR UPDATE"));
        if (student == null) {
            throw BusinessException.notFound("学生账号不存在");
        }
        List<TSubmission> current = submissionMapper.selectList(submissions(assignmentId, studentId)
                .eq(TSubmission::getCurrent, true).last("FOR UPDATE"));
        ensureSubmissionStillOpen(current);
        TSubmission latest = submissionMapper.selectOne(submissions(assignmentId, studentId)
                .select(TSubmission::getSubmissionVersion).isNotNull(TSubmission::getSubmissionVersion)
                .orderByDesc(TSubmission::getSubmissionVersion).last("LIMIT 1"));

        // A failed parse stays visible as an attempt, but only replaces another failed attempt.
        boolean makeCurrent = parsed != null || current.stream().allMatch(row -> "parse_failed".equals(row.getStatus()));
        if (makeCurrent && !current.isEmpty()) {
            submissionMapper.update(null, new LambdaUpdateWrapper<TSubmission>()
                    .in(TSubmission::getId, current.stream().map(TSubmission::getId).toList())
                    .set(TSubmission::getCurrent, false));
        }

        fileStorageService.registerSubmissionZip(file);
        TSubmission submission = new TSubmission();
        submission.setAssignmentId(assignmentId);
        submission.setStudentId(studentId);
        submission.setFileUrl(file.getFileUrl());
        submission.setFileName(file.getFileName());
        submission.setSubmissionVersion(latest == null ? 1 : latest.getSubmissionVersion() + 1);
        submission.setCurrent(makeCurrent);
        submission.setLanguage(parsed == null ? assignment.getLanguage() : parsed.language());
        submission.setUploadTime(uploadTime);
        submission.setLate(late);
        submission.setStatus(parsed == null ? "parse_failed" : "parsed");
        if (parsed != null) {
            submission.setFileCount(parsed.fileCount());
        }
        submissionMapper.insert(submission);
        if (parsed != null) {
            TProjectStructure structure = new TProjectStructure();
            structure.setSubmissionId(submission.getId());
            structure.setStructureJson(parsed.structureJson());
            structure.setLanguage(parsed.language());
            structure.setFileCount(parsed.fileCount());
            structure.setCreatedAt(LocalDateTime.now());
            structureMapper.insert(structure);
            submission.setProjectStructureId(structure.getId());
            submissionMapper.updateById(submission);
        }
        return submission;
    }

    private LambdaQueryWrapper<TSubmission> submissions(Long assignmentId, Long studentId) {
        return new LambdaQueryWrapper<TSubmission>().eq(TSubmission::getAssignmentId, assignmentId)
                .eq(TSubmission::getStudentId, studentId);
    }

    private void ensureSubmissionStillOpen(List<TSubmission> current) {
        if (current.stream().anyMatch(row -> row.getStatus() != null && LOCKED_STATUSES.contains(row.getStatus()))) {
            throw BusinessException.conflict("作业已进入评分阶段，不能再次提交");
        }
    }

    private Map<String, Object> readConfig(String json) throws JsonProcessingException {
        return json == null ? Map.of() : objectMapper.readValue(json, new TypeReference<>() {});
    }
}
