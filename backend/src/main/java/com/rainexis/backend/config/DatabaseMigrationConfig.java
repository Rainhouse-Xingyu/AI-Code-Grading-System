package com.rainexis.backend.config;

import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOnDatabaseInitialization
public class DatabaseMigrationConfig {
    private static final Logger log = LoggerFactory.getLogger(DatabaseMigrationConfig.class);

    private final JdbcTemplate jdbcTemplate;

    public DatabaseMigrationConfig(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void migrate() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_assignment_class (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  assignment_id BIGINT NOT NULL,
                  class_name VARCHAR(50) NOT NULL,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (assignment_id, class_name)
                )
                """);
        createRubricTemplateTables();
        addColumnIfMissing("t_assignment", "scoring_scope_json", "LONGTEXT");
        addColumnIfMissing("t_rubric_template", "target_language", "VARCHAR(30)");
        addColumnIfMissing("t_rubric_template_item", "target_language", "VARCHAR(30)");
        widenAssignmentClassName();
        ensureUserColumns();
        ensureAssignmentRubricColumns();
        addColumnIfMissing("t_assignment", "parent_assignment_id", "BIGINT");
        addColumnIfMissing("t_assignment", "teacher_release_required", "TINYINT DEFAULT 0");
        addColumnIfMissing("t_rubric_template_item", "scoring_method", "VARCHAR(30)");
        addColumnIfMissing("t_rubric_template_item", "score_bands_json", "LONGTEXT");
        String releaseSchema = jdbcTemplate.execute((ConnectionCallback<String>) connection ->
                connection.getMetaData().getDatabaseProductName().toLowerCase().contains("mysql") ? connection.getCatalog() : connection.getSchema());
        Integer releaseIndex = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM information_schema.table_constraints WHERE LOWER(table_schema)=LOWER(?) AND LOWER(table_name)='t_assignment' AND LOWER(constraint_name)='uq_assignment_parent_class'", Integer.class, releaseSchema);
        if (releaseIndex == null || releaseIndex == 0) {
            try {
                jdbcTemplate.execute("ALTER TABLE t_assignment ADD CONSTRAINT uq_assignment_parent_class UNIQUE (parent_assignment_id, class_name)");
            } catch (Exception ex) {
                String msg = String.valueOf(ex.getMessage()).toLowerCase();
                if (!msg.contains("duplicate") && !msg.contains("already exists")) {
                    throw ex;
                }
                log.info("Concurrent peer already created uq_assignment_parent_class; continuing startup safely");
            }
        }
        ensureSemesterTables();
        ensureAiTaskColumns();
        ensureAiReportColumns();
        widenModelNameColumns();
        ensureAiCallUsageTable();
        ensureM02WorkflowColumnsAndStageTable();
        ensureM03ReliabilityColumnsAndDeadLetterTable();
        ensureM04AccuracyAndCostColumns();
        ensureGradingQueryIndexes();
        // M01-07: Do NOT unconditionally zero out fallback-local token usage on startup;
        // real LLM tokens consumed before falling back must be preserved.
        removeLegacySuperAdmin();
        jdbcTemplate.update("""
                INSERT INTO t_assignment_class (assignment_id, class_name)
                SELECT a.id, a.class_name
                FROM t_assignment a
                WHERE a.class_name IS NOT NULL
                  AND a.class_name <> ''
                  AND NOT EXISTS (
                    SELECT 1
                    FROM t_assignment_class ac
                    WHERE ac.assignment_id = a.id
                      AND ac.class_name = a.class_name
                  )
                """);
    }

    private void ensureAssignmentRubricColumns() {
        addColumnIfMissing("t_assignment", "course_name", "VARCHAR(100)");
        addColumnIfMissing("t_assignment", "rubric_template_id", "BIGINT");
        addColumnIfMissing("t_assignment", "selected_rubric_item_ids", "LONGTEXT");
        addColumnIfMissing("t_assignment", "normalized_rubric_json", "LONGTEXT");
    }

    private void ensureSemesterTables() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_semester (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  name VARCHAR(100) NOT NULL,
                  status VARCHAR(20) NOT NULL DEFAULT 'active',
                  created_by BIGINT,
                  archived_at TIMESTAMP NULL,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_semester_student (
                  semester_id BIGINT NOT NULL,
                  student_id BIGINT NOT NULL,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  PRIMARY KEY (semester_id, student_id)
                )
                """);
        addColumnIfMissing("t_assignment", "semester_id", "BIGINT");
        Integer total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM t_semester", Integer.class);
        if (total != null && total == 0) {
            jdbcTemplate.update("INSERT INTO t_semester (name, status) VALUES (?, 'active')", "当前学期");
        }
        List<Long> activeSemesterIds = jdbcTemplate.queryForList(
                "SELECT id FROM t_semester WHERE status = 'active' ORDER BY created_at DESC LIMIT 1",
                Long.class);
        if (activeSemesterIds.isEmpty()) {
            log.info("No active semester found; skipping legacy semester backfill");
            return;
        }
        Long semesterId = activeSemesterIds.get(0);
        jdbcTemplate.update("UPDATE t_assignment SET semester_id = ? WHERE semester_id IS NULL", semesterId);
        jdbcTemplate.update("""
                INSERT INTO t_semester_student (semester_id, student_id)
                SELECT ?, u.id FROM t_user u
                WHERE u.role = 'student'
                  AND NOT EXISTS (SELECT 1 FROM t_semester_student ss WHERE ss.semester_id = ? AND ss.student_id = u.id)
                """, semesterId, semesterId);
    }

    private void ensureAiTaskColumns() {
        addColumnIfMissing("t_ai_task", "batch_id", "VARCHAR(64)");
    }

    /** CREATE TABLE IF NOT EXISTS 不会升级已有表，旧库也必须补齐并行评分字段。 */
    private void ensureAiReportColumns() {
        for (String column : List.of("llm_status", "keyword_status", "ai_process_status")) {
            addColumnIfMissing("t_ai_report", column, "VARCHAR(20)");
        }
        for (String column : List.of("llm_score", "keyword_score", "ai_process_score", "average_score")) {
            addColumnIfMissing("t_ai_report", column, "DECIMAL(5,2)");
        }
        for (String column : List.of("llm_result_json", "keyword_result_json", "ai_process_result_json")) {
            addColumnIfMissing("t_ai_report", column, "LONGTEXT");
        }
    }

    /** M01-07: Widen model_name columns to preserve real upstream model IDs (>50 chars). */
    private void widenModelNameColumns() {
        for (String table : List.of("t_ai_task", "t_ai_log", "t_ai_report")) {
            try {
                jdbcTemplate.execute("ALTER TABLE " + table + " MODIFY COLUMN model_name VARCHAR(128)");
            } catch (Exception mysqlEx) {
                try {
                    jdbcTemplate.execute("ALTER TABLE " + table + " ALTER COLUMN model_name VARCHAR(128)");
                } catch (Exception h2Ex) {
                    log.debug("Skip widening {}.model_name: {}", table, h2Ex.getMessage());
                }
            }
        }
    }

    /** M01-07: Persistent idempotent model-call usage ledger surviving report deletion/re-scoring. */
    private void ensureAiCallUsageTable() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_ai_call_usage (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  task_id BIGINT NOT NULL,
                  submission_id BIGINT NOT NULL,
                  assignment_id BIGINT NOT NULL,
                  idempotency_key VARCHAR(128) NOT NULL,
                  attempt_index INT NOT NULL DEFAULT 1,
                  stage VARCHAR(32) NOT NULL DEFAULT 'source',
                  provider VARCHAR(32) NOT NULL DEFAULT 'deepseek',
                  requested_model VARCHAR(128),
                  model_name VARCHAR(128),
                  status VARCHAR(20) NOT NULL DEFAULT 'success',
                  error_code VARCHAR(64),
                  finish_reason VARCHAR(32),
                  http_status INT,
                  prompt_tokens INT,
                  completion_tokens INT,
                  total_tokens INT,
                  reasoning_tokens INT,
                  usage_source VARCHAR(20) NOT NULL DEFAULT 'unknown',
                  latency_ms BIGINT DEFAULT 0,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (idempotency_key)
                )
                """);
    }

    /** M02: Additive stage persistence table and round/version tracking columns (idempotent, preserves all legacy data). */
    private void ensureM02WorkflowColumnsAndStageTable() {
        addColumnIfMissing("t_ai_task", "round_no", "INT DEFAULT 1");
        addColumnIfMissing("t_ai_task", "retry_mode", "VARCHAR(32) DEFAULT 'full'");
        addColumnIfMissing("t_ai_task", "target_stages", "VARCHAR(128)");
        addColumnIfMissing("t_ai_task", "rubric_hash", "VARCHAR(64)");
        addColumnIfMissing("t_ai_task", "source_hash", "VARCHAR(64)");
        addColumnIfMissing("t_ai_task", "scope_id", "VARCHAR(128)");

        addColumnIfMissing("t_ai_report", "round_no", "INT DEFAULT 1");
        addColumnIfMissing("t_ai_report", "is_current", "TINYINT DEFAULT 0");
        addColumnIfMissing("t_ai_report", "report_status", "VARCHAR(32)");
        addColumnIfMissing("t_ai_report", "scope_id", "VARCHAR(128)");
        addColumnIfMissing("t_ai_report", "rubric_hash", "VARCHAR(64)");
        addColumnIfMissing("t_ai_report", "source_hash", "VARCHAR(64)");

        for (String col : List.of("llm_status", "keyword_status", "ai_process_status")) {
            try {
                jdbcTemplate.execute("ALTER TABLE t_ai_report MODIFY COLUMN " + col + " VARCHAR(32)");
            } catch (Exception mysqlEx) {
                try {
                    jdbcTemplate.execute("ALTER TABLE t_ai_report ALTER COLUMN " + col + " VARCHAR(32)");
                } catch (Exception h2Ex) {
                    log.debug("Skip widening t_ai_report.{}: {}", col, h2Ex.getMessage());
                }
            }
        }

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_ai_stage_result (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  task_id BIGINT NOT NULL,
                  submission_id BIGINT NOT NULL,
                  assignment_id BIGINT NOT NULL,
                  round_no INT NOT NULL DEFAULT 1,
                  stage VARCHAR(32) NOT NULL,
                  status VARCHAR(32) NOT NULL DEFAULT 'pending',
                  execution_id VARCHAR(64),
                  model_name VARCHAR(128),
                  error_code VARCHAR(64),
                  error_message LONGTEXT,
                  scope_id VARCHAR(128),
                  rubric_hash VARCHAR(64),
                  source_hash VARCHAR(64),
                  score DECIMAL(5,2),
                  token_usage INT DEFAULT 0,
                  result_json LONGTEXT,
                  started_at TIMESTAMP NULL,
                  finished_at TIMESTAMP NULL,
                  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (task_id, stage)
                )
                """);

        // Mark current reports strictly from authoritative t_submission.current_report_id; never alter scores or invent stage statuses.
        jdbcTemplate.update("""
                UPDATE t_ai_report
                SET is_current = 1
                WHERE is_current = 0
                  AND id IN (SELECT current_report_id FROM t_submission WHERE current_report_id IS NOT NULL)
                """);
    }

    /** M03: Additive task lease/heartbeat/outbox columns, DB active-task uniqueness guard, and dead-letter table (idempotent). */
    private void ensureM03ReliabilityColumnsAndDeadLetterTable() {
        try {
            jdbcTemplate.execute("ALTER TABLE t_ai_task MODIFY COLUMN status VARCHAR(32) DEFAULT 'pending'");
        } catch (Exception mysqlEx) {
            try {
                jdbcTemplate.execute("ALTER TABLE t_ai_task ALTER COLUMN status VARCHAR(32)");
            } catch (Exception h2Ex) {
                log.debug("Skip widening t_ai_task.status: {}", h2Ex.getMessage());
            }
        }
        addColumnIfMissing("t_ai_task", "queued_at", "TIMESTAMP NULL");
        addColumnIfMissing("t_ai_task", "heartbeat_at", "TIMESTAMP NULL");
        addColumnIfMissing("t_ai_task", "lease_expires_at", "TIMESTAMP NULL");
        addColumnIfMissing("t_ai_task", "worker_id", "VARCHAR(128)");
        addColumnIfMissing("t_ai_task", "execution_id", "VARCHAR(64)");
        addColumnIfMissing("t_ai_task", "lease_version", "INT NOT NULL DEFAULT 0");
        addColumnIfMissing("t_ai_task", "recovery_count", "INT NOT NULL DEFAULT 0");
        addColumnIfMissing("t_ai_task", "stream_message_id", "VARCHAR(64)");
        addColumnIfMissing("t_ai_task", "dispatch_status", "VARCHAR(32) NOT NULL DEFAULT 'not_dispatched'");
        addColumnIfMissing("t_ai_task", "dispatch_started_at", "TIMESTAMP NULL");
        addColumnIfMissing("t_ai_task", "current_phase", "VARCHAR(32)");
        addColumnIfMissing("t_ai_task", "active_lock_key", "VARCHAR(128)");

        ensureUniqueConstraint("t_ai_task", "uq_ai_task_active_lock", "active_lock_key");

        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_ai_dead_letter (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  task_id BIGINT NOT NULL,
                  submission_id BIGINT NOT NULL,
                  assignment_id BIGINT NOT NULL,
                  round_no INT NOT NULL DEFAULT 1,
                  execution_id VARCHAR(64),
                  failure_stage VARCHAR(32) NOT NULL,
                  error_type VARCHAR(64) NOT NULL,
                  error_message VARCHAR(1000),
                  retry_count INT NOT NULL DEFAULT 0,
                  first_failed_at TIMESTAMP NOT NULL,
                  last_failed_at TIMESTAMP NOT NULL,
                  stage_result_ids VARCHAR(255),
                  usage_record_ids VARCHAR(255),
                  safe_to_retry TINYINT NOT NULL DEFAULT 1,
                  status VARCHAR(32) NOT NULL DEFAULT 'open',
                  resolution_note VARCHAR(500),
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE (task_id, execution_id, failure_stage)
                )
                """);
        ensureIndexIfMissing("t_ai_task", "idx_ai_task_status_lease", "status, lease_expires_at");
        ensureIndexIfMissing("t_ai_task", "idx_ai_task_status_dispatch", "status, dispatch_status");
        ensureIndexIfMissing("t_ai_dead_letter", "idx_ai_dead_letter_status", "status, last_failed_at");
        ensureIndexIfMissing("t_ai_dead_letter", "idx_ai_dead_letter_assignment", "assignment_id");
        ensureIndexIfMissing("t_ai_dead_letter", "idx_ai_dead_letter_submission", "submission_id");
        backfillActiveTaskLockKeysSafely();
    }

    /** M04: Additive cumulative execution anchor, Token breakdown columns (cache/non-reasoning/group), and stage column widening. */
    private void ensureM04AccuracyAndCostColumns() {
        addColumnIfMissing("t_ai_task", "first_started_at", "DATETIME NULL");
        addColumnIfMissing("t_ai_call_usage", "cached_prompt_tokens", "INT NULL");
        addColumnIfMissing("t_ai_call_usage", "cache_miss_tokens", "INT NULL");
        addColumnIfMissing("t_ai_call_usage", "non_reasoning_tokens", "INT NULL");
        addColumnIfMissing("t_ai_call_usage", "group_id", "VARCHAR(32)");
        try {
            jdbcTemplate.execute("ALTER TABLE t_ai_stage_result MODIFY COLUMN stage VARCHAR(64) NOT NULL");
        } catch (Exception mysqlEx) {
            try {
                jdbcTemplate.execute("ALTER TABLE t_ai_stage_result ALTER COLUMN stage VARCHAR(64) NOT NULL");
            } catch (Exception h2Ex) {
                log.debug("Skip widening t_ai_stage_result.stage: {}", h2Ex.getMessage());
            }
        }
        try {
            jdbcTemplate.update("""
                    UPDATE t_ai_task
                    SET first_started_at = start_time
                    WHERE first_started_at IS NULL AND start_time IS NOT NULL
                    """);
            jdbcTemplate.update("""
                    UPDATE t_ai_call_usage
                    SET non_reasoning_tokens = CASE
                        WHEN completion_tokens >= COALESCE(reasoning_tokens, 0) THEN completion_tokens - COALESCE(reasoning_tokens, 0)
                        ELSE 0
                    END
                    WHERE non_reasoning_tokens IS NULL AND completion_tokens IS NOT NULL
                    """);
        } catch (Exception ex) {
            log.warn("Backfill M04 columns failed safely: {}", ex.getMessage());
        }
    }

    /**
     * M03-R1-07 #5/#6: 安全回填存量活动任务的 active_lock_key。
     * - 同一 submission 仅有 1 条活动任务时自动回填 'sub:{submissionId}'；
     * - 同一 submission 存在多条存量重复活动任务时，绝不静默跳过并任其并发调度：记录告警日志，保留 NULL 并由调度器阻断并发，供管理员只读诊断去重。
     */
    private void backfillActiveTaskLockKeysSafely() {
        try {
            List<java.util.Map<String, Object>> grouped = jdbcTemplate.queryForList("""
                    SELECT submission_id, COUNT(*) AS cnt, MIN(id) AS single_id
                    FROM t_ai_task
                    WHERE status IN ('pending', 'queued', 'running', 'callback_pending')
                      AND submission_id IS NOT NULL
                    GROUP BY submission_id
                    """);
            int backfilled = 0;
            int duplicateSubmissions = 0;
            for (java.util.Map<String, Object> row : grouped) {
                Object subObj = row.get("submission_id");
                Object cntObj = row.get("cnt");
                Object idObj = row.get("single_id");
                if (!(subObj instanceof Number subNum) || !(cntObj instanceof Number cntNum) || !(idObj instanceof Number idNum)) {
                    continue;
                }
                long submissionId = subNum.longValue();
                long count = cntNum.longValue();
                if (count == 1L) {
                    int updated = jdbcTemplate.update("""
                            UPDATE t_ai_task
                            SET active_lock_key = ?
                            WHERE id = ? AND active_lock_key IS NULL
                            """, "sub:" + submissionId, idNum.longValue());
                    if (updated > 0) backfilled++;
                } else if (count > 1L) {
                    duplicateSubmissions++;
                    log.warn("M03 migration detected {} duplicate active tasks for submission_id={}; leaving active_lock_key NULL and blocking uncontrolled dispatch until admin deduplication via /api/v1/ai-tasks/diagnostics/stale",
                            count, submissionId);
                }
            }
            if (backfilled > 0 || duplicateSubmissions > 0) {
                log.info("M03 active_lock_key backfill finished: backfilled={}, duplicateSubmissionsBlocked={}", backfilled, duplicateSubmissions);
            }
        } catch (Exception ex) {
            log.warn("Skip M03 active_lock_key backfill: {}", ex.getMessage());
        }
    }

    private void ensureGradingQueryIndexes() {
        ensureIndexIfMissing("t_ai_task", "idx_ai_task_batch", "batch_id");
        ensureIndexIfMissing("t_ai_call_usage", "idx_ai_call_usage_task", "task_id");
        ensureIndexIfMissing("t_ai_call_usage", "idx_ai_call_usage_submission", "submission_id");
        ensureIndexIfMissing("t_ai_call_usage", "idx_ai_call_usage_assignment", "assignment_id");
        ensureIndexIfMissing("t_ai_stage_result", "idx_ai_stage_submission_round", "submission_id, round_no");
        ensureIndexIfMissing("t_ai_stage_result", "idx_ai_stage_assignment", "assignment_id");
    }

    private void ensureIndexIfMissing(String table, String indexName, String columnList) {
        String create = indexName + " ON " + table + " (" + columnList + ")";
        String catalog = jdbcTemplate.execute((ConnectionCallback<String>) connection -> {
            String product = connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT);
            return (product.contains("mysql") || product.contains("mariadb")) ? connection.getCatalog() : null;
        });
        if (catalog == null) {
            jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS " + create);
            return;
        }

        String columns = String.join(",", columnList.split("\\s*,\\s*"));
        if (hasFullColumnIndexPrefix(catalog, table, columns)) {
            return;
        }
        try {
            jdbcTemplate.execute("CREATE INDEX " + create);
        } catch (DataAccessException ex) {
            if (!hasFullColumnIndexPrefix(catalog, table, columns)) {
                throw ex;
            }
            log.info("Concurrent migration already supplied index {} on {}", indexName, table);
        }
    }

    private boolean hasFullColumnIndexPrefix(String catalog, String table, String columns) {
        int width = columns.split(",").length;
        Integer matches = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM (
                  SELECT index_name FROM information_schema.statistics
                  WHERE table_schema = ? AND table_name = ? AND seq_in_index <= ? AND index_type = 'BTREE'
                  GROUP BY index_name
                  HAVING COUNT(*) = ? AND COUNT(sub_part) = 0
                    AND GROUP_CONCAT(LOWER(column_name) ORDER BY seq_in_index) = ?
                ) matching_indexes
                """, Integer.class, catalog, table, width, width, columns);
        return matches != null && matches > 0;
    }

    private void ensureUniqueConstraint(String table, String constraintName, String columnList) {
        try {
            String currentSchema = jdbcTemplate.execute((ConnectionCallback<String>) connection -> {
                String productName = connection.getMetaData().getDatabaseProductName().toLowerCase();
                return (productName.contains("mysql") || productName.contains("mariadb"))
                        ? connection.getCatalog() : connection.getSchema();
            });
            Integer exists = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.table_constraints
                    WHERE LOWER(table_schema)=LOWER(?) AND LOWER(table_name)=LOWER(?) AND LOWER(constraint_name)=LOWER(?)
                    """, Integer.class, currentSchema, table, constraintName);
            if (exists != null && exists > 0) {
                return;
            }
            // In H2, unnamed UNIQUE (active_lock_key) from schema.sql may already exist with a generated name; try safely.
            jdbcTemplate.execute("ALTER TABLE " + table + " ADD CONSTRAINT " + constraintName + " UNIQUE (" + columnList + ")");
        } catch (Exception ex) {
            log.debug("Skip adding unique constraint {} on {}: {}", constraintName, table, ex.getMessage());
        }
    }

    private void ensureUserColumns() {
        addColumnIfMissing("t_user", "id_card_encrypted", "VARCHAR(512)");
        addColumnIfMissing("t_user", "employee_no", "VARCHAR(50)");
        addColumnIfMissing("t_user", "college", "VARCHAR(100)");
        addColumnIfMissing("t_user", "teaching_course", "VARCHAR(200)");
        addColumnIfMissing("t_user", "teaching_class", "VARCHAR(500)");
    }

    private void removeLegacySuperAdmin() {
        int converted = jdbcTemplate.update("""
                UPDATE t_user
                SET role = 'admin'
                WHERE role = 'super_admin'
                  AND username <> 'superadmin'
                """);
        int deleted = jdbcTemplate.update("DELETE FROM t_user WHERE username = ?", "superadmin");
        if (converted > 0 || deleted > 0) {
            log.info("Removed legacy super-admin role: converted={}, deleted={}", converted, deleted);
        }
    }

    private void createRubricTemplateTables() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_rubric_template (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  template_name VARCHAR(100) NOT NULL,
                  description LONGTEXT,
                  enabled TINYINT DEFAULT 1,
                  created_by BIGINT,
                  updated_by BIGINT,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_rubric_template_item (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  template_id BIGINT NOT NULL,
                  dimension_order INT NOT NULL,
                  dimension_name VARCHAR(100) NOT NULL,
                  point_order INT NOT NULL,
                  point_name VARCHAR(200) NOT NULL,
                  point_score DECIMAL(8,2) NOT NULL,
                  point_ratio DECIMAL(8,4),
                  criteria LONGTEXT,
                  enabled TINYINT DEFAULT 1,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS t_rubric_dimension_item (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  rubric_id BIGINT,
                  assignment_id BIGINT NOT NULL,
                  dimension_order INT NOT NULL,
                  dimension_name VARCHAR(100) NOT NULL,
                  point_order INT NOT NULL,
                  point_name VARCHAR(200) NOT NULL,
                  point_score DECIMAL(8,2) NOT NULL,
                  point_ratio DECIMAL(8,4),
                  criteria LONGTEXT,
                  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
                """);
    }

    private void widenAssignmentClassName() {
        try {
            jdbcTemplate.execute("ALTER TABLE t_assignment MODIFY COLUMN class_name VARCHAR(500)");
        } catch (Exception mysqlEx) {
            try {
                jdbcTemplate.execute("ALTER TABLE t_assignment ALTER COLUMN class_name VARCHAR(500)");
            } catch (Exception h2Ex) {
                log.debug("Skip widening t_assignment.class_name: {}", h2Ex.getMessage());
            }
        }
    }

    private void addColumnIfMissing(String table, String column, String definition) {
        String currentSchema = jdbcTemplate.execute((ConnectionCallback<String>) connection -> {
            String productName = connection.getMetaData().getDatabaseProductName().toLowerCase();
            if (productName.contains("mysql") || productName.contains("mariadb")) {
                return connection.getCatalog();
            }
            return connection.getSchema();
        });
        if (currentSchema == null || currentSchema.isBlank()) {
            throw new IllegalStateException("Unable to determine the current database schema");
        }
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM information_schema.columns
                WHERE LOWER(table_schema) = LOWER(?)
                  AND LOWER(table_name) = LOWER(?)
                  AND LOWER(column_name) = LOWER(?)
                """, Integer.class, currentSchema, table, column);
        if (count != null && count > 0) {
            return;
        }
        try {
            jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
        } catch (Exception ex) {
            String msg = String.valueOf(ex.getMessage()).toLowerCase();
            if (!msg.contains("duplicate") && !msg.contains("already exists")) {
                throw ex;
            }
            log.info("Concurrent peer already added column {}.{}; continuing startup safely", table, column);
        }
    }
}
