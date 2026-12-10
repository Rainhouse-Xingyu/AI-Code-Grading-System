"""Real MySQL 8.0 Database Migration, Idempotency & Schema Parity Verification (V1.16 -> V1.19).

Verifies on isolated `m04-mysql` (mysql:8.0):
1) Fresh M04 install: deploy/mysql/001_schema.sql -> m04_fresh
2) M00 -> M04 upgrade: m00_schema.sql + legacy data (published grade, review, 639 unleased task, duplicate active sub 202)
   -> apply V1.16, V1.17, V1.18, V1.19 -> boot real Spring Boot JAR TWICE!
3) M03 -> M04 upgrade: m00_schema.sql + V1.16..V1.18 + M03-R1 data (pending_manual, stage_result, call_usage)
   -> apply V1.19 -> boot real Spring Boot JAR TWICE!
4) Exact column (name + data_type + char_max_len) & index parity across all 5 core tables!
"""

from __future__ import annotations

import json
import os
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

E2E_DIR = Path(__file__).resolve().parent
ROOT = E2E_DIR.parents[1]
JAR_PATH = ROOT / "backend" / "target" / "backend-0.0.1-SNAPSHOT.jar"
NETWORK = "m04_net"


def run(cmd: list[str], *, check: bool = True) -> subprocess.CompletedProcess[str]:
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(cmd)}\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}")
    return res


def mysql_exec(sql: str, db: str | None = None) -> str:
    cmd = ["docker", "exec", "m04-mysql", "mysql", "--default-character-set=utf8mb4", "-N", "-B", "-uroot", "-pm04_root_pass"]
    if db:
        cmd.append(db)
    cmd.extend(["-e", sql])
    return run(cmd).stdout


def mysql_load_file(host_path: Path, db: str) -> None:
    tmp_name = f"/tmp/{host_path.name}"
    run(["docker", "cp", str(host_path), f"m04-mysql:{tmp_name}"])
    run(["docker", "exec", "m04-mysql", "sh", "-c",
         f"mysql --default-character-set=utf8mb4 -uroot -pm04_root_pass {db} < {tmp_name}"])


def boot_backend(container_name: str, db_name: str, host_port: int) -> str:
    run(["docker", "rm", "-f", container_name], check=False)
    run([
        "docker", "run", "-d", "--name", container_name,
        "--network", NETWORK,
        "-p", f"{host_port}:8080",
        "-v", f"{JAR_PATH}:/app/backend.jar:ro",
        "-e", f"DB_URL=jdbc:mysql://m04-mysql:3306/{db_name}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true",
        "-e", "DB_USERNAME=root",
        "-e", "DB_PASSWORD=m04_root_pass",
        "-e", "DB_DRIVER=com.mysql.cj.jdbc.Driver",
        "-e", "REDIS_HOST=m04-redis",
        "-e", "REDIS_PORT=6379",
        "-e", "REDIS_PASSWORD=m04_redis_pass",
        "-e", "AI_QUEUE_ENABLED=true",
        "-e", "AI_DISPATCHER_ENABLED=false",
        "-e", "AI_ENABLE_REMOTE=false",
        "-e", "JWT_SECRET=m04-mig-secret-change-me-1234567890",
        "-e", "AI_CALLBACK_SECRET=m04-callback-secret",
        "-e", "ID_CARD_ENCRYPTION_KEY=m04-idcard-secret-1234567890123456",
        "eclipse-temurin:17-jre",
        "java", "-Xmx384m", "-jar", "/app/backend.jar",
    ])
    deadline = time.time() + 75
    last_err = ""
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{host_port}/api/v1/health", timeout=2) as resp:
                if resp.status == 200:
                    break
        except urllib.error.HTTPError as err:
            if err.code in (200, 401, 403, 404):
                break
            last_err = str(err)
        except Exception as exc:
            last_err = str(exc)
            st = run(["docker", "inspect", "-f", "{{.State.Running}}", container_name], check=False).stdout.strip()
            if st == "false":
                logs = run(["docker", "logs", "--tail", "80", container_name], check=False).stdout
                raise RuntimeError(f"Container {container_name} exited early!\n{logs}")
        time.sleep(1.0)
    else:
        logs = run(["docker", "logs", "--tail", "80", container_name], check=False).stdout
        raise RuntimeError(f"Backend {container_name} failed to start: {last_err}\n{logs}")
    logs = run(["docker", "logs", container_name], check=False).stdout
    run(["docker", "rm", "-f", container_name])
    return logs


