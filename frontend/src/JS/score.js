// 评分项按两位小数录入，先转换为整数“分”再求和，避免浮点尾差进入保存请求。
export function sumScores(rows) {
  return rows.reduce((sum, item) => sum + Math.round(Number(item.score || 0) * 100), 0) / 100;
}
