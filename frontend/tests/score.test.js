import test from "node:test";
import assert from "node:assert/strict";
import { sumScores } from "../src/JS/score.js";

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
