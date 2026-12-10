-- M03: Async task reliability, Redis Streams dispatch tracking, execution leases/heartbeats,
-- cross-instance DB mutual exclusion (active_lock_key), and persistent dead-letter management.
-- Purely additive migration: preserves all historical tasks, reports, stage results, reviews,
-- published grades, and token usage ledgers. Does NOT alter historical running tasks or clear Redis queues.

ALTER TABLE t_ai_task
  MODIFY COLUMN status VARCHAR(32) DEFAULT 'pending',
  ADD COLUMN queued_at DATETIME DEFAULT NULL,
  ADD COLUMN heartbeat_at DATETIME DEFAULT NULL,
  ADD COLUMN lease_expires_at DATETIME DEFAULT NULL,
  ADD COLUMN worker_id VARCHAR(128) DEFAULT NULL,
  ADD COLUMN execution_id VARCHAR(64) DEFAULT NULL,
  ADD COLUMN lease_version INT NOT NULL DEFAULT 0,
  ADD COLUMN recovery_count INT NOT NULL DEFAULT 0,
  ADD COLUMN stream_message_id VARCHAR(64) DEFAULT NULL,
  ADD COLUMN dispatch_status VARCHAR(32) NOT NULL DEFAULT 'not_dispatched',
  ADD COLUMN dispatch_started_at DATETIME DEFAULT NULL,
  ADD COLUMN current_phase VARCHAR(32) DEFAULT NULL,
  ADD COLUMN active_lock_key VARCHAR(128) DEFAULT NULL,
  ADD UNIQUE KEY uq_ai_task_active_lock (active_lock_key),
  ADD KEY idx_ai_task_status_lease (status, lease_expires_at),
  ADD KEY idx_ai_task_status_dispatch (status, dispatch_status);

CREATE TABLE IF NOT EXISTS t_ai_dead_letter (
  id BIGINT NOT NULL AUTO_INCREMENT,
  task_id BIGINT NOT NULL,
  submission_id BIGINT NOT NULL,
  assignment_id BIGINT NOT NULL,
  round_no INT NOT NULL DEFAULT 1,
  execution_id VARCHAR(64) DEFAULT NULL,
  failure_stage VARCHAR(32) NOT NULL,
  error_type VARCHAR(64) NOT NULL,
  error_message VARCHAR(1000) DEFAULT NULL,
  retry_count INT NOT NULL DEFAULT 0,
  first_failed_at DATETIME NOT NULL,
  last_failed_at DATETIME NOT NULL,
  stage_result_ids VARCHAR(255) DEFAULT NULL,
  usage_record_ids VARCHAR(255) DEFAULT NULL,
  safe_to_retry TINYINT NOT NULL DEFAULT 1,
  status VARCHAR(32) NOT NULL DEFAULT 'open',
  resolution_note VARCHAR(500) DEFAULT NULL,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uq_ai_dead_letter_exec_stage (task_id, execution_id, failure_stage),
  KEY idx_ai_dead_letter_status (status, last_failed_at),
  KEY idx_ai_dead_letter_assignment (assignment_id),
  KEY idx_ai_dead_letter_submission (submission_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
