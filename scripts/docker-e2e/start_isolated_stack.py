"""Start or tear down the completely isolated M04 8-container Docker test stack on `m04_net`.

Never touches pre-existing unrelated containers/volumes on the host!
Services started:
- m04-mysql (mysql:8.0, port 13306)
- m04-redis (redis:7.2-alpine, port 16379, AOF enabled)
- m04-mock-openai (python:3.12-slim running scripts/docker-e2e/mock_openai.py, port 18099)
- m04-backend-1 (18080) & m04-backend-2 (18081) sharing volume m04_storage
- m04-worker-1 (18001, m04_w1_state) & m04-worker-2 (18002, m04_w2_state)
- m04-frontend (nginx:1.27-alpine, port 18088 -> proxies /api/ to m04-backend-1:8080)

Usage:
  python scripts/docker-e2e/start_isolated_stack.py [--reset-all] [--teardown]
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

E2E_DIR = Path(__file__).resolve().parent
ROOT = E2E_DIR.parents[1]
JAR_PATH = ROOT / "backend" / "target" / "backend-0.0.1-SNAPSHOT.jar"
DIST_PATH = ROOT / "frontend" / "dist"
NGINX_CONF = E2E_DIR / "nginx.conf"
MOCK_SCRIPT = E2E_DIR / "mock_openai.py"
NETWORK = "m04_net"
IMAGE_MODEL = "m04-model-service:test"

CONTAINERS = [
    "m04-frontend",
    "m04-worker-1",
    "m04-worker-2",
    "m04-backend-1",
    "m04-backend-2",
    "m04-mock-openai",
    "m04-redis",
    "m04-mysql",
]
VOLUMES = ["m04_mysql_data", "m04_redis_data", "m04_storage", "m04_w1_state", "m04_w2_state"]


def run(cmd: list[str], *, check: bool = True) -> subprocess.CompletedProcess[str]:
    res = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and res.returncode != 0:
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(cmd)}\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}")
    return res


def wait_http(url: str, *, accept_codes: tuple[int, ...] = (200,), timeout: int = 90, container: str = "") -> int:
    deadline = time.time() + timeout
    last_err = ""
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=3) as resp:
                if resp.status in accept_codes:
                    return resp.status
        except urllib.error.HTTPError as err:
            if err.code in accept_codes:
                return err.code
            last_err = str(err)
        except Exception as exc:
            last_err = str(exc)
            if container:
                st = run(["docker", "inspect", "-f", "{{.State.Running}}", container], check=False).stdout.strip()
                if st == "false":
                    logs = run(["docker", "logs", "--tail", "80", container], check=False).stdout
                    raise RuntimeError(f"Container {container} exited early!\n{logs}")
        time.sleep(1.0)
    logs = run(["docker", "logs", "--tail", "80", container], check=False).stdout if container else ""
    raise RuntimeError(f"Timed out waiting for {url}: {last_err}\n{logs}")


def ensure_infra() -> None:
    net_check = run(["docker", "network", "inspect", NETWORK], check=False)
    if net_check.returncode != 0:
        run(["docker", "network", "create", NETWORK])
    for vol in VOLUMES:
        run(["docker", "volume", "create", vol])

    # 1) m04-mysql
    if run(["docker", "inspect", "-f", "{{.State.Running}}", "m04-mysql"], check=False).stdout.strip() != "true":
        run(["docker", "rm", "-f", "m04-mysql"], check=False)
        run([
            "docker", "run", "-d", "--name", "m04-mysql",
            "--network", NETWORK,
            "-p", "13306:3306",
            "-v", "m04_mysql_data:/var/lib/mysql",
            "-e", "MYSQL_ROOT_PASSWORD=m04_root_pass",
            "-e", "MYSQL_DATABASE=ai_code_grading_m04",
            "-e", "TZ=Asia/Shanghai",
            "mysql:8.0",
            "--character-set-server=utf8mb4",
            "--collation-server=utf8mb4_0900_ai_ci",
            "--max_connections=300",
        ])
        deadline = time.time() + 90
        while time.time() < deadline:
            chk = run(["docker", "exec", "m04-mysql", "mysqladmin", "ping", "-uroot", "-pm04_root_pass", "--silent"], check=False)
            if chk.returncode == 0:
                break
            time.sleep(1.5)
        else:
            raise RuntimeError("m04-mysql did not become ready in time")

    # 2) m04-redis
    if run(["docker", "inspect", "-f", "{{.State.Running}}", "m04-redis"], check=False).stdout.strip() != "true":
        run(["docker", "rm", "-f", "m04-redis"], check=False)
        run([
            "docker", "run", "-d", "--name", "m04-redis",
            "--network", NETWORK,
            "-p", "16379:6379",
            "-v", "m04_redis_data:/data",
            "redis:7.2-alpine",
            "redis-server", "--requirepass", "m04_redis_pass", "--appendonly", "yes",
        ])
        deadline = time.time() + 30
        while time.time() < deadline:
            chk = run(["docker", "exec", "m04-redis", "redis-cli", "-a", "m04_redis_pass", "--no-auth-warning", "PING"], check=False)
            if "PONG" in chk.stdout:
                break
            time.sleep(0.5)
        else:
            raise RuntimeError("m04-redis did not respond PONG")

    # 3) m04-mock-openai
    run(["docker", "rm", "-f", "m04-mock-openai"], check=False)
    run([
        "docker", "run", "-d", "--name", "m04-mock-openai",
        "--network", NETWORK,
        "-p", "18099:8099",
        "-v", f"{MOCK_SCRIPT}:/app/mock_openai.py:ro",
        "-e", "MOCK_PORT=8099",
        "python:3.12-slim",
        "python", "/app/mock_openai.py",
    ])
    wait_http("http://127.0.0.1:18099/health", accept_codes=(200,), container="m04-mock-openai")


def launch_worker(
    name: str,
    host_port: int,
    volume: str,
    backend_url: str,
    *,
    extra_env: dict[str, str] | None = None,
) -> None:
    run(["docker", "rm", "-f", name], check=False)
    env_map = {
        "WORKER_ENABLED": "true",
        "AI_WORKER_CONCURRENCY": "5",
        "REDIS_URL": "redis://:m04_redis_pass@m04-redis:6379/0",
        "AI_REDIS_QUEUE": "ai:grading:tasks",
        "AI_REDIS_STREAM_GROUP": "ai-grading-workers",
        "AI_LEASE_TTL_SECONDS": "20",
        "AI_HEARTBEAT_INTERVAL_SECONDS": "4",
        "AI_STREAM_AUTOCLAIM_INTERVAL_SECONDS": "4",
        "AI_CALLBACK_COMPENSATION_INTERVAL_SECONDS": "2",
        "AI_CALLBACK_MAX_RETRIES": "8",
        "AI_SQLITE_RETENTION_DAYS": "7",
        "AI_WORKER_STATE_DIR": "/data/model-service-state",
        "BACKEND_CALLBACK_URL": backend_url,
        "AI_CALLBACK_SECRET": "m04-callback-secret",
        "AI_ENABLE_REMOTE": "true",
        "AI_PROVIDER": "deepseek",
        "DEEPSEEK_API_KEY": "mock-key",
        "DEEPSEEK_BASE_URL": "http://m04-mock-openai:8099/v1/chat/completions",
        "LOCAL_AI_BASE_URL": "http://m04-mock-openai:8099/v1/chat/completions",
        "LOCAL_AI_API_KEY": "mock-backup-key",
        "LOCAL_AI_MODEL": "deepseek-v4-flash-backup",
        "AI_MODEL": "DeepSeek/DeepSeek-R1",
        "AI_OUTPUT_TOKEN_PARAM": "max_tokens",
        "AI_MAX_COMPLETION_TOKENS": "8192",
        "AI_MAX_COMPLETION_TOKENS_LIMIT": "16384",
        "AI_MAX_TASK_REQUESTS": "8",
        "AI_MAX_TASK_DURATION_SECONDS": "600",
        "AI_ADAPTIVE_BATCH_ENABLED": "true",
        "AI_ADAPTIVE_BATCH_MAX_GROUPS": "4",
        "AI_PROMPT_SEMANTIC_BUDGET_CHARS": "96000",
        "AI_REASONING_MODE": "default",
        "AI_GATEWAY_RPM_LIMIT": "2400",
        "AI_GATEWAY_TPM_LIMIT": "20000000",
        "AI_GATEWAY_MAX_CONCURRENCY": "8",
        "AI_BATCH_TOKEN_BUDGET": "0",
        "AI_BACKUP_GATEWAY_SHARED": "false",
        "AI_GATEWAY_RATE_LIMIT_WAIT_MAX_SECONDS": "60",
        "AI_GATEWAY_CIRCUIT_BREAKER_THRESHOLD": "15",
        "AI_GATEWAY_CIRCUIT_BREAKER_COOLDOWN_SECONDS": "5",
    }
    if extra_env:
        env_map.update(extra_env)
    cmd = [
        "docker", "run", "-d", "--name", name,
        "--network", NETWORK,
        "-p", f"{host_port}:8000",
        "-v", f"{volume}:/data/model-service-state",
    ]
    for k, v in env_map.items():
        cmd.extend(["-e", f"{k}={v}"])
    cmd.append(IMAGE_MODEL)
    run(cmd)


def launch_backend(
    name: str,
    host_port: int,
    *,
    dispatcher_enabled: bool = True,
    extra_env: dict[str, str] | None = None,
) -> None:
    run(["docker", "rm", "-f", name], check=False)
    env_map = {
        "TZ": "Asia/Shanghai",
        "SERVER_PORT": "8080",
        "DB_URL": "jdbc:mysql://m04-mysql:3306/ai_code_grading_m04?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true",
        "DB_USERNAME": "root",
        "DB_PASSWORD": "m04_root_pass",
        "DB_DRIVER": "com.mysql.cj.jdbc.Driver",
        "REDIS_HOST": "m04-redis",
        "REDIS_PORT": "6379",
        "REDIS_PASSWORD": "m04_redis_pass",
        "JWT_SECRET": "m04-jwt-secret-change-me-1234567890",
        "AI_CALLBACK_SECRET": "m04-callback-secret",
        "ID_CARD_ENCRYPTION_KEY": "m04-idcard-secret-1234567890123456",
        "STORAGE_ROOT": "/data/ai-grading",
        "AI_QUEUE_ENABLED": "true",
        "AI_DISPATCHER_ENABLED": "true" if dispatcher_enabled else "false",
        "AI_DISPATCH_INTERVAL_MS": "1000",
        "AI_EVIDENCE_URL": "http://m04-worker-1:8000",
        "AI_REDIS_QUEUE": "ai:grading:tasks",
        "AI_REDIS_STREAM_GROUP": "ai-grading-workers",
        "AI_MAX_QUEUED_TASKS": "120",
        "AI_LEASE_TTL_SECONDS": "20",
        "AI_HEARTBEAT_INTERVAL_SECONDS": "4",
        "AI_MAX_RECOVERY_COUNT": "3",
        "AI_MAX_CUMULATIVE_EXECUTION_MINUTES": "180",
        "AI_DISPATCH_TIMEOUT_SECONDS": "20",
        "AI_CALLBACK_TIMEOUT_MINUTES": "5",
        "AI_QUEUED_LOSS_GRACE_SECONDS": "8",
        "AI_AUTO_RECOVER_LEGACY_UNLEASED": "false",
        "AI_STREAM_TRIM_RETENTION_HOURS": "24",
        "AI_ENABLE_REMOTE": "true",
        "AI_PROVIDER": "deepseek",
        "DEEPSEEK_API_KEY": "mock-key",
        "DEEPSEEK_BASE_URL": "http://m04-mock-openai:8099/v1/chat/completions",
        "LOCAL_AI_BASE_URL": "http://m04-mock-openai:8099/v1/chat/completions",
        "LOCAL_AI_API_KEY": "mock-backup-key",
        "LOCAL_AI_MODEL": "deepseek-v4-flash-backup",
        "AI_MODEL": "DeepSeek/DeepSeek-R1",
        "AI_OUTPUT_TOKEN_PARAM": "max_tokens",
        "AI_MAX_COMPLETION_TOKENS": "8192",
        "AI_MAX_COMPLETION_TOKENS_LIMIT": "16384",
        "AI_MAX_TASK_REQUESTS": "8",
        "AI_MAX_TASK_DURATION_SECONDS": "600",
        "AI_ADAPTIVE_BATCH_ENABLED": "true",
        "AI_REASONING_MODE": "default",
    }
    if extra_env:
        env_map.update(extra_env)
    cmd = [
        "docker", "run", "-d", "--name", name,
        "--network", NETWORK,
        "-p", f"{host_port}:8080",
        "-v", f"{JAR_PATH}:/app/backend.jar:ro",
        "-v", "m04_storage:/data/ai-grading",
    ]
    for k, v in env_map.items():
        cmd.extend(["-e", f"{k}={v}"])
    cmd.extend(["eclipse-temurin:17-jre", "java", "-Xmx640m", "-jar", "/app/backend.jar"])
    run(cmd)


def start_full_stack(*, worker_extra_env: dict[str, str] | None = None) -> dict[str, object]:
    ensure_infra()
    for cname in ("m04-frontend", "m04-worker-1", "m04-worker-2", "m04-backend-1", "m04-backend-2"):
        run(["docker", "rm", "-f", cname], check=False)
    for vol in ("m04_storage", "m04_w1_state", "m04_w2_state"):
        run(["docker", "volume", "rm", "-f", vol], check=False)
        run(["docker", "volume", "create", vol])

    run(["docker", "exec", "m04-mysql", "mysql", "--default-character-set=utf8mb4", "-uroot", "-pm04_root_pass", "-e",
         "DROP DATABASE IF EXISTS ai_code_grading_m04; CREATE DATABASE ai_code_grading_m04 CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"])
    run(["docker", "cp", str(ROOT / "deploy" / "mysql" / "001_schema.sql"), "m04-mysql:/tmp/001_schema.sql"])
    run(["docker", "exec", "m04-mysql", "sh", "-c",
         "mysql --default-character-set=utf8mb4 -uroot -pm04_root_pass ai_code_grading_m04 < /tmp/001_schema.sql"])
    run(["docker", "exec", "m04-redis", "redis-cli", "-a", "m04_redis_pass", "--no-auth-warning", "FLUSHALL"])

    launch_backend("m04-backend-1", 18080, dispatcher_enabled=True)
    launch_backend("m04-backend-2", 18081, dispatcher_enabled=True)
    wait_http("http://127.0.0.1:18080/api/v1/health", accept_codes=(200, 401, 403, 404), container="m04-backend-1")
    wait_http("http://127.0.0.1:18081/api/v1/health", accept_codes=(200, 401, 403, 404), container="m04-backend-2")

    launch_worker("m04-worker-1", 18001, "m04_w1_state", "http://m04-backend-1:8080/internal/ai-callback", extra_env=worker_extra_env)
    launch_worker("m04-worker-2", 18002, "m04_w2_state", "http://m04-backend-2:8080/internal/ai-callback", extra_env=worker_extra_env)
    wait_http("http://127.0.0.1:18001/health", accept_codes=(200,), container="m04-worker-1")
    wait_http("http://127.0.0.1:18002/health", accept_codes=(200,), container="m04-worker-2")

    run([
        "docker", "run", "-d", "--name", "m04-frontend",
        "--network", NETWORK,
        "-p", "18088:80",
        "-v", f"{DIST_PATH}:/usr/share/nginx/html:ro",
        "-v", f"{NGINX_CONF}:/etc/nginx/conf.d/default.conf:ro",
        "nginx:1.27-alpine",
    ])
    wait_http("http://127.0.0.1:18088/", accept_codes=(200,), container="m04-frontend")
    api_code = wait_http("http://127.0.0.1:18088/api/v1/rubric-templates", accept_codes=(200, 401), container="m04-frontend")

    w1 = json.loads(urllib.request.urlopen("http://127.0.0.1:18001/health", timeout=5).read().decode("utf-8"))
    w2 = json.loads(urllib.request.urlopen("http://127.0.0.1:18002/health", timeout=5).read().decode("utf-8"))
    return {
        "stack_status": "READY",
        "backend_1": "http://127.0.0.1:18080",
        "backend_2": "http://127.0.0.1:18081",
        "worker_1": w1,
        "worker_2": w2,
        "frontend_nginx": "http://127.0.0.1:18088",
        "frontend_api_proxy_code": api_code,
    }


def teardown(*, remove_image: bool = False) -> None:
    for cname in CONTAINERS + ["m04-mig-fresh", "m04-mig-m00-run1", "m04-mig-m00-run2", "m04-mig-m03-run1", "m04-mig-m03-run2"]:
        run(["docker", "rm", "-f", cname], check=False)
    for vol in VOLUMES:
        run(["docker", "volume", "rm", "-f", vol], check=False)
    run(["docker", "network", "rm", NETWORK], check=False)
    if remove_image:
        run(["docker", "rmi", "-f", IMAGE_MODEL], check=False)
    print(json.dumps({"teardown": "COMPLETE", "removed_image": remove_image}, indent=2))


def main() -> None:
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy"):
        os.environ.pop(k, None)
    os.environ["NO_PROXY"] = "127.0.0.1,localhost"

    parser = argparse.ArgumentParser()
    parser.add_argument("--infra-only", action="store_true")
    parser.add_argument("--teardown", action="store_true")
    parser.add_argument("--remove-image", action="store_true")
    args = parser.parse_args()

    if args.teardown:
        teardown(remove_image=args.remove_image)
        return
    if args.infra_only:
        ensure_infra()
        print(json.dumps({"infra_status": "READY"}))
        return
    out = start_full_stack()
    print(json.dumps(out, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
