"""Built-in starter definitions and config-starter merging for Assistant.

All built-in starter templates are generic workflow instructions safe for
public version control. Operator-specific starter overrides live outside the
repository in `$XDG_CONFIG_HOME/wellness/assistant.json`.
"""
from __future__ import annotations

from typing import Any

BUILTIN_STARTERS: tuple[dict[str, Any], ...] = (
    {
        "id": "move_workout",
        "label": "Move workout",
        "description": "Move an unworked scheduled workout to a free date",
        "icon": "calendar",
        "requires_input": True,
        "placeholder": "e.g., Move tomorrow's strength session to Saturday",
        "prompt_template": (
            "Workflow: Single-workout reschedule.\n"
            "1. Inspect the relevant schedule window in `coach-localdb` using explicit "
            "`YYYY-MM-DD` date bounds (`get_workout_plan`, `get_workout_logs`) and check "
            "any relevant `plans/*.md` schedule notes.\n"
            "2. Verify that `from_date` has an unworked scheduled workout plan (no "
            "plan-linked logs; off-plan `extra_zone2` logs do not block moves) and that "
            "`to_date` is free (no scheduled workout plan).\n"
            "3. Strictly propose a single `move_workout_plan(from_date, to_date)` move — "
            "never cascade subsequent workout days. If `to_date` already has a scheduled "
            "workout plan, report the conflict clearly and ask how to proceed (propose "
            "`swap=true` only when the user explicitly asked to swap two days).\n"
            "4. State the exact proposed change (including any `plans/*.md` date update) "
            "and end your response with a blank line followed by `[proposal]` at column 0."
        ),
    },
    {
        "id": "edit_plan",
        "label": "Edit plan",
        "description": "Adjust exercises, sets, loads, or swap movements in a plan",
        "icon": "edit",
        "requires_input": True,
        "placeholder": "e.g., Swap barbell bench for dumbbell bench today",
        "prompt_template": (
            "Workflow: Targeted workout plan edit.\n"
            "1. Inspect the target date(s) in `coach-localdb` (`get_workout_plan`, "
            "`get_workout_logs`) with explicit `YYYY-MM-DD` dates and check relevant "
            "`plans/*.md` files.\n"
            "2. On any date that already has logged sets, NEVER rename "
            "(`update_exercise(name=...)`), `remove_exercise`, or `remove_block` an "
            "exercise with logged sets: instead cap `target_sets` on the partially-"
            "completed exercise to its completed sets and `add_exercise` a distinct "
            "`exercise_key` for the remaining sets.\n"
            "3. Prefer targeted in-place edits (`update_exercise`, `add_exercise`, "
            "`update_block`, `update_plan_metadata`) over rebuilding a whole day.\n"
            "4. Present the exact proposed updates to `coach.db` and any affected "
            "`plans/*.md` files, ending with a blank line followed by `[proposal]` at "
            "column 0."
        ),
    },
    {
        "id": "workout_feedback",
        "label": "Workout feedback",
        "description": "Review your latest completed workout across Coach, HR strap, Garmin, and Journal",
        "icon": "activity",
        "requires_input": False,
        "placeholder": "Optional note or focus question",
        "prompt_template": (
            "Workflow: Post-workout feedback.\n"
            "1. If `garmy-localdb` tools are available, run its synchronous sync tool "
            "first and explicitly report the latest `sync_status.synced_at` timestamp "
            "plus any sync failure, cooldown, or unconfigured state so stale metrics "
            "are never presented as current.\n"
            "2. Query `coach-localdb` (`get_workout_logs`, `get_workout_plan`) with "
            "explicit `YYYY-MM-DD` bounds around today to identify the target completed "
            "session.\n"
            "3. Check `hr-localdb` `list_sessions` matching the workout date (using "
            "`exercise_key` when disambiguating multi-ride guided captures) and review "
            "relevant Garmin recovery/activity metrics and recent `journal-localdb` "
            "entries.\n"
            "4. Deliver concise, actionable coaching feedback using `[ok]`, `[watch]`, "
            "and `[act]` status markers. Do not append `[proposal]` unless you are "
            "proposing a concrete workout-plan change awaiting confirmation."
        ),
    },
    {
        "id": "progression",
        "label": "Progression",
        "description": "Review recent performance and propose next-session or next-week progressions",
        "icon": "trending-up",
        "requires_input": False,
        "placeholder": "Optional focus block, lift, or constraint",
        "prompt_template": (
            "Workflow: Workout progression.\n"
            "1. If a `progression` skill is available in the workspace, activate and "
            "follow it; otherwise analyze recent Coach training history (`get_workout_logs`, "
            "`get_workout_plan`), recovery context, and `plans/*.md` program files.\n"
            "2. Formulate clear, concrete progression recommendations (loads, reps, sets, "
            "or block adjustments) for upcoming scheduled workouts and `plans/*.md`.\n"
            "3. Present the proposed changes clearly so we can iterate or apply them, "
            "ending concrete write proposals with a blank line followed by `[proposal]` "
            "at column 0."
        ),
    },
)


def merge_starters(custom_starters: list[dict[str, Any]] | None) -> list[dict[str, Any]]:
    """Merge config `starters` with `BUILTIN_STARTERS`.

    Entries in `custom_starters` with a matching built-in `id` override that
    built-in in place; new IDs prepend ahead of built-ins in config order.
    """
    if not custom_starters:
        return [dict(s) for s in BUILTIN_STARTERS]

    builtin_by_id = {s["id"]: dict(s) for s in BUILTIN_STARTERS}
    overrides: dict[str, dict[str, Any]] = {}
    prepended: list[dict[str, Any]] = []
    seen_new: set[str] = set()

    for entry in custom_starters:
        sid = entry["id"]
        if sid in builtin_by_id:
            merged = {**builtin_by_id[sid], **entry}
            overrides[sid] = merged
        elif sid not in seen_new:
            seen_new.add(sid)
            prepended.append(dict(entry))
        else:
            # Duplicate custom ID later in list replaces earlier custom definition
            for idx, existing in enumerate(prepended):
                if existing["id"] == sid:
                    prepended[idx] = dict(entry)
                    break

    result = list(prepended)
    for builtin in BUILTIN_STARTERS:
        sid = builtin["id"]
        result.append(overrides.get(sid, dict(builtin)))
    return result


def serialize_starter_for_wire(starter: dict[str, Any]) -> dict[str, Any]:
    """Assemble wire payload for `GET /api/assistant/starters` (omitting absent optionals)."""
    out: dict[str, Any] = {
        "id": starter["id"],
        "label": starter["label"],
        "description": starter["description"],
        "requires_input": bool(starter["requires_input"]),
    }
    icon = starter.get("icon")
    if icon:
        out["icon"] = icon
    placeholder = starter.get("placeholder")
    if placeholder:
        out["placeholder"] = placeholder
    return out
