#!/usr/bin/env python3
"""Read-only diagnostic tool for historical AI grading reports (M01 Section 11).

Strictly READ-ONLY:
- Never modifies student grades, reports, tasks, or teacher reviews.
- Only flags records as SUSPECTED ANOMALIES ("疑似异常") for teacher/ops verification.
- Supports scanning a MySQL SQL dump file (--sql-file) directly without a live DB,
  or querying a MySQL database using a read-only session (--mysql-url / --host ...).

Usage examples:
  python scripts/diagnose_historical_reports.py --sql-file docs/ai_code_grading20261209.sql
  python scripts/diagnose_historical_reports.py --sql-file docs/ai_code_grading20261209.sql --json-out report.json
"""
from __future__ import annotations

import argparse
from collections import Counter
from decimal import Decimal
import json
from pathlib import Path
import sys
from typing import Any, Iterator

ZERO_PAD_MARKERS = (
    "模型未返回该评分维度",
    "服务端已按评分标准补齐",
    "服务端已按 Rubric 维度名规范化",
    "AI 返回的评分维度与 Rubric 不完全一致",
)


def parse_mysql_insert_values(values_blob: str) -> Iterator[list[Any]]:
    """Stream-parse tuples from a MySQL INSERT INTO ... VALUES (...),(...); statement."""
    n = len(values_blob)
    i = 0
    while i < n:
        while i < n and values_blob[i] in " \t\r\n,":
            i += 1
        if i >= n or values_blob[i] != "(":
            break
        i += 1  # skip '('
        row: list[Any] = []
        while i < n:
            while i < n and values_blob[i] in " \t\r\n":
                i += 1
            if i >= n:
                break
            ch = values_blob[i]
            if ch == "'":
                i += 1
                buf: list[str] = []
                while i < n:
                    c = values_blob[i]
                    if c == "\\":
                        if i + 1 < n:
                            nxt = values_blob[i + 1]
                            esc_map = {"n": "\n", "r": "\r", "t": "\t", "0": "\0", "\\": "\\", "'": "'", '"': '"'}
                            buf.append(esc_map.get(nxt, nxt))
                            i += 2
                            continue
                    if c == "'":
                        if i + 1 < n and values_blob[i + 1] == "'":
                            buf.append("'")
                            i += 2
                            continue
                        i += 1
                        break
                    buf.append(c)
                    i += 1
                row.append("".join(buf))
            else:
                start = i
                while i < n and values_blob[i] not in ",)":
                    i += 1
                token = values_blob[start:i].strip()
                if token.upper() == "NULL":
                    row.append(None)
                else:
                    row.append(token)
            while i < n and values_blob[i] in " \t\r\n":
                i += 1
            if i < n and values_blob[i] == ",":
                i += 1
                continue
            if i < n and values_blob[i] == ")":
                i += 1
                break
        yield row


