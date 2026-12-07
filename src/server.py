"""
Wellness - Unified FastAPI server
Mounts module API routers and serves the single-page PWA.
"""
import asyncio
import hashlib
import importlib
import ipaddress
import json
import logging
import os
import uuid
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path

from fastapi import APIRouter, FastAPI, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, Response

from config import MODULES, get_enabled_modules, get_db_path, PUBLIC_DIR
from modules.garmin import parse_client_clock, record_client_zone

logger = logging.getLogger(__name__)


def _compute_server_version() -> str:
    """Cache-bust token derived from the committed build stamp.

    Stable across restarts (so the service worker doesn't re-precache the whole
    app shell on every boot) and changes only when public/version.json is
    re-stamped at commit time. Falls back to a random token in dev when
    version.json is absent.
    """
    try:
        data = json.loads((PUBLIC_DIR / "version.json").read_text())
        if data.get("buildDate"):
            return hashlib.sha256(data["buildDate"].encode()).hexdigest()[:8]
    except (OSError, ValueError, KeyError):
        pass
    return uuid.uuid4().hex[:8]


SERVER_VERSION = _compute_server_version()
BASE_PATH = "/wellness"


@asynccontextmanager
async def lifespan(app):
    # Module routers initialize their own databases in create_router()
    yield


# The server binds 0.0.0.0 (Tailscale + loopback are the intended ingress),
# which also exposes the port on any LAN the host joins. There is no auth
# layer — Tailscale IS the auth — so the app itself refuses clients outside
# the trusted source ranges (codex review 2026-07-09 P1). Loopback covers
# dev, tests, and `tailscale serve` (which proxies from 127.0.0.1); the CGNAT
# and ULA ranges cover direct tailnet connections over v4/v6.
TRUSTED_CLIENTS_DEFAULT = (
    "127.0.0.0/8",
    "::1/128",
    "100.64.0.0/10",          # Tailscale CGNAT (IPv4 tailnet addresses)
    "fd7a:115c:a1e0::/48",    # Tailscale ULA (IPv6 tailnet addresses)
)


def _trusted_networks():
    """Trusted client CIDRs: WELLNESS_TRUSTED_CLIENTS (comma-separated)
    REPLACES the default set; the single value "*" disables the guard
    entirely. Invalid CIDRs fail loudly at startup — a silently-ignored typo
    here would either lock every client out or quietly open the door."""
    raw = os.environ.get("WELLNESS_TRUSTED_CLIENTS", "").strip()
    if raw == "*":
        return None  # guard disabled
    cidrs = ([c.strip() for c in raw.split(",") if c.strip()]
             if raw else TRUSTED_CLIENTS_DEFAULT)
    return [ipaddress.ip_network(c) for c in cidrs]


class ClientGuardMiddleware:
    """Reject HTTP requests whose source address is outside the trusted
    ranges (403). A missing or non-IP `scope["client"]` — the synthetic
    "testclient" of Starlette's TestClient, or ASGI servers that omit the
    field — passes: real uvicorn always supplies the peer IP, so the guard
    binds exactly to real network exposure."""

    def __init__(self, app, networks):
        self.app = app
        self.networks = networks

    async def __call__(self, scope, receive, send):
        if self.networks is not None and scope["type"] == "http":
            client = scope.get("client")
            if client:
                try:
                    ip = ipaddress.ip_address(client[0])
                except ValueError:
                    ip = None  # synthetic client (tests) — not a network peer
                if ip is not None and not any(ip in n for n in self.networks):
                    logger.warning("Rejected untrusted client %s", client[0])
                    await send({
                        "type": "http.response.start", "status": 403,
                        "headers": [(b"content-type", b"application/json")],
                    })
                    await send({
                        "type": "http.response.body",
                        "body": b'{"detail":"Client address not trusted"}',
                    })
                    return
        await self.app(scope, receive, send)


CLIENT_ZONE_HEADER = b"x-client-zone"
CLIENT_OFFSET_HEADER = b"x-client-offset-min"


