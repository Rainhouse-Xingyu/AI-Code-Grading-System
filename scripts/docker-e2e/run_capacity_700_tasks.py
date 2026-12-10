"""M04-05 Real 8-Container Docker 700-Student Capacity, Mixed Workload & Fault-Injection Acceptance Suite.

Runs ONLY against the isolated m04-* containers (18080/18081/18001/18002/18088/18099/13306/16379).
Never touches unrelated host containers, production databases, or paid LLM APIs.
"""

from __future__ import annotations

import asyncio
import concurrent.futures
import io
import json
import math
import os
import platform
import shutil
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
import uuid
import zipfile
from pathlib import Path
from typing import Any

E2E_DIR = Path(__file__).resolve().parent
ROOT = E2E_DIR.parents[1]
sys.path.insert(0, str(ROOT / "model-service"))
sys.path.insert(0, str(E2E_DIR))

from app.gateway_limiter import GatewayRateLimitError, GlobalGatewayRateLimiter  # noqa: E402

B1 = "http://127.0.0.1:18080"
B2 = "http://127.0.0.1:18081"
W1 = "http://127.0.0.1:18001"
W2 = "http://127.0.0.1:18002"
MOCK = "http://127.0.0.1:18099"


def run_cmd(cmd: list[str], *, check: bool = True) -> subprocess.CompletedProcess[str]:
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(cmd)}\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}")
    return res


def mysql_q(sql: str) -> str:
    return run_cmd([
        "docker", "exec", "m04-mysql", "mysql",
        "--default-character-set=utf8mb4", "-N", "-B",
        "-uroot", "-pm04_root_pass", "ai_code_grading_m04", "-e", sql,
    ]).stdout.strip()


def redis_cli(*args: str) -> str:
    return run_cmd([
        "docker", "exec", "m04-redis", "redis-cli",
        "-a", "m04_redis_pass", "--no-auth-warning", *args,
    ]).stdout.strip()


def http_json(
    url: str,
    *,
    method: str = "GET",
    body: Any = None,
    token: str | None = None,
    csrf: str | None = None,
    timeout: int = 45,
) -> tuple[int, Any]:
    headers: dict[str, str] = {"Accept": "application/json"}
    data: bytes | None = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if csrf:
        headers["X-CSRF-Token"] = csrf
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, (json.loads(raw) if raw.strip().startswith(("{", "[")) else raw)
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = {"raw": raw}
        return err.code, parsed


def http_bytes(url: str, *, token: str | None = None, timeout: int = 45) -> tuple[int, int, str]:
    headers: dict[str, str] = {}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, len(raw), resp.headers.get("Content-Type", "")
    except urllib.error.HTTPError as err:
        return err.code, 0, str(err)


def upload_zip(base_url: str, token: str, csrf: str, assignment_id: int, filename: str, zip_bytes: bytes) -> tuple[int, Any, float]:
    boundary = f"----M04Boundary{uuid.uuid4().hex}"
    payload = b"".join([
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"assignmentId\"\r\n\r\n{assignment_id}\r\n".encode("utf-8"),
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\nContent-Type: application/zip\r\n\r\n".encode("utf-8"),
        zip_bytes,
        f"\r\n--{boundary}--\r\n".encode("utf-8"),
    ])
    headers = {
        "Authorization": f"Bearer {token}",
        "X-CSRF-Token": csrf,
        "Content-Type": f"multipart/form-data; boundary={boundary}",
        "Content-Length": str(len(payload)),
    }
    t0 = time.perf_counter()
    req = urllib.request.Request(f"{base_url}/api/v1/submissions", data=payload, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=45) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw), (time.perf_counter() - t0) * 1000.0
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        return err.code, raw, (time.perf_counter() - t0) * 1000.0


def build_zip_bytes(tag: str, *, variant: str = "normal", include_ai_log: bool = True) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        if variant == "long300":
            pad = "\n".join(f"    private int field_{k} = {k};" for k in range(1, 140))
            pad2 = "\n".join(f"        acc += {k};" for k in range(1, 140))
            main_java = (
                f"package edu.demo;\n// M04TAG_{tag}\nimport java.util.*;\n"
                f"public class Main {{\n{pad}\n"
                f"    public int warmup() {{\n        int acc = 0;\n{pad2}\n        return acc;\n    }}\n"
                f"    public int coreLogicAfterLine290(int[] a) {{\n"
                f"        if (a == null) return 0;\n        Arrays.sort(a);\n        return a.length;\n    }}\n"
                f"    public static void main(String[] args) {{ System.out.println(new Main().coreLogicAfterLine290(new int[]{{3,1,2}})); }}\n"
                f"}}\n"
            )
            zf.writestr("src/Main.java", main_java)
        else:
            main_java = (
                f"package edu.demo;\n// M04TAG_{tag}\nimport java.util.*;\n"
                f"public class Main {{\n"
                f"    public static int solve(int[] nums) {{\n"
                f"        if (nums == null) throw new IllegalArgumentException(\"null\");\n"
                f"        int sum = 0;\n        for (int n : nums) sum += n;\n        return sum;\n"
                f"    }}\n"
                f"    public static void main(String[] args) {{ System.out.println(solve(new int[]{{1, 2, 3}})); }}\n"
                f"}}\n"
            )
            zf.writestr("src/Main.java", main_java)
            zf.writestr("src/Helper.java", "package edu.demo;\npublic class Helper { public static int twice(int x) { return x * 2; } }\n")

        if variant == "mixed_js":
            zf.writestr("web/app.js", "export const render = (xs) => xs.map(x => x + 1);\n")
            zf.writestr("node_modules/vendor-lib/index.js", "module.exports = { sort: () => [] };\n")
            zf.writestr("target/classes/Main.class", b"\xca\xfe\xba\xbe\x00\x00")

        if include_ai_log:
            zf.writestr("ai_interaction.json", json.dumps({
                "tool": "DeepSeek",
                "turns": [
                    {"role": "user", "content": "请帮我检查边界异常处理"},
                    {"role": "assistant", "content": "建议补充空数组校验"},
                ],
            }, ensure_ascii=False))
    return buf.getvalue()


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int(math.ceil(p / 100.0 * len(s))) - 1))
    return round(s[idx], 2)


