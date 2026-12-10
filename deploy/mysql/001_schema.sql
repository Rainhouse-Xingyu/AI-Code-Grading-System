SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

CREATE TABLE IF NOT EXISTS `t_user` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `username` varchar(50) NOT NULL,
  `password` varchar(100) NOT NULL,
  `role` varchar(20) NOT NULL,
  `real_name` varchar(50) DEFAULT NULL,
  `email` varchar(100) DEFAULT NULL,
  `phone` varchar(30) DEFAULT NULL,
  `class_name` varchar(500) DEFAULT NULL,
  `id_card_encrypted` varchar(512) DEFAULT NULL,
  `employee_no` varchar(50) DEFAULT NULL,
  `college` varchar(100) DEFAULT NULL,
  `teaching_course` varchar(200) DEFAULT NULL,
  `teaching_class` varchar(500) DEFAULT NULL,
  `need_password_change` tinyint DEFAULT 0,
  `login_fail_count` int DEFAULT 0,
  `locked_until` datetime DEFAULT NULL,
  `token_version` int DEFAULT 0,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_assignment` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `title` varchar(100) NOT NULL,
  `course_name` varchar(100) DEFAULT NULL,
  `description` longtext,
  `teacher_id` bigint NOT NULL,
  `language` varchar(50) DEFAULT NULL,
  `class_name` varchar(500) DEFAULT NULL,
  `start_time` datetime DEFAULT NULL,
  `end_time` datetime DEFAULT NULL,
  `late_policy` varchar(20) DEFAULT 'forbid',
  `late_penalty_percent` int DEFAULT 0,
  `rubric_template_id` bigint DEFAULT NULL,
  `selected_rubric_item_ids` longtext,
  `normalized_rubric_json` longtext,
  `parent_assignment_id` bigint DEFAULT NULL,
  `teacher_release_required` tinyint DEFAULT 0,
  `semester_id` bigint DEFAULT NULL,
  `status` varchar(20) DEFAULT 'draft',
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_assignment_teacher` (`teacher_id`),
  KEY `idx_assignment_class` (`class_name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_semester` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `name` varchar(100) NOT NULL,
  `status` varchar(20) NOT NULL DEFAULT 'active',
  `created_by` bigint DEFAULT NULL,
  `archived_at` datetime DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_semester_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_semester_student` (
  `semester_id` bigint NOT NULL,
  `student_id` bigint NOT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`semester_id`, `student_id`),
  KEY `idx_semester_student_student` (`student_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_assignment_class` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `assignment_id` bigint NOT NULL,
  `class_name` varchar(50) NOT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_assignment_class` (`assignment_id`,`class_name`),
  KEY `idx_assignment_class_name` (`class_name`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_file` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `file_name` varchar(255) DEFAULT NULL,
  `storage_name` varchar(255) DEFAULT NULL,
  `file_url` varchar(500) DEFAULT NULL,
  `file_type` varchar(50) DEFAULT NULL,
  `file_size` bigint DEFAULT NULL,
  `uploader_id` bigint DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_file_uploader` (`uploader_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_submission` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `assignment_id` bigint NOT NULL,
  `student_id` bigint NOT NULL,
  `file_url` varchar(500) NOT NULL,
  `file_name` varchar(255) DEFAULT NULL,
  `submission_version` int DEFAULT 1,
  `is_current` tinyint DEFAULT 1,
  `project_structure_id` bigint DEFAULT NULL,
  `language` varchar(50) DEFAULT NULL,
  `file_count` int DEFAULT 0,
  `upload_time` datetime DEFAULT CURRENT_TIMESTAMP,
  `is_late` tinyint DEFAULT 0,
  `status` varchar(20) DEFAULT 'uploaded',
  `current_score` decimal(5,2) DEFAULT NULL,
  `current_report_id` bigint DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_submission_assignment` (`assignment_id`),
  KEY `idx_submission_student` (`student_id`),
  KEY `idx_submission_current` (`assignment_id`,`student_id`,`is_current`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_project_structure` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `submission_id` bigint NOT NULL,
  `structure_json` longtext,
  `language` varchar(50) DEFAULT NULL,
  `file_count` int DEFAULT 0,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_project_structure_submission` (`submission_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_rubric` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `assignment_id` bigint NOT NULL,
  `rubric_type` varchar(20) DEFAULT 'manual',
  `file_url` varchar(500) DEFAULT NULL,
  `rubric_json` longtext NOT NULL,
  `parsed_json` longtext,
  `version` int DEFAULT 1,
  `rubric_version` int DEFAULT 1,
  `is_active` tinyint DEFAULT 1,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_rubric_assignment` (`assignment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_rubric_template` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `template_name` varchar(100) NOT NULL,
  `description` longtext,
  `enabled` tinyint DEFAULT 1,
  `created_by` bigint DEFAULT NULL,
  `updated_by` bigint DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_rubric_template_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `template_id` bigint NOT NULL,
  `dimension_order` int NOT NULL,
  `dimension_name` varchar(100) NOT NULL,
  `point_order` int NOT NULL,
  `point_name` varchar(200) NOT NULL,
  `point_score` decimal(8,2) NOT NULL,
  `point_ratio` decimal(8,4) DEFAULT NULL,
  `criteria` longtext,
  `scoring_method` varchar(30) DEFAULT NULL,
  `score_bands_json` longtext,
  `enabled` tinyint DEFAULT 1,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_rubric_template_item_template` (`template_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_rubric_dimension_item` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `rubric_id` bigint DEFAULT NULL,
  `assignment_id` bigint NOT NULL,
  `dimension_order` int NOT NULL,
  `dimension_name` varchar(100) NOT NULL,
  `point_order` int NOT NULL,
  `point_name` varchar(200) NOT NULL,
  `point_score` decimal(8,2) NOT NULL,
  `point_ratio` decimal(8,4) DEFAULT NULL,
  `criteria` longtext,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_rubric_dimension_item_rubric` (`rubric_id`),
  KEY `idx_rubric_dimension_item_assignment` (`assignment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_ai_task` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `submission_id` bigint NOT NULL,
  `assignment_id` bigint NOT NULL,
  `batch_id` varchar(64) DEFAULT NULL,
  `model_name` varchar(128) DEFAULT NULL,
  `status` varchar(32) DEFAULT 'pending',
  `prompt_tokens` int DEFAULT 0,
  `completion_tokens` int DEFAULT 0,
  `total_tokens` int DEFAULT 0,
  `error_message` longtext,
  `retry_count` int DEFAULT 0,
  `start_time` datetime DEFAULT NULL,
  `end_time` datetime DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `round_no` int DEFAULT 1,
  `retry_mode` varchar(32) DEFAULT 'full',
  `target_stages` varchar(128) DEFAULT NULL,
  `rubric_hash` varchar(64) DEFAULT NULL,
  `source_hash` varchar(64) DEFAULT NULL,
  `scope_id` varchar(128) DEFAULT NULL,
  `queued_at` datetime DEFAULT NULL,
  `heartbeat_at` datetime DEFAULT NULL,
  `lease_expires_at` datetime DEFAULT NULL,
  `worker_id` varchar(128) DEFAULT NULL,
  `execution_id` varchar(64) DEFAULT NULL,
  `lease_version` int NOT NULL DEFAULT 0,
  `recovery_count` int NOT NULL DEFAULT 0,
  `stream_message_id` varchar(64) DEFAULT NULL,
  `dispatch_status` varchar(32) NOT NULL DEFAULT 'not_dispatched',
  `dispatch_started_at` datetime DEFAULT NULL,
  `current_phase` varchar(32) DEFAULT NULL,
  `active_lock_key` varchar(128) DEFAULT NULL,
  `first_started_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_ai_task_active_lock` (`active_lock_key`),
  KEY `idx_ai_task_batch` (`batch_id`),
  KEY `idx_ai_task_assignment` (`assignment_id`),
  KEY `idx_ai_task_submission` (`submission_id`),
  KEY `idx_ai_task_status_lease` (`status`, `lease_expires_at`),
  KEY `idx_ai_task_status_dispatch` (`status`, `dispatch_status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_ai_log` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `task_id` bigint NOT NULL,
  `submission_id` bigint NOT NULL,
  `level` varchar(20) DEFAULT 'INFO',
  `message` longtext,
  `model_name` varchar(128) DEFAULT NULL,
  `duration_ms` bigint DEFAULT 0,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_ai_log_task` (`task_id`),
  KEY `idx_ai_log_submission` (`submission_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_ai_report` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `submission_id` bigint NOT NULL,
  `task_id` bigint DEFAULT NULL,
  `model_name` varchar(128) DEFAULT NULL,
  `total_score` decimal(5,2) DEFAULT NULL,
  `llm_status` varchar(32) DEFAULT NULL,
  `keyword_status` varchar(32) DEFAULT NULL,
  `ai_process_status` varchar(32) DEFAULT NULL,
  `llm_score` decimal(5,2) DEFAULT NULL,
  `keyword_score` decimal(5,2) DEFAULT NULL,
  `ai_process_score` decimal(5,2) DEFAULT NULL,
  `average_score` decimal(5,2) DEFAULT NULL,
  `llm_result_json` longtext,
  `keyword_result_json` longtext,
  `ai_process_result_json` longtext,
  `score_json` longtext,
  `score_detail_json` longtext,
  `file_analysis_json` longtext,
  `token_usage` int DEFAULT 0,
  `report_markdown` longtext,
  `suggestion` longtext,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `round_no` int DEFAULT 1,
  `is_current` tinyint DEFAULT 0,
  `report_status` varchar(32) DEFAULT NULL,
  `scope_id` varchar(128) DEFAULT NULL,
  `rubric_hash` varchar(64) DEFAULT NULL,
  `source_hash` varchar(64) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_ai_report_submission` (`submission_id`),
  KEY `idx_ai_report_task` (`task_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_teacher_review` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `submission_id` bigint NOT NULL,
  `ai_report_id` bigint DEFAULT NULL,
  `teacher_id` bigint NOT NULL,
  `final_score` decimal(5,2) DEFAULT NULL,
  `final_comment` longtext,
  `modified_json` longtext,
  `modified_markdown` longtext,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_teacher_review_submission` (`submission_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_grade_publish` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `submission_id` bigint NOT NULL,
  `assignment_id` bigint NOT NULL,
  `student_id` bigint NOT NULL,
  `final_score` decimal(5,2) DEFAULT NULL,
  `report_id` bigint DEFAULT NULL,
  `is_published` tinyint DEFAULT 0,
  `published_at` datetime DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_grade_publish_assignment` (`assignment_id`),
  KEY `idx_grade_publish_student` (`student_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_ai_call_usage` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `task_id` bigint NOT NULL,
  `submission_id` bigint NOT NULL,
  `assignment_id` bigint NOT NULL,
  `idempotency_key` varchar(128) NOT NULL,
  `attempt_index` int NOT NULL DEFAULT 1,
  `stage` varchar(32) NOT NULL DEFAULT 'source',
  `provider` varchar(32) NOT NULL DEFAULT 'deepseek',
  `requested_model` varchar(128) DEFAULT NULL,
  `model_name` varchar(128) DEFAULT NULL,
  `status` varchar(20) NOT NULL DEFAULT 'success',
  `error_code` varchar(64) DEFAULT NULL,
  `finish_reason` varchar(32) DEFAULT NULL,
  `http_status` int DEFAULT NULL,
  `prompt_tokens` int DEFAULT NULL,
  `completion_tokens` int DEFAULT NULL,
  `total_tokens` int DEFAULT NULL,
  `reasoning_tokens` int DEFAULT NULL,
  `cached_prompt_tokens` int DEFAULT NULL,
  `cache_miss_tokens` int DEFAULT NULL,
  `non_reasoning_tokens` int DEFAULT NULL,
  `group_id` varchar(32) DEFAULT NULL,
  `usage_source` varchar(20) NOT NULL DEFAULT 'unknown',
  `latency_ms` bigint DEFAULT 0,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_ai_call_usage_idempotency` (`idempotency_key`),
  KEY `idx_ai_call_usage_task` (`task_id`),
  KEY `idx_ai_call_usage_submission` (`submission_id`),
  KEY `idx_ai_call_usage_assignment` (`assignment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_ai_stage_result` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `task_id` bigint NOT NULL,
  `submission_id` bigint NOT NULL,
  `assignment_id` bigint NOT NULL,
  `round_no` int NOT NULL DEFAULT 1,
  `stage` varchar(64) NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'pending',
  `execution_id` varchar(64) DEFAULT NULL,
  `model_name` varchar(128) DEFAULT NULL,
  `error_code` varchar(64) DEFAULT NULL,
  `error_message` longtext,
  `scope_id` varchar(128) DEFAULT NULL,
  `rubric_hash` varchar(64) DEFAULT NULL,
  `source_hash` varchar(64) DEFAULT NULL,
  `score` decimal(5,2) DEFAULT NULL,
  `token_usage` int DEFAULT 0,
  `result_json` longtext,
  `started_at` datetime DEFAULT NULL,
  `finished_at` datetime DEFAULT NULL,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_ai_stage_task_stage` (`task_id`, `stage`),
  KEY `idx_ai_stage_submission_round` (`submission_id`, `round_no`),
  KEY `idx_ai_stage_assignment` (`assignment_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS `t_ai_dead_letter` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `task_id` bigint NOT NULL,
  `submission_id` bigint NOT NULL,
  `assignment_id` bigint NOT NULL,
  `round_no` int NOT NULL DEFAULT 1,
  `execution_id` varchar(64) DEFAULT NULL,
  `failure_stage` varchar(32) NOT NULL,
  `error_type` varchar(64) NOT NULL,
  `error_message` varchar(1000) DEFAULT NULL,
  `retry_count` int NOT NULL DEFAULT 0,
  `first_failed_at` datetime NOT NULL,
  `last_failed_at` datetime NOT NULL,
  `stage_result_ids` varchar(255) DEFAULT NULL,
  `usage_record_ids` varchar(255) DEFAULT NULL,
  `safe_to_retry` tinyint NOT NULL DEFAULT 1,
  `status` varchar(32) NOT NULL DEFAULT 'open',
  `resolution_note` varchar(500) DEFAULT NULL,
  `created_at` datetime DEFAULT CURRENT_TIMESTAMP,
  `updated_at` datetime DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_ai_dead_letter_exec_stage` (`task_id`, `execution_id`, `failure_stage`),
  KEY `idx_ai_dead_letter_status` (`status`, `last_failed_at`),
  KEY `idx_ai_dead_letter_assignment` (`assignment_id`),
  KEY `idx_ai_dead_letter_submission` (`submission_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

INSERT INTO `t_user`
  (`username`, `password`, `role`, `real_name`, `need_password_change`, `login_fail_count`, `token_version`)
VALUES
  ('admin', '$2a$10$uL6.NfU18h7tij7fjBfdrOHo9UpksmkfdkotLObczLNJo3dPNomEq', 'admin', '系统管理员', 0, 0, 0)
ON DUPLICATE KEY UPDATE
  `password` = VALUES(`password`),
  `role` = 'admin',
  `real_name` = VALUES(`real_name`),
  `need_password_change` = 0,
  `login_fail_count` = 0,
  `locked_until` = NULL;

INSERT INTO `t_semester` (`name`, `status`)
SELECT '当前学期', 'active'
WHERE NOT EXISTS (SELECT 1 FROM `t_semester` WHERE `status` = 'active');

UPDATE `t_assignment`
SET `semester_id` = (SELECT `id` FROM `t_semester` WHERE `status` = 'active' ORDER BY `id` DESC LIMIT 1)
WHERE `semester_id` IS NULL;

INSERT IGNORE INTO `t_semester_student` (`semester_id`, `student_id`)
SELECT s.`id`, u.`id`
FROM `t_semester` s
JOIN `t_user` u ON u.`role` = 'student'
WHERE s.`status` = 'active';

SET FOREIGN_KEY_CHECKS = 1;
