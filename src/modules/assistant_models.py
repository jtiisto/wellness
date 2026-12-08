"""Model lists reported by the Codex and agy CLIs (ARCHITECTURE "Model lists").

`discover_models()` runs `codex debug models` and `agy models` concurrently and
keeps each provider's last good list in memory: 10 minutes for a good list, and
a failed listing keeps the last good one and is retried no sooner than 60 s later.
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import signal
import time
from pathlib import Path

from .assistant_config import resolve_provider_binary

LISTING_TIMEOUT_SEC = 10.0
REAP_TIMEOUT_SEC = 2.0
GOOD_TTL_SEC = 600.0
RETRY_AFTER_SEC = 60.0
_LISTING_ARGS: dict[str, tuple[str, ...]] = {"codex": ("debug", "models"), "agy": ("models",)}

logger = logging.getLogger(__name__)
_clock = time.monotonic
_cache: dict[str, tuple[tuple[str, ...], float]] = {}  # pid -> (last good list, refresh due at)
_lock = asyncio.Lock()


def _clean_ids(ids) -> list[str]:
    """Trimmed ids, first occurrence kept; drops empty, `-`-led, whitespace or control chars."""
    cleaned: list[str] = []
    for raw in ids:
        model_id = raw.strip()
        if (
            model_id
            and not model_id.startswith("-")
            and model_id.isprintable()
            and not any(c.isspace() for c in model_id)
            and model_id not in cleaned
        ):
            cleaned.append(model_id)
    return cleaned


def parse_codex_models(text: str) -> list[str]:
    """Slugs of `visibility == "list"` entries, ordered by `priority`; `[]` when malformed."""
    try:
        entries = json.loads(text)["models"]
        listed = [
            e for e in entries if e.get("visibility") == "list" and isinstance(e.get("slug"), str)
        ]
        listed.sort(key=lambda e: e.get("priority", 0))
        return _clean_ids(e["slug"] for e in listed)
    except (ValueError, TypeError, KeyError, AttributeError):
        return []


def parse_agy_models(text: str) -> list[str]:
    """Gemini ids (`gemini-*-medium`) of `id<TAB>label` lines, in CLI order."""
    ids = []
    for line in text.splitlines():
        model_id, sep, _label = line.partition("\t")
        model_id = model_id.strip()
        if sep and model_id.startswith("gemini-") and model_id.endswith("-medium"):
            ids.append(model_id)
    return _clean_ids(ids)


_PARSERS = {"codex": parse_codex_models, "agy": parse_agy_models}


async def run_listing(binary: Path, args: tuple[str, ...], env: dict[str, str]) -> str | None:
    """Run `binary args` in `/` with stdin closed; stdout text, or None on failure or timeout.

    On timeout or cancellation the child's process group is killed and reaped
    (the reap bounded by `REAP_TIMEOUT_SEC`); a cancellation is then re-raised.
    """
    try:
        proc = await asyncio.create_subprocess_exec(
            str(binary), *args,
            stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL, cwd="/", env=env, start_new_session=True,
        )
    except OSError:
        return None
    try:
        stdout, _ = await asyncio.wait_for(proc.communicate(), LISTING_TIMEOUT_SEC)
    except (asyncio.TimeoutError, asyncio.CancelledError) as exc:
        try:
            os.killpg(proc.pid, signal.SIGKILL)  # the process group, so no grandchild keeps stdout
        except ProcessLookupError:
            pass
        try:
            await asyncio.wait_for(proc.wait(), REAP_TIMEOUT_SEC)
        except asyncio.TimeoutError:
            pass
        if isinstance(exc, asyncio.CancelledError):
            raise
        return None
    if proc.returncode != 0:
        return None
    return stdout.decode("utf-8", errors="replace")


def _listing_env(pid: str) -> dict[str, str]:
    env = dict(os.environ)
    agy_home = os.environ.get("ASSISTANT_AGY_SOURCE_HOME", "").strip()
    if pid == "agy" and agy_home:
        env["HOME"] = agy_home
    return env


async def _refresh(pid: str, binary: Path) -> None:
    try:
        text = await run_listing(binary, _LISTING_ARGS[pid], _listing_env(pid))
        models = tuple(_PARSERS[pid](text)) if text is not None else ()
    except Exception as exc:  # a listing never fails the request
        logger.warning("Model listing for %s failed: %s", pid, type(exc).__name__)
        models = ()
    now = _clock()
    if models:
        _cache[pid] = (models, now + GOOD_TTL_SEC)
    else:
        last_good = _cache.get(pid, ((), 0.0))[0]
        _cache[pid] = (last_good, now + RETRY_AFTER_SEC)


async def discover_models() -> dict[str, tuple[str, ...]]:
    """Provider id -> CLI-reported model list, for providers whose binary exists."""
    binaries = {pid: resolve_provider_binary(pid) for pid in _LISTING_ARGS}
    present = {pid: b for pid, b in binaries.items() if b is not None}
    async with _lock:
        now = _clock()
        due = [pid for pid in present if pid not in _cache or now >= _cache[pid][1]]
        await asyncio.gather(*(_refresh(pid, present[pid]) for pid in due))
        return {pid: _cache[pid][0] for pid in present if _cache[pid][0]}


def reset_cache() -> None:
    """Forget every cached list and start a fresh lock (tests)."""
    global _lock
    _cache.clear()
    _lock = asyncio.Lock()
