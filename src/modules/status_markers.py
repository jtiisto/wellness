"""Shared status-marker normalization across LLM report/session surfaces.

Both Analysis and Assistant normalize colored emoji markers written by AI CLIs
into the neutral wire vocabulary (`[ok]`, `[watch]`, `[act]`) at read time,
preserving stored markdown verbatim in SQLite.
"""
import re

STATUS_MARKER_WORD = r"(?:OK|RED|YELLOW|GREEN|PASS|FAIL)"

STATUS_MARKER_TOKENS = {
    "✅": "[ok]",
    "🟡": "[watch]",
    "⚠": "[watch]",
    "🔴": "[act]",
}

# Spelled as a regex escape rather than pasted in, because the character is
# invisible in source: the emoji variation selector, which is what makes ⚠ and
# ⚠️ the one marker they read as.
_VARIATION_SELECTOR = "\\ufe0f"

STATUS_MARKER_RE = re.compile(
    rf"(?:\b{STATUS_MARKER_WORD}\s+)?"
    rf"({'|'.join(STATUS_MARKER_TOKENS)}){_VARIATION_SELECTOR}?"
    rf"(?:\s+{STATUS_MARKER_WORD}\b)?",
    re.IGNORECASE,
)


def normalize_status_markers(markdown: str | None) -> str | None:
    """Rewrite legacy status markers in a response body into the wire's tokens.

    Pure, and applied at *read* time only — the stored row keeps whatever the
    CLI wrote, so the mapping stays revisable and no row is ever rewritten in
    place. Anything unrecognized passes through verbatim.
    """
    if not markdown:
        return markdown
    return STATUS_MARKER_RE.sub(lambda m: STATUS_MARKER_TOKENS[m.group(1)], markdown)
