export function scoringMethodLabel(value) {
  return ({ ai_semantic: "AI语义＋规则校验", ai_rule_average: "AI＋规则平均（历史）", ai_only: "AI语义评分", manual: "教师评分" })[value] || "按评分标准";
}
