"""M04-02: Single-call-first & error-driven adaptive batching with durable group checkpoints.

Rules:
1. Normal projects ALWAYS attempt a single unified LLM request first (no fixed 10-dim split).
2. Adaptive batching triggers ONLY on qualifying errors/conditions:
   - HTTP 413 (REQUEST_TOO_LARGE)
   - Context budget overflow / incomplete semantic source coverage
   - Output still truncated (OUTPUT_LIMIT_EXCEEDED) at max_tokens_limit
   - Repeated incomplete dimensions / JSON truncation with clear batching benefit
   NEVER triggers on 401/403 (AUTHENTICATION_ERROR), 404 (MODEL_NOT_FOUND), or config errors!
3. Dynamic grouping by language/file-scope/semantic affinity & budget (no hardcoded fixed size).
4. Strictly excludes all manual & AI-process dimensions.
5. Disjoint partition covering 100% of auto dimensions; NEVER re-normalizes max_score; NEVER pads missing dims to 0.
6. Each group checkpoint is persisted independently with (task_id, round_no, group_id, rubric_hash,
   source_hash, scope_id, group_plan_hash, model_name) so restarts/retries execute ONLY unfinished groups.
"""

from __future__ import annotations

from copy import deepcopy
import hashlib
import json
import math
from typing import Any

from app.scoring_scope import for_dimensions

BATCH_STRATEGY_VERSION = "adaptive-batch-v1"

NON_BATCHABLE_ERROR_CODES: set[str] = {
    "AUTHENTICATION_ERROR",
    "MODEL_NOT_FOUND",
    "CONFIGURATION_ERROR",
    "BAD_REQUEST",
    "CANCELLED",
    "LEASE_LOST",
}

BATCHABLE_ERROR_CODES: set[str] = {
    "REQUEST_TOO_LARGE",
    "CONTEXT_LIMIT_EXCEEDED",
    "OUTPUT_LIMIT_EXCEEDED",
    "INCOMPLETE_DIMENSIONS",
    "JSON_PARSE_ERROR",
    "EMPTY_CONTENT",
}


def should_trigger_adaptive_batch(
    *,
    error_code: str = "",
    error_message: str = "",
    coverage_incomplete: bool = False,
    auto_dim_count: int = 0,
    at_max_output_budget: bool = False,
    batch_enabled: bool = True,
) -> tuple[bool, str]:
    """Decide whether adaptive batching should trigger based on explicit error classification."""
    if not batch_enabled:
        return False, "adaptive_batch_disabled"
    if auto_dim_count < 2:
        return False, "insufficient_dimensions_to_split"
    code = str(error_code or "").strip().upper()
    msg_low = str(error_message or "").lower()

    if code in NON_BATCHABLE_ERROR_CODES:
        return False, f"non_batchable_error:{code}"
    if any(tok in msg_low for tok in ("model_not_found", "invalid_api_key", "unauthorized", "forbidden", "401", "403", "404")):
        return False, "non_batchable_auth_or_model_error"

    if code == "REQUEST_TOO_LARGE" or "413" in msg_low or "entity too large" in msg_low:
        return True, "http_413_request_too_large"
    if code == "CONTEXT_LIMIT_EXCEEDED" or any(tok in msg_low for tok in ("context length", "maximum context", "too many tokens", "prompt is too long")):
        return True, "context_budget_exceeded"
    if code == "OUTPUT_LIMIT_EXCEEDED" and at_max_output_budget:
        return True, "output_truncated_at_max_budget"
    if code in ("INCOMPLETE_DIMENSIONS", "JSON_PARSE_ERROR", "EMPTY_CONTENT") and auto_dim_count >= 2:
        return True, f"repeated_structural_failure:{code}"
    if coverage_incomplete:
        return True, "incomplete_single_request_source_coverage"
    return False, f"not_eligible:{code or 'none'}"


def _dimension_identity(dim: dict[str, Any]) -> str:
    dim_id = str(dim.get("dimension_id") or dim.get("id") or "").strip()
    name = str(dim.get("name") or "").strip()
    return dim_id or name