def collect_host_and_docker_specs() -> dict[str, Any]:
    disk = shutil.disk_usage(str(ROOT))
    dinfo = run_cmd([
        "docker", "info", "--format",
        "{{.ServerVersion}}|{{.NCPU}}|{{.MemTotal}}|{{.OperatingSystem}}",
    ]).stdout.strip().split("|")
    mem_bytes = int(dinfo[2]) if len(dinfo) > 2 and dinfo[2].isdigit() else 0
    return {
        "host_os": f"{platform.system()} {platform.release()} ({platform.machine()})",
        "host_cpu_logical": os.cpu_count(),
        "workspace_disk_free_gb": round(disk.free / (1024 ** 3), 2),
        "docker_server_version": dinfo[0] if len(dinfo) > 0 else "unknown",
        "docker_engine_cpus": int(dinfo[1]) if len(dinfo) > 1 and dinfo[1].isdigit() else 0,
        "docker_engine_mem_gb": round(mem_bytes / (1024 ** 3), 2),
        "docker_engine_os": dinfo[3] if len(dinfo) > 3 else "unknown",
        "container_jvm_xmx": "640m per backend (x2)",
        "worker_concurrency_env": "AI_WORKER_CONCURRENCY=5 per worker (x2), global AI_GATEWAY_MAX_CONCURRENCY=8",
    }


def parse_mem_mib(mem_usage_str: str) -> float:
    used = mem_usage_str.split("/")[0].strip()
    if used.endswith("GiB"):
        return round(float(used[:-3]) * 1024.0, 2)
    if used.endswith("MiB"):
        return round(float(used[:-3]), 2)
    if used.endswith("KiB"):
        return round(float(used[:-3]) / 1024.0, 2)
    return 0.0


class ContainerTelemetrySampler:
    def __init__(self, names: list[str], interval: float = 3.0) -> None:
        self.names = names
        self.interval = interval
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self.samples: dict[str, list[dict[str, float]]] = {n: [] for n in names}

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._thread.join(timeout=10)

    def _loop(self) -> None:
        while not self._stop.is_set():
            res = run_cmd([
                "docker", "stats", "--no-stream",
                "--format", "{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}",
                *self.names,
            ], check=False)
            for line in res.stdout.splitlines():
                parts = line.strip().split("|")
                if len(parts) == 3 and parts[0] in self.samples:
                    try:
                        cpu = float(parts[1].replace("%", "").strip())
                    except Exception:
                        cpu = 0.0
                    mem = parse_mem_mib(parts[2])
                    self.samples[parts[0]].append({"cpu_pct": cpu, "mem_mib": mem})
            self._stop.wait(self.interval)

    def summary(self) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for n, rows in self.samples.items():
            if not rows:
                continue
            cpus = [r["cpu_pct"] for r in rows]
            mems = [r["mem_mib"] for r in rows]
            out[n] = {
                "samples": len(rows),
                "peak_cpu_pct": round(max(cpus), 2),
                "avg_cpu_pct": round(statistics.mean(cpus), 2),
                "peak_mem_mib": round(max(mems), 2),
                "avg_mem_mib": round(statistics.mean(mems), 2),
            }
        return out


async def verify_real_redis_global_limiter() -> dict[str, Any]:
    """Verify M04-04 shared Redis RPM, TPM pre-reserve/reconcile, concurrency & batch budget across 2 independent limiter instances!"""
    redis_url = "redis://:m04_redis_pass@127.0.0.1:16379/0"
    redis_cli("EVAL", "for _,k in ipairs(redis.call('KEYS','ai:gw:*')) do redis.call('DEL',k) end return 1", "0")

    lim_a = GlobalGatewayRateLimiter(redis_url=redis_url, rpm_limit=4, tpm_limit=3000, max_concurrency=2, batch_token_budget=2500, max_wait_seconds=1)
    lim_b = GlobalGatewayRateLimiter(redis_url=redis_url, rpm_limit=4, tpm_limit=3000, max_concurrency=2, batch_token_budget=2500, max_wait_seconds=1)

    p1 = await lim_a.acquire(provider="deepseek", estimated_tokens=1000, batch_id="gw-batch-1")
    p2 = await lim_b.acquire(provider="deepseek", estimated_tokens=1000, batch_id="gw-batch-1")
    assert not p1.used_local_fallback and not p2.used_local_fallback
    third_blocked = False
    try:
        await lim_a.acquire(provider="deepseek", estimated_tokens=500, batch_id="gw-batch-1")
    except GatewayRateLimitError as exc:
        third_blocked = exc.error_code == "GATEWAY_RATE_LIMIT_TIMEOUT"
    assert third_blocked, "3rd concurrent permit across Worker A+B must be blocked by global Redis max_concurrency=2!"

    await lim_a.release_and_reconcile(p1, actual_tokens=400, usage_known=True)
    await lim_b.release_and_reconcile(p2, actual_tokens=None, usage_known=False)
    batch_used_after = int(redis_cli("GET", "ai:gw:batch:gw-batch-1:tokens") or "0")
    assert batch_used_after == 1400, f"Expected reconciled batch tokens 400+1000=1400, got {batch_used_after}"

    budget_rejected = False
    try:
        await lim_b.acquire(provider="deepseek", estimated_tokens=1500, batch_id="gw-batch-1")
    except GatewayRateLimitError as exc:
        budget_rejected = exc.error_code == "BATCH_TOKEN_BUDGET_EXCEEDED" and not exc.retryable
    assert budget_rejected, "Batch token budget cap must reject non-retryably across workers!"

    redis_cli("EVAL", "for _,k in ipairs(redis.call('KEYS','ai:gw:*')) do redis.call('DEL',k) end return 1", "0")
    return {
        "status": "PASSED",
        "shared_cross_instance_concurrency_enforced": third_blocked,
        "reconciled_batch_tokens_actual_plus_conservative_unknown": batch_used_after,
        "batch_token_budget_hard_cap_enforced": budget_rejected,
    }