def _read_client_clock(scope):
    """The (zone_id, offset_min) a request reports, or None.

    BOTH headers or neither: an id without an offset cannot be cross-checked
    and an offset without an id carries no DST rules, so a half-reported clock
    is treated as no clock at all. Nothing beyond "the offset is an integer" is
    checked here — the storage rules live in `modules.garmin`, one authority.
    """
    zone_id = offset = None
    for name, value in scope.get("headers", ()):
        if name == CLIENT_ZONE_HEADER:
            zone_id = value
        elif name == CLIENT_OFFSET_HEADER:
            offset = value
    if zone_id is None or offset is None:
        return None
    try:
        return zone_id.decode("latin-1"), int(offset.decode("latin-1"))
    except (UnicodeDecodeError, ValueError):
        return None


class ClientClockMiddleware:
    """Read the phone's clock off every request; keep the timeline current.

    The Android client sends `X-Client-Zone` (an IANA zone id) and
    `X-Client-Offset-Min` on every request; the PWA deliberately sends
    neither, because a laptop at home is not where the watch is. See
    docs/ARCHITECTURE.md "Device clock".

    The COMPLETE pair is validated first, through `parse_client_clock` — the
    one authority, shared with the recorder. That sharing is the point: a
    clock good enough to move a handler's calendar date is exactly the clock
    good enough to store, so a real zone id carrying a nonsense offset cannot
    shift the sleep ledger's `today` while leaving no row to explain it.

    Two effects follow, both of which must be invisible when they fail:

    1. `request.state.client_zone` is set BEFORE the handler runs, so a
       handler that needs the device's calendar date (the sleep ledger's
       `today`) can have it. A request that reported no clock, or an
       unacceptable one, leaves the key ABSENT — a handler reads "no device
       zone" and falls back to the server's own date.
    2. After the response, the pair is handed to `record_client_zone` in a
       worker thread. That call is a dict lookup unless the zone actually
       changed, and it never raises; doing it after the response means even
       the write on a travel day costs the client nothing.

    A plain ASGI middleware rather than `BaseHTTPMiddleware`, matching the two
    that already wrap this app: it needs the raw scope and nothing else, and
    the file's static handlers stream files that BaseHTTPMiddleware would
    needlessly wrap. Every exception is swallowed — a request must never fail
    over a header it does not depend on.
    """

    def __init__(self, app, zone_db_path):
        self.app = app
        # None when the garmin module is disabled: state is still published,
        # nothing is recorded (there is no table to record into).
        self.zone_db_path = zone_db_path

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        clock, zone = None, None
        try:
            reported = _read_client_clock(scope)
            if reported is not None:
                zone = parse_client_clock(*reported)
                if zone is not None:
                    clock = reported
        except Exception:
            logger.debug("Unreadable client clock headers", exc_info=True)
        if zone is not None:
            # Starlette's `request.state` is a view over scope["state"], so a
            # key set here is what the handler reads. Only an ACCEPTED clock
            # gets one, so publication and persistence can never disagree.
            scope.setdefault("state", {})["client_zone"] = zone

        await self.app(scope, receive, send)

        if clock is not None and self.zone_db_path is not None:
            try:
                await asyncio.to_thread(
                    record_client_zone, self.zone_db_path,
                    clock[0], clock[1], datetime.now(timezone.utc))
            except Exception:
                logger.warning("Client clock recording failed", exc_info=True)


class StripPrefixMiddleware:
    """ASGI middleware that strips BASE_PATH prefix from incoming requests.

    Frontend assets use absolute paths with the prefix (e.g. /wellness/api/journal/sync)
    because that's the URL the browser sees via Tailscale. This middleware
    strips the prefix so backend routes can stay at root (e.g. /api/journal/sync).

    This serves two purposes:
    1. Direct access (localhost:9000/wellness/...) works for local dev/testing
       without needing Tailscale.
    2. Tailscale `serve --set-path /wellness` already strips the prefix, so
       requests arriving without it pass through unchanged.
    """
    def __init__(self, app, prefix: str):
        self.app = app
        self.prefix = prefix

    async def __call__(self, scope, receive, send):
        if scope["type"] in ("http", "websocket"):
            path = scope.get("path", "")
            if path.startswith(self.prefix):
                scope = dict(scope, path=path[len(self.prefix):] or "/")
        await self.app(scope, receive, send)


