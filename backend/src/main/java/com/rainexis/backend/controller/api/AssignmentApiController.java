package com.rainexis.backend.controller.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rainexis.backend.common.ApiResponse;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TAiTask;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TRubricTemplateItem;
import com.rainexis.backend.entity.TRubricTemplate;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.entity.TUser;
import com.rainexis.backend.mapper.TAiLogMapper;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TAiTaskMapper;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TGradePublishMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricDimensionItemMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TRubricTemplateItemMapper;
import com.rainexis.backend.mapper.TRubricTemplateMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import com.rainexis.backend.mapper.TTeacherReviewMapper;
import com.rainexis.backend.mapper.TUserMapper;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import com.rainexis.backend.service.business.AccessControlService;
import com.rainexis.backend.service.business.AssignmentClassService;
import com.rainexis.backend.service.business.AssignmentDownloadService;
import com.rainexis.backend.service.business.RubricDimensionItemService;
import com.rainexis.backend.service.business.RubricTemplateStructureService;
import com.rainexis.backend.service.business.RubricScoringPolicy;
import com.rainexis.backend.service.business.ScoringScopeService;
import com.rainexis.backend.service.business.ScoreSheetExportService;
import com.rainexis.backend.service.business.SemesterService;
import com.rainexis.backend.service.business.SubmissionCleanupService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.dao.DuplicateKeyException;

/**
 * 作业管理 API 控制器
 * 教师：创建/编辑/发布作业、查看提交统计
 * 学生：查看本班已发布的作业列表
 */
@RestController
@RequestMapping("/api/v1/assignments")
public class AssignmentApiController {
    private final TAssignmentMapper assignmentMapper;
    private final TSubmissionMapper submissionMapper;
    private final TUserMapper userMapper;
    private final TProjectStructureMapper structureMapper;
    private final TAiTaskMapper taskMapper;
    private final TAiLogMapper logMapper;
    private final TAiReportMapper reportMapper;
    private final TTeacherReviewMapper reviewMapper;
    private final TGradePublishMapper publishMapper;
    private final TRubricMapper rubricMapper;
    private final TRubricDimensionItemMapper rubricDimensionItemMapper;
    private final TRubricTemplateItemMapper templateItemMapper;
    private final TRubricTemplateMapper templateMapper;
    private final AccessControlService accessControlService;
    private final AssignmentClassService assignmentClassService;
    private final AssignmentDownloadService assignmentDownloadService;
    private final RubricDimensionItemService dimensionItemService;
    private final ScoreSheetExportService scoreSheetExportService;
    private final SemesterService semesterService;
    private final SubmissionCleanupService submissionCleanupService;
    private final ObjectMapper objectMapper;
    private final RubricTemplateStructureService templateStructureService;

    public AssignmentApiController(TAssignmentMapper assignmentMapper,
                                   TSubmissionMapper submissionMapper,
                                   TUserMapper userMapper,
                                   TProjectStructureMapper structureMapper,
                                   TAiTaskMapper taskMapper,
                                   TAiLogMapper logMapper,
                                   TAiReportMapper reportMapper,
                                   TTeacherReviewMapper reviewMapper,
                                   TGradePublishMapper publishMapper,
                                   TRubricMapper rubricMapper,
                                   TRubricDimensionItemMapper rubricDimensionItemMapper,
                                   TRubricTemplateItemMapper templateItemMapper, TRubricTemplateMapper templateMapper,
                                   AccessControlService accessControlService,
                                   AssignmentClassService assignmentClassService,
                                   AssignmentDownloadService assignmentDownloadService,
                                   RubricDimensionItemService dimensionItemService,
                                   ScoreSheetExportService scoreSheetExportService,
                                   SemesterService semesterService,
                                   SubmissionCleanupService submissionCleanupService,
                                   ObjectMapper objectMapper, RubricTemplateStructureService templateStructureService) {
        this.assignmentMapper = assignmentMapper;
        this.submissionMapper = submissionMapper;
        this.userMapper = userMapper;
        this.structureMapper = structureMapper;
        this.taskMapper = taskMapper;
        this.logMapper = logMapper;
        this.reportMapper = reportMapper;
        this.reviewMapper = reviewMapper;
        this.publishMapper = publishMapper;
        this.rubricMapper = rubricMapper;
        this.rubricDimensionItemMapper = rubricDimensionItemMapper;
        this.templateItemMapper = templateItemMapper;
        this.templateMapper = templateMapper;
        this.accessControlService = accessControlService;
        this.assignmentClassService = assignmentClassService;
        this.assignmentDownloadService = assignmentDownloadService;
        this.dimensionItemService = dimensionItemService;
        this.scoreSheetExportService = scoreSheetExportService;
        this.semesterService = semesterService;
        this.submissionCleanupService = submissionCleanupService;
        this.objectMapper = objectMapper;
        this.templateStructureService = templateStructureService;
    }

    @GetMapping("/my-classes")
    public ApiResponse<List<String>> myClasses() {
        AuthContext.requireTeacher();
        return ApiResponse.ok(assignmentClassService.managedClassNames(AuthContext.get()));
    }

