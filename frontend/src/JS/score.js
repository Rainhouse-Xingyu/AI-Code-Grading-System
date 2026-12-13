// 评分项按两位小数录入，先转换为整数“分”再求和，避免浮点尾差进入保存请求。
export function sumScores(rows) {
  return rows.reduce((sum, item) => sum + Math.round(Number(item.score || 0) * 100), 0) / 100;
}

export function isManualDimensionRow(row) {
  return Boolean(row?.manual_review_required || row?.scoring_method === "manual");
}

export function hasNumericScore(value) {
  if (value === null || value === undefined || value === "" || typeof value === "boolean") {
    return false;
  }
  return Number.isFinite(Number(value));
}

export function computeScoreBreakdown(dimensionScores = []) {
  const rows = Array.isArray(dimensionScores) ? dimensionScores : [];
  const autoRows = rows.filter((row) => !isManualDimensionRow(row));
  const manualRows = rows.filter((row) => isManualDimensionRow(row));
  const sumCents = (list, getter) =>
    list.reduce((acc, item) => acc + Math.round(Number(getter(item) || 0) * 100), 0) / 100;

  const autoMaxScore = sumCents(autoRows, (row) => row.max_score ?? row.maxScore ?? row.weight ?? 0);
  const manualMaxScore = sumCents(manualRows, (row) => row.max_score ?? row.maxScore ?? row.weight ?? 0);
  const autoAllNumeric = autoRows.length > 0 && autoRows.every((row) => hasNumericScore(row.score));
  const autoScore = autoRows.length === 0 ? 0 : (autoAllNumeric ? sumCents(autoRows, (row) => row.score) : null);

  const pendingManualRows = manualRows.filter((row) => !hasNumericScore(row.score));
  const allManualCompleted = manualRows.length === 0 || pendingManualRows.length === 0;
  const manualScore = manualRows.length === 0 ? null : (allManualCompleted ? sumCents(manualRows, (row) => row.score) : null);

  let finalScore = null;
  if (allManualCompleted && (autoRows.length === 0 || autoScore !== null)) {
    finalScore = Math.round(((autoScore || 0) + (manualScore || 0)) * 100) / 100;
  }
  return {
    autoCount: autoRows.length,
    manualCount: manualRows.length,
    autoScore,
    autoMaxScore,
    manualScore,
    manualMaxScore,
    pendingManualCount: pendingManualRows.length,
    allManualCompleted,
    finalScore
  };
}

export function validateManualDimensionRows(dimensionScores = []) {
  const rows = Array.isArray(dimensionScores) ? dimensionScores : [];
  const errors = [];
  for (const row of rows) {
    const label = row?.name || "未命名维度";
    if (!hasNumericScore(row?.score)) {
      errors.push(`维度「${label}」尚未填写合法分数`);
      continue;
    }
    const score = Number(row.score);
    const maxScore = Number(row.max_score ?? row.maxScore ?? 100);
    if (score < 0) {
      errors.push(`维度「${label}」分值不能为负数`);
    } else if (Number.isFinite(maxScore) && score > maxScore + 1e-9) {
      errors.push(`维度「${label}」分值 ${score} 超出满分 ${maxScore}`);
    }
  }
  return { valid: errors.length === 0, errors };
}

export function stageStatusMeta(status) {
  const value = String(status || "").trim().toLowerCase();
  if (value === "success") return { label: "成功", type: "success" };
  if (value === "skipped") return { label: "已跳过", type: "info" };
  if (value === "running") return { label: "执行中", type: "warning" };
  if (value === "review_required") return { label: "待复核", type: "warning" };
  if (value === "failed") return { label: "失败", type: "danger" };
  if (value === "cancelled") return { label: "已取消", type: "info" };
  if (value === "pending") return { label: "等待", type: "warning" };
  return { label: "未开始", type: "info" };
}

export function reportStatusMeta(report) {
  if (!report) return { label: "未生成", type: "info" };
  const explicit = String(report.reportStatus || "").trim().toLowerCase();
  if (explicit === "manual" || report.modelName === "manual") return { label: "人工评分", type: "primary" };
  if (explicit === "pending_manual") return { label: "待人工评分", type: "warning" };
  if (explicit === "review_required") return { label: "待教师复核", type: "warning" };
  if (explicit === "partial") return { label: "部分完成", type: "warning" };
  if (explicit === "failed") return { label: "评分失败", type: "danger" };
  if (explicit === "completed") return { label: "已完成评分", type: "success" };
  if (report.modelName === "fallback-local" || report.llmStatus === "failed") return { label: "评分失败", type: "danger" };
  if (report.llmStatus === "review_required" || report.keywordStatus === "review_required") return { label: "待教师复核", type: "warning" };
  if (report.totalScore == null) return { label: "部分完成", type: "warning" };
  return { label: "已完成评分", type: "success" };
}

