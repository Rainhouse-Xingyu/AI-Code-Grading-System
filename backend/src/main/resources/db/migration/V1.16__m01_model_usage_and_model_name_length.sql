-- M01-07: Widen model_name columns to preserve real upstream model IDs
-- and create persistent idempotent model-call usage ledger table.

ALTER TABLE t_ai_task MODIFY COLUMN model_name VARCHAR(128) DEFAULT NULL;
ALTER TABLE t_ai_log MODIFY COLUMN model_name VARCHAR(128) DEFAULT NULL;
ALTER TABLE t_ai_report MODIFY COLUMN model_name VARCHAR(128) DEFAULT NULL;

CREATE TABLE IF NOT EXISTS t_ai_call_usage (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  submission_id BIGINT NOT NULL,
  assignment_id BIGINT NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  attempt_index INT NOT NULL DEFAULT 1,
  stage VARCHAR(32) NOT NULL DEFAULT 'source',
  provider VARCHAR(32) NOT NULL DEFAULT 'deepseek',
  requested_model VARCHAR(128) DEFAULT NULL,
  model_name VARCHAR(128) DEFAULT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'success',
  error_code VARCHAR(64) DEFAULT NULL,
  finish_reason VARCHAR(32) DEFAULT NULL,
  http_status INT DEFAULT NULL,
  prompt_tokens INT DEFAULT NULL,
  completion_tokens INT DEFAULT NULL,
  total_tokens INT DEFAULT NULL,
  reasoning_tokens INT DEFAULT NULL,
  usage_source VARCHAR(20) NOT NULL DEFAULT 'unknown',
  latency_ms BIGINT DEFAULT 0,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uq_ai_call_usage_idempotency (idempotency_key),
  KEY idx_ai_call_usage_task (task_id),
  KEY idx_ai_call_usage_submission (submission_id),
  KEY idx_ai_call_usage_assignment (assignment_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
