"""M03 + M03-R1 durable worker persistence: stage checkpoints, per-call Token usage outbox,
in-flight LLM markers, multi-instance-safe callback outbox, local dead-letters & retention maintenance.

Uses stdlib SQLite in WAL + synchronous=FULL mode so state survives OS-level SIGKILL / container recreation
on a persistent volume with zero extra runtime dependencies.
Scope boundary: guarantees single-host persistent-volume durability; never stores API keys or DB passwords.
"""

from __future__ import annotations

import json
import os
import random
import re
import sqlite3
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Callable, TypeVar

T = TypeVar("T")

_SENSITIVE_KEY_RE = re.compile(r"(?i)(api[_-]?key|password|secret|authorization|private[_-]?key|token_secret)")
_SECRET_VALUE_PATTERNS = (
    (re.compile(r"(?i)(bearer\s+)[A-Za-z0-9._\-]+"), r"\1***"),
    (re.compile(r"\bsk-[A-Za-z0-9_\-]{8,}\b"), "sk-***"),
)


def sanitize_for_persistence(value: Any) -> Any:
    """Recursively strip accidental secret keys/tokens before persisting payloads to local SQLite."""
    if isinstance(value, dict):
        cleaned: dict[str, Any] = {}
        for k, v in value.items():
            if _SENSITIVE_KEY_RE.search(str(k)):
                continue
            cleaned[k] = sanitize_for_persistence(v)
        return cleaned
    if isinstance(value, list):
        return [sanitize_for_persistence(item) for item in value]
    if isinstance(value, str):
        text = value
        for pat, repl in _SECRET_VALUE_PATTERNS:
            text = pat.sub(repl, text)
        return text
    return value


def resolve_state_db_path(configured_dir: str | None = None) -> Path:
    candidates: list[Path] = []
    if configured_dir and configured_dir.strip():
        candidates.append(Path(configured_dir.strip()))
    candidates.append(Path(tempfile.gettempdir()) / "ai-code-grading-worker-state")
    for directory in candidates:
        try:
            directory.mkdir(parents=True, exist_ok=True)
            probe = directory / ".write_probe"
            probe.write_text("ok", encoding="utf-8")
            probe.unlink(missing_ok=True)
            return directory / "worker_state.db"
        except OSError:
            continue
    return Path(tempfile.gettempdir()) / "ai_worker_state_fallback.db"