def _dimension_scope_key(dim: dict[str, Any], scope: dict[str, Any]) -> tuple[str, str]:
    name = str(dim.get("name") or "").strip()
    for entry in scope.get("dimension_scopes") or []:
        if isinstance(entry, dict) and str(entry.get("name") or "").strip() == name:
            langs = ",".join(sorted(str(x) for x in (entry.get("target_languages") or [])))
            files = ",".join(sorted(str(x) for x in (entry.get("scoring_files") or [])))
            return langs, files
    return "", ""


def _semantic_bucket_label(dim: dict[str, Any]) -> str:
    text = (str(dim.get("name") or "") + " " + str(dim.get("criteria") or "")).lower()
    if any(k in text for k in ("语法", "变量", "类型", "循环", "条件", "基础", "数组")):
        return "01_syntax_basics"
    if any(k in text for k in ("类", "对象", "封装", "继承", "多态", "接口", "泛型", "结构", "设计")):
        return "02_oop_architecture"
    if any(k in text for k in ("集合", "算法", "排序", "查找", "递归", "数据", "核心", "功能", "业务")):
        return "03_core_logic"
    if any(k in text for k in ("异常", "文件", "io", "线程", "并发", "网络", "数据库", "安全", "测试")):
        return "04_io_reliability"
    return "05_quality_other"


def plan_adaptive_groups(
    source_rubric: dict[str, Any],
    scoped_code_json: dict[str, Any],
    *,
    is_manual_fn: Any,
    is_ai_process_fn: Any,
    model_name: str = "",
    max_groups: int = 4,
    input_char_budget: int = 96_000,
    estimated_source_chars: int = 0,
    trigger_reason: str = "",
) -> dict[str, Any]:
    """Dynamically partition ONLY auto-scoring dimensions into disjoint balanced groups.

    Never hardcodes a fixed dimension count; preserves original max_score without re-normalization.
    """
    raw_dims = [d for d in (source_rubric.get("dimensions") or []) if isinstance(d, dict)]
    auto_dims = [d for d in raw_dims if not is_manual_fn(d) and not is_ai_process_fn(d)]
    if len(auto_dims) < 2:
        return {"groups": [], "group_plan_hash": "", "auto_dim_count": len(auto_dims)}

    scope = scoped_code_json.get("scoring_scope") if isinstance(scoped_code_json.get("scoring_scope"), dict) else {}
    # Order dimensions by (language_scope, semantic_cluster, original_index) so related dimensions share context
    indexed = list(enumerate(auto_dims))
    indexed.sort(key=lambda pair: (_dimension_scope_key(pair[1], scope), _semantic_bucket_label(pair[1]), pair[0]))
    ordered_dims = [pair[1] for pair in indexed]

    # Compute dynamic group count from BOTH dimension count and source/output pressure (NO hardcoded 10-dim rule!)
    capped_max = max(2, min(int(max_groups or 4), len(ordered_dims)))
    char_ratio = math.ceil(estimated_source_chars / max(12_000, int(input_char_budget * 0.75))) if estimated_source_chars > 0 else 1
    # Output pressure: large rubrics (>12 dims) split cleanly into 2..capped_max groups when triggered
    if trigger_reason in ("output_truncated_at_max_budget", "http_413_request_too_large", "context_budget_exceeded"):
        base_groups = max(2, char_ratio, math.ceil(len(ordered_dims) / max(4, math.ceil(len(ordered_dims) / 2))))
    else:
        base_groups = max(2, char_ratio)
    group_count = max(2, min(capped_max, base_groups, len(ordered_dims)))

    # Balanced contiguous slice of semantically sorted dimensions (strictly disjoint, preserves every dim!)
    buckets: list[list[dict[str, Any]]] = []
    n = len(ordered_dims)
    start = 0
    for g_idx in range(group_count):
        remaining_dims = n - start
        remaining_groups = group_count - g_idx
        size = math.ceil(remaining_dims / remaining_groups)
        chunk = ordered_dims[start:start + size]
        start += size
        if chunk:
            buckets.append(chunk)

    plan_signature_payload = {
        "strategy": BATCH_STRATEGY_VERSION,
        "model": str(model_name or ""),
        "groups": [[_dimension_identity(d) for d in chunk] for chunk in buckets],
    }
    plan_hash = hashlib.sha256(
        json.dumps(plan_signature_payload, ensure_ascii=False, sort_keys=True).encode("utf-8")
    ).hexdigest()[:16]

    groups: list[dict[str, Any]] = []
    for idx, chunk in enumerate(buckets, start=1):
        gid = f"g{idx}_{plan_hash[:6]}"
        stage_key = f"source_llm_g:{gid}"
        group_rubric = deepcopy(source_rubric)
        group_rubric["dimensions"] = deepcopy(chunk)
        # Explicitly keep original max_score sum — NEVER re-normalize group to 100!
        group_max_score = round(sum(float(d.get("max_score", d.get("weight", 0)) or 0) for d in chunk), 2)
        group_rubric["total_max_score"] = group_max_score
        group_rubric["adaptive_batch_group"] = {
            "group_id": gid,
            "group_index": idx,
            "group_count": len(buckets),
            "group_plan_hash": plan_hash,
            "group_max_score": group_max_score,
            "do_not_renormalize": True,
        }
        group_code = for_dimensions(scoped_code_json, chunk)
        groups.append({
            "group_id": gid,
            "stage_key": stage_key,
            "group_index": idx,
            "group_count": len(buckets),
            "group_plan_hash": plan_hash,
            "dimension_ids": [_dimension_identity(d) for d in chunk],
            "dimension_names": [str(d.get("name") or "") for d in chunk],
            "group_max_score": group_max_score,
            "rubric": group_rubric,
            "code_json": group_code,
        })

    # Invariant check: disjoint & 100% coverage of auto_dims
    all_assigned = [name for g in groups for name in g["dimension_names"]]
    assert len(all_assigned) == len(auto_dims) and len(set(all_assigned)) == len(auto_dims), \
        f"Adaptive batch partition invariant violated: {all_assigned}"

    return {
        "strategy": BATCH_STRATEGY_VERSION,
        "trigger_reason": trigger_reason,
        "group_plan_hash": plan_hash,
        "group_count": len(groups),
        "auto_dim_count": len(auto_dims),
        "groups": groups,
    }


