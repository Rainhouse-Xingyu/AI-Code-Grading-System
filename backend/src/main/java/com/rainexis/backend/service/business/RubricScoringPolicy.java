package com.rainexis.backend.service.business;

import com.rainexis.backend.common.BusinessException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class RubricScoringPolicy {
    public static final String AVERAGE = "ai_rule_average";
    public static final String SEMANTIC = "ai_semantic";
    public static final String AI = "ai_only";
    public static final String MANUAL = "manual";
    private RubricScoringPolicy() {}

    /** M02-R1: AI过程性应用评分统一识别规则（仅允许教师人工评分，禁止模型打分）。 */
    public static boolean isAiProcessText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("ai过程")
                || lower.contains("ai 过程")
                || lower.contains("过程性应用")
                || lower.contains("ai_process")
                || lower.contains("ai process");
    }

    public static boolean isAiProcessDimension(Map<String, Object> dimension) {
        if (dimension == null) {
            return false;
        }
        String text = String.join(" ",
                String.valueOf(dimension.getOrDefault("name", "")),
                String.valueOf(dimension.getOrDefault("criteria", "")),
                String.valueOf(dimension.getOrDefault("description", "")));
        return isAiProcessText(text);
    }

    public static String method(String explicit, String text) {
        String safeText = text == null ? "" : text;
        if (explicit != null && !explicit.isBlank()) {
            if (!Set.of(AVERAGE, SEMANTIC, AI, MANUAL).contains(explicit)) {
                throw BusinessException.badRequest("评分方式无效");
            }
            // M02-R1: AI过程性应用强制归类为人工评分，禁止旧模板显式 ai_only/ai_semantic 绕过限制。
            if (isAiProcessText(safeText)) {
                return MANUAL;
            }
            // Legacy templates opt into the new policy when graded again.
            return AVERAGE.equals(explicit) ? SEMANTIC : explicit;
        }
        if (isAiProcessText(safeText)) return MANUAL;
        if (safeText.contains("系统交互")) return MANUAL;
        if (safeText.contains("新技术") || safeText.contains("创新")) return AI;
        return SEMANTIC;
    }

    public static String method(Map<String, Object> dimension) {
        if (dimension == null) {
            return SEMANTIC;
        }
        if (isAiProcessDimension(dimension)) {
            return MANUAL;
        }
        String text = String.valueOf(dimension.getOrDefault("name", ""));
        String explicit = dimension.get("scoring_method") instanceof String value ? value : "";
        if (explicit.isBlank() && Boolean.TRUE.equals(dimension.get("manual_review_required"))) return MANUAL;
        return method(explicit, text);
    }
}
