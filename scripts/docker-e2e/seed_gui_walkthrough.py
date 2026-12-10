"""Seed a clean, deterministic dataset into the isolated M04 Docker stack for Section 10 real Browser GUI walkthrough.

Creates:
- Accounts:
  * Admin:   gui_admin   / Admin123456!
  * Teacher: gui_teacher / Teacher123456! (class CS-GUI)
  * Student: gui_student / Student123456! (class CS-GUI)
- Templates & Assignments:
  1. `GUI-80自动20人工实战作业` (40+40 auto = 80 pts + AI过程性应用 20 pts manual):
     - Student `gui_student` submitted Java project + valid `ai_interaction.json`
     - Round 1 scored as `DeepSeek/DeepSeek-V3-Baseline` (autoScore=72/80, pending_manual)
     - Round 2 force-rescored as `DeepSeek/DeepSeek-R1` (autoScore=76/80, pending_manual)
       -> Enables real GUI inspection of: auto score & max display, manual score input, AI interaction viewer,
          history reports list, multi-model comparison, teacher review, batch publish, student grade view, PDF/Excel export!
  2. `GUI-异常失败重试演示作业` (3 auto dims):
     - Student `gui_student` submission initially failed (`incomplete_dims`), then Mock switches to `normal`
       -> Enables real GUI inspection of failure reason display + clicking failed-stage retry button!
"""

from __future__ import annotations

import io
import json
import os
import subprocess
import time
import urllib.request
import uuid
import zipfile

B1 = "http://127.0.0.1:18080"
MOCK = "http://127.0.0.1:18099"


def mysql_q(sql: str) -> str:
    res = subprocess.run([
        "docker", "exec", "m04-mysql", "mysql",
        "--default-character-set=utf8mb4", "-N", "-B",
        "-uroot", "-pm04_root_pass", "ai_code_grading_m04", "-e", sql,
    ], capture_output=True, text=True, encoding="utf-8", errors="replace", check=True)
    return res.stdout.strip()


def http_json(url: str, *, method: str = "GET", body=None, token: str | None = None, csrf: str | None = None):
    headers = {"Accept": "application/json"}
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if csrf:
        headers["X-CSRF-Token"] = csrf
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))


def upload_zip(token: str, csrf: str, assignment_id: int, filename: str, zip_bytes: bytes):
    boundary = f"----GUIBoundary{uuid.uuid4().hex}"
    payload = b"".join([
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"assignmentId\"\r\n\r\n{assignment_id}\r\n".encode("utf-8"),
        f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\nContent-Type: application/zip\r\n\r\n".encode("utf-8"),
        zip_bytes,
        f"\r\n--{boundary}--\r\n".encode("utf-8"),
    ])
    req = urllib.request.Request(f"{B1}/api/v1/submissions", data=payload, method="POST", headers={
        "Authorization": f"Bearer {token}",
        "X-CSRF-Token": csrf,
        "Content-Type": f"multipart/form-data; boundary={boundary}",
    })
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.status, json.loads(resp.read().decode("utf-8"))


def make_zip(tag: str) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("src/Main.java", (
            f"package demo;\n// M04TAG_{tag}\nimport java.util.*;\n"
            "public class Main {\n"
            "    public static int compute(int[] arr) {\n"
            "        if (arr == null) throw new IllegalArgumentException(\"null\");\n"
            "        int s = 0; for (int x : arr) s += x; return s;\n"
            "    }\n"
            "    public static void main(String[] a) { System.out.println(compute(new int[]{1,2,3})); }\n"
            "}\n"
        ))
        zf.writestr("ai_interaction.json", json.dumps({
            "tool": "DeepSeek Chat",
            "session_title": "Java 数组边界校验讨论",
            "turns": [
                {"role": "user", "content": "如何避免空数组导致的 NullPointerException？"},
                {"role": "assistant", "content": "在方法入口先校验 arr == null 并抛出 IllegalArgumentException。"},
                {"role": "user", "content": "请帮我检查循环求和的时间复杂度。"},
                {"role": "assistant", "content": "单层遍历时间复杂度为 O(n)，空间复杂度为 O(1)。"},
            ],
        }, ensure_ascii=False, indent=2))
    return buf.getvalue()


