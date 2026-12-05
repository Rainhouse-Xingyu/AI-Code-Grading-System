ALTER TABLE t_assignment ADD COLUMN scoring_scope_json LONGTEXT;
ALTER TABLE t_rubric_template ADD COLUMN target_language VARCHAR(30) DEFAULT NULL;
ALTER TABLE t_rubric_template_item ADD COLUMN target_language VARCHAR(30) DEFAULT NULL;