def register_and_login(base_url: str, username: str, password: str, real_name: str, class_name: str, role: str) -> dict[str, Any]:
    http_json(f"{base_url}/api/v1/auth/register", method="POST", body={
        "username": username, "password": password, "realName": real_name,
        "email": f"{username}@test.edu.cn", "className": class_name,
    })
    tc = class_name if role in ("teacher", "admin") else ""
    mysql_q(f"UPDATE t_user SET role='{role}', class_name='{class_name}', teaching_class='{tc}' WHERE username='{username}'")
    if role == "student":
        mysql_q(
            f"INSERT IGNORE INTO t_semester_student (semester_id, student_id) "
            f"SELECT s.id, u.id FROM t_semester s JOIN t_user u ON u.username='{username}' WHERE s.status='active'"
        )
    st, resp = http_json(f"{base_url}/api/v1/auth/login", method="POST", body={"username": username, "password": password})
    assert st == 200 and resp.get("code") == 200, f"Login {username} failed: {st} {resp}"
    return resp["data"]


def create_custom_template(admin: dict[str, Any], name: str, items: list[dict[str, Any]]) -> tuple[int, list[int]]:
    st, res = http_json(
        f"{B1}/api/v1/rubric-templates", method="POST",
        body={"templateName": name, "description": name, "enabled": True, "items": items},
        token=admin["token"], csrf=admin["csrfToken"],
    )
    assert st == 200 and res.get("code") == 200, f"Create template {name} failed: {st} {res}"
    tid = int(res["data"]["id"])
    st2, res2 = http_json(f"{B1}/api/v1/rubric-templates/{tid}/items", token=admin["token"])
    assert st2 == 200 and res2.get("code") == 200
    return tid, [int(x["id"]) for x in res2["data"]]


def create_assignment(actor: dict[str, Any], title: str, tpl_id: int, item_ids: list[int], class_name: str = "CS-700") -> int:
    st, res = http_json(
        f"{B1}/api/v1/assignments", method="POST",
        body={
            "title": title,
            "courseName": "Java程序设计",
            "description": title,
            "language": "java",
            "className": class_name,
            "classNames": [class_name],
            "startTime": "2026-01-01T00:00:00",
            "endTime": "2027-12-31T23:59:59",
            "latePolicy": "allow_mark",
            "latePenaltyPercent": 0,
            "published": True,
            "rubricTemplateId": tpl_id,
            "selectedRubricItemIds": item_ids,
        },
        token=actor["token"], csrf=actor["csrfToken"],
    )
    assert st == 200 and res.get("code") == 200, f"Create assignment {title} failed: {st} {res}"
    return int(res["data"]["id"])


def bulk_seed_700_students(sem_id: int, class_name: str, password_hash: str) -> list[dict[str, Any]]:
    vals = []
    for i in range(1, 701):
        uname = f"stu700_{i:04d}"
        vals.append(f"('{uname}','{password_hash}','student','压测学生{i:04d}','{uname}@test.edu.cn','{class_name}','',0,0,NOW())")
    for start in range(0, len(vals), 200):
        mysql_q(
            "INSERT IGNORE INTO t_user (username,password,role,real_name,email,class_name,teaching_class,need_password_change,token_version,created_at) "
            "VALUES " + ",".join(vals[start : start + 200])
        )
    rows = mysql_q("SELECT id, username FROM t_user WHERE username LIKE 'stu700_%' ORDER BY username").splitlines()
    students = []
    ss_vals = []
    for line in rows:
        uid_s, uname = line.split("\t")
        uid = int(uid_s)
        students.append({"id": uid, "username": uname})
        ss_vals.append(f"({sem_id},{uid})")
    for start in range(0, len(ss_vals), 200):
        mysql_q("INSERT IGNORE INTO t_semester_student (semester_id, student_id) VALUES " + ",".join(ss_vals[start : start + 200]))
    return students