def reg_login(username: str, password: str, real_name: str, role: str) -> dict:
    try:
        http_json(f"{B1}/api/v1/auth/register", method="POST", body={
            "username": username, "password": password, "realName": real_name,
            "email": f"{username}@gui.edu.cn", "className": "CS-GUI",
        })
    except Exception:
        pass
    tc = "CS-GUI" if role in ("teacher", "admin") else ""
    mysql_q(f"UPDATE t_user SET role='{role}', class_name='CS-GUI', teaching_class='{tc}' WHERE username='{username}'")
    if role == "student":
        mysql_q(
            f"INSERT IGNORE INTO t_semester_student (semester_id, student_id) "
            f"SELECT s.id, u.id FROM t_semester s JOIN t_user u ON u.username='{username}' WHERE s.status='active'"
        )
    _, login = http_json(f"{B1}/api/v1/auth/login", method="POST", body={"username": username, "password": password})
    return login["data"]


def create_template(admin: dict, name: str, items: list[dict]) -> tuple[int, list[int]]:
    _, res = http_json(f"{B1}/api/v1/rubric-templates", method="POST", token=admin["token"], csrf=admin["csrfToken"], body={
        "templateName": name, "description": name, "enabled": True, "items": items,
    })
    tid = int(res["data"]["id"])
    _, it = http_json(f"{B1}/api/v1/rubric-templates/{tid}/items", token=admin["token"])
    return tid, [int(x["id"]) for x in it["data"]]


def create_assignment(actor: dict, title: str, tpl_id: int, item_ids: list[int]) -> int:
    _, res = http_json(f"{B1}/api/v1/assignments", method="POST", token=actor["token"], csrf=actor["csrfToken"], body={
        "title": title, "courseName": "Java程序设计", "description": title, "language": "java",
        "className": "CS-GUI", "classNames": ["CS-GUI"],
        "startTime": "2026-01-01T00:00:00", "endTime": "2027-12-31T23:59:59",
        "latePolicy": "allow_mark", "latePenaltyPercent": 0, "published": True,
        "rubricTemplateId": tpl_id, "selectedRubricItemIds": item_ids,
    })
    return int(res["data"]["id"])


def wait_task_done(task_id: int, timeout: int = 60) -> str:
    deadline = time.time() + timeout
    while time.time() < deadline:
        st = mysql_q(f"SELECT status FROM t_ai_task WHERE id={task_id}")
        if st in ("success", "failed", "cancelled"):
            return st
        time.sleep(0.6)
    raise RuntimeError(f"Task {task_id} did not finish in time")