class DurableWorkerStore:
    """Crash-safe SQLite WAL store for stage checkpoints, per-call usage outbox, callback outbox, and dead-letters."""

    def __init__(self, db_path: str | Path | None = None) -> None:
        self.db_path = Path(db_path) if db_path is not None else resolve_state_db_path(os.getenv("AI_WORKER_STATE_DIR"))
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._init_schema()
        self._restrict_permissions()

    def _restrict_permissions(self) -> None:
        if os.name != "nt":
            try:
                if self.db_path.exists():
                    os.chmod(self.db_path, 0o600)
            except OSError:
                pass

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=30.0, isolation_level=None)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=FULL;")
        conn.execute("PRAGMA busy_timeout=30000;")
        return conn

    def _with_sqlite_retry(self, fn: Callable[[sqlite3.Connection], T], *, max_retries: int = 5) -> T:
        """Execute a SQLite operation with bounded jittered retries on multi-process database-is-locked errors."""
        last_exc: Exception | None = None
        for attempt in range(max_retries):
            with self._lock:
                conn = self._connect()
                try:
                    return fn(conn)
                except sqlite3.OperationalError as exc:
                    msg = str(exc).lower()
                    if ("locked" in msg or "busy" in msg) and attempt + 1 < max_retries:
                        last_exc = exc
                    else:
                        raise
                finally:
                    conn.close()
            time.sleep(0.02 * (attempt + 1) + random.uniform(0.005, 0.02))
        assert last_exc is not None
        raise last_exc

    def _ensure_column(self, conn: sqlite3.Connection, table: str, column: str, definition: str) -> None:
        cols = {row["name"] for row in conn.execute(f"PRAGMA table_info({table})").fetchall()}
        if column not in cols:
            conn.execute(f"ALTER TABLE {table} ADD COLUMN {column} {definition}")

    def _init_schema(self) -> None:
        def _setup(conn: sqlite3.Connection) -> None:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS stage_checkpoints (
                    task_id INTEGER NOT NULL,
                    round_no INTEGER NOT NULL DEFAULT 1,
                    stage TEXT NOT NULL,
                    status TEXT NOT NULL,
                    execution_id TEXT NOT NULL DEFAULT '',
                    rubric_hash TEXT NOT NULL DEFAULT '',
                    source_hash TEXT NOT NULL DEFAULT '',
                    scope_id TEXT NOT NULL DEFAULT '',
                    result_json TEXT NOT NULL,
                    call_usages_json TEXT NOT NULL DEFAULT '[]',
                    updated_at REAL NOT NULL,
                    PRIMARY KEY (task_id, round_no, stage)
                );

                CREATE TABLE IF NOT EXISTS inflight_llm_markers (
                    task_id INTEGER NOT NULL,
                    execution_id TEXT NOT NULL,
                    lease_version INTEGER NOT NULL DEFAULT 0,
                    stage TEXT NOT NULL,
                    started_at REAL NOT NULL,
                    PRIMARY KEY (task_id, execution_id, stage)
                );

                CREATE TABLE IF NOT EXISTS call_usage_outbox (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_id INTEGER NOT NULL,
                    submission_id INTEGER,
                    execution_id TEXT NOT NULL,
                    attempt_index INTEGER NOT NULL,
                    stage TEXT NOT NULL DEFAULT 'source',
                    usage_json TEXT NOT NULL,
                    status TEXT NOT NULL DEFAULT 'pending',
                    attempts INTEGER NOT NULL DEFAULT 0,
                    next_retry_at REAL NOT NULL,
                    claimed_by TEXT,
                    claimed_until REAL,
                    last_error TEXT,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL,
                    UNIQUE (task_id, execution_id, attempt_index, stage)
                );

                CREATE TABLE IF NOT EXISTS callback_outbox (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_id INTEGER NOT NULL,
                    submission_id INTEGER,
                    execution_id TEXT NOT NULL,
                    lease_version INTEGER,
                    payload_json TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    max_attempts INTEGER NOT NULL DEFAULT 5,
                    next_retry_at REAL NOT NULL,
                    first_failed_at REAL,
                    last_error TEXT,
                    status TEXT NOT NULL DEFAULT 'pending',
                    claimed_by TEXT,
                    claimed_until REAL,
                    created_at REAL NOT NULL,
                    updated_at REAL NOT NULL,
                    UNIQUE (task_id, execution_id)
                );

                CREATE TABLE IF NOT EXISTS local_dead_letters (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    task_id INTEGER NOT NULL,
                    submission_id INTEGER,
                    execution_id TEXT NOT NULL,
                    failure_stage TEXT NOT NULL,
                    error_type TEXT NOT NULL,
                    error_message TEXT NOT NULL,
                    attempts INTEGER NOT NULL DEFAULT 0,
                    first_failed_at REAL NOT NULL,
                    last_failed_at REAL NOT NULL,
                    safe_to_retry INTEGER NOT NULL DEFAULT 1,
                    reported_to_backend INTEGER NOT NULL DEFAULT 0,
                    UNIQUE (task_id, execution_id, failure_stage)
                );
                """
            )
            # Additive schema upgrade for pre-M03-R1 worker_state.db files
            self._ensure_column(conn, "callback_outbox", "claimed_by", "TEXT")
            self._ensure_column(conn, "callback_outbox", "claimed_until", "REAL")

        self._with_sqlite_retry(_setup)

    def is_writable(self) -> bool:
        try:
            def _probe(conn: sqlite3.Connection) -> bool:
                conn.execute("BEGIN IMMEDIATE")
                conn.execute("ROLLBACK")
                return True
            return self._with_sqlite_retry(_probe, max_retries=2)
        except Exception:
            return False

    # ---------- Stage Checkpoints ----------

    def save_stage_checkpoint(
        self,
        *,
        task_id: int,
        round_no: int,
        stage: str,
        status: str,
        execution_id: str,
        rubric_hash: str,
        source_hash: str,
        scope_id: str,
        result: dict[str, Any],
        call_usages: list[dict[str, Any]] | None = None,
    ) -> None:
        now = time.time()
        safe_result = sanitize_for_persistence(result)
        safe_usages = sanitize_for_persistence(call_usages or [])

        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    """
                    INSERT INTO stage_checkpoints
                      (task_id, round_no, stage, status, execution_id, rubric_hash, source_hash, scope_id, result_json, call_usages_json, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(task_id, round_no, stage) DO UPDATE SET
                      status=excluded.status,
                      execution_id=excluded.execution_id,
                      rubric_hash=excluded.rubric_hash,
                      source_hash=excluded.source_hash,
                      scope_id=excluded.scope_id,
                      result_json=excluded.result_json,
                      call_usages_json=excluded.call_usages_json,
                      updated_at=excluded.updated_at
                    """,
                    (
                        int(task_id),
                        int(round_no or 1),
                        str(stage),
                        str(status),
                        str(execution_id or ""),
                        str(rubric_hash or ""),
                        str(source_hash or ""),
                        str(scope_id or ""),
                        json.dumps(safe_result, ensure_ascii=False),
                        json.dumps(safe_usages, ensure_ascii=False),
                        now,
                    ),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def load_stage_checkpoints(
        self,
        *,
        task_id: int,
        round_no: int,
        rubric_hash: str = "",
        source_hash: str = "",
        scope_id: str = "",
    ) -> dict[str, dict[str, Any]]:
        def _op(conn: sqlite3.Connection) -> list[sqlite3.Row]:
            return conn.execute(
                "SELECT * FROM stage_checkpoints WHERE task_id = ? AND round_no = ?",
                (int(task_id), int(round_no or 1)),
            ).fetchall()

        rows = self._with_sqlite_retry(_op)
        out: dict[str, dict[str, Any]] = {}
        for row in rows:
            if rubric_hash and row["rubric_hash"] and row["rubric_hash"] != rubric_hash:
                continue
            if source_hash and row["source_hash"] and row["source_hash"] != source_hash:
                continue
            if scope_id and row["scope_id"] and row["scope_id"] != scope_id:
                continue
            try:
                parsed_result = json.loads(row["result_json"])
                parsed_usages = json.loads(row["call_usages_json"] or "[]")
            except Exception:
                continue
            out[row["stage"]] = {
                "status": row["status"],
                "execution_id": row["execution_id"],
                "result": parsed_result,
                "call_usages": parsed_usages,
            }
        return out

    # ---------- M03-R1-04: Per-Call Token Usage Outbox ----------

    def record_call_usage(
        self,
        *,
        task_id: int,
        submission_id: int | None,
        execution_id: str,
        attempt_index: int,
        stage: str,
        usage_entry: dict[str, Any],
    ) -> int:
        now = time.time()
        safe_entry = sanitize_for_persistence(usage_entry)

        def _op(conn: sqlite3.Connection) -> int:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    """
                    INSERT INTO call_usage_outbox
                      (task_id, submission_id, execution_id, attempt_index, stage, usage_json,
                       status, attempts, next_retry_at, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'pending', 0, ?, ?, ?)
                    ON CONFLICT(task_id, execution_id, attempt_index, stage) DO NOTHING
                    """,
                    (
                        int(task_id),
                        int(submission_id) if submission_id is not None else None,
                        str(execution_id),
                        int(attempt_index),
                        str(stage or "source"),
                        json.dumps(safe_entry, ensure_ascii=False),
                        now,
                        now,
                        now,
                    ),
                )
                row = conn.execute(
                    "SELECT id FROM call_usage_outbox WHERE task_id=? AND execution_id=? AND attempt_index=? AND stage=?",
                    (int(task_id), str(execution_id), int(attempt_index), str(stage or "source")),
                ).fetchone()
                conn.execute("COMMIT")
                return int(row["id"]) if row else 0
            except Exception:
                conn.execute("ROLLBACK")
                raise

        return self._with_sqlite_retry(_op)

    def claim_due_call_usages(
        self,
        owner_id: str = "default",
        *,
        now: float | None = None,
        claim_ttl_seconds: float = 60.0,
        limit: int = 50,
    ) -> list[dict[str, Any]]:
        ts = time.time() if now is None else now
        claim_until = ts + max(5.0, claim_ttl_seconds)

        def _op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            conn.execute("BEGIN IMMEDIATE")
            try:
                rows = conn.execute(
                    """
                    SELECT * FROM call_usage_outbox
                    WHERE status = 'pending' AND next_retry_at <= ?
                      AND (claimed_until IS NULL OR claimed_until <= ?)
                    ORDER BY id ASC
                    LIMIT ?
                    """,
                    (ts, ts, int(limit)),
                ).fetchall()
                ids = [int(r["id"]) for r in rows]
                for rid in ids:
                    conn.execute(
                        "UPDATE call_usage_outbox SET claimed_by = ?, claimed_until = ?, updated_at = ? WHERE id = ?",
                        (str(owner_id), claim_until, ts, rid),
                    )
                conn.execute("COMMIT")
                items = []
                for r in rows:
                    item = dict(r)
                    item["usage"] = json.loads(item["usage_json"])
                    items.append(item)
                return items
            except Exception:
                conn.execute("ROLLBACK")
                raise

        return self._with_sqlite_retry(_op)

    def mark_call_usage_delivered(self, row_id: int) -> None:
        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    "UPDATE call_usage_outbox SET status = 'delivered', claimed_until = NULL, updated_at = ? WHERE id = ?",
                    (time.time(), int(row_id)),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def record_call_usage_retry_failure(self, row_id: int, error_message: str) -> None:
        now = time.time()

        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                row = conn.execute("SELECT attempts FROM call_usage_outbox WHERE id = ?", (int(row_id),)).fetchone()
                attempts = (int(row["attempts"]) if row else 0) + 1
                delay = min(60.0, 2.0 * (2 ** min(attempts - 1, 5)))
                conn.execute(
                    """
                    UPDATE call_usage_outbox
                    SET attempts = ?, next_retry_at = ?, claimed_until = NULL, last_error = ?, updated_at = ?
                    WHERE id = ?
                    """,
                    (attempts, now + delay, str(error_message)[:500], now, int(row_id)),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def list_call_usages(self, task_id: int | None = None) -> list[dict[str, Any]]:
        def _op(conn: sqlite3.Connection) -> list[sqlite3.Row]:
            if task_id is not None:
                return conn.execute(
                    "SELECT * FROM call_usage_outbox WHERE task_id = ? ORDER BY attempt_index ASC, id ASC",
                    (int(task_id),),
                ).fetchall()
            return conn.execute("SELECT * FROM call_usage_outbox ORDER BY id ASC").fetchall()

        rows = self._with_sqlite_retry(_op)
        result = []
        for r in rows:
            item = dict(r)
            item["usage"] = json.loads(item["usage_json"])
            result.append(item)
        return result

    # ---------- In-flight LLM Markers (R05 uncertainty diagnostics) ----------

    def mark_llm_inflight(self, task_id: int, execution_id: str, lease_version: int, stage: str = "source") -> None:
        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    """
                    INSERT OR REPLACE INTO inflight_llm_markers (task_id, execution_id, lease_version, stage, started_at)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    (int(task_id), str(execution_id), int(lease_version or 0), str(stage), time.time()),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def clear_llm_inflight(self, task_id: int, execution_id: str, stage: str = "source") -> None:
        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    "DELETE FROM inflight_llm_markers WHERE task_id = ? AND execution_id = ? AND stage = ?",
                    (int(task_id), str(execution_id), str(stage)),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def list_orphaned_inflight(self, task_id: int | None = None) -> list[dict[str, Any]]:
        def _op(conn: sqlite3.Connection) -> list[sqlite3.Row]:
            if task_id is not None:
                return conn.execute("SELECT * FROM inflight_llm_markers WHERE task_id = ?", (int(task_id),)).fetchall()
            return conn.execute("SELECT * FROM inflight_llm_markers").fetchall()

        return [dict(r) for r in self._with_sqlite_retry(_op)]

    # ---------- Callback Compensation Outbox (Multi-Instance Safe Claiming) ----------

    def enqueue_callback(
        self,
        *,
        task_id: int,
        submission_id: int | None,
        execution_id: str,
        lease_version: int | None,
        payload: dict[str, Any],
        max_attempts: int = 5,
    ) -> int:
        now = time.time()
        safe_payload = sanitize_for_persistence(payload)

        def _op(conn: sqlite3.Connection) -> int:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    """
                    INSERT INTO callback_outbox
                      (task_id, submission_id, execution_id, lease_version, payload_json, attempts, max_attempts,
                       next_retry_at, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, 0, ?, ?, 'pending', ?, ?)
                    ON CONFLICT(task_id, execution_id) DO UPDATE SET
                      payload_json=excluded.payload_json,
                      lease_version=excluded.lease_version,
                      max_attempts=excluded.max_attempts,
                      updated_at=excluded.updated_at
                    """,
                    (
                        int(task_id),
                        int(submission_id) if submission_id is not None else None,
                        str(execution_id),
                        int(lease_version) if lease_version is not None else None,
                        json.dumps(safe_payload, ensure_ascii=False),
                        max(1, int(max_attempts)),
                        now,
                        now,
                        now,
                    ),
                )
                row = conn.execute(
                    "SELECT id FROM callback_outbox WHERE task_id = ? AND execution_id = ?",
                    (int(task_id), str(execution_id)),
                ).fetchone()
                conn.execute("COMMIT")
                return int(row["id"])
            except Exception:
                conn.execute("ROLLBACK")
                raise

        return self._with_sqlite_retry(_op)

    def due_callbacks(self, now: float | None = None, limit: int = 20) -> list[dict[str, Any]]:
        ts = time.time() if now is None else now

        def _op(conn: sqlite3.Connection) -> list[sqlite3.Row]:
            return conn.execute(
                """
                SELECT * FROM callback_outbox
                WHERE status = 'pending' AND next_retry_at <= ?
                  AND (claimed_until IS NULL OR claimed_until <= ?)
                ORDER BY next_retry_at ASC, id ASC
                LIMIT ?
                """,
                (ts, ts, int(limit)),
            ).fetchall()

        items = []
        for row in self._with_sqlite_retry(_op):
            item = dict(row)
            item["payload"] = json.loads(item["payload_json"])
            items.append(item)
        return items

    def claim_due_callbacks(
        self,
        owner_id: str,
        *,
        now: float | None = None,
        claim_ttl_seconds: float = 60.0,
        limit: int = 20,
    ) -> list[dict[str, Any]]:
        """Atomically claim pending outbox rows so two model-service instances never dispatch the same row simultaneously."""
        ts = time.time() if now is None else now
        claim_until = ts + max(5.0, claim_ttl_seconds)

        def _op(conn: sqlite3.Connection) -> list[dict[str, Any]]:
            conn.execute("BEGIN IMMEDIATE")
            try:
                rows = conn.execute(
                    """
                    SELECT * FROM callback_outbox
                    WHERE status = 'pending' AND next_retry_at <= ?
                      AND (claimed_until IS NULL OR claimed_until <= ?)
                    ORDER BY next_retry_at ASC, id ASC
                    LIMIT ?
                    """,
                    (ts, ts, int(limit)),
                ).fetchall()
                for row in rows:
                    conn.execute(
                        "UPDATE callback_outbox SET claimed_by = ?, claimed_until = ?, updated_at = ? WHERE id = ?",
                        (str(owner_id), claim_until, ts, int(row["id"])),
                    )
                conn.execute("COMMIT")
                items = []
                for row in rows:
                    item = dict(row)
                    item["payload"] = json.loads(item["payload_json"])
                    item["claimed_by"] = str(owner_id)
                    item["claimed_until"] = claim_until
                    items.append(item)
                return items
            except Exception:
                conn.execute("ROLLBACK")
                raise

        return self._with_sqlite_retry(_op)

    def mark_callback_delivered(self, outbox_id: int) -> None:
        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    "UPDATE callback_outbox SET status = 'delivered', claimed_until = NULL, updated_at = ? WHERE id = ?",
                    (time.time(), int(outbox_id)),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def record_callback_retry_failure(
        self,
        outbox_id: int,
        error_message: str,
        *,
        permanent: bool = False,
        base_backoff_seconds: float = 2.0,
        max_backoff_seconds: float = 60.0,
    ) -> dict[str, Any]:
        now = time.time()

        def _op(conn: sqlite3.Connection) -> dict[str, Any]:
            conn.execute("BEGIN IMMEDIATE")
            try:
                row = conn.execute("SELECT * FROM callback_outbox WHERE id = ?", (int(outbox_id),)).fetchone()
                if row is None:
                    conn.execute("COMMIT")
                    return {"exists": False, "dead_lettered": False}
                attempts = int(row["attempts"]) + 1
                max_attempts = int(row["max_attempts"])
                first_failed = row["first_failed_at"] if row["first_failed_at"] is not None else now
                exhausted = permanent or attempts >= max_attempts
                next_status = "dead_letter" if exhausted else "pending"
                delay = min(max_backoff_seconds, base_backoff_seconds * (2 ** min(attempts - 1, 6)))
                next_retry = now + delay
                conn.execute(
                    """
                    UPDATE callback_outbox
                    SET attempts = ?, first_failed_at = ?, last_error = ?, status = ?, next_retry_at = ?,
                        claimed_until = NULL, updated_at = ?
                    WHERE id = ?
                    """,
                    (attempts, first_failed, str(error_message)[:800], next_status, next_retry, now, int(outbox_id)),
                )
                conn.execute("COMMIT")
                return {
                    "exists": True,
                    "dead_lettered": exhausted,
                    "attempts": attempts,
                    "max_attempts": max_attempts,
                    "first_failed_at": first_failed,
                    "last_failed_at": now,
                    "task_id": row["task_id"],
                    "submission_id": row["submission_id"],
                    "execution_id": row["execution_id"],
                }
            except Exception:
                conn.execute("ROLLBACK")
                raise

        return self._with_sqlite_retry(_op)

    # ---------- Local Dead Letters (Metadata Only + Backend Report Compensation) ----------

    def record_local_dead_letter(
        self,
        *,
        task_id: int,
        submission_id: int | None,
        execution_id: str,
        failure_stage: str,
        error_type: str,
        error_message: str,
        attempts: int,
        safe_to_retry: bool = True,
        reported_to_backend: bool = False,
    ) -> None:
        now = time.time()
        safe_err = sanitize_for_persistence(str(error_message)[:800])

        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute(
                    """
                    INSERT INTO local_dead_letters
                      (task_id, submission_id, execution_id, failure_stage, error_type, error_message,
                       attempts, first_failed_at, last_failed_at, safe_to_retry, reported_to_backend)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(task_id, execution_id, failure_stage) DO UPDATE SET
                      error_type=excluded.error_type,
                      error_message=excluded.error_message,
                      attempts=excluded.attempts,
                      last_failed_at=excluded.last_failed_at,
                      safe_to_retry=excluded.safe_to_retry,
                      reported_to_backend=MAX(local_dead_letters.reported_to_backend, excluded.reported_to_backend)
                    """,
                    (
                        int(task_id),
                        int(submission_id) if submission_id is not None else None,
                        str(execution_id),
                        str(failure_stage),
                        str(error_type),
                        safe_err,
                        int(attempts),
                        now,
                        now,
                        1 if safe_to_retry else 0,
                        1 if reported_to_backend else 0,
                    ),
                )
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    def unreported_dead_letters(self, limit: int = 20) -> list[dict[str, Any]]:
        def _op(conn: sqlite3.Connection) -> list[sqlite3.Row]:
            return conn.execute(
                "SELECT * FROM local_dead_letters WHERE reported_to_backend = 0 ORDER BY last_failed_at ASC LIMIT ?",
                (int(limit),),
            ).fetchall()

        return [dict(r) for r in self._with_sqlite_retry(_op)]

    def mark_dead_letter_reported(self, dl_id: int) -> None:
        def _op(conn: sqlite3.Connection) -> None:
            conn.execute("BEGIN IMMEDIATE")
            try:
                conn.execute("UPDATE local_dead_letters SET reported_to_backend = 1 WHERE id = ?", (int(dl_id),))
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise

        self._with_sqlite_retry(_op)

    # ---------- M03-R1-06: Safe Retention Cleanup & WAL Checkpoint ----------

    def run_maintenance(
        self,
        *,
        delivered_retention_seconds: float = 7 * 86400.0,
        checkpoint_retention_seconds: float = 7 * 86400.0,
        wal_checkpoint: bool = True,
        now: float | None = None,
    ) -> dict[str, Any]:
        """Safely prune ONLY delivered outbox rows and expired checkpoints not referenced by any active/pending work.

        NEVER deletes pending callbacks, pending call usages, active inflight markers, or unresolved dead-letters.
        """
        ts = time.time() if now is None else now
        delivered_cutoff = ts - max(60.0, float(delivered_retention_seconds))
        checkpoint_cutoff = ts - max(60.0, float(checkpoint_retention_seconds))

        def _op(conn: sqlite3.Connection) -> dict[str, Any]:
            conn.execute("BEGIN IMMEDIATE")
            try:
                del_cb = conn.execute(
                    "DELETE FROM callback_outbox WHERE status = 'delivered' AND updated_at < ?",
                    (delivered_cutoff,),
                ).rowcount
                del_usage = conn.execute(
                    "DELETE FROM call_usage_outbox WHERE status = 'delivered' AND updated_at < ?",
                    (delivered_cutoff,),
                ).rowcount
                del_cp = conn.execute(
                    """
                    DELETE FROM stage_checkpoints
                    WHERE updated_at < ?
                      AND task_id NOT IN (SELECT task_id FROM callback_outbox WHERE status = 'pending')
                      AND task_id NOT IN (SELECT task_id FROM inflight_llm_markers)
                    """,
                    (checkpoint_cutoff,),
                ).rowcount
                conn.execute("COMMIT")
            except Exception:
                conn.execute("ROLLBACK")
                raise
            wal_result = None
            if wal_checkpoint:
                row = conn.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
                wal_result = list(row) if row is not None else None
            return {
                "pruned_delivered_callbacks": int(del_cb or 0),
                "pruned_delivered_usages": int(del_usage or 0),
                "pruned_expired_checkpoints": int(del_cp or 0),
                "wal_checkpoint": wal_result,
            }

        return self._with_sqlite_retry(_op)

    def stats(self) -> dict[str, Any]:
        def _op(conn: sqlite3.Connection) -> dict[str, int]:
            return {
                "pending_callbacks": int(conn.execute("SELECT COUNT(*) FROM callback_outbox WHERE status = 'pending'").fetchone()[0]),
                "dead_letter_callbacks": int(conn.execute("SELECT COUNT(*) FROM callback_outbox WHERE status = 'dead_letter'").fetchone()[0]),
                "pending_call_usages": int(conn.execute("SELECT COUNT(*) FROM call_usage_outbox WHERE status = 'pending'").fetchone()[0]),
                "local_dead_letters": int(conn.execute("SELECT COUNT(*) FROM local_dead_letters").fetchone()[0]),
                "unreported_dead_letters": int(conn.execute("SELECT COUNT(*) FROM local_dead_letters WHERE reported_to_backend = 0").fetchone()[0]),
                "stage_checkpoints": int(conn.execute("SELECT COUNT(*) FROM stage_checkpoints").fetchone()[0]),
                "inflight_llm_markers": int(conn.execute("SELECT COUNT(*) FROM inflight_llm_markers").fetchone()[0]),
            }

        counts = self._with_sqlite_retry(_op)
        wal_path = Path(f"{self.db_path}-wal")
        db_bytes = self.db_path.stat().st_size if self.db_path.exists() else 0
        wal_bytes = wal_path.stat().st_size if wal_path.exists() else 0
        return {
            **counts,
            "db_bytes": int(db_bytes),
            "wal_bytes": int(wal_bytes),
            "writable": self.is_writable(),
        }
