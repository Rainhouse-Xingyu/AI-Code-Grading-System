package com.rainexis.backend.service.business;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.Node;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Local evidence when the multi-language parser service is unavailable. Never awards points. */
public final class CodeEvidenceService {
    private CodeEvidenceService() {}

    public static String language(String path) {
        String name = path.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        return switch (dot < 0 ? "" : name.substring(dot)) {
            case ".java" -> "java";
            case ".js", ".mjs", ".cjs" -> "javascript";
            case ".py" -> "python";
            case ".c", ".h" -> "c";
            case ".cpp", ".cc", ".cxx", ".hpp" -> "cpp";
            case ".ts" -> "typescript";
            default -> "unknown";
        };
    }

    public static String sourceLanguage(String content) {
        if (content.matches("(?s)\\s*#![^\\n]*python.*") || content.matches("(?s).*?(?m)^\\s*(?:async\\s+)?def\\s+\\w+\\s*\\([^\\n]*\\)\\s*(?:->[^:]+)?:.*")) return "python";
        if (content.matches("(?s).*?(?m)^\\s*(?:(?:export|async)\\s+)*(?:function\\s+\\w+\\s*\\(|(?:let|const|var)\\s+\\w+\\s*=).*")) return "javascript";
        if (content.matches("(?s).*\\b(?:public\\s+static\\s+void\\s+main|import\\s+java\\.|package\\s+[\\w.]+\\s*;).*")) return "java";
        if (content.contains("std::") || content.matches("(?s).*#\\s*include\\s*<(?:iostream|vector|string)>.*")) return "cpp";
        if (content.matches("(?s).*#\\s*include\\s*[<\"].*")) return "c";
        return "unknown";
    }

    public static Map<String, Object> localEvidence(Map<String, Object> structure) {
        List<Map<String, Object>> files = new ArrayList<>();
        Map<String, Object> scope = ScoringScopeService.map(structure.get("scoring_scope"));
        StringBuilder markdown = new StringBuilder(scope.getOrDefault("report_markdown", "").toString()).append("\n\n## 语言与 AST 规则证据\n\n证据辅助语义评分，不生成关键词分数，不与 AI 分数取平均。\n\n");
        String declared = String.valueOf(structure.getOrDefault("declared_language", structure.getOrDefault("language", "auto")));
        boolean reviewRequired = Boolean.TRUE.equals(scope.get("review_required"));
        if (structure.get("file_tree") instanceof List<?> tree) {
            for (Object value : tree) {
                if (!(value instanceof Map<?, ?> file)) continue;
                String path = String.valueOf(file.get("path"));
                String lang = language(path);
                if ("unknown".equals(lang) && file.get("language") != null) lang = file.get("language").toString();
                if (path.toLowerCase(Locale.ROOT).endsWith(".h") && "cpp".equals(file.get("language"))) lang = "cpp";
                List<Map<String, Object>> facts = new ArrayList<>();
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("file", path);
                entry.put("language", lang);
                entry.put("facts", facts);
                entry.put("status", "unverified");
                if ("java".equals(lang) && !Boolean.TRUE.equals(file.get("content_truncated"))) {
                    try {
                        var unit = StaticJavaParser.parse(String.valueOf(file.get("content")));
                        unit.walk(node -> {
                            String kind = node.getClass().getSimpleName();
                            String concept = switch (kind) {
                                case "VariableDeclarator" -> "variable";
                                case "MethodDeclaration", "ConstructorDeclaration" -> "function";
                                case "MethodCallExpr" -> "call";
                                case "IfStmt", "SwitchStmt", "SwitchExpr" -> "condition";
                                case "ForStmt", "ForEachStmt", "WhileStmt", "DoStmt" -> "loop";
                                case "ArrayCreationExpr", "ArrayInitializerExpr" -> "array";
                                default -> "";
                            };
                            if (!concept.isEmpty() && facts.size() < 80) facts.add(fact(node, concept, path));
                        });
                        entry.put("status", "verified");
                    } catch (RuntimeException ex) {
                        entry.put("reason", "Java AST 解析失败；无法验证不等于知识点缺失。");
                    }
                } else {
                    entry.put("reason", "多语言 AST 服务不可用，当前文件需结合源码进行语义复核。");
                }
                boolean mismatch = !List.of("auto", "mixed", "unknown", "").contains(declared) && !declared.equals(lang);
                entry.put("language_mismatch", mismatch);
                reviewRequired |= mismatch || !"verified".equals(entry.get("status"));
                files.add(entry);
                markdown.append("- ").append(path).append(": ").append(lang).append("，")
                        .append("verified".equals(entry.get("status")) ? "AST 已解析" : entry.get("reason")).append("\n");
                if (mismatch) markdown.append("  - 与教师指定语言 ").append(declared).append(" 不符，请结合要求复核。\n");
                for (var fact : facts.stream().limit(12).toList()) markdown.append("  - ").append(fact.get("concept"))
                        .append(": 第 ").append(fact.get("line")).append(" 行（").append(fact.get("node_type")).append("）\n");
            }
        }
        Map<String, Object> result = new LinkedHashMap<>(Map.of("version", "semantic-v1", "model_name", "language-ast-evidence", "model_source", "evidence",
                "files", files, "dimension_scores", List.of(), "review_required", reviewRequired || files.isEmpty(), "report_markdown", markdown.toString()));
        result.put("scoring_scope", scope); result.put("scope_id", scope.getOrDefault("scope_id", ""));
        return result;
    }

    private static Map<String, Object> fact(Node node, String concept, String path) {
        return Map.of("concept", concept, "node_type", node.getClass().getSimpleName(), "file", path,
                "line", node.getBegin().map(position -> position.line).orElse(1), "end_line", node.getEnd().map(position -> position.line).orElse(1));
    }
}
