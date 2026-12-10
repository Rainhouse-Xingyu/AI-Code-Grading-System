# Isolated Docker Full-Stack, Migration & 700-Student Capacity E2E Suite

This directory packages the reusable M03-R1 / M04 isolated Docker verification assets. All scripts operate strictly on dedicated `m04-*` containers, `m04_net` network, `m04_*` volumes, and high ports (`13306`, `16379`, `18080`, `18081`, `18001`, `18002`, `18088`, `18099`, `18181–18183`), never touching production databases, real student data, paid LLM APIs, or unrelated containers on the host.

## Prerequisites

1. Docker Desktop (Linux Engine) running.
2. Built backend JAR (`mvn -f backend/pom.xml package -DskipTests`).
3. Built frontend static bundle (`npm --prefix frontend run build`).
4. Model-service Docker image built (`docker build -t m04-model-service:test model-service`).
5. Python virtualenv (`model-service/.venv`) with `requirements.txt` installed.

## Scripts

| Script | Purpose |
|---|---|
| `start_isolated_stack.py` | Start (`--infra-only` or full 8 containers) or clean up (`--teardown [--remove-image]`) the isolated `m04-*` stack. |
| `verify_mysql8_migrations.py` | Real MySQL 8.0 `V1.16`–`V1.19` verification (`Fresh M04`, `M00→M04`, `M03→M04`), double-restart idempotency & exact 5-table column/index parity. |
| `run_m04_benchmark.py` | Controlled before/after M04-01 semantic coverage (20-file 58k & 50-file 140k Java fixtures) and M04-03 Mock OpenAI token breakdown (single vs 2/3-group adaptive batch, reasoning vs non-reasoning). |
| `run_capacity_700_tasks.py` | Real 8-container 700-student concurrent upload stress, 700-task async scoring stress, mixed concurrent teacher/student read/review/publish/export workload, live container fault injection, and real-Redis global rate-limiter verification. |
| `seed_gui_walkthrough.py` | Seeds deterministic Admin/Teacher/Student accounts and 80/20 + multi-model comparison + failed-retry fixtures for real browser GUI verification at `http://127.0.0.1:18088`. |
| `mock_openai.py` | Controllable Mock OpenAI-compatible HTTP server with dynamic rubric dimension parsing, reasoning/cache token simulation, and tag-based fault injection. |
| `m00_schema.sql` | Baseline M00 MySQL schema snapshot used by `verify_mysql8_migrations.py`. |
| `nginx.conf` | Nginx reverse-proxy configuration serving `frontend/dist` and forwarding `/api/` to `m04-backend-1:8080`. |

## Typical Execution Order

```powershell
# 1. Start MySQL 8 + Redis 7 + Mock OpenAI and verify V1.16-V1.19 migrations
model-service\.venv\Scripts\python.exe scripts\docker-e2e\start_isolated_stack.py --infra-only
model-service\.venv\Scripts\python.exe scripts\docker-e2e\verify_mysql8_migrations.py

# 2. Run controlled M04-01 & M04-03 coverage/token benchmark
model-service\.venv\Scripts\python.exe scripts\docker-e2e\run_m04_benchmark.py

# 3. Boot full 8-container stack & execute 700-student capacity + fault-injection suite
model-service\.venv\Scripts\python.exe scripts\docker-e2e\start_isolated_stack.py
model-service\.venv\Scripts\python.exe scripts\docker-e2e\run_capacity_700_tasks.py

# 4. Seed GUI walkthrough dataset for browser verification at http://127.0.0.1:18088
model-service\.venv\Scripts\python.exe scripts\docker-e2e\seed_gui_walkthrough.py

# 5. Tear down ONLY m04-* test resources
model-service\.venv\Scripts\python.exe scripts\docker-e2e\start_isolated_stack.py --teardown --remove-image
```