export function reportRiskWarnings(report, dimensionScores = []) {
  if (!report) return [];
  const warnings = [];
  if (report.modelName === "fallback-local" || report.llmStatus === "failed") {
    warnings.push("源码大模型评分失败或已回退兜底，禁止直接作为正式成绩发布，可仅重试失败阶段或人工评分。");
  }
  if (report.llmStatus === "review_required") {
    warnings.push("评分范围或维度绑定存在歧义，需要教师人工确认后再复核。");
  }
  if (report.keywordStatus === "review_required" || dimensionScores.some((row) => row?.evidence_review_required)) {
    warnings.push("AST 规则证据存在解析未验证或语法待复核项（AST 证据仅作核验辅助，不单独计分）。");
  }
  if (report.aiProcessStatus === "failed") {
    warnings.push("AI 过程性应用评分失败，请核对原因后选择“仅重试失败阶段”。通过校验的源码评分结果可保留。");
  }
  const pendingManual = dimensionScores.filter(
    (row) => isManualDimensionRow(row) && (row?.manual_review_status !== "completed" || !hasNumericScore(row?.score))
  );
  if (pendingManual.length > 0 && report.modelName !== "manual") {
    warnings.push(`存在 ${pendingManual.length} 项待人工评分维度（${pendingManual.map((r) => r.name).join("、")}），请完成人工评分后再保存和发布。`);
  } else if (report.totalScore == null && report.modelName !== "manual") {
    warnings.push("当前报告尚未生成完整总分（部分完成/失败），不会自动纳入批量复核。");
  }
  return warnings;
}

export function isHistoryReportReadOnly(report, currentReportId) {
  if (!report || !report.id) return false;
  if (currentReportId != null && String(report.id) !== String(currentReportId)) {
    return true;
  }
  return report.current === false;
}

// M03: 异步任务调度状态（区分等待派发、排队中、执行中、等待结果补偿及三类终态）
export const ACTIVE_TASK_STATUSES = ["pending", "queued", "running", "callback_pending"];

export function isTaskActiveStatus(status) {
  return ACTIVE_TASK_STATUSES.includes(String(status || "").trim().toLowerCase());
}

export function taskStatusMeta(status) {
  const value = String(status || "").trim().toLowerCase();
  if (value === "pending") return { label: "等待派发", type: "info" };
  if (value === "queued") return { label: "排队中", type: "info" };
  if (value === "running") return { label: "执行中", type: "warning" };
  if (value === "callback_pending") return { label: "等待补偿", type: "warning" };
  if (value === "success") return { label: "成功", type: "success" };
  if (value === "failed") return { label: "失败", type: "danger" };
  if (value === "cancelled") return { label: "已取消", type: "info" };
  return { label: status || "未知", type: "info" };
}

/**
 * M03: 精确计算最近批次自动评分进度。
 * - 自动完成率（completionRate）：(success + failed + cancelled) / total，人工评分未完成绝不阻塞达到 100%。
 * - 自动成功率（successRate）：success / (total - cancelled)，失败任务明确与完成率区分，绝不误报“全部成功”。
 */
export function computeBatchProgressSummary(progress) {
  const counts = progress?.latestBatchCounts || {};
  const total = Number(progress?.latestBatchTotal || 0);
  const pending = Number(counts.pending || 0);
  const queued = Number(counts.queued || 0);
  const running = Number(counts.running || 0);
  const callbackPending = Number(counts.callback_pending || 0);
  const success = Number(counts.success || 0);
  const failed = Number(counts.failed || 0);
  const cancelled = Number(counts.cancelled || 0);
  const terminal = success + failed + cancelled;
  const effectiveTotal = Math.max(0, total - cancelled);

  const completionRate = typeof progress?.autoCompletionRate === "number"
    ? Math.min(100, Math.max(0, Math.round(progress.autoCompletionRate)))
    : (total > 0 ? Math.min(100, Math.round((terminal / total) * 100)) : 0);

  const successRate = typeof progress?.autoSuccessRate === "number"
    ? Math.min(100, Math.max(0, Math.round(progress.autoSuccessRate)))
    : (effectiveTotal > 0 ? Math.min(100, Math.round((success / effectiveTotal) * 100)) : 0);

  const pendingManualSubmissions = Number(progress?.pendingManualSubmissions || 0);
  const openDeadLetterCount = Number(progress?.openDeadLetterCount || 0);
  const allFinished = total > 0 && terminal >= total;
  const hasFailures = failed > 0 || openDeadLetterCount > 0;
  const allAutoSucceeded = allFinished && failed === 0 && cancelled === 0;

  let summaryText = "选择任务可查看完整运行日志";
  if (total > 0) {
    if (!allFinished) {
      summaryText = `自动评分完成 ${completionRate}%（排队 ${queued} / 执行 ${running} / 补偿 ${callbackPending} / 成功 ${success} / 失败 ${failed}）`;
    } else if (hasFailures) {
      summaryText = `自动评分已结束（完成率 ${completionRate}%，成功率 ${successRate}%，失败 ${failed} 项）`;
    } else if (cancelled > 0) {
      summaryText = `批次已结束（成功 ${success}，已取消 ${cancelled}）`;
    } else if (pendingManualSubmissions > 0) {
      summaryText = `自动评分已全部成功（100%），另有 ${pendingManualSubmissions} 份待教师人工评分`;
    } else {
      summaryText = "自动评分已全部成功（100%）";
    }
  }

  return {
    total,
    pending,
    queued,
    running,
    callbackPending,
    success,
    failed,
    cancelled,
    pendingManualSubmissions,
    openDeadLetterCount,
    completionRate,
    successRate,
    allFinished,
    hasFailures,
    allAutoSucceeded,
    summaryText
  };
}