def main() -> None:
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(k, None)
    os.environ["NO_PROXY"] = "127.0.0.1,localhost"

    http_json(f"{MOCK}/__control/reset", method="POST", body={})
    http_json(f"{MOCK}/__control/config", method="POST", body={
        "default_delay": 0.02,
        "simulate_cache_hit": True,
        "rules": {
            "GUI_FAIL_ONCE": {"mode": "incomplete_dims", "remaining": 10, "delay": 0.02},
        },
    })

    admin = reg_login("gui_admin", "Admin123456!", "GUI管理员", "admin")
    teacher = reg_login("gui_teacher", "Teacher123456!", "GUI教师", "teacher")
    student = reg_login("gui_student", "Student123456!", "GUI学生", "student")

    # Templates
    tpl_8020, items_8020 = create_template(admin, "GUI-80自动20人工模板", [
        {"dimensionOrder": 1, "dimensionName": "核心算法实现", "pointOrder": 1, "pointName": "数组求和与逻辑", "pointScore": 40, "criteria": "数组求和核心逻辑正确", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 2, "dimensionName": "异常处理与规范", "pointOrder": 1, "pointName": "边界校验与规范", "pointScore": 40, "criteria": "空指针边界校验与命名规范", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 3, "dimensionName": "AI过程性应用", "pointOrder": 1, "pointName": "AI交互反思评价", "pointScore": 20, "criteria": "由教师查阅AI交互记录人工评分（满分20分）", "scoringMethod": "manual"},
    ])
    tpl_fail, items_fail = create_template(admin, "GUI-失败重试演示模板", [
        {"dimensionOrder": 1, "dimensionName": "核心逻辑", "pointOrder": 1, "pointName": "主流程实现", "pointScore": 35, "criteria": "核心实现", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 2, "dimensionName": "异常处理", "pointOrder": 1, "pointName": "边界校验", "pointScore": 35, "criteria": "异常处理", "scoringMethod": "ai_semantic"},
        {"dimensionOrder": 3, "dimensionName": "代码规范", "pointOrder": 1, "pointName": "规范清晰", "pointScore": 30, "criteria": "规范清晰", "scoringMethod": "ai_semantic"},
    ])
    # Also ensure an all-30 template is available for GUI teacher "Create Assignment -> Select All Points"!
    all30_items = [
        {"dimensionOrder": i, "dimensionName": f"Java能力维{i:02d}", "pointOrder": 1, "pointName": f"能力核验{i:02d}", "pointScore": 3, "criteria": f"检查第{i}项Java实现", "scoringMethod": "ai_semantic"}
        for i in range(1, 29)
    ] + [
        {"dimensionOrder": 29, "dimensionName": "AI过程性应用", "pointOrder": 1, "pointName": "AI交互过程", "pointScore": 10, "criteria": "教师人工打分", "scoringMethod": "manual"},
        {"dimensionOrder": 30, "dimensionName": "答辩评价", "pointOrder": 1, "pointName": "现场答辩", "pointScore": 6, "criteria": "教师人工打分", "scoringMethod": "manual"},
    ]
    tpl_all30, _ = create_template(admin, "GUI-30项全选模板", all30_items)

    # 1) 80/20 Assignment with 2 historical reports from different models!
    a1_id = create_assignment(admin, "GUI-80自动20人工实战作业", tpl_8020, items_8020)
    _, sub1 = upload_zip(student["token"], student["csrfToken"], a1_id, "gui_student_main.zip", make_zip("GUI_OK_R1"))
    sub1_id = int(sub1["data"]["submission"]["id"])

    _, b1 = http_json(f"{B1}/api/v1/ai-tasks/batch-score", method="POST", token=teacher["token"], csrf=teacher["csrfToken"], body={
        "assignmentId": a1_id, "submissionIds": [sub1_id],
    })
    t1_id = int(b1["data"][0]["id"])
    assert wait_task_done(t1_id) == "success"

    # Relabel Round 1 as baseline model & force-rescore Round 2 at 0.95 ratio for visible multi-model comparison!
    mysql_q(f"UPDATE t_ai_report SET model_name='DeepSeek/DeepSeek-V3-Baseline' WHERE submission_id={sub1_id}")
    http_json(f"{MOCK}/__control/config", method="POST", body={
        "rules": {
            "GUI_OK_R1": {"mode": "normal", "remaining": -1, "score_ratio": 0.95, "delay": 0.02, "simulate_cache_hit": True},
            "GUI_FAIL_ONCE": {"mode": "incomplete_dims", "remaining": 10, "delay": 0.02},
        },
    })
    _, b1_r2 = http_json(f"{B1}/api/v1/ai-tasks/batch-score", method="POST", token=teacher["token"], csrf=teacher["csrfToken"], body={
        "assignmentId": a1_id, "submissionIds": [sub1_id], "retryMode": "full",
    })
    t2_id = int(b1_r2["data"][0]["id"])
    assert wait_task_done(t2_id) == "success"

    # 2) Failed task assignment ready for live GUI failed-stage retry button!
    a2_id = create_assignment(admin, "GUI-异常失败重试演示作业", tpl_fail, items_fail)
    _, sub2 = upload_zip(student["token"], student["csrfToken"], a2_id, "gui_student_fail.zip", make_zip("GUI_FAIL_ONCE"))
    sub2_id = int(sub2["data"]["submission"]["id"])
    _, b2 = http_json(f"{B1}/api/v1/ai-tasks/batch-score", method="POST", token=teacher["token"], csrf=teacher["csrfToken"], body={
        "assignmentId": a2_id, "submissionIds": [sub2_id],
    })
    t_fail_id = int(b2["data"][0]["id"])
    assert wait_task_done(t_fail_id) == "failed"

    # Switch Mock rule for GUI_FAIL_ONCE to normal so clicking Retry in browser succeeds live!
    http_json(f"{MOCK}/__control/config", method="POST", body={
        "rules": {
            "GUI_FAIL_ONCE": {"mode": "normal", "remaining": -1, "score_ratio": 0.92, "delay": 0.02},
        },
    })

    print(json.dumps({
        "gui_seed": "READY",
        "url": "http://127.0.0.1:18088",
        "accounts": {
            "admin": "gui_admin / Admin123456!",
            "teacher": "gui_teacher / Teacher123456!",
            "student": "gui_student / Student123456!",
        },
        "template_all30_id": tpl_all30,
        "a1_80_20_id": a1_id,
        "sub1_id": sub1_id,
        "sub1_report_versions": int(mysql_q(f"SELECT COUNT(*) FROM t_ai_report WHERE submission_id={sub1_id}") or "0"),
        "a2_fail_retry_id": a2_id,
        "sub2_id": sub2_id,
        "failed_task_id": t_fail_id,
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