def is_group_checkpoint_reusable(
    checkpoint_entry: dict[str, Any] | None,
    *,
    group_spec: dict[str, Any],
    expected_model: str = "",
) -> bool:
    """Strict boundary check before reusing a persisted group result."""
    if not isinstance(checkpoint_entry, dict):
        return False
    if str(checkpoint_entry.get("status") or "").lower() != "success":
        return False
    res = checkpoint_entry.get("result")
    if not isinstance(res, dict):
        return False
    if str(res.get("group_plan_hash") or "") != str(group_spec["group_plan_hash"]):
        return False
    if str(res.get("group_id") or "") != str(group_spec["group_id"]):
        return False
    if list(res.get("dimension_names") or []) != list(group_spec["dimension_names"]):
        return False
    if expected_model and str(res.get("requested_model") or "") and str(res.get("requested_model")) != expected_model:
        return False
    dim_scores = res.get("dimension_scores")
    if not isinstance(dim_scores, list) or len(dim_scores) != len(group_spec["dimension_names"]):
        return False
    returned_names = {str(item.get("name") or "").strip() for item in dim_scores if isinstance(item, dict)}
    return returned_names == set(group_spec["dimension_names"])


def merge_adaptive_group_results(
    *,
    plan: dict[str, Any],
    group_results: dict[str, dict[str, Any]],
    full_source_rubric: dict[str, Any],
    reused_group_ids: list[str],
    executed_group_ids: list[str],
    evidence: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Merge all succeeded adaptive batch groups strictly verifying completeness & zero re-normalization."""
    expected_dims = [d for d in (full_source_rubric.get("dimensions") or []) if isinstance(d, dict)]
    by_name: dict[str, dict[str, Any]] = {}
    issues: list[dict[str, Any]] = []
    file_analysis_by_path: dict[str, dict[str, Any]] = {}
    markdown_parts: list[str] = []
    call_usages: list[dict[str, Any]] = []
    total_prompt = 0
    total_completion = 0
    total_tokens = 0
    total_reasoning = 0
    total_cached = 0
    total_cache_miss = 0
    cache_reported = False
    models_used: list[str] = []
    model_source = "deepseek"

    for spec in plan["groups"]:
        gid = spec["group_id"]
        gres = group_results.get(gid)
        if not isinstance(gres, dict):
            raise ValueError(f"自适应分批组 {gid} 缺失有效评分结果")
        m_name = str(gres.get("model_name") or "").strip()
        if m_name and m_name not in models_used:
            models_used.append(m_name)
        if gres.get("model_source"):
            model_source = str(gres["model_source"])
        for row in gres.get("dimension_scores") or []:
            if not isinstance(row, dict):
                continue
            rname = str(row.get("name") or "").strip()
            if rname in by_name:
                raise ValueError(f"自适应分批出现重复评分维度: {rname}")
            by_name[rname] = deepcopy(row)
        for iss in gres.get("issues") or []:
            if isinstance(iss, dict):
                issues.append(deepcopy(iss))
        for fa in gres.get("file_analysis") or []:
            if isinstance(fa, dict):
                fpath = str(fa.get("file") or "")
                if fpath and fpath not in file_analysis_by_path:
                    file_analysis_by_path[fpath] = deepcopy(fa)
        md = str(gres.get("report_markdown") or "").strip()
        if md:
            markdown_parts.append(f"### 分组 {spec['group_index']}（{', '.join(spec['dimension_names'])}）\n\n{md}")
        for cu in gres.get("call_usages") or []:
            if isinstance(cu, dict):
                call_usages.append(deepcopy(cu))
        total_prompt += int(gres.get("prompt_tokens") or 0)
        total_completion += int(gres.get("completion_tokens") or 0)
        total_tokens += int(gres.get("token_usage") or 0)
        total_reasoning += int(gres.get("reasoning_tokens") or 0)
        if gres.get("cached_prompt_tokens") is not None or gres.get("cache_miss_tokens") is not None:
            cache_reported = True
            total_cached += int(gres.get("cached_prompt_tokens") or 0)
            total_cache_miss += int(gres.get("cache_miss_tokens") or 0)

    ordered_scores: list[dict[str, Any]] = []
    missing: list[str] = []
    for dim in expected_dims:
        dname = str(dim.get("name") or "").strip()
        if dname not in by_name:
            missing.append(dname)
        else:
            ordered_scores.append(by_name[dname])
    if missing:
        raise ValueError(f"自适应分批汇总缺少评分维度（禁止自动补零）: {', '.join(missing)}")

    merged_total = round(sum(float(item.get("score") or 0) for item in ordered_scores), 2)
    merged: dict[str, Any] = {
        "total_score": merged_total,
        "dimension_scores": ordered_scores,
        "issues": issues or [{"severity": "suggestion", "file": "project", "line": 1, "description": "已完成自适应分批源码评分。"}],
        "file_analysis": list(file_analysis_by_path.values()),
        "report_markdown": "\n\n".join(markdown_parts) if markdown_parts else f"# 自适应分批评分报告\n\n自动评分合计：{merged_total}",
        "model_name": models_used[0] if len(models_used) == 1 else (",".join(models_used) or "DeepSeek/DeepSeek-R1"),
        "model_source": model_source,
        "prompt_tokens": total_prompt,
        "completion_tokens": total_completion,
        "token_usage": total_tokens,
        "reasoning_tokens": total_reasoning,
        "non_reasoning_tokens": max(0, total_completion - total_reasoning) if total_completion >= total_reasoning else 0,
        "cached_prompt_tokens": total_cached if cache_reported else None,
        "cache_miss_tokens": total_cache_miss if cache_reported else None,
        "call_usages": call_usages,
        "adaptive_batching": {
            "enabled": True,
            "strategy": plan["strategy"],
            "trigger_reason": plan["trigger_reason"],
            "group_plan_hash": plan["group_plan_hash"],
            "group_count": plan["group_count"],
            "reused_groups": list(reused_group_ids),
            "executed_groups": list(executed_group_ids),
        },
    }
    if evidence is not None:
        merged["rule_evidence"] = evidence
    return merged