def schema_sig(db_name: str, tables: list[str]) -> dict[str, list[str]]:
    out: dict[str, list[str]] = {}
    for t in tables:
        rows = mysql_exec(
            f"SELECT column_name, data_type, IFNULL(character_maximum_length, '') "
            f"FROM information_schema.columns "
            f"WHERE table_schema='{db_name}' AND table_name='{t}' ORDER BY column_name"
        )
        out[t] = [r.strip() for r in rows.splitlines() if r.strip()]
    return out


def index_sig(db_name: str, tables: list[str]) -> dict[str, list[str]]:
    out: dict[str, list[str]] = {}
    for t in tables:
        rows = mysql_exec(
            f"SELECT index_name, non_unique, GROUP_CONCAT(column_name ORDER BY seq_in_index) "
            f"FROM information_schema.statistics "
            f"WHERE table_schema='{db_name}' AND table_name='{t}' "
            f"GROUP BY index_name, non_unique ORDER BY index_name"
        )
        out[t] = [r.strip() for r in rows.splitlines() if r.strip()]
    return out


def main() -> None:
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(k, None)
    os.environ["NO_PROXY"] = "127.0.0.1,localhost"

    report: dict[str, object] = {}
    mig_dir = ROOT / "backend" / "src" / "main" / "resources" / "db" / "migration"

    for db in ("m04_fresh", "m04_from_m00", "m04_from_m03"):
        mysql_exec(f"DROP DATABASE IF EXISTS `{db}`; CREATE DATABASE `{db}` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;")

    # 1) Fresh M04 install
    mysql_load_file(ROOT / "deploy" / "mysql" / "001_schema.sql", "m04_fresh")
    boot_backend("m04-mig-fresh", "m04_fresh", 18181)
    report["fresh_m04_install"] = "PASSED"

    # 2) M00 -> M04 (V1.16 -> V1.17 -> V1.18 -> V1.19 + double boot)
    mysql_load_file(E2E_DIR / "m00_schema.sql", "m04_from_m00")
    mysql_exec("""
    INSERT INTO t_user (id, username, password, role, real_name, class_name, need_password_change, token_version)
    VALUES
      (10, 'legacy_t', '$2a$10$dummy', 'teacher', '旧教师', 'CS-Old', 0, 0),
      (11, 'legacy_s1', '$2a$10$dummy', 'student', '旧学生1', 'CS-Old', 0, 0),
      (12, 'legacy_s2', '$2a$10$dummy', 'student', '旧学生2', 'CS-Old', 0, 0);
    INSERT INTO t_assignment (id, title, course_name, language, class_name, teacher_id, status)
    VALUES (100, '旧版M00作业', 'Java程序设计', 'java', 'CS-Old', 10, 'published');
    INSERT INTO t_submission (id, assignment_id, student_id, file_name, file_url, language, status, is_current, submission_version, current_score, current_report_id)
    VALUES
      (201, 100, 11, 's1.zip', 'uploads/s1.zip', 'java', 'published', 1, 1, 88.50, 301),
      (202, 100, 12, 's2.zip', 'uploads/s2.zip', 'java', 'scoring', 1, 1, NULL, NULL);
    INSERT INTO t_ai_report (id, submission_id, task_id, total_score, model_name, token_usage, llm_status, keyword_status, ai_process_status)
    VALUES
      (301, 201, 639, 88.50, 'DeepSeek/DeepSeek-R1', 12000, 'success', 'success', 'success'),
      (302, 201, NULL, NULL, 'fallback-local', 5000, 'failed', 'success', 'pending');
    INSERT INTO t_teacher_review (id, submission_id, ai_report_id, teacher_id, final_score, final_comment)
    VALUES (401, 201, 301, 10, 88.50, '历史复核保留');
    INSERT INTO t_grade_publish (id, submission_id, assignment_id, student_id, final_score, report_id, is_published, published_at)
    VALUES (501, 201, 100, 11, 88.50, 301, 1, NOW());
    INSERT INTO t_ai_task (id, assignment_id, submission_id, status, model_name, start_time, created_at)
    VALUES
      (639, 100, 201, 'running', 'DeepSeek/DeepSeek-R1', DATE_SUB(NOW(), INTERVAL 3 HOUR), DATE_SUB(NOW(), INTERVAL 3 HOUR)),
      (701, 100, 202, 'pending', 'DeepSeek/DeepSeek-R1', NULL, DATE_SUB(NOW(), INTERVAL 10 MINUTE)),
      (702, 100, 202, 'running', 'DeepSeek/DeepSeek-R1', DATE_SUB(NOW(), INTERVAL 5 MINUTE), DATE_SUB(NOW(), INTERVAL 5 MINUTE));
    """, "m04_from_m00")

    for sql_name in (
        "V1.16__m01_model_usage_and_model_name_length.sql",
        "V1.17__m02_workflow_stages_and_report_versions.sql",
        "V1.18__m03_async_reliability_leases_and_dead_letters.sql",
        "V1.19__m04_token_breakdown_and_cumulative_budget.sql",
    ):
        mysql_load_file(mig_dir / sql_name, "m04_from_m00")

    logs_m00_1 = boot_backend("m04-mig-m00-run1", "m04_from_m00", 18182)
    boot_backend("m04-mig-m00-run2", "m04_from_m00", 18182)

    pub_score = mysql_exec("SELECT final_score FROM t_grade_publish WHERE id=501", "m04_from_m00").strip()
    t639 = mysql_exec("SELECT status, IFNULL(active_lock_key,'NULL'), IFNULL(first_started_at,'NULL') FROM t_ai_task WHERE id=639", "m04_from_m00").strip()
    t701_lock = mysql_exec("SELECT IFNULL(active_lock_key,'NULL') FROM t_ai_task WHERE id=701", "m04_from_m00").strip()
    t702_lock = mysql_exec("SELECT IFNULL(active_lock_key,'NULL') FROM t_ai_task WHERE id=702", "m04_from_m00").strip()
    assert pub_score == "88.50", f"Published score modified: {pub_score}"
    assert t639.startswith("running\tsub:201\t"), f"Task 639 invalid: {t639}"
    assert t701_lock == "NULL" and t702_lock == "NULL", f"Duplicate sub 202 locks must stay NULL: {t701_lock}, {t702_lock}"
    assert "duplicate active tasks for submission_id=202" in logs_m00_1
    report["m00_to_m04_upgrade"] = {
        "status": "PASSED",
        "double_restart_idempotent": True,
        "published_grade_preserved": pub_score,
        "legacy_639_preserved": t639,
        "duplicate_sub_202_blocked": True,
    }

    # 3) M03 -> M04 (V1.19 only + double boot)
    mysql_load_file(E2E_DIR / "m00_schema.sql", "m04_from_m03")
    for sql_name in (
        "V1.16__m01_model_usage_and_model_name_length.sql",
        "V1.17__m02_workflow_stages_and_report_versions.sql",
        "V1.18__m03_async_reliability_leases_and_dead_letters.sql",
    ):
        mysql_load_file(mig_dir / sql_name, "m04_from_m03")
    mysql_exec("""
    INSERT INTO t_user (id, username, password, role, real_name, class_name, need_password_change, token_version)
    VALUES (20, 'm03_t', '$2a$10$dummy', 'teacher', 'T', 'CS-3', 0, 0),
           (21, 'm03_s', '$2a$10$dummy', 'student', 'S', 'CS-3', 0, 0);
    INSERT INTO t_assignment (id, title, course_name, language, class_name, teacher_id, status)
    VALUES (200, 'M03作业', 'Java', 'java', 'CS-3', 20, 'published');
    INSERT INTO t_submission (id, assignment_id, student_id, file_name, file_url, language, status, is_current, submission_version, current_report_id)
    VALUES (250, 200, 21, 's.zip', 'uploads/s.zip', 'java', 'pending_manual', 1, 1, 350);
    INSERT INTO t_ai_report (id, submission_id, task_id, total_score, model_name, token_usage, llm_status, keyword_status, ai_process_status, round_no, is_current, report_status)
    VALUES (350, 250, 801, NULL, 'DeepSeek/DeepSeek-R1', 9000, 'success', 'success', 'skipped', 1, 1, 'pending_manual');
    INSERT INTO t_ai_task (id, assignment_id, submission_id, status, model_name, round_no, start_time)
    VALUES (801, 200, 250, 'success', 'DeepSeek/DeepSeek-R1', 1, DATE_SUB(NOW(), INTERVAL 20 MINUTE));
    INSERT INTO t_ai_stage_result (task_id, submission_id, assignment_id, round_no, stage, status, score, token_usage)
    VALUES (801, 250, 200, 1, 'source_llm', 'success', 72.00, 9000),
           (801, 250, 200, 1, 'ai_process', 'skipped', NULL, 0);
    INSERT INTO t_ai_call_usage (task_id, submission_id, assignment_id, idempotency_key, attempt_index, stage, provider, model_name, status, prompt_tokens, completion_tokens, reasoning_tokens, total_tokens, usage_source)
    VALUES (801, 250, 200, 'task:801:exec:m03:attempt:1:source', 1, 'source', 'deepseek', 'DeepSeek/DeepSeek-R1', 'success', 6000, 3000, 2200, 9000, 'actual');
    """, "m04_from_m03")
    mysql_load_file(mig_dir / "V1.19__m04_token_breakdown_and_cumulative_budget.sql", "m04_from_m03")
    boot_backend("m04-mig-m03-run1", "m04_from_m03", 18183)
    boot_backend("m04-mig-m03-run2", "m04_from_m03", 18183)

    non_reason = mysql_exec("SELECT non_reasoning_tokens FROM t_ai_call_usage WHERE task_id=801", "m04_from_m03").strip()
    stage_len = mysql_exec("SELECT character_maximum_length FROM information_schema.columns WHERE table_schema='m04_from_m03' AND table_name='t_ai_stage_result' AND column_name='stage'", "m04_from_m03").strip()
    assert non_reason == "800", f"Expected V1.19 backfilled non_reasoning_tokens=800 (3000-2200), got {non_reason}"
    assert stage_len == "64", f"Expected stage VARCHAR(64), got {stage_len}"
    report["m03_to_m04_upgrade"] = {
        "status": "PASSED",
        "double_restart_idempotent": True,
        "non_reasoning_tokens_backfilled": int(non_reason),
        "stage_column_length": int(stage_len),
    }

    # 4) Exact Schema Parity (columns + lengths + indexes across all 5 tables)
    tables = ["t_ai_task", "t_ai_report", "t_ai_stage_result", "t_ai_call_usage", "t_ai_dead_letter"]
    s_fresh = schema_sig("m04_fresh", tables)
    s_m00 = schema_sig("m04_from_m00", tables)
    s_m03 = schema_sig("m04_from_m03", tables)
    i_fresh = index_sig("m04_fresh", tables)
    i_m00 = index_sig("m04_from_m00", tables)
    i_m03 = index_sig("m04_from_m03", tables)

    col_diff_m00 = {t: {"fresh_only": sorted(set(s_fresh[t]) - set(s_m00[t])), "upgraded_only": sorted(set(s_m00[t]) - set(s_fresh[t]))} for t in tables if s_fresh[t] != s_m00[t]}
    col_diff_m03 = {t: {"fresh_only": sorted(set(s_fresh[t]) - set(s_m03[t])), "upgraded_only": sorted(set(s_m03[t]) - set(s_fresh[t]))} for t in tables if s_fresh[t] != s_m03[t]}
    idx_diff_m00 = {t: {"fresh_only": sorted(set(i_fresh[t]) - set(i_m00[t])), "upgraded_only": sorted(set(i_m00[t]) - set(i_fresh[t]))} for t in tables if i_fresh[t] != i_m00[t]}
    idx_diff_m03 = {t: {"fresh_only": sorted(set(i_fresh[t]) - set(i_m03[t])), "upgraded_only": sorted(set(i_m03[t]) - set(i_fresh[t]))} for t in tables if i_fresh[t] != i_m03[t]}

    report["schema_parity"] = {
        "tables_checked": tables,
        "column_diffs_m00_vs_fresh": col_diff_m00,
        "column_diffs_m03_vs_fresh": col_diff_m03,
        "index_diffs_m00_vs_fresh": idx_diff_m00,
        "index_diffs_m03_vs_fresh": idx_diff_m03,
        "exact_parity": not (col_diff_m00 or col_diff_m03 or idx_diff_m00 or idx_diff_m03),
    }

    # Cleanup temporary migration databases
    for db in ("m04_fresh", "m04_from_m00", "m04_from_m03"):
        mysql_exec(f"DROP DATABASE IF EXISTS `{db}`;")

    print(json.dumps(report, ensure_ascii=False, indent=2))
    assert report["schema_parity"]["exact_parity"], f"Schema parity mismatch! {report['schema_parity']}"


if __name__ == "__main__":
    main()
