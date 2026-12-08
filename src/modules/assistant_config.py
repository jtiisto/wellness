"""Runtime configuration loader for Assistant (`$XDG_CONFIG_HOME/wellness/assistant.json`).

Follows `docs/conventions/web-service.md`: runtime CLI defaults, model lists,
vetted external stdio MCP servers, and custom starter templates live outside the
repository in `~/.config/wellness/assistant.json` (overridable via
`ASSISTANT_CONFIG_PATH`), falling back to built-in defaults when absent.
"""
from __future__ import annotations

import json
import os
import re
import shutil
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .assistant_starters import merge_starters, serialize_starter_for_wire

SUPPORTED_PROVIDERS: tuple[str, ...] = ("agy", "claude", "codex")
CORE_MCP_SERVER_NAMES: frozenset[str] = frozenset(
    {"coach-localdb", "journal-localdb", "hr-localdb"}
)
_MCP_NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
MAX_STARTER_TEMPLATE_CHARS = 32_768
MAX_STARTER_TEMPLATE_BYTES = 32_768
DEFAULT_TURN_TIMEOUT_SEC = 360

_DEFAULT_PROVIDER_SPECS: dict[str, dict[str, Any]] = {
    "agy": {
        "label": "Antigravity",
        "default_model": "gemini-4-carbon-medium",
        "models": ["gemini-4-carbon-medium"],
    },
    "claude": {
        "label": "Claude",
        "default_model": "fable",
        "models": ["fable", "opus", "sonnet"],
    },
    "codex": {
        "label": "Codex",
        "default_model": None,
        "models": [],
    },
}


class AssistantConfigError(ValueError):
    """Raised when `assistant.json` contains malformed, oversized, or NUL-bearing data."""


@dataclass(frozen=True)
class ProviderConfig:
    id: str
    label: str
    available: bool
    binary_path: Path | None
    default_model: str | None
    models: tuple[str, ...]


@dataclass(frozen=True)
class AssistantRuntimeConfig:
    default_provider: str
    turn_timeout_sec: int
    providers: dict[str, ProviderConfig]
    external_mcp_servers: dict[str, dict[str, Any]]
    starters: tuple[dict[str, Any], ...]

    def get_starter(self, starter_id: str) -> dict[str, Any] | None:
        for s in self.starters:
            if s["id"] == starter_id:
                return s
        return None


def get_assistant_config_path() -> Path:
    """Resolve `ASSISTANT_CONFIG_PATH` > `$XDG_CONFIG_HOME/wellness/assistant.json`."""
    override = os.environ.get("ASSISTANT_CONFIG_PATH", "").strip()
    if override:
        return Path(override)
    xdg = os.environ.get("XDG_CONFIG_HOME", "").strip()
    base = Path(xdg) if xdg else (Path.home() / ".config")
    return base / "wellness" / "assistant.json"


def resolve_provider_binary(provider_id: str) -> Path | None:
    """Resolve CLI binary: `ASSISTANT_<PROVIDER>_BIN` > `PATH` > `~/.local/bin/<provider>`.

    When `ASSISTANT_<PROVIDER>_BIN` is explicitly set in the environment, only
    that path is checked (matching `GARMIN_SYNC_CMD` test-isolation semantics so
    tests can pin unavailability without discovering host binaries).
    """
    if provider_id not in SUPPORTED_PROVIDERS:
        return None
    env_key = f"ASSISTANT_{provider_id.upper()}_BIN"
    if env_key in os.environ:
        raw = os.environ[env_key].strip()
        if not raw:
            return None
        candidate = Path(raw).absolute()  # listings and turns run from another cwd
        return candidate if (candidate.is_file() and os.access(candidate, os.X_OK)) else None

    found = shutil.which(provider_id)
    if found:
        candidate = Path(found)
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate

    fallback = Path.home() / ".local" / "bin" / provider_id
    if fallback.is_file() and os.access(fallback, os.X_OK):
        return fallback
    return None


def _reject_nul_recursive(value: Any, path: str = "assistant.json") -> None:
    if isinstance(value, str):
        if "\x00" in value:
            raise AssistantConfigError(f"NUL byte forbidden in {path}")
    elif isinstance(value, list):
        for i, item in enumerate(value):
            _reject_nul_recursive(item, f"{path}[{i}]")
    elif isinstance(value, dict):
        for k, v in value.items():
            if not isinstance(k, str) or "\x00" in k:
                raise AssistantConfigError(f"Invalid key in {path}")
            _reject_nul_recursive(v, f"{path}.{k}")


