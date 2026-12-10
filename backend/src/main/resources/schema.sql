CREATE TABLE IF NOT EXISTS t_user (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  username VARCHAR(50) NOT NULL UNIQUE,
  password VARCHAR(100) NOT NULL,
  role VARCHAR(20) NOT NULL,
  real_name VARCHAR(50),
  email VARCHAR(100),
  phone VARCHAR(30),
  class_name VARCHAR(500),
  id_card_encrypted VARCHAR(512),
  employee_no VARCHAR(50),
  college VARCHAR(100),
  teaching_course VARCHAR(200),
  teaching_class VARCHAR(500),
  need_password_change TINYINT DEFAULT 0,
  login_fail_count INT DEFAULT 0,
  locked_until TIMESTAMP,
  token_version INT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_assignment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  title VARCHAR(100) NOT NULL,
  course_name VARCHAR(100),
  description LONGTEXT,
  teacher_id BIGINT NOT NULL,
  language VARCHAR(50),
  class_name VARCHAR(500),
  start_time TIMESTAMP,
  end_time TIMESTAMP,
  late_policy VARCHAR(20) DEFAULT 'forbid',
  late_penalty_percent INT DEFAULT 0,
  rubric_template_id BIGINT,
  selected_rubric_item_ids LONGTEXT,
  normalized_rubric_json LONGTEXT,
  scoring_scope_json LONGTEXT,
  parent_assignment_id BIGINT,
  teacher_release_required TINYINT DEFAULT 0,
  semester_id BIGINT,
  status VARCHAR(20) DEFAULT 'draft',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_semester (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  name VARCHAR(100) NOT NULL,
  status VARCHAR(20) NOT NULL DEFAULT 'active',
  created_by BIGINT,
  archived_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_semester_student (
  semester_id BIGINT NOT NULL,
  student_id BIGINT NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (semester_id, student_id)
);

CREATE TABLE IF NOT EXISTS t_assignment_class (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  assignment_id BIGINT NOT NULL,
  class_name VARCHAR(50) NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (assignment_id, class_name)
);

CREATE TABLE IF NOT EXISTS t_file (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  file_name VARCHAR(255),
  storage_name VARCHAR(255),
  file_url VARCHAR(500),
  file_type VARCHAR(50),
  file_size BIGINT,
  uploader_id BIGINT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_submission (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  assignment_id BIGINT NOT NULL,
  student_id BIGINT NOT NULL,
  file_url VARCHAR(500) NOT NULL,
  file_name VARCHAR(255),
  submission_version INT DEFAULT 1,
  is_current TINYINT DEFAULT 1,
  project_structure_id BIGINT,
  language VARCHAR(50),
  file_count INT DEFAULT 0,
  upload_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  is_late TINYINT DEFAULT 0,
  status VARCHAR(20) DEFAULT 'uploaded',
  current_score DECIMAL(5,2),
  current_report_id BIGINT
);

CREATE TABLE IF NOT EXISTS t_project_structure (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  submission_id BIGINT NOT NULL,
  structure_json LONGTEXT,
  language VARCHAR(50),
  file_count INT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_rubric (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  assignment_id BIGINT NOT NULL,
  rubric_type VARCHAR(20) DEFAULT 'manual',
  file_url VARCHAR(500),
  rubric_json LONGTEXT NOT NULL,
  parsed_json LONGTEXT,
  version INT DEFAULT 1,
  rubric_version INT DEFAULT 1,
  is_active TINYINT DEFAULT 1,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_rubric_template (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  template_name VARCHAR(100) NOT NULL,
  description LONGTEXT,
  target_language VARCHAR(30),
  enabled TINYINT DEFAULT 1,
  created_by BIGINT,
  updated_by BIGINT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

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
  scoring_method VARCHAR(30),
  target_language VARCHAR(30),
  score_bands_json LONGTEXT,
  enabled TINYINT DEFAULT 1,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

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
);

CREATE TABLE IF NOT EXISTS t_ai_task (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  submission_id BIGINT NOT NULL,
  assignment_id BIGINT NOT NULL,
  batch_id VARCHAR(64),
  model_name VARCHAR(128),
  status VARCHAR(32) DEFAULT 'pending',
  prompt_tokens INT DEFAULT 0,
  completion_tokens INT DEFAULT 0,
  total_tokens INT DEFAULT 0,
  error_message LONGTEXT,
  retry_count INT DEFAULT 0,
  start_time TIMESTAMP,
  end_time TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  round_no INT DEFAULT 1,
  retry_mode VARCHAR(32) DEFAULT 'full',
  target_stages VARCHAR(128),
  rubric_hash VARCHAR(64),
  source_hash VARCHAR(64),
  scope_id VARCHAR(128),
  queued_at TIMESTAMP,
  heartbeat_at TIMESTAMP,
  lease_expires_at TIMESTAMP,
  worker_id VARCHAR(128),
  execution_id VARCHAR(64),
  lease_version INT NOT NULL DEFAULT 0,
  recovery_count INT NOT NULL DEFAULT 0,
  stream_message_id VARCHAR(64),
  dispatch_status VARCHAR(32) NOT NULL DEFAULT 'not_dispatched',
  dispatch_started_at TIMESTAMP,
  current_phase VARCHAR(32),
  active_lock_key VARCHAR(128),
  first_started_at TIMESTAMP,
  UNIQUE (active_lock_key)
);

CREATE TABLE IF NOT EXISTS t_ai_log (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_id BIGINT NOT NULL,
  submission_id BIGINT NOT NULL,
  level VARCHAR(20) DEFAULT 'INFO',
  message LONGTEXT,
  model_name VARCHAR(128),
  duration_ms BIGINT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_ai_report (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  submission_id BIGINT NOT NULL,
  task_id BIGINT,
  model_name VARCHAR(128),
  total_score DECIMAL(5,2),
  llm_status VARCHAR(32),
  keyword_status VARCHAR(32),
  ai_process_status VARCHAR(32),
  llm_score DECIMAL(5,2),
  keyword_score DECIMAL(5,2),
  ai_process_score DECIMAL(5,2),
  average_score DECIMAL(5,2),
  llm_result_json LONGTEXT,
  keyword_result_json LONGTEXT,
  ai_process_result_json LONGTEXT,
  score_json LONGTEXT,
  score_detail_json LONGTEXT,
  file_analysis_json LONGTEXT,
  token_usage INT DEFAULT 0,
  report_markdown LONGTEXT,
  suggestion LONGTEXT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  round_no INT DEFAULT 1,
  is_current TINYINT DEFAULT 0,
  report_status VARCHAR(32),
  scope_id VARCHAR(128),
  rubric_hash VARCHAR(64),
  source_hash VARCHAR(64)
);

CREATE TABLE IF NOT EXISTS t_teacher_review (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  submission_id BIGINT NOT NULL,
  ai_report_id BIGINT,
  teacher_id BIGINT NOT NULL,
  final_score DECIMAL(5,2),
  final_comment LONGTEXT,
  modified_json LONGTEXT,
  modified_markdown LONGTEXT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS t_grade_publish (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  submission_id BIGINT NOT NULL,
  assignment_id BIGINT NOT NULL,
  student_id BIGINT NOT NULL,
  final_score DECIMAL(5,2),
  report_id BIGINT,
  is_published TINYINT DEFAULT 0,
  published_at TIMESTAMP
);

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
  cached_prompt_tokens INT,
  cache_miss_tokens INT,
  non_reasoning_tokens INT,
  group_id VARCHAR(32),
  usage_source VARCHAR(20) NOT NULL DEFAULT 'unknown',
  latency_ms BIGINT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (idempotency_key)
);

CREATE TABLE IF NOT EXISTS t_ai_stage_result (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_id BIGINT NOT NULL,
  submission_id BIGINT NOT NULL,
  assignment_id BIGINT NOT NULL,
  round_no INT NOT NULL DEFAULT 1,
  stage VARCHAR(64) NOT NULL,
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
  started_at TIMESTAMP,
  finished_at TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (task_id, stage)
);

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
);
