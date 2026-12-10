import test from "node:test";
import assert from "node:assert/strict";
import { computeBatchProgressSummary, computeScoreBreakdown, isHistoryReportReadOnly, isTaskActiveStatus, reportRiskWarnings, reportStatusMeta, stageStatusMeta, sumScores, taskStatusMeta, validateManualDimensionRows } from "../src/JS/score.js";

test("客户第2轮满分显示和提交均为100，不携带浮点尾差", () => {
  const scores = [9.68, 9.68, 9.68, 6.45, 6.45, 9.68, 9.68, 6.45, 6.45, 6.45, 6.45, 6.45, 6.45];
  assert.ok(scores.reduce((sum, score) => sum + score, 0) > 100);
  const total = sumScores(scores.map(score => ({score})));
  assert.equal(total, 100);
  assert.equal(JSON.stringify({finalScore: total}), '{"finalScore":100}');
});

test("小数分项精确合计，保留0分与空列表", () => {
  assert.equal(sumScores([{score: 0.1}, {score: 0.2}]), 0.3);
  assert.equal(sumScores([...Array(12).fill({score: 7.69}), {score: 7.72}]), 100);
  assert.equal(sumScores([{score: 0}, {score: null}]), 0);
  assert.equal(sumScores([]), 0);
});

test("真实超分不会被自动截断为100", () => {
  assert.equal(sumScores([{score: 99}, {score: 1.01}]), 100.01);
});

test("M02 阶段状态与报告状态准确区分部分完成、待人工评分、待复核、失败和跳过", () => {
  assert.deepEqual(stageStatusMeta("success"), { label: "成功", type: "success" });
  assert.deepEqual(stageStatusMeta("skipped"), { label: "已跳过", type: "info" });
  assert.deepEqual(stageStatusMeta("review_required"), { label: "待复核", type: "warning" });
  assert.deepEqual(stageStatusMeta("failed"), { label: "失败", type: "danger" });
  assert.deepEqual(stageStatusMeta("cancelled"), { label: "已取消", type: "info" });

  assert.equal(reportStatusMeta({ reportStatus: "pending_manual", totalScore: null }).label, "待人工评分");
  assert.equal(reportStatusMeta({ reportStatus: "partial", totalScore: null }).label, "部分完成");
  assert.equal(reportStatusMeta({ reportStatus: "review_required" }).label, "待教师复核");
  assert.equal(reportStatusMeta({ reportStatus: "completed", totalScore: 88 }).label, "已完成评分");
});

test("M02-R1 自动分与人工分动态汇总，未填人工分保持待评且显式0分合法", () => {
  // R01/R06: 自动80分(得分72)、人工20分(未填null) -> 最终成绩为null
  const pending = computeScoreBreakdown([
    { name: "代码实现", score: 72, max_score: 80, scoring_method: "ai_semantic" },
    { name: "AI过程性应用", score: null, max_score: 20, scoring_method: "manual", manual_review_required: true }
  ]);
  assert.equal(pending.autoScore, 72);
  assert.equal(pending.autoMaxScore, 80);
  assert.equal(pending.manualScore, null);
  assert.equal(pending.manualMaxScore, 20);
  assert.equal(pending.pendingManualCount, 1);
  assert.equal(pending.allManualCompleted, false);
  assert.equal(pending.finalScore, null);

  // R17: 自动72 + 人工17 = 89
  const completed = computeScoreBreakdown([
    { name: "代码实现", score: 72, max_score: 80, scoring_method: "ai_semantic" },
    { name: "AI过程性应用", score: 17, max_score: 20, scoring_method: "manual", manual_review_required: true }
  ]);
  assert.equal(completed.manualScore, 17);
  assert.equal(completed.allManualCompleted, true);
  assert.equal(completed.finalScore, 89);

  // R07: 教师显式输入合法0分
  const explicitZero = computeScoreBreakdown([
    { name: "代码实现", score: 85, max_score: 90, scoring_method: "ai_semantic" },
    { name: "AI过程性应用", score: 0, max_score: 10, scoring_method: "manual", manual_review_required: true }
  ]);
  assert.equal(explicitZero.autoMaxScore, 90);
  assert.equal(explicitZero.manualMaxScore, 10);
  assert.equal(explicitZero.manualScore, 0);
  assert.equal(explicitZero.allManualCompleted, true);
  assert.equal(explicitZero.finalScore, 85);

  // R08: 校验空值、负数和超满分
  assert.equal(validateManualDimensionRows([{ name: "AI过程性应用", score: null, max_score: 20 }]).valid, false);
  assert.equal(validateManualDimensionRows([{ name: "AI过程性应用", score: -1, max_score: 20 }]).valid, false);
  assert.equal(validateManualDimensionRows([{ name: "AI过程性应用", score: 20.5, max_score: 20 }]).valid, false);
  assert.equal(validateManualDimensionRows([{ name: "AI过程性应用", score: 0, max_score: 20 }]).valid, true);
});