def _validate_external_mcp_servers(raw: Any) -> dict[str, dict[str, Any]]:
    if raw is None:
        return {}
    if not isinstance(raw, dict):
        raise AssistantConfigError("external_mcp_servers must be an object")

    validated: dict[str, dict[str, Any]] = {}
    for name, spec in raw.items():
        if not _MCP_NAME_RE.match(name):
            raise AssistantConfigError(f"Invalid MCP server name: {name!r}")
        if name in CORE_MCP_SERVER_NAMES:
            raise AssistantConfigError(f"external_mcp_servers cannot override core server {name!r}")
        if not isinstance(spec, dict):
            raise AssistantConfigError(f"MCP server {name!r} must be an object")
        if "url" in spec or "serverUrl" in spec:
            raise AssistantConfigError(f"Only stdio external_mcp_servers are supported ({name!r})")
        cmd = spec.get("command")
        if not isinstance(cmd, str) or not cmd.strip():
            raise AssistantConfigError(f"MCP server {name!r} requires non-empty string 'command'")
        args = spec.get("args", [])
        if not isinstance(args, list) or not all(isinstance(a, str) for a in args):
            raise AssistantConfigError(f"MCP server {name!r} 'args' must be a list of strings")
        env = spec.get("env", {})
        if not isinstance(env, dict) or not all(
            isinstance(k, str) and isinstance(v, str) for k, v in env.items()
        ):
            raise AssistantConfigError(f"MCP server {name!r} 'env' must be a string map")
        entry: dict[str, Any] = {
            "command": cmd.strip(),
            "args": list(args),
        }
        if env:
            entry["env"] = dict(env)
        cwd = spec.get("cwd")
        if cwd is not None:
            if not isinstance(cwd, str) or not cwd.strip():
                raise AssistantConfigError(f"MCP server {name!r} 'cwd' must be a non-empty string")
            entry["cwd"] = cwd.strip()
        validated[name] = entry
    return validated


def _validate_custom_starters(raw: Any) -> list[dict[str, Any]]:
    if raw is None:
        return []
    if not isinstance(raw, list):
        raise AssistantConfigError("starters must be a list")

    validated: list[dict[str, Any]] = []
    for idx, item in enumerate(raw):
        if not isinstance(item, dict):
            raise AssistantConfigError(f"starters[{idx}] must be an object")
        sid = item.get("id")
        label = item.get("label")
        desc = item.get("description")
        tmpl = item.get("prompt_template")
        req_in = item.get("requires_input", False)
        if not isinstance(sid, str) or not sid.strip() or len(sid) > 64:
            raise AssistantConfigError(f"starters[{idx}].id must be 1..64 chars")
        if not isinstance(label, str) or not label.strip() or len(label) > 120:
            raise AssistantConfigError(f"starters[{idx}].label must be 1..120 chars")
        if not isinstance(desc, str) or not desc.strip() or len(desc) > 500:
            raise AssistantConfigError(f"starters[{idx}].description must be 1..500 chars")
        if not isinstance(req_in, bool):
            raise AssistantConfigError(f"starters[{idx}].requires_input must be a boolean")
        if not isinstance(tmpl, str) or not tmpl.strip() or len(tmpl) > MAX_STARTER_TEMPLATE_CHARS:
            raise AssistantConfigError(
                f"starters[{idx}].prompt_template must be 1..{MAX_STARTER_TEMPLATE_CHARS} chars"
            )
        try:
            tmpl_bytes = tmpl.encode("utf-8")
        except UnicodeEncodeError as exc:
            raise AssistantConfigError(
                f"starters[{idx}].prompt_template contains invalid UTF-8 surrogates"
            ) from exc
        if len(tmpl_bytes) > MAX_STARTER_TEMPLATE_BYTES:
            raise AssistantConfigError(
                f"starters[{idx}].prompt_template exceeds {MAX_STARTER_TEMPLATE_BYTES} UTF-8 bytes"
            )
        entry: dict[str, Any] = {
            "id": sid.strip(),
            "label": label.strip(),
            "description": desc.strip(),
            "requires_input": req_in,
            "prompt_template": tmpl,
        }
        for opt_key in ("icon", "placeholder"):
            val = item.get(opt_key)
            if val is not None:
                if not isinstance(val, str) or len(val) > 200:
                    raise AssistantConfigError(f"starters[{idx}].{opt_key} must be a string <= 200 chars")
                entry[opt_key] = val.strip() or None
        validated.append(entry)
    return validated


