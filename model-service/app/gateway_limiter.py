"""M04-04: Redis-backed global LLM gateway rate limiter, TPM pre-reservation, circuit breaker & fail-safe fallback.

Reuses existing Redis 7 (zero extra middleware). Guarantees:
1. Cross-Worker shared RPM, TPM (pre-reserve + actual reconciliation), max concurrency, and batch token budget.
2. Separate or shared buckets for primary vs backup models (`AI_BACKUP_GATEWAY_SHARED`).
3. Respects HTTP 429 `Retry-After` + bounded exponential backoff with random jitter.
4. During wait: checks `lease_lost_event` continuously (never blocks cancellation/fencing) and returns
   exact `wait_seconds` so TaskExecutionTracker does NOT burn LLM retry execution duration while waiting!
5. Circuit breaker opens on persistent upstream failures to prevent stampedes and emits clear diagnostics.
6. Fail-safe on Redis outage: falls back to conservative in-process local limits — NEVER fails open to
   unlimited paid model calls!
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
import logging
import math
import random
import threading
import time
from typing import Any
import uuid

logger = logging.getLogger("ai-code-grading.gateway-limiter")


@dataclass
class GatewayPermit:
    bucket: str
    slot_id: str
    reserved_tokens: int
    minute_key: str
    batch_key: str | None
    wait_seconds: float
    used_local_fallback: bool
    reconciled: bool = False


class GatewayRateLimitError(RuntimeError):
    def __init__(self, error_code: str, message: str, *, retryable: bool = True) -> None:
        super().__init__(message)
        self.error_code = error_code
        self.retryable = retryable


class _LocalFallbackState:
    """Conservative per-process limiter activated ONLY when Redis rate-limiter is unreachable (fail-safe!)."""

    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.minute_rpm: dict[tuple[str, int], int] = {}
        self.minute_tpm: dict[tuple[str, int], int] = {}
        self.inflight: dict[str, set[str]] = {}
        self.batch_tokens: dict[str, int] = {}
        self.consecutive_failures: dict[str, int] = {}
        self.circuit_open_until: dict[str, float] = {}


class GlobalGatewayRateLimiter:
    def __init__(
        self,
        *,
        redis_url: str = "",
        rpm_limit: int = 0,
        tpm_limit: int = 0,
        max_concurrency: int = 0,
        batch_token_budget: int = 0,
        backup_shared: bool = False,
        max_wait_seconds: int = 120,
        circuit_threshold: int = 5,
        circuit_cooldown_seconds: int = 30,
        inflight_ttl_seconds: int = 660,
        redis_client_factory: Any = None,
    ) -> None:
        self.redis_url = str(redis_url or "").strip()
        self.rpm_limit = max(0, int(rpm_limit or 0))
        self.tpm_limit = max(0, int(tpm_limit or 0))
        self.max_concurrency = max(0, int(max_concurrency or 0))
        self.batch_token_budget = max(0, int(batch_token_budget or 0))
        self.backup_shared = bool(backup_shared)
        self.max_wait_seconds = max(1, int(max_wait_seconds or 120))
        self.circuit_threshold = max(1, int(circuit_threshold or 5))
        self.circuit_cooldown_seconds = max(1, int(circuit_cooldown_seconds or 30))
        self.inflight_ttl_seconds = max(30, int(inflight_ttl_seconds or 660))
        self._redis_client_factory = redis_client_factory
        self._local = _LocalFallbackState()

    def is_enabled(self) -> bool:
        return (
            self.rpm_limit > 0
            or self.tpm_limit > 0
            or self.max_concurrency > 0
            or self.batch_token_budget > 0
        )

    def bucket_for_provider(self, provider: str) -> str:
        prov = str(provider or "deepseek").strip().lower()
        if self.backup_shared:
            return "shared_gateway"
        return "local_backup" if prov == "local" else "primary_deepseek"

    def _get_redis(self) -> Any:
        if self._redis_client_factory is not None:
            return self._redis_client_factory()
        if not self.redis_url:
            return None
        import redis.asyncio as aioredis
        return aioredis.from_url(self.redis_url, decode_responses=True, socket_timeout=2.0, socket_connect_timeout=2.0)

    def _conservative_local_limits(self) -> tuple[int, int, int]:
        """Conservative local limits used on Redis outage so workers NEVER stampede paid LLM gateways."""
        local_rpm = max(1, math.ceil(self.rpm_limit / 4)) if self.rpm_limit > 0 else 0
        local_tpm = max(1000, math.ceil(self.tpm_limit / 4)) if self.tpm_limit > 0 else 0
        local_conc = max(1, min(2, self.max_concurrency)) if self.max_concurrency > 0 else 0
        return local_rpm, local_tpm, local_conc

    async def acquire(
        self,
        *,
        provider: str,
        estimated_tokens: int,
        batch_id: str | None = None,
        lease_lost_event: asyncio.Event | None = None,
    ) -> GatewayPermit:
        bucket = self.bucket_for_provider(provider)
        est_tok = max(1, int(estimated_tokens or 1000))
        slot_id = f"{bucket}:{uuid.uuid4().hex[:12]}"
        start_wait = time.monotonic()
        attempt = 0

        while True:
            if lease_lost_event is not None and lease_lost_event.is_set():
                raise GatewayRateLimitError("LEASE_LOST", "等待全局网关限流期间租约已失效或任务已取消", retryable=False)

            elapsed_wait = time.monotonic() - start_wait
            if elapsed_wait >= self.max_wait_seconds:
                raise GatewayRateLimitError(
                    "GATEWAY_RATE_LIMIT_TIMEOUT",
                    f"全局网关限流等待超过上限 ({self.max_wait_seconds}s, bucket={bucket})",
                    retryable=True,
                )

            # Check circuit breaker first
            open_rem = await self._circuit_open_remaining(bucket)
            if open_rem > 0:
                if elapsed_wait + open_rem > self.max_wait_seconds:
                    raise GatewayRateLimitError(
                        "GATEWAY_CIRCUIT_OPEN",
                        f"模型网关持续不可用，熔断保护生效中 (bucket={bucket}, 剩余 {open_rem:.1f}s)",
                        retryable=True,
                    )
                await self._interruptible_sleep(min(open_rem, 2.0), lease_lost_event)
                continue

            if not self.is_enabled():
                return GatewayPermit(
                    bucket=bucket, slot_id=slot_id, reserved_tokens=0,
                    minute_key="", batch_key=None, wait_seconds=round(time.monotonic() - start_wait, 3),
                    used_local_fallback=False,
                )

            ok, reason, wait_hint, permit = await self._try_acquire_once(bucket, slot_id, est_tok, batch_id)
            if ok and permit is not None:
                permit.wait_seconds = round(time.monotonic() - start_wait, 3)
                return permit
            if reason == "batch_budget_exceeded":
                raise GatewayRateLimitError(
                    "BATCH_TOKEN_BUDGET_EXCEEDED",
                    f"当前批次模型 Token 消耗已达到设定上限 ({self.batch_token_budget})",
                    retryable=False,
                )

            attempt += 1
            jitter = random.uniform(0.05, 0.35)
            sleep_sec = min(max(0.15, wait_hint) + jitter, max(0.2, self.max_wait_seconds - elapsed_wait), 5.0)
            await self._interruptible_sleep(sleep_sec, lease_lost_event)

    async def _interruptible_sleep(self, seconds: float, lease_lost_event: asyncio.Event | None) -> None:
        end_ts = time.monotonic() + max(0.05, seconds)
        while time.monotonic() < end_ts:
            if lease_lost_event is not None and lease_lost_event.is_set():
                raise GatewayRateLimitError("LEASE_LOST", "等待限流期间任务租约失效或被取消", retryable=False)
            await asyncio.sleep(min(0.25, max(0.05, end_ts - time.monotonic())))

    async def _try_acquire_once(
        self, bucket: str, slot_id: str, est_tokens: int, batch_id: str | None
    ) -> tuple[bool, str, float, GatewayPermit | None]:
        minute_bucket = int(time.time() // 60)
        rpm_key = f"ai:gw:{bucket}:rpm:{minute_bucket}"
        tpm_key = f"ai:gw:{bucket}:tpm:{minute_bucket}"
        conc_key = f"ai:gw:{bucket}:inflight"
        batch_key = f"ai:gw:batch:{batch_id}:tokens" if (self.batch_token_budget > 0 and batch_id) else None

        client = None
        try:
            client = self._get_redis()
            if client is None:
                return self._try_acquire_local(bucket, slot_id, est_tokens, minute_bucket, batch_id)

            # 1) Batch token budget (hard cap)
            if batch_key:
                cur_batch = int(await client.get(batch_key) or 0)
                if cur_batch + est_tokens > self.batch_token_budget:
                    return False, "batch_budget_exceeded", 0.0, None

            # 2) Global max concurrency via expiring ZSET members
            now_ts = time.time()
            if self.max_concurrency > 0:
                await client.zremrangebyscore(conc_key, "-inf", now_ts - self.inflight_ttl_seconds)
                inflight_cnt = int(await client.zcard(conc_key) or 0)
                if inflight_cnt >= self.max_concurrency:
                    return False, "max_concurrency", 0.4, None

            # 3) Global RPM
            rpm_incremented = False
            if self.rpm_limit > 0:
                new_rpm = int(await client.incr(rpm_key))
                if new_rpm == 1:
                    await client.expire(rpm_key, 75)
                if new_rpm > self.rpm_limit:
                    await client.decr(rpm_key)
                    sec_left = max(0.5, 60.0 - (time.time() % 60.0))
                    return False, "rpm_limit", min(sec_left, 3.0), None
                rpm_incremented = True

            # 4) Global TPM pre-reservation
            tpm_reserved = 0
            if self.tpm_limit > 0:
                new_tpm = int(await client.incrby(tpm_key, est_tokens))
                if new_tpm == est_tokens:
                    await client.expire(tpm_key, 75)
                if new_tpm > self.tpm_limit:
                    await client.decrby(tpm_key, est_tokens)
                    if rpm_incremented:
                        await client.decr(rpm_key)
                    sec_left = max(0.5, 60.0 - (time.time() % 60.0))
                    return False, "tpm_limit", min(sec_left, 3.0), None
                tpm_reserved = est_tokens

            # 5) Commit inflight slot & batch reservation
            if self.max_concurrency > 0:
                await client.zadd(conc_key, {slot_id: now_ts})
                await client.expire(conc_key, self.inflight_ttl_seconds + 60)
            if batch_key:
                new_b = int(await client.incrby(batch_key, est_tokens))
                if new_b == est_tokens:
                    await client.expire(batch_key, 86400)

            return True, "ok", 0.0, GatewayPermit(
                bucket=bucket, slot_id=slot_id, reserved_tokens=tpm_reserved or est_tokens,
                minute_key=tpm_key, batch_key=batch_key, wait_seconds=0.0, used_local_fallback=False,
            )
        except Exception as exc:  # noqa: BLE001
            # M04-04 #12: Fail-SAFE on Redis error -> switch to conservative local limits (NEVER unlimited!)
            logger.warning("Redis global rate limiter unavailable (%s); activating conservative local fallback", exc)
            return self._try_acquire_local(bucket, slot_id, est_tokens, minute_bucket, batch_id)
        finally:
            if client is not None and self._redis_client_factory is None:
                try:
                    await client.aclose()
                except Exception:
                    pass

    def _try_acquire_local(
        self, bucket: str, slot_id: str, est_tokens: int, minute_bucket: int, batch_id: str | None
    ) -> tuple[bool, str, float, GatewayPermit | None]:
        local_rpm, local_tpm, local_conc = self._conservative_local_limits()
        with self._local.lock:
            if self.batch_token_budget > 0 and batch_id:
                cur_b = self._local.batch_tokens.get(batch_id, 0)
                if cur_b + est_tokens > self.batch_token_budget:
                    return False, "batch_budget_exceeded", 0.0, None
            if local_conc > 0:
                slots = self._local.inflight.setdefault(bucket, set())
                if len(slots) >= local_conc:
                    return False, "local_max_concurrency", 0.4, None
            if local_rpm > 0:
                rk = (bucket, minute_bucket)
                if self._local.minute_rpm.get(rk, 0) + 1 > local_rpm:
                    return False, "local_rpm_limit", 1.0, None
            if local_tpm > 0:
                tk = (bucket, minute_bucket)
                if self._local.minute_tpm.get(tk, 0) + est_tokens > local_tpm:
                    return False, "local_tpm_limit", 1.0, None
            # Commit locally
            if local_conc > 0:
                self._local.inflight.setdefault(bucket, set()).add(slot_id)
            if local_rpm > 0:
                self._local.minute_rpm[(bucket, minute_bucket)] = self._local.minute_rpm.get((bucket, minute_bucket), 0) + 1
            if local_tpm > 0:
                self._local.minute_tpm[(bucket, minute_bucket)] = self._local.minute_tpm.get((bucket, minute_bucket), 0) + est_tokens
            if self.batch_token_budget > 0 and batch_id:
                self._local.batch_tokens[batch_id] = self._local.batch_tokens.get(batch_id, 0) + est_tokens
            return True, "local_fallback_ok", 0.0, GatewayPermit(
                bucket=bucket, slot_id=slot_id, reserved_tokens=est_tokens,
                minute_key=f"local:{bucket}:{minute_bucket}", batch_key=batch_id, wait_seconds=0.0,
                used_local_fallback=True,
            )

    async def release_and_reconcile(
        self,
        permit: GatewayPermit | None,
        *,
        actual_tokens: int | None = None,
        usage_known: bool = False,
        upstream_error: bool = False,
    ) -> None:
        """Release concurrency slot and reconcile reserved TPM/batch budget against real upstream usage.

        Conservative policy (M04-04 #5): if usage is unknown (timeout/crash/no usage block),
        keep the reserved estimate intact rather than refunding it to zero!
        """
        if permit is None or permit.reconciled:
            return
        permit.reconciled = True
        delta = (int(actual_tokens) - permit.reserved_tokens) if (usage_known and actual_tokens is not None) else 0

        if upstream_error:
            await self.record_upstream_failure(permit.bucket)
        else:
            await self.record_upstream_success(permit.bucket)

        if permit.used_local_fallback:
            with self._local.lock:
                self._local.inflight.get(permit.bucket, set()).discard(permit.slot_id)
                if delta != 0 and permit.minute_key.startswith("local:"):
                    parts = permit.minute_key.split(":")
                    if len(parts) == 3:
                        tk = (parts[1], int(parts[2]))
                        self._local.minute_tpm[tk] = max(0, self._local.minute_tpm.get(tk, 0) + delta)
                if delta != 0 and permit.batch_key:
                    self._local.batch_tokens[permit.batch_key] = max(0, self._local.batch_tokens.get(permit.batch_key, 0) + delta)
            return

        if not self.is_enabled():
            return

        client = None
        try:
            client = self._get_redis()
            if client is None:
                return
            if self.max_concurrency > 0:
                await client.zrem(f"ai:gw:{permit.bucket}:inflight", permit.slot_id)
            if delta != 0 and self.tpm_limit > 0 and permit.minute_key:
                await client.incrby(permit.minute_key, delta)
            if delta != 0 and permit.batch_key:
                await client.incrby(permit.batch_key, delta)
        except Exception as exc:  # noqa: BLE001
            logger.debug("Gateway limiter release/reconcile error: %s", exc)
        finally:
            if client is not None and self._redis_client_factory is None:
                try:
                    await client.aclose()
                except Exception:
                    pass

    async def record_upstream_failure(self, bucket: str) -> None:
        key_fail = f"ai:gw:{bucket}:cb_fails"
        key_open = f"ai:gw:{bucket}:cb_open_until"
        client = None
        try:
            client = self._get_redis()
            if client is not None:
                cnt = int(await client.incr(key_fail))
                await client.expire(key_fail, max(60, self.circuit_cooldown_seconds * 3))
                if cnt >= self.circuit_threshold:
                    open_until = time.time() + self.circuit_cooldown_seconds
                    await client.set(key_open, str(open_until), ex=self.circuit_cooldown_seconds + 5)
                    await client.delete(key_fail)
                return
        except Exception:
            pass
        finally:
            if client is not None and self._redis_client_factory is None:
                try:
                    await client.aclose()
                except Exception:
                    pass
        with self._local.lock:
            cnt = self._local.consecutive_failures.get(bucket, 0) + 1
            if cnt >= self.circuit_threshold:
                self._local.circuit_open_until[bucket] = time.time() + self.circuit_cooldown_seconds
                self._local.consecutive_failures[bucket] = 0
            else:
                self._local.consecutive_failures[bucket] = cnt

    async def record_upstream_success(self, bucket: str) -> None:
        client = None
        try:
            client = self._get_redis()
            if client is not None:
                await client.delete(f"ai:gw:{bucket}:cb_fails")
                return
        except Exception:
            pass
        finally:
            if client is not None and self._redis_client_factory is None:
                try:
                    await client.aclose()
                except Exception:
                    pass
        with self._local.lock:
            self._local.consecutive_failures[bucket] = 0

    async def _circuit_open_remaining(self, bucket: str) -> float:
        client = None
        try:
            client = self._get_redis()
            if client is not None:
                raw = await client.get(f"ai:gw:{bucket}:cb_open_until")
                if raw:
                    rem = float(raw) - time.time()
                    return max(0.0, rem)
                return 0.0
        except Exception:
            pass
        finally:
            if client is not None and self._redis_client_factory is None:
                try:
                    await client.aclose()
                except Exception:
                    pass
        with self._local.lock:
            rem = self._local.circuit_open_until.get(bucket, 0.0) - time.time()
            return max(0.0, rem)

    def snapshot_config(self) -> dict[str, Any]:
        return {
            "enabled": self.is_enabled(),
            "rpm_limit": self.rpm_limit,
            "tpm_limit": self.tpm_limit,
            "max_concurrency": self.max_concurrency,
            "batch_token_budget": self.batch_token_budget,
            "backup_shared": self.backup_shared,
            "max_wait_seconds": self.max_wait_seconds,
            "circuit_threshold": self.circuit_threshold,
            "circuit_cooldown_seconds": self.circuit_cooldown_seconds,
        }


def compute_bounded_backoff_with_jitter(attempt_index: int, retry_after: float | None = None, *, max_delay: float = 30.0) -> float:
    base = min(max_delay, 1.5 * (2 ** max(0, attempt_index - 1)))
    target = max(base, float(retry_after or 0.0))
    jitter = random.uniform(0.1, min(1.0, max(0.2, target * 0.2)))
    return min(max_delay, target + jitter)
