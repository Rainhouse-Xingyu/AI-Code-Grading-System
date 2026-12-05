import test from "node:test";
import assert from "node:assert/strict";
import { assignmentOptionLabel, assignmentClassNames, availableAssignmentId, submissionsForAssignment } from "../src/JS/assignment.js";

test("同一总任务的班级子作业在选择器中可以区分", () => {
  const assignments = ["测试1", "测试2", "测试3"].map((className) => ({
    title: "期末大作业-第2轮", className, status: "published"
  }));
  assert.deepEqual(assignments.map(assignmentOptionLabel), [
    "期末大作业-第2轮｜测试1", "期末大作业-第2轮｜测试2", "期末大作业-第2轮｜测试3"
  ]);
});

test("兼容旧班级字段及多班级作业并保留草稿标识", () => {
  assert.equal(assignmentOptionLabel({title: "练习", className: " A，B,A ", status: "draft"}),
    "练习｜A、B（草稿）");
  assert.deepEqual(assignmentClassNames({classNames: [" A ", "B", "A"], className: "旧班级"}), ["A", "B"]);
});

test("缺少历史字段时选择器仍可渲染", () => {
  assert.equal(assignmentOptionLabel(null), "未命名作业｜未指定班级");
});

test("直接进入评分页不会默认选中总任务，并保留已选班级任务", () => {
  const assignments = [{id: 1, teacherReleaseRequired: true}, {id: 2}, {id: 3}];
  assert.equal(availableAssignmentId(assignments, null, true), 2);
  assert.equal(availableAssignmentId(assignments, 1, true), 2);
  assert.equal(availableAssignmentId(assignments, '3', true), 3);
  assert.equal(availableAssignmentId(assignments, 1, false), 1);
  assert.equal(availableAssignmentId(assignments.slice(0, 1), null, true), null);
});

test("学生切换作业后只显示该作业的提交和当前成绩", () => {
  const submissions = [
    {id: 1, assignmentId: 10, current: true, currentScore: 99.75},
    {id: 2, assignmentId: 11, current: true, currentScore: null},
    {id: 3, assignmentId: 10, current: false, currentScore: 85}
  ];
  assert.deepEqual(submissionsForAssignment(submissions, '11').map(item => item.id), [2]);
  assert.deepEqual(submissionsForAssignment(submissions, 10).map(item => item.id), [1, 3]);
  assert.deepEqual(submissionsForAssignment(submissions, null), []);
});