# ==================== Static File Serving ====================
# Backend routes stay at root. The StripPrefixMiddleware handles stripping
# /wellness from incoming requests, so the app works both directly and behind
# Tailscale serve --set-path. These handlers read only module-level state
# (PUBLIC_DIR, SERVER_VERSION, BASE_PATH), so they live on a shared router that
# every app built by create_app() mounts.


def _safe_static_file(subdir: str, file_path: str) -> Path:
    """Resolve PUBLIC_DIR/<subdir>/<file_path>, rejecting path traversal.

    The `{file_path:path}` route parameter is untrusted: a non-normalizing HTTP
    client can send `../` segments to escape the public directory. We resolve the
    candidate and require it to stay within PUBLIC_DIR/<subdir> and be a regular
    file. Returns the resolved Path on success; raises HTTPException(404)
    otherwise (404 rather than 403 so the endpoint doesn't reveal whether a path
    outside the root exists).
    """
    base = (PUBLIC_DIR / subdir).resolve()
    try:
        candidate = (base / file_path).resolve()
    except (OSError, RuntimeError, ValueError):
        raise HTTPException(status_code=404, detail="Not found")
    if not candidate.is_relative_to(base) or not candidate.is_file():
        raise HTTPException(status_code=404, detail="Not found")
    return candidate


def _app_shell_urls() -> list:
    """Build the service worker's precache list by walking PUBLIC_DIR.

    Generated at serve time so a newly added JS module/component or vendored
    library under public/js/ is precached automatically — there is no
    hand-maintained list in sw.js to drift out of sync. (Drift previously
    dropped coach/last-performance.js from the precache, breaking Coach offline
    after every deploy.) Returns BASE_PATH-prefixed URLs; injected into sw.js as
    a JSON array literal in place of the $APP_SHELL_URLS$ placeholder.
    """
    urls = [
        f"{BASE_PATH}/",
        f"{BASE_PATH}/styles.css",
        f"{BASE_PATH}/manifest.json",
        f"{BASE_PATH}/version.json",
    ]
    fonts_dir = PUBLIC_DIR / "fonts"
    if fonts_dir.is_dir():
        for font in sorted(fonts_dir.glob("*.woff2")):
            urls.append(f"{BASE_PATH}/fonts/{font.name}")
    js_dir = PUBLIC_DIR / "js"
    if js_dir.is_dir():
        for js_file in sorted(js_dir.rglob("*.js")):
            rel = js_file.relative_to(js_dir).as_posix()
            urls.append(f"{BASE_PATH}/js/{rel}")
    return urls


static_router = APIRouter()


@static_router.get("/")
def serve_root():
    """Serve the main index.html with cache-busting version injected."""
    index_path = PUBLIC_DIR / "index.html"
    if not index_path.exists():
        raise HTTPException(status_code=404, detail="index.html not found")

    html = index_path.read_text()
    html = html.replace(f'href="{BASE_PATH}/styles.css"', f'href="{BASE_PATH}/styles.css?v={SERVER_VERSION}"')
    html = html.replace(f'src="{BASE_PATH}/js/app.js"', f'src="{BASE_PATH}/js/app.js?v={SERVER_VERSION}"')

    return HTMLResponse(
        content=html,
        headers={"Cache-Control": "no-cache, must-revalidate"}
    )


