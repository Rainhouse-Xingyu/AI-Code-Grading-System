export function normalizedClassNames(values) {
  return [...new Set((values || [])
    .flatMap((value) => String(value || "").split(/[,，]/))
    .map((item) => item.trim())
    .filter(Boolean))];
}

export function assignmentClassNames(assignment) {
  if (!assignment) return [];
  if (Array.isArray(assignment.classNames) && assignment.classNames.length) {
    return normalizedClassNames(assignment.classNames);
  }
  return normalizedClassNames([assignment.className]);
}

export function assignmentOptionLabel(assignment) {
  const title = assignment?.title || "未命名作业";
  const classes = assignmentClassNames(assignment).join("、") || "未指定班级";
  return `${title}｜${classes}${assignment?.status === "draft" ? "（草稿）" : ""}`;
}

export function availableAssignmentId(assignments, currentId, operationalOnly = false) {
  const available = operationalOnly ? assignments.filter((item) => !item.teacherReleaseRequired) : assignments;
  return available.find((item) => String(item.id) === String(currentId))?.id ?? available[0]?.id ?? null;
}
