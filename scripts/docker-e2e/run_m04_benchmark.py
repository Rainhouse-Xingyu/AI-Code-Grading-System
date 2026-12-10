"""M04-01 & M04-03 Controlled Before/After Coverage, Prompt & Token Benchmark.

Measures on the EXACT same synthetic fixtures & rubrics:
1) 20-file ~58k-char Java project (6 long 300+-line files + 14 domain files + JS + node_modules)
   with 30-item built-in rubric (28 auto dims + 1 AI-process manual dim):
   - Legacy M01 fixed 8k/30k/100-line truncation vs M04 AST-guided semantic coverage (96k budget)
   - Exact source chars, sent chars, UTF-8 bytes, key post-line-100/EOF method recall, AST coverage
2) Oversized 50-file ~140k-char Java project exceeding 96k budget:
   - Legacy first-100-line truncation vs M04 Tier-2 AST semantic_blocks
   - Key rubric-referenced post-line-100 & EOF methods recall
3) Controlled Mock OpenAI token breakdown comparison (strictly labeled as Mock Usage, NOT real paid API):
   - Single-call (28 auto dims) vs 2-group adaptive batch vs 3-group adaptive batch
   - Reasoning mode vs Non-reasoning mode (`reasoning_effort="none"`)
   - Real-only cache reporting (omitted -> null vs reported -> cached_prompt + cache_miss)
"""

from __future__ import annotations

import asyncio
import json
import os
import sys
import urllib.request
from pathlib import Path
from typing import Any

E2E_DIR = Path(__file__).resolve().parent
ROOT = E2E_DIR.parents[1]
sys.path.insert(0, str(ROOT / "model-service"))

from app import main  # noqa: E402
from app.adaptive_batching import plan_adaptive_groups  # noqa: E402
from app.semantic_coverage import select_semantic_source_for_prompt  # noqa: E402


def make_synthetic_java_project(long_files: int = 6, normal_files: int = 14) -> tuple[dict[str, Any], list[str]]:
    files: list[dict[str, Any]] = []
    key_symbols: list[str] = []
    for idx in range(1, long_files + 1):
        pad_head = "\n".join(f"    private int field{idx}_{k} = {k};" for k in range(1, 115))
        pad_mid = "\n".join(f"        acc += {k}; // padding line {k}" for k in range(1, 95))
        sym_mid = f"coreAlgorithmAfterLine200_{idx}"
        sym_eof = f"verifyInvariantAtEof_{idx}"
        key_symbols.extend([sym_mid, sym_eof])
        content = (
            f"package edu.demo.module{idx};\n"
            f"import java.util.*;\n"
            f"public class LongModule{idx}Service {{\n"
            f"{pad_head}\n"
            f"    public int helperWarmup() {{\n"
            f"        int acc = 0;\n"
            f"{pad_mid}\n"
            f"        return acc;\n"
            f"    }}\n"
            f"    public List<Integer> {sym_mid}(int[] input) {{\n"
            f"        if (input == null) throw new IllegalArgumentException(\"null\");\n"
            f"        List<Integer> res = new ArrayList<>();\n"
            f"        for (int v : input) {{ if (v > 0) res.add(v * {idx}); }}\n"
            f"        Collections.sort(res);\n"
            f"        return res;\n"
            f"    }}\n"
            f"    public boolean {sym_eof}(List<Integer> data) {{\n"
            f"        try {{\n"
            f"            return data != null && !data.isEmpty();\n"
            f"        }} catch (RuntimeException ex) {{\n"
            f"            return false;\n"
            f"        }}\n"
            f"    }}\n"
            f"}}\n"
        )
        files.append({"path": f"src/main/java/edu/demo/module{idx}/LongModule{idx}Service.java", "content": content, "language": "java"})

    for idx in range(long_files + 1, long_files + normal_files + 1):
        body_lines = "\n".join(f"        sum += items.get({k % 5}); // domain step {k}" for k in range(36))
        content = (
            f"package edu.demo.domain;\n"
            f"import java.util.*;\n"
            f"import edu.demo.module1.LongModule1Service;\n"
            f"public class DomainComponent{idx} {{\n"
            f"    private final LongModule1Service dep = new LongModule1Service();\n"
            f"    public int computeScore{idx}(List<Integer> items) {{\n"
            f"        int sum = 0;\n"
            f"{body_lines}\n"
            f"        return sum + dep.coreAlgorithmAfterLine200_1(new int[]{{1, 2}}).size();\n"
            f"    }}\n"
            f"}}\n"
        )
        files.append({"path": f"src/main/java/edu/demo/domain/DomainComponent{idx}.java", "content": content, "language": "java"})

    # Add JS auxiliary & third-party vendor files to prove scope isolation remains intact
    files.append({"path": "web/app.js", "content": "export function render(items){ return items.map(x => x * 2); }\n", "language": "javascript"})
    files.append({"path": "node_modules/vendor-lib/index.js", "content": "module.exports = { sort: () => [] };\n", "language": "javascript"})

    edges = [
        {
            "from": f"src/main/java/edu/demo/domain/DomainComponent{long_files + 1}.java",
            "to": "src/main/java/edu/demo/module1/LongModule1Service.java",
            "type": "import",
        }
    ]
    return (
        {
            "language": "java",
            "declared_language": "java",
            "total_files": len(files),
            "file_tree": files,
            "dependency_graph": {"nodes": [{"id": f["path"]} for f in files[:-2]], "edges": edges},
        },
        key_symbols,
    )


