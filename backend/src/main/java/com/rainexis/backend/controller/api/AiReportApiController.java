package com.rainexis.backend.controller.api;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rainexis.backend.common.ApiResponse;
import com.rainexis.backend.common.BusinessException;
import com.rainexis.backend.entity.TAssignment;
import com.rainexis.backend.entity.TAiCallUsage;
import com.rainexis.backend.entity.TAiReport;
import com.rainexis.backend.entity.TProjectStructure;
import com.rainexis.backend.entity.TRubric;
import com.rainexis.backend.entity.TSubmission;
import com.rainexis.backend.mapper.TAssignmentMapper;
import com.rainexis.backend.mapper.TAiCallUsageMapper;
import com.rainexis.backend.mapper.TAiCallUsageMapper.TokenQuotaGroup;
import com.rainexis.backend.mapper.TAiReportMapper;
import com.rainexis.backend.mapper.TProjectStructureMapper;
import com.rainexis.backend.mapper.TRubricMapper;
import com.rainexis.backend.mapper.TSubmissionMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.RequestParam;
import com.rainexis.backend.security.AuthContext;
import com.rainexis.backend.security.AuthUser;
import com.rainexis.backend.service.business.AccessControlService;
import com.rainexis.backend.service.business.RubricScoringPolicy;
import com.rainexis.backend.service.business.RuntimeConfigService;
import com.rainexis.backend.service.business.StudentGradeService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.transaction.annotation.Transactional;

/**
 * AI 评分报告 API 控制器
 * 教师和学生都可以查看评分报告（各自有权限限制）
 */
@RestController
@RequestMapping("/api/v1/ai-reports")
public class AiReportApiController {
    private final TAiReportMapper reportMapper;
    private final TSubmissionMapper submissionMapper;
    private final TAssignmentMapper assignmentMapper;
    private final AccessControlService accessControlService;
    private final long deepSeekTokenQuota;
    private final String localModel;
    private final RuntimeConfigService runtimeConfigService;
    private final ObjectMapper objectMapper;
    private final TAiCallUsageMapper callUsageMapper;
    private final StudentGradeService studentGradeService;
    @Autowired(required = false)
    private TProjectStructureMapper structureMapper;
    @Autowired(required = false)
    private TRubricMapper rubricMapper;

    public AiReportApiController(TAiReportMapper reportMapper,
                                 TAiCallUsageMapper callUsageMapper,
                                 StudentGradeService studentGradeService,
                                 TSubmissionMapper submissionMapper,
                                 TAssignmentMapper assignmentMapper,
                                 AccessControlService accessControlService,
                                 @Value("${app.ai.deepseek-token-quota}") long deepSeekTokenQuota,
                                 @Value("${app.ai.local-model}") String localModel,
                                 RuntimeConfigService runtimeConfigService,
                                 ObjectMapper objectMapper) {
        this.reportMapper = reportMapper;
        this.callUsageMapper = callUsageMapper;
        this.studentGradeService = studentGradeService;
        this.submissionMapper = submissionMapper;
        this.assignmentMapper = assignmentMapper;
        this.accessControlService = accessControlService;
        this.deepSeekTokenQuota = deepSeekTokenQuota;
        this.localModel = localModel;
        this.runtimeConfigService = runtimeConfigService;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/{submissionId}")
    public ApiResponse<TAiReport> teacherReport(@PathVariable Long submissionId,
                                                @RequestParam(defaultValue = "false") boolean latestRound) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        if (latestRound) {
            TAiReport report = reportMapper.latestRound(submissionId);
            if (report != null) return ApiResponse.ok(report);
        }
        return ApiResponse.ok(latestReport(submissionId));
    }

