-- M02: Workflow stage-level persistence, scoring round tracking, and non-destructive report history.
-- Purely additive migration: preserves all historical reports, teacher reviews, published grades, and token ledgers.

ALTER TABLE t_ai_task
  ADD COLUMN round_no INT DEFAULT 1,
  ADD COLUMN retry_mode VARCHAR(32) DEFAULT 'full',
  ADD COLUMN target_stages VARCHAR(128) DEFAULT NULL,
  ADD COLUMN rubric_hash VARCHAR(64) DEFAULT NULL,
  ADD COLUMN source_hash VARCHAR(64) DEFAULT NULL,
  ADD COLUMN scope_id VARCHAR(128) DEFAULT NULL;

ALTER TABLE t_ai_report
  MODIFY COLUMN llm_status VARCHAR(32) DEFAULT NULL,
  MODIFY COLUMN keyword_status VARCHAR(32) DEFAULT NULL,
  MODIFY COLUMN ai_process_status VARCHAR(32) DEFAULT NULL,
  ADD COLUMN round_no INT DEFAULT 1,
  ADD COLUMN is_current TINYINT DEFAULT 0,
  ADD COLUMN report_status VARCHAR(32) DEFAULT NULL,
  ADD COLUMN scope_id VARCHAR(128) DEFAULT NULL,
  ADD COLUMN rubric_hash VARCHAR(64) DEFAULT NULL,
  ADD COLUMN source_hash VARCHAR(64) DEFAULT NULL;

-- Backfill is_current ONLY from the explicit authoritative t_submission.current_report_id pointer.
-- Never alter scores or invent historical stage statuses.
UPDATE t_ai_report r
JOIN t_submission s ON s.current_report_id = r.id
SET r.is_current = 1
WHERE r.is_current = 0;

CREATE TABLE IF NOT EXISTS t_ai_stage_result (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  submission_id BIGINT NOT NULL,
  assignment_id BIGINT NOT NULL,
  round_no INT NOT NULL DEFAULT 1,
  stage VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL DEFAULT 'pending',
  execution_id VARCHAR(64) DEFAULT NULL,
  model_name VARCHAR(128) DEFAULT NULL,
  error_code VARCHAR(64) DEFAULT NULL,
  error_message LONGTEXT,
  scope_id VARCHAR(128) DEFAULT NULL,
  rubric_hash VARCHAR(64) DEFAULT NULL,
  source_hash VARCHAR(64) DEFAULT NULL,
  score DECIMAL(5,2) DEFAULT NULL,
  token_usage INT DEFAULT 0,
  result_json LONGTEXT,
  started_at DATETIME DEFAULT NULL,
  finished_at DATETIME DEFAULT NULL,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uq_ai_stage_task_stage (task_id, stage),
  KEY idx_ai_stage_submission_round (submission_id, round_no),
  KEY idx_ai_stage_assignment (assignment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