def make_29_dim_rubric() -> dict[str, Any]:
    dims: list[dict[str, Any]] = []
    # 28 auto dims (total 80 pts) + 1 manual AI-process dim (20 pts) = 100 pts (M02-R1 compliant!)
    for i in range(1, 29):
        crit = f"检查第 {i} 项 Java 核心实现"
        if i <= 6:
            crit += f"，验证 coreAlgorithmAfterLine200_{i} 与 verifyInvariantAtEof_{i} 的算法与异常处理"
        dims.append({
            "name": f"Java能力维度{i:02d}",
            "max_score": round(80.0 / 28.0, 2) if i < 28 else round(80.0 - round(80.0 / 28.0, 2) * 27, 2),
            "criteria": crit,
            "scoring_method": "ai_semantic",
        })
    dims.append({
        "name": "AI过程性应用",
        "max_score": 20.0,
        "criteria": "教师依据AI交互记录人工评分",
        "scoring_method": "manual",
    })
    return {"dimensions": dims}


def simulate_legacy_m01_head_truncation(scoped: dict[str, Any], *, max_lines: int = 100, core_limit: int = 30_000) -> tuple[int, list[str]]:
    """Exact reproduction of pre-M04 fixed first-100-line / 30k-char head truncation."""
    files = scoped.get("file_tree") or []
    total_chars = sum(len(f.get("content", "")) for f in files if isinstance(f, dict))
    sent_chunks: list[str] = []
    if total_chars <= 8000:
        sent_chunks = [f.get("content", "") for f in files]
    elif total_chars <= core_limit:
        sent_chunks = [f.get("content", "") for f in files]
    else:
        for f in files:
            lines = (f.get("content") or "").splitlines()
            sent_chunks.append("\n".join(lines[:max_lines]))
    joined = "\n".join(sent_chunks)
    return len(joined), sent_chunks


def count_symbol_recall(sent_texts: list[str], key_symbols: list[str]) -> dict[str, Any]:
    blob = "\n".join(sent_texts)
    found = [s for s in key_symbols if s in blob]
    missing = [s for s in key_symbols if s not in blob]
    return {
        "total_key_symbols": len(key_symbols),
        "present": len(found),
        "missing": len(missing),
        "recall_ratio": round(len(found) / max(1, len(key_symbols)), 4),
        "missing_sample": missing[:6],
    }