def load_assistant_config(
    config_path: Path | None = None,
    discovered: Mapping[str, Sequence[str]] | None = None,
) -> AssistantRuntimeConfig:
    """Load and validate runtime Assistant config (using built-in defaults if absent).

    A provider's model list is `providers.<id>.models` when present (a pin), else
    the non-empty `discovered[<id>]` list its CLI reported, else the built-in one.
    """
    path = config_path if config_path is not None else get_assistant_config_path()
    raw_data: dict[str, Any] = {}
    if path.exists():
        try:
            text = path.read_text(encoding="utf-8")
            parsed = json.loads(text)
        except (OSError, UnicodeDecodeError, ValueError) as exc:
            raise AssistantConfigError(f"Failed to read assistant config at {path}: {exc}") from exc
        if not isinstance(parsed, dict):
            raise AssistantConfigError("assistant.json root must be a JSON object")
        _reject_nul_recursive(parsed)
        raw_data = parsed

    default_provider = raw_data.get("default_provider", "agy")
    if default_provider not in SUPPORTED_PROVIDERS:
        raise AssistantConfigError(f"Unsupported default_provider: {default_provider!r}")

    turn_timeout_sec = raw_data.get("turn_timeout_sec", DEFAULT_TURN_TIMEOUT_SEC)
    if (
        isinstance(turn_timeout_sec, bool)
        or not isinstance(turn_timeout_sec, int)
        or turn_timeout_sec < 1
        or turn_timeout_sec > 3600
    ):
        raise AssistantConfigError("turn_timeout_sec must be an integer between 1 and 3600")

    raw_providers = raw_data.get("providers", {})
    if raw_providers is not None and not isinstance(raw_providers, dict):
        raise AssistantConfigError("providers must be an object")
    raw_providers = raw_providers or {}
    for unknown_p in set(raw_providers) - set(SUPPORTED_PROVIDERS):
        raise AssistantConfigError(f"Unsupported provider in config: {unknown_p!r}")

    providers: dict[str, ProviderConfig] = {}
    for pid in SUPPORTED_PROVIDERS:
        base = _DEFAULT_PROVIDER_SPECS[pid]
        override = raw_providers.get(pid) or {}
        if not isinstance(override, dict):
            raise AssistantConfigError(f"providers.{pid} must be an object")

        label = override.get("label", base["label"])
        if not isinstance(label, str) or not label.strip():
            raise AssistantConfigError(f"providers.{pid}.label must be a non-empty string")

        if "models" in override:
            models_raw = override["models"]
            if not isinstance(models_raw, list) or not all(
                isinstance(m, str) and m.strip() for m in models_raw
            ):
                raise AssistantConfigError(
                    f"providers.{pid}.models must be a list of non-empty strings"
                )
            models = tuple(m.strip() for m in models_raw)
        else:
            models = tuple((discovered or {}).get(pid) or base["models"])

        if "default_model" in override:
            def_model = override["default_model"]
        elif models:
            def_model = base["default_model"] if base["default_model"] in models else models[0]
        else:
            def_model = None

        if def_model is not None:
            if not isinstance(def_model, str) or not def_model.strip():
                raise AssistantConfigError(f"providers.{pid}.default_model must be a non-empty string")
            def_model = def_model.strip()
            if models and def_model not in models:
                models = (def_model, *models)

        binary = resolve_provider_binary(pid)
        providers[pid] = ProviderConfig(
            id=pid,
            label=label.strip(),
            available=binary is not None,
            binary_path=binary,
            default_model=def_model,
            models=models,
        )

    external_mcps = _validate_external_mcp_servers(raw_data.get("external_mcp_servers"))
    custom_starters = _validate_custom_starters(raw_data.get("starters"))
    merged_starters = tuple(merge_starters(custom_starters))

    return AssistantRuntimeConfig(
        default_provider=default_provider,
        turn_timeout_sec=turn_timeout_sec,
        providers=providers,
        external_mcp_servers=external_mcps,
        starters=merged_starters,
    )


def serialize_config_for_wire(cfg: AssistantRuntimeConfig) -> dict[str, Any]:
    """Assemble wire response for `GET /api/assistant/config` (omitting null optionals)."""
    providers_wire: list[dict[str, Any]] = []
    for pid in SUPPORTED_PROVIDERS:
        p = cfg.providers[pid]
        entry: dict[str, Any] = {
            "id": p.id,
            "label": p.label,
            "available": p.available,
            "models": list(p.models),
        }
        if p.default_model:
            entry["default_model"] = p.default_model
        providers_wire.append(entry)

    return {
        "default_provider": cfg.default_provider,
        "turn_timeout_sec": cfg.turn_timeout_sec,
        "providers": providers_wire,
    }


def serialize_starters_for_wire(cfg: AssistantRuntimeConfig) -> list[dict[str, Any]]:
    """Assemble wire response for `GET /api/assistant/starters`."""
    return [serialize_starter_for_wire(s) for s in cfg.starters]