test("M02 风险提示准确识别兜底、AST待复核、AI过程失败与人工待评项", () => {
  const warnings = reportRiskWarnings(
    { modelName: "DeepSeek-R1", llmStatus: "success", keywordStatus: "review_required", aiProcessStatus: "failed", totalScore: null },
    [{ name: "系统交互", manual_review_required: true, manual_review_status: "pending", score: null }]
  );
  assert.ok(warnings.some((w) => w.includes("AST 规则证据")));
  assert.ok(warnings.some((w) => w.includes("AI 过程性应用评分失败")));
  assert.ok(warnings.some((w) => w.includes("待人工评分维度")));
});

test("M02 历史报告强制只读，当前报告允许复核", () => {
  assert.equal(isHistoryReportReadOnly({ id: 10, current: false }, 12), true);
  assert.equal(isHistoryReportReadOnly({ id: 12, current: true }, 12), false);
  assert.equal(isHistoryReportReadOnly({ id: 10, current: false }, null), true);
});

test("M03 任务状态区分待派发、排队中、执行中、等待补偿及终态", () => {
  assert.deepEqual(taskStatusMeta("pending"), { label: "等待派发", type: "info" });
  assert.deepEqual(taskStatusMeta("queued"), { label: "排队中", type: "info" });
  assert.deepEqual(taskStatusMeta("running"), { label: "执行中", type: "warning" });
  assert.deepEqual(taskStatusMeta("callback_pending"), { label: "等待补偿", type: "warning" });
  assert.deepEqual(taskStatusMeta("success"), { label: "成功", type: "success" });
  assert.deepEqual(taskStatusMeta("failed"), { label: "失败", type: "danger" });
  assert.deepEqual(taskStatusMeta("cancelled"), { label: "已取消", type: "info" });

  assert.equal(isTaskActiveStatus("pending"), true);
  assert.equal(isTaskActiveStatus("queued"), true);
  assert.equal(isTaskActiveStatus("running"), true);
  assert.equal(isTaskActiveStatus("callback_pending"), true);
  assert.equal(isTaskActiveStatus("success"), false);
  assert.equal(isTaskActiveStatus("failed"), false);
  assert.equal(isTaskActiveStatus("cancelled"), false);
});

test("M03 R29 批次进度严格区分自动完成率与成功率，失败任务绝不误报全部成功", () => {
  const withFailures = computeBatchProgressSummary({
    latestBatchTotal: 4,
    latestBatchCounts: { pending: 0, queued: 0, running: 0, callback_pending: 0, success: 2, failed: 2, cancelled: 0 },
    autoCompletionRate: 100.0,
    autoSuccessRate: 50.0,
    pendingManualSubmissions: 2,
    openDeadLetterCount: 1
  });
  assert.equal(withFailures.completionRate, 100);
  assert.equal(withFailures.successRate, 50);
  assert.equal(withFailures.allFinished, true);
  assert.equal(withFailures.hasFailures, true);
  assert.equal(withFailures.allAutoSucceeded, false);
  assert.ok(withFailures.summaryText.includes("失败 2 项"));
  assert.ok(!withFailures.summaryText.includes("全部成功"));

  // R27: 全部自动完成但存在待人工评分时，自动完成率仍准确达到 100%
  const pendingManual = computeBatchProgressSummary({
    latestBatchTotal: 5,
    latestBatchCounts: { pending: 0, queued: 0, running: 0, callback_pending: 0, success: 5, failed: 0, cancelled: 0 },
    autoCompletionRate: 100.0,
    autoSuccessRate: 100.0,
    pendingManualSubmissions: 5,
    openDeadLetterCount: 0
  });
  assert.equal(pendingManual.completionRate, 100);
  assert.equal(pendingManual.successRate, 100);
  assert.equal(pendingManual.allAutoSucceeded, true);
  assert.ok(pendingManual.summaryText.includes("待教师人工评分"));

  // 运行中批次正确统计排队、执行与补偿数量
  const inProgress = computeBatchProgressSummary({
    latestBatchTotal: 10,
    latestBatchCounts: { pending: 1, queued: 3, running: 2, callback_pending: 1, success: 3, failed: 0, cancelled: 0 }
  });
  assert.equal(inProgress.completionRate, 30);
  assert.equal(inProgress.allFinished, false);
  assert.ok(inProgress.summaryText.includes("排队 3"));
  assert.ok(inProgress.summaryText.includes("补偿 1"));
});