async def run_mock_cost_experiments(mock_url: str, scoped: dict[str, Any], rubric: dict[str, Any]) -> dict[str, Any]:
    """Compare single-call vs adaptive-batch & reasoning vs non-reasoning against live Mock OpenAI container."""
    auto_rubric = {**rubric, "dimensions": [d for d in rubric["dimensions"] if d.get("scoring_method") != "manual"]}
    evidence = main.analyze_code(scoped, auto_rubric)
    req = main.ScoreRequest(task_id=88001, submission_id=88001, code_json=scoped, rubric_json=auto_rubric)
    cfg_base = {
        **main.runtime_model_config(),
        "remote_enabled": True,
        "api_key": "mock-key",
        "base_url": f"{mock_url}/v1/chat/completions",
        "local_url": "",
        "model": "DeepSeek/DeepSeek-R1",
        "output_token_param": "max_tokens",
        "max_tokens": 8192,
        "max_tokens_limit": 16384,
    }

    async def exec_case(reasoning_mode: str, *, simulate_cache: bool, force_batch_groups: int = 0) -> dict[str, Any]:
        urllib.request.urlopen(urllib.request.Request(f"{mock_url}/__control/reset", data=b"{}", method="POST"), timeout=5)
        cfg_body = json.dumps({
            "default_delay": 0.01,
            "simulate_cache_hit": simulate_cache,
            "global_mode": "normal",
        }).encode("utf-8")
        urllib.request.urlopen(urllib.request.Request(f"{mock_url}/__control/config", data=cfg_body, method="POST"), timeout=5)

        prev_mode = main.REASONING_MODE
        main.REASONING_MODE = reasoning_mode
        tok = main.SCORING_CONFIG.set(cfg_base)
        tracker = main.TaskExecutionTracker(max_requests=10, max_duration_seconds=120)
        ttok = main.TASK_TRACKER.set(tracker)
        try:
            candidate = {
                "provider_source": "deepseek",
                "base_url": cfg_base["base_url"],
                "api_key": "mock-key",
                "model": cfg_base["model"],
                "timeout": 60,
                "output_token_param": "max_tokens",
                "max_tokens": 8192,
                "max_tokens_limit": 16384,
            }
            if force_batch_groups == 0:
                res = await main._run_single_source_attempt_with_candidate(req, scoped, auto_rubric, candidate, evidence)
            else:
                prev_max = main.ADAPTIVE_BATCH_MAX_GROUPS
                main.ADAPTIVE_BATCH_MAX_GROUPS = force_batch_groups
                try:
                    # Force exact group count by passing synthetic budget
                    plan = plan_adaptive_groups(
                        auto_rubric, scoped,
                        is_manual_fn=main.is_manual_review_dimension,
                        is_ai_process_fn=main.is_ai_process_dimension,
                        model_name=candidate["model"],
                        max_groups=force_batch_groups,
                        input_char_budget=1,  # force max_groups split for benchmark comparison
                        estimated_source_chars=999_999,
                        trigger_reason="benchmark_forced_split",
                    )
                    for spec in plan["groups"]:
                        await main._run_single_source_attempt_with_candidate(req, spec["code_json"], spec["rubric"], candidate, None, group_id=spec["group_id"])
                    res = {"groups": len(plan["groups"])}
                finally:
                    main.ADAPTIVE_BATCH_MAX_GROUPS = prev_max
            summary = main.summarize_usage_records(tracker.call_usages)
            return {
                "calls": len(tracker.call_usages),
                "prompt_tokens": summary["prompt_tokens"],
                "completion_tokens": summary["completion_tokens"],
                "reasoning_tokens": summary["reasoning_tokens"],
                "non_reasoning_tokens": summary["non_reasoning_tokens"],
                "cached_prompt_tokens": summary["cached_prompt_tokens"],
                "cache_miss_tokens": summary["cache_miss_tokens"],
                "total_tokens": summary.get("total_tokens", summary.get("token_usage", 0)),
                "note": "Mock OpenAI deterministic simulation (NOT paid upstream API)",
            }
        finally:
            main.TASK_TRACKER.reset(ttok)
            main.SCORING_CONFIG.reset(tok)
            main.REASONING_MODE = prev_mode

    single_reasoning = await exec_case("default", simulate_cache=False, force_batch_groups=0)
    single_reasoning_cached = await exec_case("default", simulate_cache=True, force_batch_groups=0)
    single_non_reasoning = await exec_case("non_reasoning", simulate_cache=False, force_batch_groups=0)
    batch_2_reasoning = await exec_case("default", simulate_cache=False, force_batch_groups=2)
    batch_3_reasoning = await exec_case("default", simulate_cache=False, force_batch_groups=3)
    return {
        "single_call_28dim_reasoning_no_cache": single_reasoning,
        "single_call_28dim_reasoning_with_reported_cache": single_reasoning_cached,
        "single_call_28dim_non_reasoning": single_non_reasoning,
        "adaptive_2group_reasoning": batch_2_reasoning,
        "adaptive_3group_reasoning": batch_3_reasoning,
        "batch_2_vs_single_token_ratio": round(batch_2_reasoning["total_tokens"] / max(1, single_reasoning["total_tokens"]), 2),
        "batch_3_vs_single_token_ratio": round(batch_3_reasoning["total_tokens"] / max(1, single_reasoning["total_tokens"]), 2),
        "non_reasoning_vs_reasoning_completion_ratio": round(single_non_reasoning["completion_tokens"] / max(1, single_reasoning["completion_tokens"]), 2),
    }