def extract_table_columns(sql_path: Path, target_tables: set[str]) -> dict[str, list[str]]:
    columns: dict[str, list[str]] = {}
    current_table: str | None = None
    with sql_path.open("r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            stripped = line.strip()
            if stripped.startswith("CREATE TABLE"):
                for tbl in target_tables:
                    if f"`{tbl}`" in stripped or f" {tbl} " in stripped:
                        current_table = tbl
                        columns[tbl] = []
                        break
                continue
            if current_table is not None:
                if stripped.startswith(")"):
                    current_table = None
                    continue
                if stripped.startswith("`"):
                    col_name = stripped.split("`")[1]
                    columns[current_table].append(col_name)
    return columns


def iter_dump_rows(sql_path: Path, table: str, cols: list[str]) -> Iterator[dict[str, Any]]:
    prefix_bt = f"INSERT INTO `{table}` VALUES "
    prefix_plain = f"INSERT INTO {table} VALUES "
    with sql_path.open("r", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            blob = None
            if line.startswith(prefix_bt):
                blob = line[len(prefix_bt):].rstrip(";\r\n ")
            elif line.startswith(prefix_plain):
                blob = line[len(prefix_plain):].rstrip(";\r\n ")
            if blob is None:
                continue
            for raw_row in parse_mysql_insert_values(blob):
                yield {cols[idx]: raw_row[idx] if idx < len(raw_row) else None for idx in range(len(cols))}


def safe_decimal(value: Any) -> Decimal | None:
    if value is None or value == "":
        return None
    try:
        dec = Decimal(str(value))
        return dec if dec.is_finite() else None
    except Exception:
        return None


def safe_json(text: Any) -> Any:
    if not isinstance(text, str) or not text.strip():
        return None
    try:
        return json.loads(text)
    except Exception:
        return None


def diagnose_records(
    reports: list[dict[str, Any]],
    submissions: dict[str, dict[str, Any]],
    tasks: dict[str, dict[str, Any]],
    *,
    zero_ratio_threshold: float = 0.5,
    score_diff_tolerance: Decimal = Decimal("0.05"),
) -> dict[str, Any]:
    summary_counts: Counter[str] = Counter()
    model_counts: Counter[str] = Counter()
    llm_status_counts: Counter[str] = Counter()
    flagged_reports: list[dict[str, Any]] = []

    for rpt in reports:
        summary_counts["total_reports"] += 1
        report_id = rpt.get("id")
        sub_id = str(rpt.get("submission_id") or "")
        task_id = str(rpt.get("task_id") or "")
        model_name = str(rpt.get("model_name") or "")
        llm_status = str(rpt.get("llm_status") or "")
        keyword_status = str(rpt.get("keyword_status") or "")
        ai_process_status = str(rpt.get("ai_process_status") or "")
        total_score = safe_decimal(rpt.get("total_score"))
        token_usage = safe_decimal(rpt.get("token_usage")) or Decimal("0")

        model_counts[model_name or "<empty>"] += 1
        llm_status_counts[llm_status or "<null>"] += 1

        llm_result = safe_json(rpt.get("llm_result_json"))
        keyword_result = safe_json(rpt.get("keyword_result_json"))
        score_rows = safe_json(rpt.get("score_detail_json")) or safe_json(rpt.get("score_json")) or []
        if not isinstance(score_rows, list):
            score_rows = []
        sub = submissions.get(sub_id) or {}
        task = tasks.get(task_id) or {}

        is_semantic_v1 = (
            (isinstance(keyword_result, dict) and keyword_result.get("version") == "semantic-v1")
            or (isinstance(llm_result, dict) and isinstance(llm_result.get("scoring_scope"), dict) and llm_result["scoring_scope"].get("version") == "scope-v1")
        )
        if is_semantic_v1:
            summary_counts["semantic_v1_reports"] += 1

        reasons: list[str] = []

        # Check 1: fallback-local misclassified as success / having formal score
        is_fallback_model = "fallback" in model_name.lower()
        if is_fallback_model:
            summary_counts["fallback_local_reports"] += 1
            if llm_status.lower() == "success" or total_score is not None or str(sub.get("status") or "").lower() in {"scored", "published"}:
                summary_counts["suspected_fallback_marked_success"] += 1
                reasons.append("fallback_marked_as_success_or_scored")
            if token_usage == 0 and task:
                task_tot = safe_decimal(task.get("total_tokens")) or Decimal("0")
                if task_tot == 0:
                    summary_counts["fallback_with_zero_tokens"] += 1

        # Check 2: zero-padding / normalization marker scan in raw text & dimension comments
        raw_blob = " ".join(
            str(rpt.get(k) or "")
            for k in ("score_json", "score_detail_json", "llm_result_json", "report_markdown", "suggestion")
        )
        hit_markers = [m for m in ZERO_PAD_MARKERS if m in raw_blob]
        if hit_markers:
            summary_counts["suspected_auto_zero_padded_marker"] += 1
            reasons.append("auto_pad_or_rename_marker:" + ",".join(hit_markers))

        # Check 3: high ratio of zero-score auto dimensions & missing evidence on zero dimensions
        auto_dims = []
        zero_dims = []
        zero_without_evidence = []
        dim_sum = Decimal("0")
        for row in score_rows:
            if not isinstance(row, dict):
                continue
            method = str(row.get("scoring_method") or "").lower()
            if method == "manual" or row.get("manual_review_required") is True:
                continue
            max_s = safe_decimal(row.get("max_score"))
            if max_s is not None and max_s <= 0:
                continue
            sc = safe_decimal(row.get("score"))
            if sc is None:
                continue
            auto_dims.append(row)
            dim_sum += sc
            if sc == 0:
                zero_dims.append(row)
                comment = str(row.get("comment") or "").strip()
                if (
                    not comment
                    or len(comment) < 8
                    or comment in {"AI 初评。", "无评语"}
                    or any(m in comment for m in ZERO_PAD_MARKERS)
                ):
                    zero_without_evidence.append(str(row.get("name") or ""))

        if len(auto_dims) >= 3:
            zero_ratio = len(zero_dims) / len(auto_dims)
            if zero_ratio >= zero_ratio_threshold:
                summary_counts["suspected_high_zero_ratio"] += 1
                reasons.append(f"high_zero_ratio:{len(zero_dims)}/{len(auto_dims)}({zero_ratio:.0%})")
        if zero_without_evidence:
            summary_counts["suspected_zero_without_evidence"] += 1
            reasons.append(f"zero_without_evidence:{len(zero_without_evidence)}")

        # Check 4: total_score vs sum(auto dimension scores) inconsistency
        if total_score is not None and auto_dims:
            expected_total = min(dim_sum, Decimal("100"))
            diff = abs(total_score - expected_total)
            if diff > score_diff_tolerance:
                summary_counts["suspected_total_score_mismatch"] += 1
                reasons.append(f"total_score_mismatch:total={total_score},sum={expected_total},diff={diff}")

        # Check 5: raw llm_result_json dimension count vs score_detail_json auto count
        if isinstance(llm_result, dict) and isinstance(llm_result.get("dimension_scores"), list):
            llm_dims = llm_result["dimension_scores"]
            llm_zero_pad = [
                str(d.get("name") or "")
                for d in llm_dims
                if isinstance(d, dict) and any(m in str(d.get("comment") or "") for m in ZERO_PAD_MARKERS)
            ]
            if llm_zero_pad:
                summary_counts["suspected_llm_result_zero_padded"] += 1
                if not any(r.startswith("auto_pad") for r in reasons):
                    reasons.append(f"llm_result_zero_padded:{len(llm_zero_pad)}")

        if reasons:
            summary_counts["total_suspected_reports"] += 1
            flagged_reports.append({
                "report_id": report_id,
                "task_id": rpt.get("task_id"),
                "submission_id": rpt.get("submission_id"),
                "assignment_id": sub.get("assignment_id") or task.get("assignment_id"),
                "submission_status": sub.get("status"),
                "model_name": model_name,
                "llm_status": llm_status,
                "keyword_status": keyword_status,
                "ai_process_status": ai_process_status,
                "semantic_v1": is_semantic_v1,
                "total_score": float(total_score) if total_score is not None else None,
                "auto_dim_count": len(auto_dims),
                "zero_dim_count": len(zero_dims),
                "suspected_reasons": reasons,
                "diagnostic_label": "疑似异常（仅供人工复核，不得直接判定学生被误评）",
            })

    # Task-level token diagnostic
    task_stats: Counter[str] = Counter()
    for t in tasks.values():
        task_stats["total_tasks"] += 1
        status = str(t.get("status") or "")
        task_stats[f"status_{status}"] += 1
        p = safe_decimal(t.get("prompt_tokens")) or Decimal("0")
        c = safe_decimal(t.get("completion_tokens")) or Decimal("0")
        tot = safe_decimal(t.get("total_tokens")) or Decimal("0")
        if p == 0 and c == 0:
            task_stats["tasks_prompt_and_completion_zero"] += 1
        if status == "success" and tot == 0:
            task_stats["success_tasks_with_zero_total_tokens"] += 1
        if status == "failed" and tot == 0:
            task_stats["failed_tasks_with_zero_total_tokens"] += 1

    return {
        "disclaimer": "只读诊断结果：所有命中项仅标记为“疑似异常”，需由教师或管理员结合原始代码与评审记录人工核验，本脚本不修改任何数据库记录。",
        "report_summary": dict(summary_counts),
        "model_distribution": dict(model_counts.most_common(20)),
        "llm_status_distribution": dict(llm_status_counts),
        "task_token_summary": dict(task_stats),
        "suspected_sample_count": len(flagged_reports),
        "suspected_reports_preview": flagged_reports[:50],
    }


def run_sql_file_diagnosis(sql_path: Path, zero_ratio: float) -> dict[str, Any]:
    tables = {"t_ai_report", "t_submission", "t_ai_task"}
    cols = extract_table_columns(sql_path, tables)
    for tbl in tables:
        if not cols.get(tbl):
            raise RuntimeError(f"Could not find CREATE TABLE definition for {tbl} in {sql_path}")
    submissions = {str(row["id"]): row for row in iter_dump_rows(sql_path, "t_submission", cols["t_submission"])}
    tasks = {str(row["id"]): row for row in iter_dump_rows(sql_path, "t_ai_task", cols["t_ai_task"])}
    reports = list(iter_dump_rows(sql_path, "t_ai_report", cols["t_ai_report"]))
    result = diagnose_records(reports, submissions, tasks, zero_ratio_threshold=zero_ratio)
    result["source_type"] = "mysql_dump_readonly"
    result["source_file"] = str(sql_path.name)
    return result


def run_mysql_readonly_diagnosis(host: str, port: int, user: str, password: str, database: str, zero_ratio: float) -> dict[str, Any]:
    try:
        import pymysql  # type: ignore
    except ImportError as exc:
        raise RuntimeError("Live MySQL read-only mode requires pymysql (pip install pymysql). Alternatively pass --sql-file.") from exc

    conn = pymysql.connect(
        host=host,
        port=port,
        user=user,
        password=password,
        database=database,
        charset="utf8mb4",
        cursorclass=pymysql.cursors.DictCursor,
        autocommit=True,
    )
    try:
        with conn.cursor() as cur:
            cur.execute("SET SESSION TRANSACTION READ ONLY")
            cur.execute("SELECT id, assignment_id, status, current_score, current_report_id FROM t_submission")
            submissions = {str(row["id"]): row for row in cur.fetchall()}
            cur.execute("SELECT id, submission_id, assignment_id, model_name, status, prompt_tokens, completion_tokens, total_tokens FROM t_ai_task")
            tasks = {str(row["id"]): row for row in cur.fetchall()}
            cur.execute(
                "SELECT id, submission_id, task_id, model_name, total_score, llm_status, keyword_status, ai_process_status, "
                "llm_result_json, keyword_result_json, score_json, score_detail_json, token_usage, report_markdown, suggestion "
                "FROM t_ai_report"
            )
            reports = list(cur.fetchall())
    finally:
        conn.close()
    result = diagnose_records(reports, submissions, tasks, zero_ratio_threshold=zero_ratio)
    result["source_type"] = "mysql_live_readonly"
    result["database"] = database
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Read-only historical AI grading report risk diagnostic tool (M01).")
    parser.add_argument("--sql-file", type=Path, help="Path to read-only MySQL SQL dump file")
    parser.add_argument("--host", help="MySQL host for live read-only SELECT diagnosis")
    parser.add_argument("--port", type=int, default=3306)
    parser.add_argument("--user", default="root")
    parser.add_argument("--password", default="")
    parser.add_argument("--database", default="ai_code_grading")
    parser.add_argument("--zero-ratio", type=float, default=0.5, help="Zero-score dimension ratio threshold (default 0.5)")
    parser.add_argument("--json-out", type=Path, help="Optional output path for full JSON summary (anonymized IDs only)")
    args = parser.parse_args()

    if args.sql_file:
        result = run_sql_file_diagnosis(args.sql_file, args.zero_ratio)
    elif args.host:
        result = run_mysql_readonly_diagnosis(args.host, args.port, args.user, args.password, args.database, args.zero_ratio)
    else:
        parser.error("Provide either --sql-file or --host")

    rendered = json.dumps(result, ensure_ascii=False, indent=2)
    if args.json_out:
        args.json_out.write_text(rendered, encoding="utf-8")
        print(f"Wrote read-only diagnostic summary to {args.json_out}")
    else:
        print(rendered)
    return 0


if __name__ == "__main__":
    sys.exit(main())