@static_router.get("/styles.css")
def serve_css():
    """Serve the stylesheet."""
    css_path = PUBLIC_DIR / "styles.css"
    if css_path.exists():
        return FileResponse(
            css_path,
            media_type="text/css",
            headers={"Cache-Control": "no-cache, must-revalidate"}
        )
    raise HTTPException(status_code=404, detail="styles.css not found")


@static_router.get("/js/{file_path:path}")
def serve_js(file_path: str):
    """Serve JavaScript files."""
    return FileResponse(
        _safe_static_file("js", file_path),
        media_type="application/javascript",
        headers={"Cache-Control": "no-cache, must-revalidate"}
    )


@static_router.get("/manifest.json")
def serve_manifest():
    """Serve the PWA manifest."""
    manifest_path = PUBLIC_DIR / "manifest.json"
    if manifest_path.exists():
        return FileResponse(
            manifest_path,
            media_type="application/manifest+json",
            headers={"Cache-Control": "no-cache, must-revalidate"}
        )
    raise HTTPException(status_code=404, detail="manifest.json not found")


@static_router.get("/version.json")
def serve_version():
    """Serve the build version stamp (written by pre-commit hook)."""
    version_path = PUBLIC_DIR / "version.json"
    if version_path.exists():
        return FileResponse(
            version_path,
            media_type="application/json",
            headers={"Cache-Control": "no-cache, must-revalidate"}
        )
    raise HTTPException(status_code=404, detail="version.json not found")


@static_router.get("/sw.js")
def serve_sw():
    """Serve the service worker with version injected for cache invalidation."""
    sw_path = PUBLIC_DIR / "sw.js"
    if not sw_path.exists():
        raise HTTPException(status_code=404, detail="sw.js not found")

    content = sw_path.read_text()
    content = content.replace("$SERVER_VERSION$", SERVER_VERSION)
    content = content.replace("$APP_SHELL_URLS$", json.dumps(_app_shell_urls()))
    content = content.replace("$BASE_PATH$", BASE_PATH)

    return Response(
        content=content,
        media_type="application/javascript",
        headers={
            "Cache-Control": "no-cache, must-revalidate",
            "Service-Worker-Allowed": f"{BASE_PATH}/"
        }
    )


@static_router.get("/fonts/{file_path:path}")
def serve_fonts(file_path: str):
    """Serve font files."""
    return FileResponse(
        _safe_static_file("fonts", file_path),
        media_type="font/woff2",
        headers={"Cache-Control": "public, max-age=31536000, immutable"}
    )


@static_router.get("/icons/{file_path:path}")
def serve_icons(file_path: str):
    """Serve icon files."""
    icon_path = _safe_static_file("icons", file_path)
    media_type = "image/png"
    if icon_path.suffix == ".svg":
        media_type = "image/svg+xml"
    elif icon_path.suffix == ".ico":
        media_type = "image/x-icon"
    return FileResponse(
        icon_path,
        media_type=media_type,
        headers={"Cache-Control": "public, max-age=31536000, immutable"}
    )


# ==================== App Factory ====================