def main_cli() -> None:
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(k, None)
    os.environ["NO_PROXY"] = "127.0.0.1,localhost"

    rubric = make_29_dim_rubric()
    auto_rubric = {**rubric, "dimensions": [d for d in rubric["dimensions"] if d.get("scoring_method") != "manual"]}

    # Case A: 20-file ~58k-char Java project (+ 2 excluded non-Java/vendor files)
    proj20, syms20 = make_synthetic_java_project(long_files=6, normal_files=14)
    scoped20 = main.ensure_scope(proj20, auto_rubric)
    ev20 = main.analyze_code(scoped20, auto_rubric)
    orig20_chars = sum(len(f.get("content", "")) for f in scoped20["file_tree"])
    legacy20_chars, legacy20_chunks = simulate_legacy_m01_head_truncation(scoped20)
    m04_20 = select_semantic_source_for_prompt(scoped20, auto_rubric, ev20, char_budget=96_000)
    m04_20_chunks = [f["content"] for f in m04_20["file_tree"]]
    req20 = main.ScoreRequest(task_id=1, submission_id=1, code_json=scoped20, rubric_json=auto_rubric)
    sys_msg = main.build_system_prompt(main.compact_rubric_for_prompt(auto_rubric))
    user_msg = main.build_prompt(req20, auto_rubric, precomputed_evidence=ev20)
    http_body = json.dumps({
        "model": "DeepSeek/DeepSeek-R1",
        "messages": [{"role": "system", "content": sys_msg}, {"role": "user", "content": user_msg}],
        "temperature": 0.2,
        "response_format": {"type": "json_object"},
        "max_tokens": 16384,
    }, ensure_ascii=False)

    # Case B: Oversized 50-file ~140k-char Java project (> 96,000 budget -> Tier-2 AST semantic_blocks!)
    proj50, syms50 = make_synthetic_java_project(long_files=16, normal_files=34)
    scoped50 = main.ensure_scope(proj50, auto_rubric)
    ev50 = main.analyze_code(scoped50, auto_rubric)
    orig50_chars = sum(len(f.get("content", "")) for f in scoped50["file_tree"])
    legacy50_chars, legacy50_chunks = simulate_legacy_m01_head_truncation(scoped50)
    m04_50 = select_semantic_source_for_prompt(scoped50, auto_rubric, ev50, char_budget=96_000)
    m04_50_chunks = [f["content"] for f in m04_50["file_tree"]]
    # Key rubric-referenced symbols (modules 1..6)
    rubric_syms50 = [s for s in syms50 if any(s.endswith(f"_{k}") for k in range(1, 7))]

    mock_url = os.environ.get("MOCK_OPENAI_URL", "http://127.0.0.1:18099")
    mock_costs: dict[str, Any] = {}
    try:
        with urllib.request.urlopen(f"{mock_url}/health", timeout=2) as r:
            if r.status == 200:
                mock_costs = asyncio.run(run_mock_cost_experiments(mock_url, scoped20, rubric))
    except Exception as exc:
        mock_costs = {"skipped": f"Mock OpenAI not reachable at {mock_url}: {exc}"}

    out = {
        "case_a_20file_medium_java": {
            "raw_total_files": proj20["total_files"],
            "in_scope_java_files": len(scoped20["file_tree"]),
            "excluded_files": proj20["total_files"] - len(scoped20["file_tree"]),
            "original_in_scope_source_chars": orig20_chars,
            "legacy_m01_first_100_lines": {
                "sent_source_chars": legacy20_chars,
                "char_coverage_ratio": round(legacy20_chars / orig20_chars, 4),
                "post_line_100_and_eof_recall": count_symbol_recall(legacy20_chunks, syms20),
            },
            "m04_ast_semantic_coverage": {
                "mode": m04_20["code_coverage"]["mode"],
                "sent_source_chars": m04_20["code_coverage"]["sent_code_chars"],
                "char_coverage_ratio": m04_20["code_coverage"]["char_coverage_ratio"],
                "symbol_coverage_ratio": m04_20["code_coverage"]["symbol_coverage_ratio"],
                "post_line_100_and_eof_recall": count_symbol_recall(m04_20_chunks, syms20),
                "system_prompt_chars": len(sys_msg),
                "user_prompt_chars": len(user_msg),
                "final_http_json_chars": len(http_body),
                "final_http_json_utf8_bytes": len(http_body.encode("utf-8")),
                "local_estimated_prompt_tokens": len(http_body) // 3,
            },
        },
        "case_b_50file_oversized_java": {
            "in_scope_java_files": len(scoped50["file_tree"]),
            "original_in_scope_source_chars": orig50_chars,
            "legacy_m01_first_100_lines": {
                "sent_source_chars": legacy50_chars,
                "char_coverage_ratio": round(legacy50_chars / orig50_chars, 4),
                "rubric_matched_post_line_100_recall": count_symbol_recall(legacy50_chunks, rubric_syms50),
            },
            "m04_tier2_semantic_blocks": {
                "mode": m04_50["code_coverage"]["mode"],
                "sent_source_chars": m04_50["code_coverage"]["sent_code_chars"],
                "char_coverage_ratio": m04_50["code_coverage"]["char_coverage_ratio"],
                "symbol_coverage_ratio": m04_50["code_coverage"]["symbol_coverage_ratio"],
                "adaptive_batch_recommended": m04_50["code_coverage"]["adaptive_batch_recommended"],
                "omitted_symbols_reported": len(m04_50["code_coverage"]["omitted_symbols"]),
                "rubric_matched_post_line_100_recall": count_symbol_recall(m04_50_chunks, rubric_syms50),
            },
        },
        "case_c_mock_token_cost_matrix": mock_costs,
    }
    print(json.dumps(out, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main_cli()
