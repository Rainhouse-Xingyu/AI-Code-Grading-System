-- M04: Token breakdown (cache hit/miss, non-reasoning completion), adaptive batching group attribution,
-- stage column widening for per-group checkpoints (source_llm_g:<group_id>), and cumulative execution anchor (first_started_at).
-- Purely additive & backward-compatible: preserves all historical tasks, reports, stage results, reviews,
-- published grades, and token usage ledgers.

ALTER TABLE t_ai_task
  ADD COLUMN first_started_at DATETIME DEFAULT NULL;

ALTER TABLE t_ai_call_usage
  ADD COLUMN cached_prompt_tokens INT DEFAULT NULL,
  ADD COLUMN cache_miss_tokens INT DEFAULT NULL,
  ADD COLUMN non_reasoning_tokens INT DEFAULT NULL,
  ADD COLUMN group_id VARCHAR(32) DEFAULT NULL;

ALTER TABLE t_ai_stage_result
  MODIFY COLUMN stage VARCHAR(64) NOT NULL;

-- Backfill cumulative execution anchor and non-reasoning output tokens on historical rows (idempotent)
UPDATE t_ai_task
  SET first_started_at = start_time
  WHERE first_started_at IS NULL AND start_time IS NOT NULL;

UPDATE t_ai_call_usage
  SET non_reasoning_tokens = GREATEST(0, completion_tokens - COALESCE(reasoning_tokens, 0))
  WHERE non_reasoning_tokens IS NULL AND completion_tokens IS NOT NULL;
