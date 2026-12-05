package com.rainexis.backend.config;

import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
            jdbcTemplate.execute("ALTER TABLE t_assignment ADD CONSTRAINT uq_assignment_parent_class UNIQUE (parent_assignment_id, class_name)");
        }
        ensureSemesterTables();
        ensureAiTaskColumns();
        ensureAiReportColumns();
        normalizeFallbackTokenUsage();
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

    /** 旧版本曾把确定性兜底的字符估算写成 Token；兜底没有调用模型，真实用量应为 0。 */
    private void normalizeFallbackTokenUsage() {
        int updated = jdbcTemplate.update("""
                UPDATE t_ai_report
                SET token_usage = 0
                WHERE LOWER(COALESCE(model_name, '')) = 'fallback-local'
                  AND COALESCE(token_usage, 0) <> 0
                """);
        if (updated > 0) {
            log.info("Normalized token usage for {} deterministic fallback reports", updated);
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
        jdbcTemplate.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }
}
