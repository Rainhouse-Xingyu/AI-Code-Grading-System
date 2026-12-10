package com.rainexis.backend.service.business;

import com.rainexis.backend.common.BusinessException;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class RuntimeConfigService {
    private static final String AI_WORKER_CONCURRENCY = "AI_WORKER_CONCURRENCY";
    private static final int AI_WORKER_CONCURRENCY_MIN = 1;
    private static final int AI_WORKER_CONCURRENCY_MAX = 10;
    private static final Set<String> VALID_OUTPUT_TOKEN_PARAMS = Set.of("max_tokens", "max_completion_tokens", "omit");
    private static final Set<String> ALLOWED_KEYS = Set.of(
            "DEEPSEEK_API_KEY",
            "DEEPSEEK_BASE_URL",
            "LOCAL_AI_BASE_URL",
            "LOCAL_AI_API_KEY",
            "LOCAL_AI_MODEL",
            "AI_MODEL",
            "AI_PROVIDER",
            "DEEPSEEK_TIMEOUT_SECONDS",
            "LOCAL_AI_TIMEOUT_SECONDS",
            "AI_OUTPUT_TOKEN_PARAM",
            "AI_MAX_COMPLETION_TOKENS",
            "AI_MAX_COMPLETION_TOKENS_LIMIT",
            "LOCAL_AI_OUTPUT_TOKEN_PARAM",
            "LOCAL_AI_MAX_COMPLETION_TOKENS",
            "LOCAL_AI_MAX_COMPLETION_TOKENS_LIMIT",
            "AI_MAX_TASK_REQUESTS",
            "AI_MAX_TASK_DURATION_SECONDS",
            "DEEPSEEK_TOKEN_QUOTA",
            "AI_ENABLE_REMOTE",
            "AI_QUEUE_ENABLED",
            "AI_REDIS_QUEUE",
            "AI_DISPATCHER_ENABLED",
            "AI_MAX_CONCURRENT_TASKS",
            AI_WORKER_CONCURRENCY,
            "AI_DISPATCH_INTERVAL_MS",
            "AI_RUNNING_TIMEOUT_MINUTES",
            "STORAGE_ROOT",
            "JWT_SECRET",
            "JWT_EXPIRATION_HOURS",
            "DB_URL",
            "DB_USERNAME",
            "DB_PASSWORD",
            "REDIS_HOST",
            "REDIS_PORT",
            "REDIS_PASSWORD"
    );
    private static final Set<String> RESTART_REQUIRED_KEYS = Set.of(
            "STORAGE_ROOT",
            "JWT_SECRET",
            "JWT_EXPIRATION_HOURS",
            "DB_URL",
            "DB_USERNAME",
            "DB_PASSWORD",
            "REDIS_HOST",
            "REDIS_PORT",
            "REDIS_PASSWORD",
            "AI_REDIS_QUEUE",
            AI_WORKER_CONCURRENCY
    );
    private static final Set<String> SECRET_KEYS = Set.of(
            "DEEPSEEK_API_KEY",
            "LOCAL_AI_API_KEY",
            "JWT_SECRET",
            "DB_PASSWORD",
            "REDIS_PASSWORD"
    );

    private final Path envPath;
    private volatile Map<String, String> values = Map.of();

    public RuntimeConfigService(@Value("${APP_ENV_FILE:}") String configuredEnvPath) {
        this.envPath = resolveEnvPath(configuredEnvPath);
    }

    @PostConstruct
    public void load() {
        values = readEnvFile();
    }

    public List<Map<String, Object>> list() {
        Map<String, String> snapshot = values;
        return ALLOWED_KEYS.stream()
                .sorted()
                .map(key -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("key", key);
                    item.put("value", snapshot.getOrDefault(key, ""));
                    item.put("secret", SECRET_KEYS.contains(key));
                    item.put("restartRequired", RESTART_REQUIRED_KEYS.contains(key));
                    item.put("editable", true);
                    if (AI_WORKER_CONCURRENCY.equals(key)) {
                        item.put("inputType", "number");
                        item.put("min", AI_WORKER_CONCURRENCY_MIN);
                        item.put("max", AI_WORKER_CONCURRENCY_MAX);
                        item.put("defaultValue", "5");
                    }
                    return item;
                })
                .toList();
    }

    public synchronized List<Map<String, Object>> update(Map<String, String> updates) {
        if (updates == null || updates.isEmpty()) {
            return list();
        }
        Map<String, String> cleaned = new LinkedHashMap<>();
        updates.forEach((key, value) -> {
            if (!ALLOWED_KEYS.contains(key)) {
                throw BusinessException.badRequest("不支持修改的配置项: " + key);
            }
            cleaned.put(key, value == null ? "" : value.trim());
        });
        validateUpdates(cleaned);
        Map<String, String> next = new LinkedHashMap<>(values);
        next.putAll(cleaned);
        validateBudgetConsistency(next);
        writeEnvFile(next);
        values = next;
        return list();
    }

    public String get(String key, String fallback) {
        String value = values.get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    /**
     * Explicit empty string in .env overrides container/default fallback
     * (e.g., admin clearing LOCAL_AI_BASE_URL to disable backup model).
     */
    public String getAllowEmpty(String key, String fallback) {
        if (values.containsKey(key)) {
            String value = values.get(key);
            return value == null ? "" : value.trim();
        }
        return fallback;
    }

    public int getInt(String key, int fallback) {
        String value = get(key, "");
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public long getLong(String key, long fallback) {
        String value = get(key, "");
        if (value.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    public boolean getBoolean(String key, boolean fallback) {
        String value = get(key, "");
        if (value.isBlank()) {
            return fallback;
        }
        return "true".equalsIgnoreCase(value) || "1".equals(value) || "yes".equalsIgnoreCase(value);
    }

    public Path envPath() {
        return envPath;
    }

    private void validateUpdates(Map<String, String> updates) {
        String workerConcurrency = updates.get(AI_WORKER_CONCURRENCY);
        if (workerConcurrency != null && !workerConcurrency.isBlank()) {
            try {
                int value = Integer.parseInt(workerConcurrency);
                if (value < AI_WORKER_CONCURRENCY_MIN || value > AI_WORKER_CONCURRENCY_MAX) {
                    throw BusinessException.badRequest("模型评分并发数必须是 1 到 10 之间的整数");
                }
            } catch (NumberFormatException ex) {
                throw BusinessException.badRequest("模型评分并发数必须是 1 到 10 之间的整数");
            }
        }
        for (String paramKey : List.of("AI_OUTPUT_TOKEN_PARAM", "LOCAL_AI_OUTPUT_TOKEN_PARAM")) {
            String paramVal = updates.get(paramKey);
            if (paramVal != null && !paramVal.isBlank() && !VALID_OUTPUT_TOKEN_PARAMS.contains(paramVal.toLowerCase())) {
                throw BusinessException.badRequest(paramKey + " 仅支持 max_tokens、max_completion_tokens 或 omit");
            }
        }
        for (String tokenKey : List.of("AI_MAX_COMPLETION_TOKENS", "AI_MAX_COMPLETION_TOKENS_LIMIT", "LOCAL_AI_MAX_COMPLETION_TOKENS", "LOCAL_AI_MAX_COMPLETION_TOKENS_LIMIT")) {
            String tokenVal = updates.get(tokenKey);
            if (tokenVal != null && !tokenVal.isBlank()) {
                try {
                    int parsed = Integer.parseInt(tokenVal);
                    if (parsed < 1 || parsed > 1_000_000) {
                        throw BusinessException.badRequest(tokenKey + " 必须是 1 到 1000000 之间的整数");
                    }
                } catch (NumberFormatException ex) {
                    throw BusinessException.badRequest(tokenKey + " 必须是 1 到 1000000 之间的整数");
                }
            }
        }
        String maxReq = updates.get("AI_MAX_TASK_REQUESTS");
        if (maxReq != null && !maxReq.isBlank()) {
            try {
                int parsed = Integer.parseInt(maxReq);
                if (parsed < 1 || parsed > 20) {
                    throw BusinessException.badRequest("AI_MAX_TASK_REQUESTS 必须是 1 到 20 之间的整数");
                }
            } catch (NumberFormatException ex) {
                throw BusinessException.badRequest("AI_MAX_TASK_REQUESTS 必须是 1 到 20 之间的整数");
            }
        }
        String maxDur = updates.get("AI_MAX_TASK_DURATION_SECONDS");
        if (maxDur != null && !maxDur.isBlank()) {
            try {
                int parsed = Integer.parseInt(maxDur);
                if (parsed < 30 || parsed > 7200) {
                    throw BusinessException.badRequest("AI_MAX_TASK_DURATION_SECONDS 必须是 30 到 7200 之间的整数");
                }
            } catch (NumberFormatException ex) {
                throw BusinessException.badRequest("AI_MAX_TASK_DURATION_SECONDS 必须是 30 到 7200 之间的整数");
            }
        }
    }

    private void validateBudgetConsistency(Map<String, String> merged) {
        Integer primaryInit = parseOptionalInt(merged.get("AI_MAX_COMPLETION_TOKENS"));
        Integer primaryLimit = parseOptionalInt(merged.get("AI_MAX_COMPLETION_TOKENS_LIMIT"));
        if (primaryInit != null && primaryLimit != null && primaryInit > primaryLimit) {
            throw BusinessException.badRequest("主模型初始输出预算 AI_MAX_COMPLETION_TOKENS (" + primaryInit + ") 不能大于最大允许预算 AI_MAX_COMPLETION_TOKENS_LIMIT (" + primaryLimit + ")");
        }
        Integer localInit = parseOptionalInt(merged.get("LOCAL_AI_MAX_COMPLETION_TOKENS"));
        Integer localLimit = parseOptionalInt(merged.get("LOCAL_AI_MAX_COMPLETION_TOKENS_LIMIT"));
        if (localInit != null && localLimit != null && localInit > localLimit) {
            throw BusinessException.badRequest("备用模型初始输出预算 LOCAL_AI_MAX_COMPLETION_TOKENS (" + localInit + ") 不能大于最大允许预算 LOCAL_AI_MAX_COMPLETION_TOKENS_LIMIT (" + localLimit + ")");
        }
    }

    private Integer parseOptionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private Map<String, String> readEnvFile() {
        Map<String, String> result = new LinkedHashMap<>();
        if (!Files.exists(envPath)) {
            return result;
        }
        try {
            for (String line : Files.readAllLines(envPath, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains("=")) {
                    continue;
                }
                int index = trimmed.indexOf('=');
                String key = trimmed.substring(0, index).trim();
                if (ALLOWED_KEYS.contains(key)) {
                    result.put(key, unquote(trimmed.substring(index + 1).trim()));
                }
            }
            return result;
        } catch (IOException ex) {
            throw new BusinessException(500, "读取 .env 失败: " + ex.getMessage());
        }
    }

    private void writeEnvFile(Map<String, String> nextValues) {
        List<String> lines = new ArrayList<>();
        Set<String> written = new java.util.HashSet<>();
        if (Files.exists(envPath)) {
            try {
                for (String line : Files.readAllLines(envPath, StandardCharsets.UTF_8)) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("#") && trimmed.contains("=")) {
                        String key = trimmed.substring(0, trimmed.indexOf('=')).trim();
                        if (ALLOWED_KEYS.contains(key) && nextValues.containsKey(key)) {
                            lines.add(key + "=" + quoteIfNeeded(nextValues.get(key)));
                            written.add(key);
                            continue;
                        }
                    }
                    lines.add(line);
                }
            } catch (IOException ex) {
                throw new BusinessException(500, "读取 .env 失败: " + ex.getMessage());
            }
        }
        for (String key : ALLOWED_KEYS.stream().sorted().toList()) {
            if (!written.contains(key) && nextValues.containsKey(key)) {
                lines.add(key + "=" + quoteIfNeeded(nextValues.get(key)));
            }
        }
        try {
            Files.createDirectories(envPath.getParent());
            Files.write(envPath, lines, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new BusinessException(500, "写入 .env 失败: " + ex.getMessage());
        }
    }

    private Path resolveEnvPath(String configuredEnvPath) {
        if (configuredEnvPath != null && !configuredEnvPath.isBlank()) {
            return Paths.get(configuredEnvPath).toAbsolutePath().normalize();
        }
        Path userDir = Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        if (userDir.getFileName() != null && "backend".equals(userDir.getFileName().toString())) {
            Path projectEnv = userDir.resolve("../.env").normalize();
            if (Files.exists(projectEnv) || !Files.exists(userDir.resolve(".env"))) {
                return projectEnv;
            }
        }
        List<Path> candidates = List.of(userDir.resolve(".env"), userDir.resolve("../.env").normalize());
        for (Path candidate : candidates) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return candidates.get(0);
    }

    private String quoteIfNeeded(String value) {
        String safe = value == null ? "" : value;
        if (safe.contains(" ") || safe.contains("#")) {
            return "\"" + safe.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return safe;
    }

    private String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1).replace("\\\"", "\"").replace("\\\\", "\\");
        }
        return value;
    }
}