def create_app(db_path_overrides=None):
    """Build a fully-wired Wellness ASGI app.

    Each enabled module declares its router factory as "module.path:function" in
    config; a factory for a DB-owning module (has "db_env") takes a db_path and
    returns an APIRouter whose handlers capture that path (R2 — no module-global
    DB path). A DB-LESS module (no "db_env", e.g. trends) gets its factory
    called with no argument and resolves its own read-only sources via config
    helpers. Adding a module is a config-only change.

    ``db_path_overrides`` maps a module id
("journal"/"coach"/"analysis"/"hr"/"garmin")
    to a DB path that supersedes the configured one. Production calls
    ``create_app()`` with no overrides; tests pass per-test temp paths so each
    test gets a fully isolated app+DB without poking module globals. (DB-less
    modules follow the owners' env vars, so they need no override entry.)
    """
    shutdown_hooks = []

    def register_shutdown(hook):
        shutdown_hooks.append(hook)

    @asynccontextmanager
    async def app_lifespan(app):
        # Module routers initialize their own databases in create_router()
        try:
            yield
        finally:
            for hook in reversed(shutdown_hooks):
                try:
                    res = hook()
                    if asyncio.iscoroutine(res):
                        await res
                except Exception:
                    logger.warning("Module shutdown hook failed", exc_info=True)

    inner_app = FastAPI(title="Wellness", lifespan=app_lifespan)

    # The PWA is same-origin and the native client sends no Origin header, so
    # no cross-origin access is needed at all — the old wildcard let any page
    # in a browser on a tailnet/LAN device read and write the API (codex
    # review 2026-07-09 P1). CORS is only enabled when a deployment
    # explicitly allowlists origins.
    cors_origins = [o.strip() for o in
                    os.environ.get("WELLNESS_CORS_ORIGINS", "").split(",")
                    if o.strip()]
    if cors_origins:
        inner_app.add_middleware(
            CORSMiddleware,
            allow_origins=cors_origins,
            allow_methods=["*"],
            allow_headers=["*"],
        )

    overrides = db_path_overrides or {}
    all_db_paths = {
        m["id"]: overrides.get(m["id"], get_db_path(m))
        for m in MODULES if "db_env" in m
    }
    enabled_modules = get_enabled_modules()
    resolved_db_paths = {}
    for module in enabled_modules:
        module_path, factory_name = module["router_factory"].split(":")
        create_router = getattr(importlib.import_module(module_path), factory_name)
        if "db_env" in module:
            db_path = all_db_paths[module["id"]]
            resolved_db_paths[module["id"]] = db_path
            if module["id"] == "assistant":
                router = create_router(
                    db_path,
                    coach_db_path=all_db_paths["coach"],
                    journal_db_path=all_db_paths["journal"],
                    hr_db_path=all_db_paths["hr"],
                    register_shutdown=register_shutdown,
                )
            else:
                router = create_router(db_path)
        else:
            router = create_router()  # DB-less module resolves its own sources
        inner_app.include_router(router, prefix=module["api_prefix"])

    @inner_app.get("/api/modules")
    def list_modules(client: str | None = None):
        """Return list of enabled modules for the requesting frontend.

        Headless modules (API-only, no tab — e.g. hr, garmin) are always
        filtered out. Modules with `pwa: False` (e.g. assistant) are omitted on
        the default PWA projection (`GET /api/modules`, protecting pre-deploy
        cached PWA bundles) and included for `GET /api/modules?client=android`.
        """
        include_non_pwa = (client == "android")
        return JSONResponse(content=[
            {"id": m["id"], "name": m["name"], "icon": m["icon"], "color": m["color"]}
            for m in enabled_modules
            if not m.get("headless") and (include_non_pwa or m.get("pwa", True))
        ])

    inner_app.include_router(static_router)

    # Outermost first: reject untrusted peers, THEN read their clock (an
    # address the app refuses must not get to write a timeline row), then
    # strip the Tailscale path prefix, then route. The clock middleware takes
    # the very path the garmin module was built with, overrides included, so
    # the writer and the module can never resolve different files.
    return ClientGuardMiddleware(
        ClientClockMiddleware(
            StripPrefixMiddleware(inner_app, BASE_PATH),
            resolved_db_paths.get("garmin")),
        _trusted_networks())


if __name__ == "__main__":
    import argparse
    import uvicorn

    parser = argparse.ArgumentParser(description="Wellness Server")
    parser.add_argument("--port", type=int, default=9000, help="Port number (default: 9000)")
    args = parser.parse_args()

    # Build the app inside the entrypoint, not at import time, so that importing
    # `server` is side-effect-free. create_app() runs every module's migrations
    # and the analysis stale-report recovery (which marks any in-flight report
    # failed); those belong to an actual server start, not to a stray `import
    # server` from a test or CLI tool. Prod (systemd unit + server.sh) and dev
    # both launch through this path: `python src/server.py --port N`.
    uvicorn.run(create_app(), host="0.0.0.0", port=args.port)