    /** 教师查看某份提交的 AI 交互参考材料与人工评分维度配置。 */
    @GetMapping("/{submissionId}/reference-materials")
    public ApiResponse<Map<String, Object>> referenceMaterials(@PathVariable Long submissionId) {
        AuthContext.requireTeacher();
        TSubmission submission = accessControlService.requireTeacherSubmissionAccess(submissionId);
        Map<String, Object> aiProcess = Map.of();
        if (structureMapper != null && submission.getProjectStructureId() != null) {
            TProjectStructure structure = structureMapper.selectById(submission.getProjectStructureId());
            if (structure != null && structure.getStructureJson() != null && !structure.getStructureJson().isBlank()) {
                try {
                    Map<String, Object> parsed = objectMapper.readValue(structure.getStructureJson(), new TypeReference<>() {});
                    if (parsed.get("ai_process") instanceof Map<?, ?> map) {
                        aiProcess = objectMapper.convertValue(map, new TypeReference<>() {});
                    }
                } catch (Exception ignored) {
                    aiProcess = Map.of();
                }
            }
        }
        int totalFiles = aiProcess.get("total_json_files") instanceof Number n ? n.intValue() : 0;
        int validFiles = aiProcess.get("valid_json_files") instanceof Number n ? n.intValue() : 0;
        int messageCount = aiProcess.get("message_count") instanceof Number n ? n.intValue() : 0;
        int recordCount = aiProcess.get("record_count") instanceof Number n ? n.intValue() : messageCount;
        List<Map<String, Object>> materials = new ArrayList<>();
        Set<String> materialStatuses = new HashSet<>();
        if (aiProcess.get("files") instanceof List<?> storedFiles) {
            for (Object item : storedFiles) {
                if (!(item instanceof Map<?, ?> file)) continue;
                Map<String, Object> summary = new LinkedHashMap<>();
                for (String key : List.of("path", "size", "encoding", "status", "valid_json", "record_count", "message_count", "conversation_preview", "evidence_omitted")) {
                    if (file.containsKey(key)) summary.put(key, file.get(key));
                }
                materialStatuses.add(String.valueOf(file.get("status")));
                materials.add(summary);
            }
        }
        boolean submitted = Boolean.TRUE.equals(aiProcess.get("submitted")) || totalFiles > 0;
        String status;
        String notice;
        if (Boolean.TRUE.equals(aiProcess.get("read_error"))) {
            status = "read_error";
            notice = "原始 ZIP 读取失败或已不可用，请检查附件存储";
        } else if (!submitted || totalFiles <= 0) {
            boolean scanned = aiProcess.get("parser_version") instanceof Number n && n.intValue() == 2;
            status = scanned ? "not_submitted" : "uncertain";
            notice = scanned ? "未检测到 AI 过程 JSON，请核对本作业的缺交规则" : "旧版识别结果无法确认缺交，请重新读取原始提交包";
        } else if (validFiles <= 0 && materialStatuses.contains("too_large")) {
            status = "too_large";
            notice = "存在候选 JSON，但超过大小、深度或扫描限制";
        } else if (validFiles <= 0) {
            status = "corrupted";
            notice = "检测到 " + totalFiles + " 个 AI 交互 JSON 文件，但均无法解析，请核查原始材料";
        } else if (validFiles < totalFiles || recordCount == 0) {
            status = "incomplete";
            notice = "发现 " + totalFiles + " 个候选 JSON，已解析 " + validFiles + " 个，识别 " + recordCount + " 条过程记录，材料待核查";
        } else {
            status = "valid";
            notice = "解析 " + validFiles + " 个 AI 过程 JSON，识别 " + recordCount + " 条过程记录";
        }
        Map<String, Object> aiInteraction = new LinkedHashMap<>();
        aiInteraction.put("submitted", submitted);
        aiInteraction.put("status", status);
        aiInteraction.put("notice", notice);
        aiInteraction.put("totalJsonFiles", totalFiles);
        aiInteraction.put("validJsonFiles", validFiles);
        aiInteraction.put("messageCount", messageCount);
        aiInteraction.put("recordCount", recordCount);
        aiInteraction.put("files", materials);

        TAssignment assignment = assignmentMapper.selectById(submission.getAssignmentId());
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
        BigDecimal autoMaxScore = BigDecimal.ZERO;
        BigDecimal manualMaxScore = BigDecimal.ZERO;
        List<Map<String, Object>> manualDimensions = new ArrayList<>();
        if (rubricJson != null && !rubricJson.isBlank()) {
            try {
                Map<String, Object> rubric = objectMapper.readValue(rubricJson, new TypeReference<>() {});
                List<Map<String, Object>> dims = objectMapper.convertValue(rubric.getOrDefault("dimensions", List.of()), new TypeReference<>() {});
                for (Map<String, Object> dim : dims) {
                    BigDecimal max = decimal(dim.getOrDefault("max_score", dim.getOrDefault("weight", 0)));
                    if (RubricScoringPolicy.MANUAL.equals(RubricScoringPolicy.method(dim))) {
                        manualMaxScore = manualMaxScore.add(max);
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("name", dim.get("name"));
                        m.put("max_score", max);
                        m.put("criteria", dim.getOrDefault("criteria", ""));
                        m.put("scoring_bands", dim.getOrDefault("scoring_bands", List.of()));
                        m.put("manual_review_reason", dim.getOrDefault("manual_review_reason", ""));
                        m.put("is_ai_process", RubricScoringPolicy.isAiProcessDimension(dim));
                        manualDimensions.add(m);
                    } else {
                        autoMaxScore = autoMaxScore.add(max);
                    }
                }
            } catch (Exception ignored) {}
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("submissionId", submissionId);
        payload.put("assignmentId", submission.getAssignmentId());
        payload.put("fileName", submission.getFileName());
        payload.put("aiInteraction", aiInteraction);
        payload.put("autoMaxScore", autoMaxScore.setScale(2, RoundingMode.HALF_UP));
        payload.put("manualMaxScore", manualMaxScore.setScale(2, RoundingMode.HALF_UP));
        payload.put("manualDimensions", manualDimensions);
        return ApiResponse.ok(payload);
    }

    @GetMapping("/{submissionId}/history")
    public ApiResponse<List<TAiReport>> teacherReportHistory(
            @PathVariable Long submissionId,
            @RequestParam(name = "model_name", required = false) String modelName,
            @RequestParam(name = "round_no", required = false) Integer roundNo) {
        AuthContext.requireTeacher();
        accessControlService.requireTeacherSubmissionAccess(submissionId);
        LambdaQueryWrapper<TAiReport> query = new LambdaQueryWrapper<TAiReport>()
                .eq(TAiReport::getSubmissionId, submissionId);
        if (modelName != null && !modelName.isBlank()) {
            query.like(TAiReport::getModelName, modelName.trim());
        }
        if (roundNo != null && roundNo > 0) {
            query.eq(TAiReport::getRoundNo, roundNo);
        }
        return ApiResponse.ok(reportMapper.selectList(query
                .orderByDesc(TAiReport::getRoundNo)
                .orderByDesc(TAiReport::getId)));
    }

    @PostMapping("/{submissionId}/manual")
    public ApiResponse<TAiReport> manualReport(@PathVariable Long submissionId, @RequestBody ManualReportRequest request) {
        AuthContext.requireTeacher();
        TSubmission submission = accessControlService.requireTeacherSubmissionAccess(submissionId);
        if ("published".equals(submission.getStatus())) {
            throw BusinessException.conflict("成绩已发布，需撤回后才能手动评分");
        }
        TAssignment assignment = assignmentMapper.selectById(submission.getAssignmentId());
        List<Map<String, Object>> rows = normalizeManualScores(assignment, request == null ? null : request.dimensionScores());
        BigDecimal total = request != null && request.totalScore() != null
                ? request.totalScore()
                : rows.stream()
                .map(row -> decimal(row.get("score")))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        total = clamp(total, BigDecimal.ZERO, BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
        List<Map<String, Object>> issues = normalizeIssues(request == null ? null : request.issues());
        TAiReport report = new TAiReport();
        report.setSubmissionId(submissionId);
        report.setTaskId(null);
        report.setModelName("manual");
        report.setTotalScore(total);
        try {
            String scoreJson = objectMapper.writeValueAsString(rows);
            report.setScoreJson(scoreJson);
            report.setScoreDetailJson(scoreJson);
            report.setFileAnalysisJson("[]");
            report.setSuggestion(objectMapper.writeValueAsString(issues));
        } catch (Exception ex) {
            throw new BusinessException(500, "手动评分保存失败: " + ex.getMessage());
        }
        report.setTokenUsage(0);
        report.setReportMarkdown(manualMarkdown(assignment, total, rows, issues, request == null ? null : request.reportMarkdown()));
        report.setCreatedAt(LocalDateTime.now());
        report.setRoundNo(nextRoundNo(submissionId));
        report.setCurrent(true);
        report.setReportStatus("manual");
        reportMapper.insert(report);
        if (report.getId() != null) {
            reportMapper.update(null, new LambdaUpdateWrapper<TAiReport>()
                    .eq(TAiReport::getSubmissionId, submissionId)
                    .ne(TAiReport::getId, report.getId())
                    .set(TAiReport::getCurrent, false));
        }
        submission.setStatus("scored");
        submission.setCurrentScore(total);
        submission.setCurrentReportId(report.getId());
        submissionMapper.updateById(submission);
        return ApiResponse.ok(report);
    }

    @GetMapping("/my/{submissionId}")
    public ApiResponse<TAiReport> myReport(@PathVariable Long submissionId) {
        TAiReport report = studentGradeService.bySubmission(submissionId).report();
        if (report == null) throw BusinessException.notFound("已发布报告不可用");
        return ApiResponse.ok(report);
    }

    @GetMapping("/token-quota")
    @Transactional(readOnly = true)
    public ApiResponse<Map<String, Object>> tokenQuota() {
        AuthContext.requireTeacher();
        long used = callUsageMapper.selectQuotaTotals().stream()
                .filter(this::isDeepSeekQuotaGroup)
                .mapToLong(TokenQuotaGroup::tokens)
                .sum()
                + reportMapper.selectLegacyQuotaTotals().stream()
                .filter(this::isDeepSeekQuotaGroup)
                .mapToLong(TokenQuotaGroup::tokens)
                .sum();
        long quota = Math.max(1L, runtimeConfigService.getLong("DEEPSEEK_TOKEN_QUOTA", deepSeekTokenQuota));
        long remaining = Math.max(0L, quota - used);
        BigDecimal percent = BigDecimal.valueOf(used)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(quota), 2, RoundingMode.HALF_UP);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("provider", "DeepSeek");
        payload.put("quotaTokens", quota);
        payload.put("usedTokens", used);
        payload.put("remainingTokens", remaining);
        payload.put("usagePercent", percent);
        payload.put("warningLevel", warningLevel(percent));
        payload.put("quotaExceeded", used >= quota);
        return ApiResponse.ok(payload);
    }

    @GetMapping("/token-stats")
    @Transactional(readOnly = true)
    public ApiResponse<Map<String, Object>> tokenStats() {
        AuthContext.requireTeacher();
        AuthUser current = AuthContext.get();
        Map<String, Map<String, Object>> byModel = new LinkedHashMap<>();
        Map<Long, Map<String, Object>> byAssignment = new LinkedHashMap<>();
        Map<String, Map<String, Object>> byProvider = new LinkedHashMap<>();
        long totalTokens = 0;
        long totalPromptTokens = 0;
        long totalCompletionTokens = 0;
        long totalReasoningTokens = 0;
        long totalNonReasoningTokens = 0;
        long totalCachedPromptTokens = 0;
        long totalCacheMissTokens = 0;
        long cacheReportedCalls = 0;
        long failedAndRecoveryTokens = 0;
        long totalReports = 0;
        long usageCallCount = 0;
        long knownUsageCalls = 0;
        long unknownUsageCalls = 0;
        long reconciledUnknownCalls = 0;
        java.util.Set<Long> successTaskIds = new java.util.HashSet<>();
        Map<Long, Long> tokensByTask = new LinkedHashMap<>();

        List<TAiCallUsage> ledgerRows = callUsageMapper.selectList(new LambdaQueryWrapper<TAiCallUsage>()
                .select(TAiCallUsage::getSubmissionId, TAiCallUsage::getTaskId, TAiCallUsage::getProvider,
                        TAiCallUsage::getModelName, TAiCallUsage::getUsageSource, TAiCallUsage::getStatus,
                        TAiCallUsage::getTotalTokens, TAiCallUsage::getPromptTokens, TAiCallUsage::getCompletionTokens,
                        TAiCallUsage::getReasoningTokens, TAiCallUsage::getNonReasoningTokens,
                        TAiCallUsage::getCachedPromptTokens, TAiCallUsage::getCacheMissTokens)
                .orderByDesc(TAiCallUsage::getCreatedAt));
        List<TAiReport> reports = reportMapper.selectLegacyTokenRows();
        Set<Long> submissionIds = new HashSet<>();
        ledgerRows.forEach(usage -> submissionIds.add(usage.getSubmissionId()));
        reports.forEach(report -> submissionIds.add(report.getSubmissionId()));
        submissionIds.remove(null);
        Map<Long, TAssignment> visible = accessControlService.readableTokenSubmissions(current, submissionIds);
        Set<Long> countedTaskIds = new HashSet<>();
        for (TAiCallUsage usage : ledgerRows) {
            TAssignment assignment = visible.get(usage.getSubmissionId());
            if (assignment == null) {
                continue;
            }
            if ("reconciled_unknown".equalsIgnoreCase(usage.getUsageSource())) {
                reconciledUnknownCalls++;
                continue;
            }
            usageCallCount++;
            boolean known = "actual".equalsIgnoreCase(usage.getUsageSource()) && usage.getTotalTokens() != null;
            if (known) {
                knownUsageCalls++;
            } else {
                unknownUsageCalls++;
            }
            long tokens = usage.getTotalTokens() == null ? 0L : usage.getTotalTokens();
            long pTok = usage.getPromptTokens() == null ? 0L : usage.getPromptTokens();
            long cTok = usage.getCompletionTokens() == null ? 0L : usage.getCompletionTokens();
            long rTok = usage.getReasoningTokens() == null ? 0L : usage.getReasoningTokens();
            long nrTok = usage.getNonReasoningTokens() != null
                    ? usage.getNonReasoningTokens()
                    : (usage.getCompletionTokens() != null && usage.getReasoningTokens() != null ? Math.max(0L, cTok - rTok) : 0L);
            totalPromptTokens += pTok;
            totalCompletionTokens += cTok;
            totalReasoningTokens += rTok;
            totalNonReasoningTokens += nrTok;
            if (usage.getCachedPromptTokens() != null || usage.getCacheMissTokens() != null) {
                cacheReportedCalls++;
                if (usage.getCachedPromptTokens() != null) totalCachedPromptTokens += usage.getCachedPromptTokens();
                if (usage.getCacheMissTokens() != null) totalCacheMissTokens += usage.getCacheMissTokens();
            }
            if (!"success".equalsIgnoreCase(usage.getStatus())) {
                failedAndRecoveryTokens += tokens;
            } else if (usage.getTaskId() != null) {
                successTaskIds.add(usage.getTaskId());
            }
            if (usage.getTaskId() != null) {
                tokensByTask.merge(usage.getTaskId(), tokens, Long::sum);
            }
            String modelName = blankToUnknown(usage.getModelName());
            String provider = providerOfUsage(usage, modelName);
            totalTokens += tokens;
            if (usage.getTaskId() == null || countedTaskIds.add(usage.getTaskId())) {
                totalReports++;
            }
            increment(byModel, modelName, tokens, "modelName", modelName);
            increment(byProvider, provider, tokens, "provider", provider);
            Map<String, Object> assignmentMeta = new LinkedHashMap<>();
            assignmentMeta.put("assignmentId", assignment.getId());
            assignmentMeta.put("title", assignment.getTitle());
            assignmentMeta.put("className", assignment.getClassName());
            increment(byAssignment, assignment.getId(), tokens, assignmentMeta);
        }

        for (TAiReport report : reports) {
            TAssignment assignment = visible.get(report.getSubmissionId());
            if (assignment == null) {
                continue;
            }
            long tokens = report.getTokenUsage() == null ? 0L : report.getTokenUsage();
            String modelName = blankToUnknown(report.getModelName());
            String provider = providerOf(modelName);
            totalTokens += tokens;
            totalReports++;
            increment(byModel, modelName, tokens, "modelName", modelName);
            increment(byProvider, provider, tokens, "provider", provider);
            Map<String, Object> assignmentMeta = new LinkedHashMap<>();
            assignmentMeta.put("assignmentId", assignment.getId());
            assignmentMeta.put("title", assignment.getTitle());
            assignmentMeta.put("className", assignment.getClassName());
            increment(byAssignment, assignment.getId(), tokens, assignmentMeta);
        }

        long successTaskTotalTokens = successTaskIds.stream().mapToLong(id -> tokensByTask.getOrDefault(id, 0L)).sum();
        double avgTokensPerSuccessTask = successTaskIds.isEmpty() ? 0.0
                : Math.round((successTaskTotalTokens * 100.0) / successTaskIds.size()) / 100.0;

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("totalTokens", totalTokens);
        payload.put("promptTokens", totalPromptTokens);
        payload.put("completionTokens", totalCompletionTokens);
        payload.put("reasoningTokens", totalReasoningTokens);
        payload.put("nonReasoningTokens", totalNonReasoningTokens);
        payload.put("cachedPromptTokens", cacheReportedCalls > 0 ? totalCachedPromptTokens : null);
        payload.put("cacheMissTokens", cacheReportedCalls > 0 ? totalCacheMissTokens : null);
        payload.put("cacheReportedCalls", cacheReportedCalls);
        payload.put("failedAndRecoveryTokens", failedAndRecoveryTokens);
        payload.put("avgTokensPerSuccessTask", avgTokensPerSuccessTask);
        payload.put("reportCount", totalReports);
        payload.put("taskCount", countedTaskIds.size());
        payload.put("usageCallCount", usageCallCount);
        payload.put("knownUsageCalls", knownUsageCalls);
        payload.put("unknownUsageCalls", unknownUsageCalls);
        payload.put("reconciledUnknownCalls", reconciledUnknownCalls);
        payload.put("byModel", byModel.values());
        payload.put("byProvider", byProvider.values());
        payload.put("byAssignment", byAssignment.values());
        return ApiResponse.ok(payload);
    }

    private boolean isDeepSeekQuotaGroup(TokenQuotaGroup usage) {
        if ("local".equalsIgnoreCase(usage.provider())) {
            return false;
        }
        if ("deepseek".equalsIgnoreCase(usage.provider())) {
            return true;
        }
        String modelName = blankToUnknown(usage.modelName());
        return !isLocalModelName(modelName) && modelName.toLowerCase(Locale.ROOT).contains("deepseek");
    }

    private String providerOfUsage(TAiCallUsage usage, String modelName) {
        if (usage != null && "local".equalsIgnoreCase(usage.getProvider())) {
            return "本地模型";
        }
        if (usage != null && "deepseek".equalsIgnoreCase(usage.getProvider())) {
            return "DeepSeek";
        }
        return providerOf(modelName);
    }

    /** M02-04: Unified deterministic current-report lookup (authoritative current_report_id first, never timestamp-only). */
    private TAiReport latestReport(Long submissionId) {
        TSubmission submission = submissionMapper.selectById(submissionId);
        if (submission != null && submission.getCurrentReportId() != null) {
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

    private int nextRoundNo(Long submissionId) {
        TAiReport latest = reportMapper.selectOne(new LambdaQueryWrapper<TAiReport>()
                .eq(TAiReport::getSubmissionId, submissionId)
                .orderByDesc(TAiReport::getRoundNo)
                .orderByDesc(TAiReport::getId)
                .last("limit 1"));
        if (latest == null) return 1;
        return (latest.getRoundNo() == null || latest.getRoundNo() <= 0 ? 1 : latest.getRoundNo()) + 1;
    }

    private List<Map<String, Object>> normalizeManualScores(TAssignment assignment, List<Map<String, Object>> requestedRows) {
        List<Map<String, Object>> requested = requestedRows == null ? List.of() : requestedRows;
        List<Map<String, Object>> rubricRows = rubricRows(assignment);
        List<Map<String, Object>> source = rubricRows.isEmpty() ? requested : rubricRows;
        if (source.isEmpty()) {
            throw BusinessException.badRequest("手动评分至少需要一个评分点");
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < source.size(); i++) {
            Map<String, Object> base = source.get(i);
            Map<String, Object> requestedRow = i < requestedRowsSize(requested) ? requested.get(i) : Map.of();
            BigDecimal max = decimal(firstNonNull(base.get("max_score"), base.get("maxScore"), base.get("weight"), requestedRow.get("max_score"), 100));
            if (max.compareTo(BigDecimal.ZERO) <= 0) {
                max = BigDecimal.valueOf(100);
            }
            BigDecimal score = clamp(decimal(firstNonNull(requestedRow.get("score"), base.get("score"), 0)), BigDecimal.ZERO, max)
                    .setScale(2, RoundingMode.HALF_UP);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", text(firstNonNull(base.get("name"), requestedRow.get("name"), "评分点")));
            row.put("score", score);
            row.put("max_score", max.setScale(2, RoundingMode.HALF_UP));
            row.put("comment", text(firstNonNull(requestedRow.get("comment"), base.get("comment"), "教师手动评分。")));
            rows.add(row);
        }
        return rows;
    }

    private int requestedRowsSize(List<Map<String, Object>> requested) {
        return requested == null ? 0 : requested.size();
    }

    private List<Map<String, Object>> rubricRows(TAssignment assignment) {
        if (assignment == null || assignment.getNormalizedRubricJson() == null || assignment.getNormalizedRubricJson().isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> rubric = objectMapper.readValue(assignment.getNormalizedRubricJson(), new TypeReference<>() {
            });
            Object dimensions = rubric.get("dimensions");
            if (!(dimensions instanceof List<?> list)) {
                return List.of();
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> raw) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    raw.forEach((key, value) -> row.put(String.valueOf(key), value));
                    rows.add(row);
                }
            }
            return rows;
        } catch (Exception ex) {
            throw new BusinessException(500, "读取评分标准失败: " + ex.getMessage());
        }
    }

    private List<Map<String, Object>> normalizeIssues(List<Map<String, Object>> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of(Map.of(
                    "severity", "suggestion",
                    "file", "project",
                    "line", 1,
                    "description", "教师手动评分，暂无额外问题记录。"
            ));
        }
        return requested.stream().map(item -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("severity", text(firstNonNull(item.get("severity"), "suggestion")));
            row.put("file", text(firstNonNull(item.get("file"), "project")));
            row.put("line", firstNonNull(item.get("line"), 1));
            row.put("description", text(firstNonNull(item.get("description"), item.get("message"), "")));
            return row;
        }).toList();
    }

    private String manualMarkdown(TAssignment assignment,
                                  BigDecimal total,
                                  List<Map<String, Object>> rows,
                                  List<Map<String, Object>> issues,
                                  String requestedMarkdown) {
        if (requestedMarkdown != null && !requestedMarkdown.isBlank()) {
            return requestedMarkdown;
        }
        String title = assignment == null || assignment.getCourseName() == null || assignment.getCourseName().isBlank()
                ? "评分报告"
                : assignment.getCourseName().trim() + "评分报告";
        StringBuilder markdown = new StringBuilder("# ").append(title).append("\n\n");
        markdown.append("## 总分: ").append(total).append("/100\n\n");
        markdown.append("## 分项评分\n");
        for (Map<String, Object> row : rows) {
            markdown.append("- ")
                    .append(row.get("name"))
                    .append(": ")
                    .append(row.get("score"))
                    .append("/")
                    .append(row.get("max_score"))
                    .append("，")
                    .append(row.get("comment"))
                    .append("\n");
        }
        markdown.append("\n## 问题列表\n");
        for (Map<String, Object> issue : issues) {
            markdown.append("- [")
                    .append(issue.get("severity"))
                    .append("] ")
                    .append(issue.get("file"))
                    .append(":")
                    .append(issue.get("line"))
                    .append(" ")
                    .append(issue.get("description"))
                    .append("\n");
        }
        return markdown.toString();
    }

    private BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return BigDecimal.valueOf(number.doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(value));
        } catch (Exception ex) {
            return BigDecimal.ZERO;
        }
    }

    private BigDecimal clamp(BigDecimal value, BigDecimal min, BigDecimal max) {
        if (value.compareTo(min) < 0) {
            return min;
        }
        if (value.compareTo(max) > 0) {
            return max;
        }
        return value;
    }

    private Object firstNonNull(Object... values) {
        for (Object value : values) {
            if (value != null && !String.valueOf(value).isBlank()) {
                return value;
            }
        }
        return null;
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    public record ManualReportRequest(BigDecimal totalScore,
                                      List<Map<String, Object>> dimensionScores,
                                      List<Map<String, Object>> issues,
                                      String reportMarkdown) {
    }

    private String warningLevel(BigDecimal percent) {
        if (percent.compareTo(BigDecimal.valueOf(100)) >= 0) {
            return "exceeded";
        }
        if (percent.compareTo(BigDecimal.valueOf(90)) >= 0) {
            return "critical";
        }
        if (percent.compareTo(BigDecimal.valueOf(80)) >= 0) {
            return "warning";
        }
        return "normal";
    }

    private String blankToUnknown(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }

    private String providerOf(String modelName) {
        String normalized = modelName.toLowerCase(Locale.ROOT);
        if (isLocalModelName(modelName)) {
            return "本地模型";
        }
        if (normalized.contains("deepseek")) {
            return "DeepSeek";
        }
        if (normalized.contains("fallback")) {
            return "规则兜底";
        }
        if (normalized.contains("qwen") || normalized.contains("local")) {
            return "本地模型";
        }
        return "其他模型";
    }

    private boolean isLocalModelName(String modelName) {
        String normalized = modelName == null ? "" : modelName.strip().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("local/") || normalized.startsWith("local:")) {
            return true;
        }
        // 兼容修复前已经保存、尚未带 local/ 前缀的本地模型报告。
        String configuredLocalModel = runtimeConfigService.get("LOCAL_AI_MODEL", localModel);
        return configuredLocalModel != null
                && !configuredLocalModel.isBlank()
                && normalized.equals(configuredLocalModel.strip().toLowerCase(Locale.ROOT));
    }

    private void increment(Map<String, Map<String, Object>> target,
                           String key,
                           long tokens,
                           String labelKey,
                           String labelValue) {
        Map<String, Object> row = target.computeIfAbsent(key, ignored -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put(labelKey, labelValue);
            item.put("reportCount", 0L);
            item.put("tokenUsage", 0L);
            return item;
        });
        row.put("reportCount", ((Number) row.get("reportCount")).longValue() + 1);
        row.put("tokenUsage", ((Number) row.get("tokenUsage")).longValue() + tokens);
    }

    private void increment(Map<Long, Map<String, Object>> target,
                           Long key,
                           long tokens,
                           Map<String, Object> metadata) {
        Map<String, Object> row = target.computeIfAbsent(key, ignored -> {
            Map<String, Object> item = new LinkedHashMap<>(metadata);
            item.put("reportCount", 0L);
            item.put("tokenUsage", 0L);
            return item;
        });
        row.put("reportCount", ((Number) row.get("reportCount")).longValue() + 1);
        row.put("tokenUsage", ((Number) row.get("tokenUsage")).longValue() + tokens);
    }
}