    @GetMapping
    public ApiResponse<List<TAssignment>> list(@RequestParam(name = "class_id", required = false) String classId,
                                               @RequestParam(name = "semesterId", required = false) Long semesterId) {
        AuthUser current = AuthContext.get();
        Long resolvedSemesterId = semesterId == null ? semesterService.current().getId() : semesterId;
        if (current.isStudent()) {
            List<TAssignment> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>()
                    .eq(TAssignment::getStatus, "published")
                    .eq(TAssignment::getSemesterId, resolvedSemesterId)
                    .orderByDesc(TAssignment::getCreatedAt));
            return ApiResponse.ok(assignmentClassService.attachClassNames(assignments.stream()
                    .filter(assignment -> assignmentClassService.includesClass(assignment, current.className()))
                    .filter(assignment -> !Boolean.TRUE.equals(assignment.getTeacherReleaseRequired()))
                    .filter(this::studentCanSeeAssignment)
                    .toList()));
        }
        List<TAssignment> assignments = assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>()
                .eq(TAssignment::getSemesterId, resolvedSemesterId)
                .orderByDesc(TAssignment::getCreatedAt));
        if (!"admin".equals(current.role())) {
            assignments = assignments.stream()
                    .filter(assignment -> "published".equals(assignment.getStatus()))
                    .filter(assignment -> assignmentClassService.teacherCanAccess(assignment, current))
                    .toList();
        }
        for (var assignment : assignments) {
            if (Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())) {
                List<String> used = assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, assignment.getId()))
                        .stream().map(TAssignment::getClassName).toList();
                assignment.setReleasableClassNames(assignmentClassService.ownClassNames(assignment, current).stream().filter(name -> !used.contains(name)).toList());
            }
        }
        return ApiResponse.ok(assignmentClassService.attachClassNames(assignments));
    }

    /** 创建作业 */
    @PostMapping
    @Transactional
    public ApiResponse<TAssignment> create(@RequestBody AssignmentRequest request) {
        AuthContext.requireAdmin();
        if (request.title() == null || request.title().isBlank()) {
            throw BusinessException.badRequest("作业标题不能为空");
        }
        List<String> classNames = requestClassNames(request);
        if (classNames.isEmpty() && !Boolean.TRUE.equals(request.teacherReleaseRequired())) {
            throw BusinessException.badRequest("请选择至少一个发布班级");
        }
        TAssignment assignment = new TAssignment();
        assignment.setTitle(request.title());
        assignment.setCourseName(cleanText(request.courseName()));
        assignment.setDescription(request.description());
        String targetLanguage = ScoringScopeService.normalizeLanguage(request.language());
        if (!targetLanguage.isBlank() && !java.util.Set.of("auto", "mixed", "java", "javascript", "python", "c", "cpp").contains(targetLanguage)) throw BusinessException.badRequest("作业目标语言无效");
        assignment.setLanguage(targetLanguage.isBlank() ? null : targetLanguage);
        try { assignment.setScoringScopeJson(objectMapper.writeValueAsString(ScoringScopeService.configuration(request.targetLanguages(), request.excludedPaths(), request.starterPaths()))); }
        catch (BusinessException ex) { throw ex; }
        catch (Exception ex) { throw BusinessException.badRequest("评分范围配置格式不正确"); }
        assignment.setClassName(String.join(",", classNames));
        assignment.setTeacherId(AuthContext.get().id());
        assignment.setSemesterId(semesterService.current().getId());
        assignment.setTeacherReleaseRequired(Boolean.TRUE.equals(request.teacherReleaseRequired()));
        assignment.setStartTime(request.startTime());
        assignment.setEndTime(request.endTime());
        assignment.setLatePolicy(latePolicy(request.latePolicy()));
        assignment.setLatePenaltyPercent(latePenaltyPercent(request.latePenaltyPercent()));
        List<TRubricTemplateItem> selectedTemplateItems = applyTemplateSelection(assignment, request);
        if (request.published() && selectedTemplateItems.isEmpty()) {
            throw BusinessException.badRequest("发布作业前请选择管理员发布的评分模板和评分点");
        }
        assignment.setStatus(request.published() ? "published" : "draft");
        assignment.setCreatedAt(LocalDateTime.now());
        assignmentMapper.insert(assignment);
        assignmentClassService.replaceClasses(assignment.getId(), classNames);
        persistTemplateDimensionItems(assignment.getId(), selectedTemplateItems);
        if (request.published()) releaseOwnClasses(assignment, request.ownClassRelease());
        return ApiResponse.ok(assignmentClassService.attachClassNames(assignment));
    }

    @PutMapping("/{id}")
    @Transactional
    public ApiResponse<TAssignment> update(@PathVariable Long id, @RequestBody AssignmentRequest request) {
        AuthContext.requireAdmin();
        TAssignment assignment = accessControlService.requireAssignmentOwner(id);
        semesterService.requireActive(assignment.getSemesterId());
        if (assignment.getParentAssignmentId() != null) {
            throw BusinessException.forbidden("班级子作业沿用总任务内容和评分标准，只能通过调整时间修改发布时间和截止时间");
        }
        if ("published".equals(assignment.getStatus())) {
            if (request == null || request.title() == null || request.title().isBlank()) {
                throw BusinessException.badRequest("作业标题不能为空");
            }
            assignment.setTitle(request.title().trim());
            assignment.setCourseName(cleanText(request == null ? null : request.courseName()));
            assignment.setDescription(request == null ? null : request.description());
            assignmentMapper.updateById(assignment);
            return ApiResponse.ok(assignmentClassService.attachClassNames(assignment));
        }
        if (request == null || request.title() == null || request.title().isBlank()) {
            throw BusinessException.badRequest("作业标题不能为空");
        }
        List<String> classNames = requestClassNames(request);
        if (classNames.isEmpty() && !Boolean.TRUE.equals(request.teacherReleaseRequired())) {
            throw BusinessException.badRequest("请选择至少一个发布班级");
        }
        assignment.setTitle(request.title());
        assignment.setTeacherReleaseRequired(Boolean.TRUE.equals(request.teacherReleaseRequired()));
        assignment.setCourseName(cleanText(request.courseName()));
        assignment.setDescription(request.description());
        String targetLanguage = ScoringScopeService.normalizeLanguage(request.language());
        if (!targetLanguage.isBlank() && !java.util.Set.of("auto", "mixed", "java", "javascript", "python", "c", "cpp").contains(targetLanguage)) throw BusinessException.badRequest("作业目标语言无效");
        assignment.setLanguage(targetLanguage.isBlank() ? null : targetLanguage);
        try { assignment.setScoringScopeJson(objectMapper.writeValueAsString(ScoringScopeService.configuration(request.targetLanguages(), request.excludedPaths(), request.starterPaths()))); }
        catch (BusinessException ex) { throw ex; }
        catch (Exception ex) { throw BusinessException.badRequest("评分范围配置格式不正确"); }
        assignment.setClassName(String.join(",", classNames));
        assignment.setStartTime(request.startTime());
        assignment.setEndTime(request.endTime());
        assignment.setLatePolicy(latePolicy(request.latePolicy()));
        assignment.setLatePenaltyPercent(latePenaltyPercent(request.latePenaltyPercent()));
        List<TRubricTemplateItem> selectedTemplateItems = applyTemplateSelection(assignment, request);
        if (request.published() && selectedTemplateItems.isEmpty()) {
            throw BusinessException.badRequest("发布作业前请选择管理员发布的评分模板和评分点");
        }
        assignment.setStatus(request.published() ? "published" : "draft");
        assignmentMapper.updateById(assignment);
        assignmentClassService.replaceClasses(assignment.getId(), classNames);
        persistTemplateDimensionItems(assignment.getId(), selectedTemplateItems);
        if (request.published()) releaseOwnClasses(assignment, request.ownClassRelease());
        return ApiResponse.ok(assignmentClassService.attachClassNames(assignment));
    }

    @PatchMapping("/{id}/enable-ai-process")
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public ApiResponse<TAssignment> enableAiProcess(@PathVariable Long id) {
        TAssignment authorized = accessControlService.requireAssignmentAccess(id);
        semesterService.requireActive(authorized.getSemesterId());
        if (Boolean.TRUE.equals(authorized.getTeacherReleaseRequired())
                || (!AuthContext.get().isAdmin() && assignmentClassService.ownClassNames(authorized, AuthContext.get()).isEmpty())) {
            throw BusinessException.forbidden("仅可切换自己负责的班级作业评分方式");
        }
        TAssignment assignment = assignmentMapper.selectOne(new LambdaQueryWrapper<TAssignment>()
                .eq(TAssignment::getId, id).last("FOR UPDATE"));
        if (assignment == null || !hasSelectedRubric(assignment)) {
            throw BusinessException.conflict("该作业缺少可编辑的评分标准快照");
        }
        if (rubricMapper.exists(new LambdaQueryWrapper<TRubric>()
                .eq(TRubric::getAssignmentId, id).eq(TRubric::getIsActive, (byte) 1))) {
            throw BusinessException.conflict("该作业仍使用独立的旧评分标准，请先由管理员核对当前规则");
        }
        if (taskMapper.selectCount(new LambdaQueryWrapper<TAiTask>().eq(TAiTask::getAssignmentId, id)
                .in(TAiTask::getStatus, List.of("pending", "queued", "running", "callback_pending"))) > 0) {
            throw BusinessException.conflict("请等待本作业正在进行的评分和回调结束");
        }
        try {
            JsonNode snapshot = objectMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .readTree(assignment.getNormalizedRubricJson());
            if (!(snapshot instanceof ObjectNode rubric) || !rubric.path("dimensions").isArray()) {
                throw BusinessException.conflict("评分标准快照格式无效");
            }
            boolean changed = false;
            BigDecimal auto = BigDecimal.ZERO;
            BigDecimal manual = BigDecimal.ZERO;
            for (JsonNode item : rubric.path("dimensions")) {
                if (!(item instanceof ObjectNode dimension)) {
                    throw BusinessException.conflict("评分项格式无效");
                }
                Map<String, Object> values = objectMapper.convertValue(dimension, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                String name = dimension.path("name").asText();
                if (!name.contains("系统交互") && RubricScoringPolicy.isAiProcessDimension(values)) {
                    changed |= !RubricScoringPolicy.AI.equals(dimension.path("scoring_method").asText())
                            || dimension.has("manual_review_required") || dimension.has("manual_review_reason");
                    dimension.put("scoring_method", RubricScoringPolicy.AI);
                    dimension.remove(List.of("manual_review_required", "manual_review_reason"));
                }
                JsonNode max = dimension.hasNonNull("max_score") ? dimension.get("max_score") : dimension.get("weight");
                if (max == null) throw BusinessException.conflict("评分项缺少满分");
                BigDecimal value = new BigDecimal(max.asText());
                String method = RubricScoringPolicy.method(dimension.path("scoring_method").asText(), name);
                if (RubricScoringPolicy.MANUAL.equals(method)
                        || (dimension.path("scoring_method").asText().isBlank() && dimension.path("manual_review_required").asBoolean())) {
                    manual = manual.add(value);
                } else {
                    auto = auto.add(value);
                }
            }
            if (changed) {
                rubric.put("auto_max_score", auto);
                rubric.put("manual_max_score", manual);
                assignment.setNormalizedRubricJson(objectMapper.writeValueAsString(rubric));
                assignmentMapper.updateById(assignment);
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw BusinessException.conflict("无法读取本作业评分标准快照");
        }
        return ApiResponse.ok(assignmentClassService.attachClassNames(assignment));
    }

    private boolean hasSelectedRubric(TAssignment assignment) {
        return assignment.getNormalizedRubricJson() != null && !assignment.getNormalizedRubricJson().isBlank();
    }

    /** 发布作业（变为学生可见） */
    @PatchMapping("/{id}/publish")
    @Transactional
    public ApiResponse<TAssignment> publish(@PathVariable Long id, @RequestBody(required = false) OwnClassReleaseRequest ownClassRelease) {
        AuthContext.requireAdmin();
        TAssignment assignment = accessControlService.requireAssignmentOwner(id);
        semesterService.requireActive(assignment.getSemesterId());
        if ("published".equals(assignment.getStatus()) && ownClassRelease != null && ownClassRelease.classNames() != null && !ownClassRelease.classNames().isEmpty()) {
            throw BusinessException.conflict("总任务已下发，请使用“发布到本班”单独发布");
        }
        if (assignment.getNormalizedRubricJson() == null || assignment.getNormalizedRubricJson().isBlank()) {
            throw BusinessException.badRequest("发布作业前请选择管理员发布的评分模板和评分点");
        }
        if (assignmentClassService.classNames(assignment).isEmpty() && !Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())) {
            throw BusinessException.badRequest("发布作业前请选择至少一个班级");
        }
        assignment.setStatus("published");
        assignmentMapper.updateById(assignment);
        releaseOwnClasses(assignment, ownClassRelease);
        return ApiResponse.ok(assignmentClassService.attachClassNames(assignment));
    }

    /** 删除作业及其关联数据 */
    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable Long id) {
        AuthContext.requireAdmin();
        TAssignment assignment = accessControlService.requireAssignmentOwner(id);
        semesterService.requireActive(assignment.getSemesterId());
        if (assignmentMapper.selectCount(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id)) > 0) {
            throw BusinessException.conflict("总任务已有班级作业，请先处理班级作业后再删除总任务");
        }
        long activeTaskCount = taskMapper.selectCount(new LambdaQueryWrapper<com.rainexis.backend.entity.TAiTask>()
                .eq(com.rainexis.backend.entity.TAiTask::getAssignmentId, id)
                .in(com.rainexis.backend.entity.TAiTask::getStatus, "pending", "running"));
        if (activeTaskCount > 0) {
            throw BusinessException.conflict("作业存在进行中的 AI 评分任务，请先结束评分后再删除");
        }
        List<TSubmission> submissions = submissionMapper.selectList(new LambdaQueryWrapper<TSubmission>()
                .eq(TSubmission::getAssignmentId, id));
        for (TSubmission submission : submissions) {
            submissionCleanupService.deleteStoredFile(submission.getFileUrl());
        }
        List<Long> submissionIds = submissions.stream().map(TSubmission::getId).toList();
        if (!submissionIds.isEmpty()) {
            publishMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TGradePublish>()
                    .in(com.rainexis.backend.entity.TGradePublish::getSubmissionId, submissionIds));
            reviewMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TTeacherReview>()
                    .in(com.rainexis.backend.entity.TTeacherReview::getSubmissionId, submissionIds));
            reportMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TAiReport>()
                    .in(com.rainexis.backend.entity.TAiReport::getSubmissionId, submissionIds));
            structureMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TProjectStructure>()
                    .in(com.rainexis.backend.entity.TProjectStructure::getSubmissionId, submissionIds));
            logMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TAiLog>()
                    .in(com.rainexis.backend.entity.TAiLog::getSubmissionId, submissionIds));
            submissionMapper.delete(new LambdaQueryWrapper<TSubmission>().in(TSubmission::getId, submissionIds));
        }
        taskMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TAiTask>()
                .eq(com.rainexis.backend.entity.TAiTask::getAssignmentId, id));
        rubricDimensionItemMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TRubricDimensionItem>()
                .eq(com.rainexis.backend.entity.TRubricDimensionItem::getAssignmentId, id));
        rubricMapper.delete(new LambdaQueryWrapper<com.rainexis.backend.entity.TRubric>()
                .eq(com.rainexis.backend.entity.TRubric::getAssignmentId, id));
        assignmentClassService.replaceClasses(id, List.of());
        assignmentMapper.deleteById(id);
        return ApiResponse.ok(Map.of("deleted", true, "assignmentId", id, "submissionCount", submissions.size()));
    }

    /** 获取作业提交统计（学生总数、已提交、已评分、已复核、已发布等） */
    @GetMapping("/{id}/stats")
    public ApiResponse<Map<String, Object>> stats(@PathVariable Long id) {
        AuthContext.requireTeacher();
        TAssignment assignment = accessControlService.requireAssignmentAccess(id);
        List<String> visibleClasses = Boolean.TRUE.equals(assignment.getTeacherReleaseRequired()) && AuthContext.get().isAdmin()
                ? globalProgressClasses(assignment, assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id)))
                : assignmentClassService.visibleClassNames(assignment, AuthContext.get());
        String className = visibleClasses.isEmpty() ? "" : String.join(",", visibleClasses);
        LambdaQueryWrapper<TUser> studentQuery = new LambdaQueryWrapper<TUser>()
                .eq(TUser::getRole, "student");
        if (!visibleClasses.isEmpty()) {
            studentQuery.in(TUser::getClassName, visibleClasses);
        } else if (!"admin".equals(AuthContext.get().role())) {
            studentQuery.eq(TUser::getId, -1);
        }
        long studentTotal = userMapper.selectCount(studentQuery);
        List<Long> statisticsAssignmentIds = Boolean.TRUE.equals(assignment.getTeacherReleaseRequired())
                ? assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id)).stream()
                    .filter(value -> assignmentClassService.teacherCanAccess(value, AuthContext.get())).map(TAssignment::getId).toList()
                : List.of(id);
        List<TSubmission> currentSubmissions = submissionMapper.selectList(new LambdaQueryWrapper<TSubmission>()
                .in(TSubmission::getAssignmentId, statisticsAssignmentIds.isEmpty() ? List.of(-1L) : statisticsAssignmentIds)
                .eq(TSubmission::getCurrent, true))
                .stream()
                .filter(accessControlService::canTeacherAccessSubmission)
                .toList();
        long submitted = currentSubmissions.size();
        long scored = currentSubmissions.stream().filter(submission -> List.of("scored", "reviewed", "published").contains(submission.getStatus())).count();
        long reviewed = currentSubmissions.stream().filter(submission -> List.of("reviewed", "published").contains(submission.getStatus())).count();
        long published = currentSubmissions.stream().filter(submission -> "published".equals(submission.getStatus())).count();
        long parseFailed = currentSubmissions.stream().filter(submission -> "parse_failed".equals(submission.getStatus())).count();
        long unsubmitted = Math.max(0, studentTotal - submitted);
        return ApiResponse.ok(Map.of(
                "assignmentId", id,
                "className", className == null ? "" : className,
                "studentTotal", studentTotal,
                "submitted", submitted,
                "unsubmitted", unsubmitted,
                "scored", scored,
                "reviewed", reviewed,
                "published", published,
                "parseFailed", parseFailed
        ));
    }

    @GetMapping("/{id}/download-all")
    public ResponseEntity<StreamingResponseBody> downloadAll(@PathVariable Long id) {
        AuthContext.requireTeacher();
        TAssignment assignment = accessControlService.requireAssignmentAccess(id);
        return downloadZip(id, visibleStudentIds(assignment, false));
    }

    @GetMapping("/{id}/download-selected")
    public ResponseEntity<StreamingResponseBody> downloadSelected(@PathVariable Long id, @RequestParam String studentIds) {
        AuthContext.requireTeacher();
        TAssignment assignment = accessControlService.requireAssignmentAccess(id);
        List<Long> ids = List.of(studentIds.split(",")).stream()
                .filter(value -> !value.isBlank())
                .map(Long::valueOf)
                .toList();
        if (ids.isEmpty()) {
            throw BusinessException.badRequest("请选择学生");
        }
        List<Long> visibleStudentIds = visibleStudentIds(assignment, true);
        if (!visibleStudentIds.containsAll(ids)) {
            throw BusinessException.forbidden("只能下载可访问班级的学生提交");
        }
        return downloadZip(id, ids);
    }

    @GetMapping("/{id}/download-reports")
    public ResponseEntity<StreamingResponseBody> downloadReports(@PathVariable Long id,
                                                                 @RequestParam(required = false) String studentIds) {
        AuthContext.requireTeacher();
        TAssignment assignment = accessControlService.requireAssignmentAccess(id);
        List<Long> ids = parseVisibleStudentIds(assignment, studentIds);
        StreamingResponseBody body = output -> assignmentDownloadService.writeReportsZip(id, ids, output);
        return streamZip(assignmentDownloadService.reportsFilename(id), body);
    }

    @GetMapping("/{id}/download-codes")
    public ResponseEntity<StreamingResponseBody> downloadCodes(@PathVariable Long id,
                                                               @RequestParam(required = false) String studentIds) {
        AuthContext.requireTeacher();
        TAssignment assignment = accessControlService.requireAssignmentAccess(id);
        List<Long> ids = parseVisibleStudentIds(assignment, studentIds);
        StreamingResponseBody body = output -> assignmentDownloadService.writeCodesZip(id, ids, output);
        return streamZip(assignmentDownloadService.codesFilename(id), body);
    }

    @GetMapping("/{id}/score-sheet")
    public ResponseEntity<byte[]> scoreSheet(@PathVariable Long id) {
        AuthContext.requireTeacher();
        TAssignment assignment = accessControlService.requireAssignmentAccess(id);
        ScoreSheetExportService.ExcelFile excel = scoreSheetExportService.exportAssignment(assignment);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(excel.filename(), StandardCharsets.UTF_8)
                        .build()
                        .toString())
                .body(excel.bytes());
    }

    private ResponseEntity<StreamingResponseBody> downloadZip(Long assignmentId, List<Long> studentIds) {
        String filename = assignmentDownloadService.filename(assignmentId);
        StreamingResponseBody body = output -> assignmentDownloadService.writeZip(assignmentId, studentIds, output);
        return streamZip(filename, body);
    }

    private ResponseEntity<StreamingResponseBody> streamZip(String filename, StreamingResponseBody body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(filename, StandardCharsets.UTF_8)
                        .build()
                .toString())
                .body(body);
    }

    private List<Long> parseVisibleStudentIds(TAssignment assignment, String studentIds) {
        if (studentIds == null || studentIds.isBlank()) {
            return visibleStudentIds(assignment, false);
        }
        List<Long> ids = List.of(studentIds.split(",")).stream()
                .filter(value -> !value.isBlank())
                .map(Long::valueOf)
                .toList();
        if (ids.isEmpty()) {
            throw BusinessException.badRequest("请选择学生");
        }
        List<Long> visibleStudentIds = visibleStudentIds(assignment, true);
        if (!visibleStudentIds.containsAll(ids)) {
            throw BusinessException.forbidden("只能下载可访问班级的学生提交");
        }
        return ids;
    }

    private String latePolicy(String value) {
        if (value == null || value.isBlank()) {
            return "forbid";
        }
        if (!List.of("forbid", "allow_mark", "allow_penalty").contains(value)) {
            throw BusinessException.badRequest("迟交策略无效");
        }
        return value;
    }

    private boolean studentCanSeeAssignment(TAssignment assignment) {
        if (assignment.getStartTime() != null && LocalDateTime.now().isBefore(assignment.getStartTime())) return false;
        if (assignment.getEndTime() == null || !LocalDateTime.now().isAfter(assignment.getEndTime())) {
            return true;
        }
        return !"forbid".equals(latePolicy(assignment.getLatePolicy()));
    }

    private Integer latePenaltyPercent(Integer value) {
        int percent = value == null ? 0 : value;
        if (percent < 0 || percent > 100) {
            throw BusinessException.badRequest("迟交扣分比例必须在 0-100 之间");
        }
        return percent;
    }

    private String cleanText(String value) {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        return text.isEmpty() ? null : text;
    }

    private List<TRubricTemplateItem> applyTemplateSelection(TAssignment assignment, AssignmentRequest request) {
        if (request.rubricTemplateId() == null && (request.selectedRubricItemIds() == null || request.selectedRubricItemIds().isEmpty())) {
            assignment.setRubricTemplateId(null);
            assignment.setSelectedRubricItemIds(null);
            assignment.setNormalizedRubricJson(null);
            return List.of();
        }
        if (request.rubricTemplateId() == null || request.selectedRubricItemIds() == null || request.selectedRubricItemIds().isEmpty()) {
            throw BusinessException.badRequest("请选择评分模板和至少一个评分点");
        }
        List<TRubricTemplateItem> available = templateItemMapper.selectList(new LambdaQueryWrapper<TRubricTemplateItem>()
                .eq(TRubricTemplateItem::getTemplateId, request.rubricTemplateId())
                .eq(TRubricTemplateItem::getEnabled, (byte) 1)
                .orderByAsc(TRubricTemplateItem::getDimensionOrder)
                .orderByAsc(TRubricTemplateItem::getPointOrder));
        if (request.selectedRubricItemIds().stream().anyMatch(id -> available.stream().noneMatch(item -> item.getId().equals(id)))) {
            throw BusinessException.badRequest("评分模板中存在无效或停用的评分点");
        }
        TRubricTemplate selectedTemplate = templateMapper.selectById(request.rubricTemplateId());
        for (TRubricTemplateItem item : available) if ((item.getTargetLanguage() == null || item.getTargetLanguage().isBlank()) && selectedTemplate != null) item.setTargetLanguage(selectedTemplate.getTargetLanguage());
        List<TRubricTemplateItem> selected = templateStructureService.normalize(available).stream()
                .filter(item -> item.getLegacyItemIds().stream().anyMatch(request.selectedRubricItemIds()::contains)).toList();
        try {
            assignment.setRubricTemplateId(request.rubricTemplateId());
            assignment.setSelectedRubricItemIds(objectMapper.writeValueAsString(request.selectedRubricItemIds()));
            assignment.setNormalizedRubricJson(objectMapper.writeValueAsString(normalizedRubric(selected)));
            return selected;
        } catch (Exception ex) {
            throw new BusinessException(500, "评分模板归一化失败: " + ex.getMessage());
        }
    }

    private void persistTemplateDimensionItems(Long assignmentId, List<TRubricTemplateItem> selectedTemplateItems) {
        if (selectedTemplateItems == null || selectedTemplateItems.isEmpty()) {
            dimensionItemService.clearAssignmentTemplateItems(assignmentId);
            return;
        }
        dimensionItemService.replaceAssignmentTemplateItems(assignmentId, selectedTemplateItems);
    }

    private List<String> requestClassNames(AssignmentRequest request) {
        List<String> classNames = assignmentClassService.normalize(request.classNames());
        if (!classNames.isEmpty()) {
            return classNames;
        }
        return assignmentClassService.parseLegacyClassName(request.className());
    }

    private List<Long> visibleStudentIds(TAssignment assignment, boolean requireClassLimit) {
        List<String> visibleClasses = assignmentClassService.visibleClassNames(assignment, AuthContext.get());
        if (visibleClasses.isEmpty() && "admin".equals(AuthContext.get().role()) && !requireClassLimit) {
            return List.of();
        }
        LambdaQueryWrapper<TUser> query = new LambdaQueryWrapper<TUser>()
                .eq(TUser::getRole, "student");
        if (!visibleClasses.isEmpty()) {
            query.in(TUser::getClassName, visibleClasses);
        } else {
            query.eq(TUser::getId, -1);
        }
        return userMapper.selectList(query).stream()
                .map(TUser::getId)
                .toList();
    }

    private Map<String, Object> normalizedRubric(List<TRubricTemplateItem> selected) {
        BigDecimal total = selected.stream()
                .map(TRubricTemplateItem::getPointScore)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (total.compareTo(BigDecimal.ZERO) <= 0) {
            throw BusinessException.badRequest("勾选评分点原始总分必须大于 0");
        }
        List<Map<String, Object>> dimensions = new ArrayList<>();
        BigDecimal normalizedSum = BigDecimal.ZERO;
        java.util.Set<String> dimensionNames = new java.util.HashSet<>();
        for (int i = 0; i < selected.size(); i++) {
            TRubricTemplateItem item = selected.get(i);
            BigDecimal maxScore = i == selected.size() - 1
                    ? BigDecimal.valueOf(100).subtract(normalizedSum)
                    : item.getPointScore().multiply(BigDecimal.valueOf(100)).divide(total, 2, RoundingMode.HALF_UP);
            normalizedSum = normalizedSum.add(maxScore);
            TRubricTemplateItem normalizedItem = new TRubricTemplateItem();
            org.springframework.beans.BeanUtils.copyProperties(item, normalizedItem);
            List<Map<String, Object>> scaledBands = new ArrayList<>();
            for (var original : templateStructureService.bands(item)) {
                Map<String, Object> band = new LinkedHashMap<>(original);
                for (String key : List.of("score_min", "score_max")) band.put(key, new BigDecimal(String.valueOf(original.get(key)))
                        .multiply(maxScore).divide(item.getPointScore(), 2, RoundingMode.HALF_UP));
                scaledBands.add(band);
            }
            normalizedItem.setPointScore(maxScore);
            try { normalizedItem.setScoreBandsJson(objectMapper.writeValueAsString(scaledBands)); }
            catch (Exception ex) { throw BusinessException.badRequest("评分档位归一化失败"); }
            templateStructureService.prepare(normalizedItem);
            Map<String, Object> dimension = new LinkedHashMap<>();
            String baseName = item.getDimensionName() + " - " + item.getPointName();
            String name = selected.stream().filter(other -> (other.getDimensionName() + " - " + other.getPointName()).equals(baseName)).count() > 1
                    ? baseName + " [" + (item.getTargetLanguage() == null || item.getTargetLanguage().isBlank() ? "继承作业" : item.getTargetLanguage()) + "]" : baseName;
            if (!dimensionNames.add(name)) { name += " #" + (i + 1); dimensionNames.add(name); }
            dimension.put("name", name);
            dimension.put("original_score", item.getPointScore());
            dimension.put("weight", maxScore);
            dimension.put("max_score", maxScore);
            dimension.put("criteria", normalizedItem.getCriteria());
            dimension.put("scoring_method", normalizedItem.getScoringMethod());
            if (item.getTargetLanguage() != null && !item.getTargetLanguage().isBlank()) dimension.put("target_language", item.getTargetLanguage());
            dimension.put("scoring_bands", scaledBands);
            if (isManualReviewItem(normalizedItem)) {
                dimension.put("manual_review_required", true);
                dimension.put("manual_review_reason", RubricScoringPolicy.isAiProcessText(name)
                        ? "AI过程性应用需由教师结合学生提交的 AI 交互记录手动评分，系统不调用大模型自动打分。"
                        : "系统交互性需要教师结合运行输入输出效果手动评分。");
            }
            dimension.put("items", List.of(Map.of(
                    "name", item.getPointName(),
                    "original_score", item.getPointScore(),
                    "max_score", maxScore,
                    "criteria", normalizedItem.getCriteria() == null ? "" : normalizedItem.getCriteria()
            )));
            dimensions.add(dimension);
        }
        BigDecimal manualMaxScore = dimensions.stream()
                .filter(d -> RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(d)))
                .map(d -> new BigDecimal(String.valueOf(d.getOrDefault("max_score", 0))))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal autoMaxScore = BigDecimal.valueOf(100).subtract(manualMaxScore).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rubric_name", "归一化评分标准");
        result.put("total_score", 100);
        result.put("auto_max_score", autoMaxScore);
        result.put("manual_max_score", manualMaxScore);
        result.put("normalization_formula", "归一化满分 = 原始满分 / 勾选项原始满分之和 × 100");
        result.put("dimensions", dimensions);
        return result;
    }

    private boolean isManualReviewItem(TRubricTemplateItem item) {
        return RubricScoringPolicy.MANUAL.equals(item.getScoringMethod());
    }

    public record AssignmentRequest(String title, String courseName, String description, String language, String className, List<String> classNames,
                                    LocalDateTime startTime,
                                    LocalDateTime endTime, String latePolicy, Integer latePenaltyPercent, boolean published,
                                    Long rubricTemplateId, List<Long> selectedRubricItemIds, Boolean teacherReleaseRequired,
                                    OwnClassReleaseRequest ownClassRelease, List<String> targetLanguages, List<String> excludedPaths, List<String> starterPaths) {
    }

    public record OwnClassReleaseRequest(List<String> classNames, LocalDateTime startTime, LocalDateTime endTime) {}

    private void releaseOwnClasses(TAssignment master, OwnClassReleaseRequest request) {
        if (request == null || request.classNames() == null || request.classNames().isEmpty()) return;
        if (!Boolean.TRUE.equals(master.getTeacherReleaseRequired())) {
            throw BusinessException.badRequest("只有总任务支持同时发布本人负责班级");
        }
        createClassAssignments(master, request);
    }

    private List<TAssignment> createClassAssignments(TAssignment master, OwnClassReleaseRequest request) {
        List<String> selected = assignmentClassService.normalize(request.classNames());
        if (selected.isEmpty()) throw BusinessException.badRequest("请选择本人负责班级");
        List<String> allowed = assignmentClassService.ownClassNames(master, AuthContext.get());
        if (!allowed.containsAll(selected)) throw BusinessException.forbidden("只能发布自己负责的班级");
        validateSchedule(request.startTime(), request.endTime());
        return selected.stream()
                .map(className -> createClassAssignment(master, new ClassReleaseRequest(className, request.startTime(), request.endTime())))
                .toList();
    }

    @PostMapping("/{id}/class-release")
    @Transactional
    public ApiResponse<TAssignment> releaseClass(@PathVariable Long id, @RequestBody ClassReleaseRequest request) {
        TAssignment master = requirePublishedMaster(id);
        if (request == null || !assignmentClassService.ownClassNames(master, AuthContext.get()).contains(request.className())) {
            throw BusinessException.forbidden("只能发布自己负责的班级");
        }
        validateSchedule(request.startTime(), request.endTime());
        return ApiResponse.ok(createClassAssignment(master, request));
    }

    @PostMapping("/{id}/class-releases")
    @Transactional
    public ApiResponse<List<TAssignment>> releaseClasses(@PathVariable Long id, @RequestBody OwnClassReleaseRequest request) {
        return ApiResponse.ok(createClassAssignments(requirePublishedMaster(id), request));
    }

    private TAssignment requirePublishedMaster(Long id) {
        TAssignment master = accessControlService.requireAssignmentAccess(id);
        semesterService.requireActive(master.getSemesterId());
        if (!Boolean.TRUE.equals(master.getTeacherReleaseRequired()) || master.getParentAssignmentId() != null || !"published".equals(master.getStatus())) {
            throw BusinessException.badRequest("只能从已下发的总任务发布班级作业");
        }
        return master;
    }

    private TAssignment createClassAssignment(TAssignment master, ClassReleaseRequest request) {
        TAssignment child = new TAssignment();
        child.setTitle(master.getTitle());
        child.setCourseName(master.getCourseName());
        child.setDescription(master.getDescription());
        child.setLanguage(master.getLanguage());
        child.setScoringScopeJson(master.getScoringScopeJson());
        child.setParentAssignmentId(master.getId());
        child.setTeacherReleaseRequired(false);
        child.setClassName(request.className());
        child.setTeacherId(AuthContext.get().id());
        child.setSemesterId(master.getSemesterId());
        child.setStartTime(request.startTime());
        child.setEndTime(request.endTime());
        child.setLatePolicy(master.getLatePolicy());
        child.setLatePenaltyPercent(master.getLatePenaltyPercent());
        child.setRubricTemplateId(master.getRubricTemplateId());
        child.setSelectedRubricItemIds(master.getSelectedRubricItemIds());
        child.setNormalizedRubricJson(master.getNormalizedRubricJson());
        child.setStatus("published");
        child.setCreatedAt(LocalDateTime.now());
        try { assignmentMapper.insert(child); }
        catch (DuplicateKeyException ex) { throw BusinessException.conflict("这个班级已经发布过该任务，请刷新查看"); }
        assignmentClassService.replaceClasses(child.getId(), List.of(request.className()));
        dimensionItemService.copyAssignmentTemplateItems(master.getId(), child.getId());
        return assignmentClassService.attachClassNames(child);
    }

    @PutMapping("/{id}/class-schedule")
    public ApiResponse<TAssignment> updateClassSchedule(@PathVariable Long id, @RequestBody ClassReleaseRequest request) {
        TAssignment child = accessControlService.requireAssignmentAccess(id);
        semesterService.requireActive(child.getSemesterId());
        if (child.getParentAssignmentId() == null || assignmentClassService.ownClassNames(child, AuthContext.get()).isEmpty()) {
            throw BusinessException.forbidden("只能调整本班班级作业时间");
        }
        if (request == null) throw BusinessException.badRequest("请填写本班作业时间");
        validateSchedule(request.startTime(), request.endTime());
        child.setStartTime(request.startTime());
        child.setEndTime(request.endTime());
        assignmentMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<TAssignment>()
                .eq(TAssignment::getId, id).set(TAssignment::getStartTime, request.startTime()).set(TAssignment::getEndTime, request.endTime()));
        return ApiResponse.ok(assignmentClassService.attachClassNames(child));
    }

    @GetMapping("/{id}/class-releases")
    public ApiResponse<List<Map<String, Object>>> classReleases(@PathVariable Long id) {
        AuthContext.requireAdmin();
        TAssignment master = accessControlService.requireAssignmentAccess(id);
        List<TAssignment> children = assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id));
        return ApiResponse.ok(releaseRows(globalProgressClasses(master, children), children));
    }

    @GetMapping("/{id}/my-class-releases")
    public ApiResponse<List<Map<String, Object>>> myClassReleases(@PathVariable Long id) {
        TAssignment master = accessControlService.requireAssignmentAccess(id);
        List<TAssignment> children = assignmentMapper.selectList(new LambdaQueryWrapper<TAssignment>().eq(TAssignment::getParentAssignmentId, id));
        return ApiResponse.ok(releaseRows(assignmentClassService.ownClassNames(master, AuthContext.get()), children));
    }

    @GetMapping("/{id}")
    public ApiResponse<TAssignment> detail(@PathVariable Long id) {
        return ApiResponse.ok(accessControlService.requireAssignmentAccess(id));
    }

    private List<String> globalProgressClasses(TAssignment master, List<TAssignment> children) {
        var names = new java.util.LinkedHashSet<>(assignmentClassService.classNames(master));
        names.addAll(assignmentClassService.allManagedClassNames());
        List<Long> enrolled = semesterService.studentIds(master.getSemesterId());
        if (!enrolled.isEmpty()) {
            userMapper.selectList(new LambdaQueryWrapper<TUser>().eq(TUser::getRole, "student").in(TUser::getId, enrolled))
                    .stream().map(TUser::getClassName).filter(value -> value != null && !value.isBlank()).forEach(names::add);
        }
        children.stream().map(TAssignment::getClassName).filter(value -> value != null && !value.isBlank()).forEach(names::add);
        return names.stream().sorted().toList();
    }

    private List<Map<String, Object>> releaseRows(List<String> classes, List<TAssignment> children) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String name : classes) {
            TAssignment child = children.stream().filter(value -> name.equals(value.getClassName())).findFirst().orElse(null);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("className", name);
            row.put("status", child == null ? "pending" : "published");
            row.put("assignmentId", child == null ? null : child.getId());
            row.put("startTime", child == null ? null : child.getStartTime());
            row.put("endTime", child == null ? null : child.getEndTime());
            var teacher = child == null ? null : userMapper.selectById(child.getTeacherId());
            row.put("teacherName", teacher == null ? "" : teacher.getRealName());
            row.put("submitted", child == null ? 0 : submissionMapper.selectCount(new LambdaQueryWrapper<TSubmission>()
                    .eq(TSubmission::getAssignmentId, child.getId()).eq(TSubmission::getCurrent, true)));
            rows.add(row);
        }
        return rows;
    }

    private void validateSchedule(LocalDateTime start, LocalDateTime end) {
        if (end == null || !end.isAfter(start == null ? LocalDateTime.now() : start)) {
            throw BusinessException.badRequest("截止时间必须晚于开始时间；立即发布时必须晚于当前时间");
        }
    }

    public record ClassReleaseRequest(String className, LocalDateTime startTime, LocalDateTime endTime) {}
}