def main() -> None:
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(k, None)
    os.environ["NO_PROXY"] = "127.0.0.1,localhost"

    report: dict[str, Any] = {}
    report["environment"] = collect_host_and_docker_specs()
    report["real_redis_global_limiter"] = asyncio.run(verify_real_redis_global_limiter())

    http_json(f"{MOCK}/__control/reset", method="POST", body={})

    admin = register_and_login(B1, "admin_700", "Pass123456!", "压测管理员", "CS-700", role="admin")
    teacher = register_and_login(B1, "teacher_700", "Pass123456!", "压测教师", "CS-700", role="teacher")
    pw_hash = mysql_q("SELECT password FROM t_user WHERE username='teacher_700'")
    sem_id = int(mysql_q("SELECT id FROM t_semester WHERE status='active' ORDER BY id LIMIT 1") or "1")

    students = bulk_seed_700_students(sem_id, "CS-700", pw_hash)
    assert len(students) == 700, f"Expected 700 students, got {len(students)}"

    # Concurrent real JWT logins for 700 students across dual backends
    t_login0 = time.perf_counter()
    def login_one(idx_stu: tuple[int, dict[str, Any]]) -> None:
        idx, s = idx_stu
        base = B1 if idx % 2 == 0 else B2
        st, resp = http_json(f"{base}/api/v1/auth/login", method="POST", body={"username": s["username"], "password": "Pass123456!"})
        assert st == 200 and resp.get("code") == 200, f"Login failed {s['username']}: {st} {resp}"
        s["token"] = str(resp["data"]["token"])
        s["csrfToken"] = str(resp["data"]["csrfToken"])

    with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
        list(pool.map(login_one, enumerate(students)))
    login_elapsed = round(time.perf_counter() - t_login0, 2)

    # Create Admin Rubric Templates covering all required scenarios
    tpl_8020, items_8020 = create_custom_template(admin, "M04-80自动20人工", [
        {"dimensionOrder": 1, "dimensionName": "代码结构", "pointOrder": 1, "pointName": "类与包结构", "pointScore": 20, "criteria": "类与包结构清晰", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 2, "dimensionName": "核心算法", "pointOrder": 1, "pointName": "核心算法逻辑", "pointScore": 20, "criteria": "核心算法及100行后实现正确", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 3, "dimensionName": "异常处理", "pointOrder": 1, "pointName": "边界与异常", "pointScore": 20, "criteria": "边界与异常校验完整", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 4, "dimensionName": "代码规范", "pointOrder": 1, "pointName": "编码规范", "pointScore": 20, "criteria": "命名规范与注释完整", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 5, "dimensionName": "AI过程性应用", "pointOrder": 1, "pointName": "AI交互过程", "pointScore": 20, "criteria": "教师人工评审AI交互记录", "scoringMethod": "manual"},
    ])
    full30_items = [
        {"dimensionOrder": i, "dimensionName": f"Java全选维{i:02d}", "pointOrder": 1, "pointName": f"核验点{i:02d}", "pointScore": 3, "criteria": f"检查第{i}项Java实现", "scoringMethod": "ai_semantic"}
        for i in range(1, 29)
    ] + [
        {"dimensionOrder": 29, "dimensionName": "AI过程性应用", "pointOrder": 1, "pointName": "AI交互记录", "pointScore": 10, "criteria": "教师人工打分", "scoringMethod": "manual"},
        {"dimensionOrder": 30, "dimensionName": "答辩表现", "pointOrder": 1, "pointName": "人工答辩评价", "pointScore": 6, "criteria": "教师人工打分", "scoringMethod": "manual"},
    ]
    tpl_all30, items_all30 = create_custom_template(admin, "M04-全选30项模板", full30_items)
    tpl_auto, items_auto = create_custom_template(admin, "M04-纯自动100分", [
        {"dimensionOrder": 1, "dimensionName": "功能正确性", "pointOrder": 1, "pointName": "主流程实现", "pointScore": 40, "criteria": "主流程正确", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 2, "dimensionName": "边界健壮性", "pointOrder": 1, "pointName": "异常处理", "pointScore": 30, "criteria": "异常处理完整", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 3, "dimensionName": "结构可读性", "pointOrder": 1, "pointName": "结构清晰", "pointScore": 30, "criteria": "结构清晰", "scoringMethod": "ai_semantic"},
    ])
    tpl_manual, items_manual = create_custom_template(admin, "M04-纯人工100分", [
        {"dimensionOrder": 1, "dimensionName": "架构答辩表现", "pointOrder": 1, "pointName": "现场答辩", "pointScore": 50, "criteria": "教师人工评分", "scoringMethod": "manual"},
        {"dimensionOrder": 2, "dimensionName": "AI过程性应用", "pointOrder": 1, "pointName": "AI交互评估", "pointScore": 50, "criteria": "教师人工评分", "scoringMethod": "manual"},
    ])

    # Create 5 assignments as admin (exact sum = 540 + 60 + 60 + 30 + 10 = 700!)
    a1_80_20 = create_assignment(admin, "A1-80自动20人工(540人)", tpl_8020, items_8020)
    a2_all30 = create_assignment(admin, "A2-全选30项模板(60人)", tpl_all30, items_all30)
    a3_pure_auto = create_assignment(admin, "A3-纯自动100分(60人)", tpl_auto, items_auto)
    a4_pure_manual = create_assignment(admin, "A4-纯人工评分(30人)", tpl_manual, items_manual)
    a5_cancel = create_assignment(admin, "A5-中途取消批次(10人)", tpl_8020, items_8020)

    plan: list[dict[str, Any]] = []
    mock_rules: dict[str, dict[str, Any]] = {}

    def add_scenario(stu_idx: int, aid: int, category: str, variant: str = "normal", rule: dict[str, Any] | None = None) -> None:
        tag = f"S{stu_idx + 1:04d}_{category}"
        if rule:
            mock_rules[tag] = rule
        plan.append({
            "idx": stu_idx,
            "student": students[stu_idx],
            "assignment_id": aid,
            "category": category,
            "variant": variant,
            "tag": tag,
        })

    cursor = 0
    # A1: 540 students (exact breakdown)
    for _ in range(350):
        add_scenario(cursor, a1_80_20, "normal_80_20"); cursor += 1
    for _ in range(50):
        add_scenario(cursor, a1_80_20, "mixed_java_js", variant="mixed_js"); cursor += 1
    for _ in range(30):
        add_scenario(cursor, a1_80_20, "long_300_lines", variant="long300"); cursor += 1
    for _ in range(25):
        add_scenario(cursor, a1_80_20, "http_429", rule={"mode": "http_429", "remaining": 1, "delay": 0.01}); cursor += 1
    for _ in range(25):
        add_scenario(cursor, a1_80_20, "http_503", rule={"mode": "http_503", "remaining": 1, "delay": 0.01}); cursor += 1
    for _ in range(10):
        add_scenario(cursor, a1_80_20, "http_413_batch", rule={"mode": "http_413_if_dims_gt", "dim_threshold": 3, "delay": 0.01}); cursor += 1
    for _ in range(5):
        add_scenario(cursor, a1_80_20, "batch_group_fail_reuse", rule={"mode": "http_413_then_fail_second_group_once", "dim_threshold": 3, "delay": 0.01}); cursor += 1
    for _ in range(15):
        add_scenario(cursor, a1_80_20, "trunc_batch", rule={"mode": "finish_reason_length_if_dims_gt", "dim_threshold": 3, "delay": 0.01}); cursor += 1
    for _ in range(15):
        add_scenario(cursor, a1_80_20, "legit_zero", rule={"mode": "legit_zero", "remaining": -1, "delay": 0.01}); cursor += 1
    for _ in range(10):
        add_scenario(cursor, a1_80_20, "perm_fail_incomplete", rule={"mode": "incomplete_dims", "remaining": -1, "delay": 0.01}); cursor += 1
    for _ in range(5):
        add_scenario(cursor, a1_80_20, "perm_fail_null", rule={"mode": "content_null", "remaining": -1, "delay": 0.01}); cursor += 1

    # A2: 60 all-selected 30-template students
    for _ in range(50):
        add_scenario(cursor, a2_all30, "all30_single", rule={"mode": "normal", "remaining": -1, "delay": 0.01, "simulate_cache_hit": True}); cursor += 1
    for _ in range(10):
        add_scenario(cursor, a2_all30, "all30_413_batch", rule={"mode": "http_413_if_dims_gt", "dim_threshold": 20, "delay": 0.01}); cursor += 1

    # A3: 60 pure-auto students
    for _ in range(55):
        add_scenario(cursor, a3_pure_auto, "pure_auto"); cursor += 1
    for _ in range(5):
        add_scenario(cursor, a3_pure_auto, "worker_kill_target", rule={"sequence": [{"mode": "normal", "delay": 3.0}, {"mode": "normal", "delay": 0.02}]}); cursor += 1

    # A4: 30 pure-manual students (0 LLM calls!)
    for _ in range(30):
        add_scenario(cursor, a4_pure_manual, "pure_manual"); cursor += 1

    # A5: 10 mid-batch cancelled students (slow delay so cancel-current catches them in-flight!)
    for _ in range(10):
        add_scenario(cursor, a5_cancel, "cancel_mid_batch", rule={"mode": "normal", "remaining": -1, "delay": 15.0}); cursor += 1

    assert len(plan) == 700 and cursor == 700, f"Plan count mismatch: {len(plan)}"

    http_json(f"{MOCK}/__control/config", method="POST", body={
        "default_delay": 0.015,
        "simulate_cache_hit": False,
        "rules": mock_rules,
    })

    # =========================================================================
    # PHASE 1: 700-Student Concurrent Upload & Parse Stress (SEPARATE from Scoring!)
    # =========================================================================
    sampler = ContainerTelemetrySampler([
        "m04-mysql", "m04-redis", "m04-mock-openai",
        "m04-backend-1", "m04-backend-2", "m04-worker-1", "m04-worker-2", "m04-frontend",
    ], interval=3.0)
    sampler.start()

    upload_latencies: list[float] = []
    upload_errors: list[str] = []
    upload_lock = threading.Lock()
    t_up0 = time.perf_counter()

    def do_upload(item: dict[str, Any]) -> None:
        base = B1 if item["idx"] % 2 == 0 else B2
        zb = build_zip_bytes(item["tag"], variant=item["variant"])
        st, resp, lat_ms = upload_zip(base, item["student"]["token"], item["student"]["csrfToken"], item["assignment_id"], f"{item['tag']}.zip", zb)
        with upload_lock:
            upload_latencies.append(lat_ms)
            if st != 200 or not isinstance(resp, dict) or resp.get("code") != 200:
                upload_errors.append(f"{item['tag']}: HTTP {st} {resp}")
            else:
                item["submission_id"] = int(resp["data"]["submission"]["id"])

    with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
        list(pool.map(do_upload, plan))
    upload_wall = round(time.perf_counter() - t_up0, 2)
    assert not upload_errors, f"Upload errors ({len(upload_errors)}): {upload_errors[:5]}"

    report["phase1_upload_stress"] = {
        "total_uploads": len(plan),
        "concurrency": 16,
        "errors": len(upload_errors),
        "wall_seconds": upload_wall,
        "throughput_req_per_sec": round(len(plan) / max(0.01, upload_wall), 2),
        "student_login_seconds": login_elapsed,
        "latency_ms": {
            "p50": percentile(upload_latencies, 50),
            "p95": percentile(upload_latencies, 95),
            "p99": percentile(upload_latencies, 99),
            "max": round(max(upload_latencies), 2),
        },
    }

    # =========================================================================
    # PHASE 2: 700-Task Async Scoring Stress + Live Faults + Mixed Concurrent Ops
    # =========================================================================
    t_score0 = time.perf_counter()
    by_assign: dict[int, list[dict[str, Any]]] = {}
    for item in plan:
        by_assign.setdefault(item["assignment_id"], []).append(item)

    sub_to_task: dict[int, int] = {}
    dispatch_batches = 0
    # Dispatch A3 (pure_auto) FIRST so mixed workload has completed pure_auto items to review/publish/export quickly,
    # then A1, A2, A4, and A5 (cancel batch) LAST so cancel-current catches all 10 live!
    for aid in (a3_pure_auto, a1_80_20, a2_all30, a4_pure_manual, a5_cancel):
        items = by_assign[aid]
        for start in range(0, len(items), 180):
            chunk = items[start : start + 180]
            sub_ids = [c["submission_id"] for c in chunk]
            base = B1 if dispatch_batches % 2 == 0 else B2
            st, resp = http_json(
                f"{base}/api/v1/ai-tasks/batch-score",
                method="POST",
                body={"assignmentId": aid, "submissionIds": sub_ids},
                token=teacher["token"],
                csrf=teacher["csrfToken"],
                timeout=60,
            )
            assert st == 200 and resp.get("code") == 200, f"batch-score failed for A{aid}: {st} {resp}"
            for t in resp["data"]:
                sub_to_task[int(t["submissionId"])] = int(t["id"])
            dispatch_batches += 1

    for item in plan:
        item["task_id"] = sub_to_task[item["submission_id"]]
    assert len(sub_to_task) == 700, f"Expected 700 tasks created, got {len(sub_to_task)}"

    # Start mixed concurrent teacher/student read/review/publish/export workload while 700 tasks execute!
    mixed_stop = threading.Event()
    mixed_metrics: dict[str, list[float]] = {
        "teacher_progress_ms": [],
        "teacher_token_stats_ms": [],
        "teacher_review_publish_ms": [],
        "student_grade_query_ms": [],
        "export_excel_ms": [],
        "export_pdf_ms": [],
    }
    mixed_errors: list[str] = []
    mixed_ops = {"reviewed": 0, "published": 0, "excel_bytes": 0, "pdf_bytes": 0, "restart_transient_disconnects": 0}
    pure_auto_items = [p for p in plan if p["category"] == "pure_auto"]

    def mixed_workload() -> None:
        published_subs: list[dict[str, Any]] = []
        reviewed_set: set[int] = set()
        idx = 0
        while not mixed_stop.is_set():
            base = B1 if idx % 2 == 0 else B2
            try:
                # 1) Teacher batch progress
                t0 = time.perf_counter()
                st, _ = http_json(f"{base}/api/v1/ai-tasks/progress?assignment_id={a1_80_20}", token=teacher["token"])
                mixed_metrics["teacher_progress_ms"].append((time.perf_counter() - t0) * 1000.0)
                if st != 200:
                    mixed_errors.append(f"progress:{st}")

                # 2) Token stats
                t0 = time.perf_counter()
                st, _ = http_json(f"{base}/api/v1/ai-reports/token-stats", token=teacher["token"])
                mixed_metrics["teacher_token_stats_ms"].append((time.perf_counter() - t0) * 1000.0)
                if st != 200:
                    mixed_errors.append(f"token_stats:{st}")

                # 3) Review & publish completed pure_auto submissions + student grade query!
                if len(published_subs) < 10:
                    for cand in pure_auto_items:
                        sid = cand["submission_id"]
                        if sid in reviewed_set:
                            continue
                        cur_st = mysql_q(f"SELECT status FROM t_submission WHERE id={sid}")
                        if cur_st == "scored":
                            t0 = time.perf_counter()
                            st_r, rr = http_json(
                                f"{B1}/api/v1/teacher-reviews/{sid}", method="PUT",
                                token=teacher["token"], csrf=teacher["csrfToken"],
                                body={"finalScore": 90.0, "finalComment": "高负载并发复核通过"},
                            )
                            st_p, pp = http_json(
                                f"{B1}/api/v1/grade-publish/push", method="POST",
                                token=teacher["token"], csrf=teacher["csrfToken"],
                                body={"submissionIds": [sid]},
                            )
                            mixed_metrics["teacher_review_publish_ms"].append((time.perf_counter() - t0) * 1000.0)
                            if st_r == 200 and rr.get("code") == 200 and st_p == 200 and pp.get("code") == 200:
                                reviewed_set.add(sid)
                                mixed_ops["reviewed"] += 1
                                mixed_ops["published"] += 1
                                published_subs.append(cand)
                            break

                if published_subs:
                    ps = published_subs[idx % len(published_subs)]
                    t0 = time.perf_counter()
                    st_g, _ = http_json(f"{B1}/api/v1/grade-publish/my-grade/{a3_pure_auto}", token=ps["student"]["token"])
                    mixed_metrics["student_grade_query_ms"].append((time.perf_counter() - t0) * 1000.0)
                    if st_g != 200:
                        mixed_errors.append(f"my_grade:{st_g}")

                if idx % 4 == 2 and published_subs:
                    t0 = time.perf_counter()
                    st_x, n_x, _ = http_bytes(f"{B1}/api/v1/assignments/{a3_pure_auto}/score-sheet", token=teacher["token"])
                    mixed_metrics["export_excel_ms"].append((time.perf_counter() - t0) * 1000.0)
                    if st_x == 200 and n_x > 100:
                        mixed_ops["excel_bytes"] = n_x
                    else:
                        mixed_errors.append(f"excel:{st_x}:{n_x}")
                    t0 = time.perf_counter()
                    st_p, n_p, _ = http_bytes(f"{B1}/api/v1/submissions/{published_subs[0]['submission_id']}/download-report", token=teacher["token"])
                    mixed_metrics["export_pdf_ms"].append((time.perf_counter() - t0) * 1000.0)
                    if st_p == 200 and n_p > 100:
                        mixed_ops["pdf_bytes"] = n_p
                    else:
                        mixed_errors.append(f"pdf:{st_p}:{n_p}")
            except Exception as exc:
                # Expected transient connection drop on B2 during intentional `docker restart m04-backend-2`
                if base == B2:
                    mixed_ops["restart_transient_disconnects"] += 1
                else:
                    mixed_errors.append(f"exc:{type(exc).__name__}")

            idx += 1
            mixed_stop.wait(1.0)

    mixed_thread = threading.Thread(target=mixed_workload, daemon=True)
    mixed_thread.start()

    # Live Fault Injections during the 700-task scoring wave!
    fault_log: dict[str, Any] = {}

    # Fault 1: Cancel the 10-task A5 assignment mid-batch via real cancel-current API!
    time.sleep(2.0)
    st_c, cancel_resp = http_json(
        f"{B1}/api/v1/ai-tasks/cancel-current?assignment_id={a5_cancel}",
        method="POST", body={}, token=teacher["token"], csrf=teacher["csrfToken"],
    )
    fault_log["mid_batch_cancel_http"] = st_c
    fault_log["mid_batch_cancel_count"] = len(cancel_resp.get("data") or []) if isinstance(cancel_resp, dict) else 0

    # Fault 2: Clone 10 genuine dispatched Redis Stream messages and re-XADD as duplicates!
    dup_injected = 0
    for item in plan[:40]:
        if dup_injected >= 10:
            break
        mid = mysql_q(f"SELECT IFNULL(stream_message_id,'') FROM t_ai_task WHERE id={item['task_id']}")
        if mid:
            raw_lines = run_cmd([
                "docker", "exec", "m04-redis", "redis-cli",
                "-a", "m04_redis_pass", "--no-auth-warning", "--raw",
                "XRANGE", "ai:grading:tasks:stream", mid, mid,
            ]).stdout.splitlines()
            for j in range(1, len(raw_lines) - 1, 2):
                if raw_lines[j] == "payload":
                    redis_cli("XADD", "ai:grading:tasks:stream", "*", "payload", raw_lines[j + 1])
                    dup_injected += 1
                    break
    fault_log["duplicate_stream_messages_injected"] = dup_injected

    # Fault 3: Hard `docker kill m04-worker-1` -> 4s outage -> `docker start m04-worker-1`!
    time.sleep(2.0)
    run_cmd(["docker", "kill", "m04-worker-1"])
    time.sleep(4.0)
    run_cmd(["docker", "start", "m04-worker-1"])
    fault_log["worker1_sigkill_and_restart"] = "EXECUTED"

    # Fault 4: Real `docker restart m04-backend-2` mid-load!
    time.sleep(2.0)
    run_cmd(["docker", "restart", "m04-backend-2"])
    fault_log["backend2_restart_mid_load"] = "EXECUTED"

    # Fault 5: Brief 2.5s Redis pause/unpause hiccup!
    time.sleep(3.0)
    run_cmd(["docker", "pause", "m04-redis"])
    time.sleep(2.5)
    run_cmd(["docker", "unpause", "m04-redis"])
    fault_log["redis_brief_2_5s_pause_unpause"] = "EXECUTED"

    # Wait for all 700 tasks to reach terminal status
    deadline = time.time() + 480
    while time.time() < deadline:
        cmap: dict[str, int] = {}
        for line in mysql_q("SELECT status, COUNT(*) FROM t_ai_task GROUP BY status").splitlines():
            if "\t" in line:
                k, v = line.split("\t")
                cmap[k] = int(v)
        active = sum(cmap.get(s, 0) for s in ("pending", "queued", "running", "callback_pending"))
        if active == 0:
            break
        time.sleep(2.0)
    else:
        raise RuntimeError(f"700 tasks did not drain within 480s! Remaining: {mysql_q('SELECT status, COUNT(*) FROM t_ai_task GROUP BY status')}")

    initial_drain_wall = round(time.perf_counter() - t_score0, 2)
    initial_status_counts: dict[str, int] = {}
    for line in mysql_q("SELECT status, COUNT(*) FROM t_ai_task GROUP BY status").splitlines():
        if "\t" in line:
            k, v = line.split("\t")
            initial_status_counts[k] = int(v)

    # =========================================================================
    # PHASE 2B: Adaptive Batch Single-Group Checkpoint Reuse Retry!
    # =========================================================================
    reuse_items = [p for p in plan if p["category"] == "batch_group_fail_reuse"]
    reuse_task_ids = [p["task_id"] for p in reuse_items]
    g1_ckpts_before = int(mysql_q(
        f"SELECT COUNT(*) FROM t_ai_stage_result WHERE task_id IN ({','.join(map(str, reuse_task_ids))}) "
        f"AND stage LIKE 'source_llm_g:%' AND status='success'"
    ) or "0")

    calls_before_group_retry = http_json(f"{MOCK}/__control/stats")[1]["total_calls"]
    for item in reuse_items:
        st_rt, resp_rt = http_json(
            f"{B1}/api/v1/ai-tasks/{item['task_id']}/retry", method="POST",
            body={"mode": "failed_only"}, token=teacher["token"], csrf=teacher["csrfToken"],
        )
        assert st_rt == 200 and resp_rt.get("code") == 200, f"Group retry failed for task {item['task_id']}: {st_rt} {resp_rt}"

    rt_deadline = time.time() + 90
    while time.time() < rt_deadline:
        rem = int(mysql_q(
            f"SELECT COUNT(*) FROM t_ai_task WHERE id IN ({','.join(map(str, reuse_task_ids))}) "
            f"AND status IN ('pending','queued','running','callback_pending')"
        ) or "0")
        if rem == 0:
            break
        time.sleep(1.0)
    calls_after_group_retry = http_json(f"{MOCK}/__control/stats")[1]["total_calls"]
    reuse_final_ok = int(mysql_q(
        f"SELECT COUNT(*) FROM t_ai_task WHERE id IN ({','.join(map(str, reuse_task_ids))}) AND status='success'"
    ) or "0")
    total_score_wall = round(time.perf_counter() - t_score0, 2)

    mixed_stop.set()
    mixed_thread.join(timeout=10)
    sampler.stop()
    time.sleep(2.5)

    # =========================================================================
    # COLLECT COMPREHENSIVE TELEMETRY & VERIFY ALL SECTION 8.4 INVARIANTS
    # =========================================================================
    final_status_counts: dict[str, int] = {}
    for line in mysql_q("SELECT status, COUNT(*) FROM t_ai_task GROUP BY status").splitlines():
        if "\t" in line:
            k, v = line.split("\t")
            final_status_counts[k] = int(v)

    sub_status_counts: dict[str, int] = {}
    for line in mysql_q("SELECT status, COUNT(*) FROM t_submission GROUP BY status").splitlines():
        if "\t" in line:
            k, v = line.split("\t")
            sub_status_counts[k] = int(v)

    lat_rows = mysql_q(
        "SELECT TIMESTAMPDIFF(SECOND, created_at, end_time) FROM t_ai_task "
        "WHERE status='success' AND end_time IS NOT NULL"
    ).splitlines()
    task_e2e_sec = [float(x) for x in lat_rows if x.strip()]

    false_zero_failed = int(mysql_q(
        "SELECT COUNT(*) FROM t_ai_report WHERE llm_status='failed' AND total_score IS NOT NULL"
    ) or "0")

    legit_zero_subs = [str(p["submission_id"]) for p in plan if p["category"] == "legit_zero"]
    legit_zero_saved = int(mysql_q(
        f"SELECT COUNT(DISTINCT r.submission_id) FROM t_ai_report r "
        f"JOIN t_ai_stage_result sr ON sr.submission_id=r.submission_id AND sr.round_no=r.round_no "
        f"AND sr.stage='source_llm' AND sr.status='success' AND sr.score=0.00 "
        f"WHERE r.submission_id IN ({','.join(legit_zero_subs)}) AND r.llm_status='success' AND r.is_current=1"
    ) or "0")

    all30_subs = [str(p["submission_id"]) for p in plan if p["category"].startswith("all30_")]
    all30_ok = int(mysql_q(
        f"SELECT COUNT(*) FROM t_ai_report WHERE submission_id IN ({','.join(all30_subs)}) "
        f"AND llm_status='success' AND is_current=1 AND ai_process_status='skipped'"
    ) or "0")

    pure_manual_tids = [str(p["task_id"]) for p in plan if p["category"] == "pure_manual"]
    pure_manual_calls = int(mysql_q(
        f"SELECT COUNT(*) FROM t_ai_call_usage WHERE task_id IN ({','.join(pure_manual_tids)})"
    ) or "0")

    _, token_api = http_json(f"{B1}/api/v1/ai-reports/token-stats", token=teacher["token"])
    mock_stats = http_json(f"{MOCK}/__control/stats")[1]
    w1_health = http_json(f"{W1}/health")[1]
    w2_health = http_json(f"{W2}/health")[1]

    pel_raw = redis_cli("XPENDING", "ai:grading:tasks:stream", "ai-grading-workers").splitlines()
    pel_count = int(pel_raw[0]) if pel_raw and pel_raw[0].isdigit() else -1
    stream_len = int(redis_cli("XLEN", "ai:grading:tasks:stream") or "0")
    redis_mem = ""
    for line in redis_cli("INFO", "memory").splitlines():
        if line.startswith("used_memory_human:"):
            redis_mem = line.split(":", 1)[1].strip()
            break
    dlq_count = int(mysql_q("SELECT COUNT(*) FROM t_ai_dead_letter") or "0")
    stage_rows = int(mysql_q("SELECT COUNT(*) FROM t_ai_stage_result") or "0")
    usage_rows = int(mysql_q("SELECT COUNT(*) FROM t_ai_call_usage") or "0")
    mysql_conns = mysql_q("SHOW STATUS LIKE 'Max_used_connections'")

    report["phase2_scoring_700_tasks"] = {
        "total_tasks": 700,
        "dispatch_batches": dispatch_batches,
        "initial_drain_wall_seconds": initial_drain_wall,
        "total_wall_seconds_with_group_retry": total_score_wall,
        "effective_throughput_tasks_per_min": round(700.0 / max(0.01, initial_drain_wall) * 60.0, 2),
        "initial_status_counts": initial_status_counts,
        "final_status_counts": final_status_counts,
        "submission_status_counts": sub_status_counts,
        "task_e2e_seconds": {
            "p50": percentile(task_e2e_sec, 50),
            "p95": percentile(task_e2e_sec, 95),
            "p99": percentile(task_e2e_sec, 99),
            "max": round(max(task_e2e_sec), 2) if task_e2e_sec else 0.0,
        },
        "adaptive_group_checkpoint_retry": {
            "tasks_tested": len(reuse_items),
            "persisted_group1_checkpoints_before_retry": g1_ckpts_before,
            "extra_llm_calls_on_retry": calls_after_group_retry - calls_before_group_retry,
            "tasks_succeeded_after_retry": reuse_final_ok,
        },
        "fault_injections": fault_log,
    }

    report["mixed_concurrent_workload"] = {
        "errors": len(mixed_errors),
        "error_samples": mixed_errors[:5],
        "ops": mixed_ops,
        "latency_ms": {
            k: {"count": len(v), "p50": percentile(v, 50), "p95": percentile(v, 95), "p99": percentile(v, 99)}
            for k, v in mixed_metrics.items() if v
        },
    }

    report["invariants_and_telemetry"] = {
        "stuck_tasks": sum(final_status_counts.get(s, 0) for s in ("pending", "queued", "running", "callback_pending")),
        "false_zero_failed_reports": false_zero_failed,
        "legit_zero_saved_count": f"{legit_zero_saved}/{len(legit_zero_subs)}",
        "all30_full_rubric_success_count": f"{all30_ok}/{len(all30_subs)}",
        "pure_manual_llm_calls": pure_manual_calls,
        "ai_process_llm_calls": mock_stats["ai_process_calls"],
        "mock_openai_stats": {
            "total_calls": mock_stats["total_calls"],
            "max_concurrent_calls": mock_stats["max_concurrent_calls"],
            "by_mode": mock_stats["by_mode"],
            "by_model": mock_stats["by_model"],
            "totals": mock_stats["totals"],
        },
        "token_stats_api": token_api.get("data") if isinstance(token_api, dict) else token_api,
        "redis": {
            "stream_len": stream_len,
            "pel_count": pel_count,
            "used_memory_human": redis_mem,
        },
        "mysql": {
            "stage_result_rows": stage_rows,
            "call_usage_rows": usage_rows,
            "dead_letter_rows": dlq_count,
            "max_used_connections": mysql_conns,
        },
        "sqlite_workers": {
            "worker_1": w1_health.get("worker_store"),
            "worker_2": w2_health.get("worker_store"),
        },
        "container_peak_resources": sampler.summary(),
    }

    print(json.dumps(report, ensure_ascii=False, indent=2))

    # Hard Acceptance Assertions (Section 8.4)
    assert report["invariants_and_telemetry"]["stuck_tasks"] == 0, "Stuck tasks found!"
    assert sum(final_status_counts.values()) == 700, f"Task total != 700: {final_status_counts}"
    assert false_zero_failed == 0, "False-zero failed report detected!"
    assert legit_zero_saved == len(legit_zero_subs), f"Legit zero mismatch: {legit_zero_saved}/{len(legit_zero_subs)}"
    assert all30_ok == len(all30_subs), f"All-30 rubric mismatch: {all30_ok}/{len(all30_subs)}"
    assert pure_manual_calls == 0, f"Pure manual tasks made LLM calls: {pure_manual_calls}"
    assert mock_stats["ai_process_calls"] == 0, "M02-R1 VIOLATION: AI process LLM calls > 0!"
    assert pel_count == 0, f"Redis PEL leak detected: {pel_count}"
    assert reuse_final_ok == len(reuse_items), f"Adaptive group retry failed: {reuse_final_ok}/{len(reuse_items)}"
    assert g1_ckpts_before >= len(reuse_items), f"Expected persisted Group 1 checkpoints >= {len(reuse_items)}, got {g1_ckpts_before}"
    assert (calls_after_group_retry - calls_before_group_retry) <= len(reuse_items) + 2, (
        f"Expected group retry to execute ONLY missing Group 2 (~{len(reuse_items)} calls), got {calls_after_group_retry - calls_before_group_retry}"
    )


if __name__ == "__main__":
    main()
