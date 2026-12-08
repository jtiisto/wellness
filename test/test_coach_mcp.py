"""Tests for Coach MCP server tools and helpers."""

import os
import subprocess
import sys
import sqlite3
from datetime import date, timedelta
from pathlib import Path

import pytest

from coach_mcp.config import MCPConfig
from coach_mcp.server import (
    DatabaseManager,
    SQLiteConnection,
    _ensure_exercise_ids,
    _is_bodyweight_or_band,
    _needs_transform,
    _transform_block_plan,
    _transform_block_to_exercises,
    create_mcp_server,
)
from mcp_tools import extract_tools, list_tools


# ==================== Phase 3: shared-package import boundary ====================


@pytest.mark.unit
class TestMcpSrcBootstrap:
    """P3-1: importing the coach_mcp package must put src/ on sys.path so the
    shared `modules.*` domain code resolves — including in the REAL MCP process
    (python -m coach_mcp, cwd=mcp_servers, src/ not otherwise on the path).

    Runs in a subprocess with PYTHONPATH cleared so it can't lean on pytest's
    conftest path setup; this is what actually proves the bootstrap works."""

    def test_importing_package_makes_modules_importable(self):
        repo_root = Path(__file__).resolve().parents[1]
        mcp_dir = repo_root / "mcp_servers"
        env = {**os.environ, "PYTHONPATH": ""}  # mimic the bare MCP launch env
        result = subprocess.run(
            [sys.executable, "-c",
             "import coach_mcp; import modules.db as d; print('OK', bool(d.run_migrations))"],
            cwd=str(mcp_dir), env=env, capture_output=True, text=True,
        )
        assert result.returncode == 0, f"stderr:\n{result.stderr}"
        assert result.stdout.strip().endswith("OK True"), result.stdout


# ==================== Unit 1: Pure Function Unit Tests ====================


@pytest.mark.unit
class TestNeedsTransform:
    """Tests for _needs_transform detection of raw LLM plans."""

    def test_exercise_missing_id_only_no_transform(self):
        """A formed exercise missing only `id` does NOT need transformation —
        the id is backfilled separately by _ensure_exercise_ids."""
        plan = {"blocks": [{"exercises": [{"name": "Squat", "type": "strength"}]}]}
        assert _needs_transform(plan) is False

    def test_exercises_missing_type(self):
        plan = {"blocks": [{"exercises": [{"id": "ex_1", "name": "Squat"}]}]}
        assert _needs_transform(plan) is True

    def test_fully_transformed_plan(self):
        plan = {"blocks": [{"exercises": [{"id": "ex_1", "name": "Squat", "type": "strength"}]}]}
        assert _needs_transform(plan) is False

    def test_instruction_block_without_exercises(self):
        plan = {"blocks": [{"instructions": ["Run 30 min zone 2"], "block_type": "cardio"}]}
        assert _needs_transform(plan) is True


@pytest.mark.unit
class TestEnsureExerciseIds:
    """Tests for _ensure_exercise_ids idempotent id backfill."""

    def test_assigns_missing_ids(self):
        plan = {"blocks": [{"block_type": "strength", "exercises": [
            {"name": "Squat", "type": "strength"},
            {"name": "Press", "type": "strength"},
        ]}]}
        _ensure_exercise_ids(plan)
        ids = [ex["id"] for ex in plan["blocks"][0]["exercises"]]
        assert ids == ["strength_0_1", "strength_0_2"]

    def test_preserves_existing_ids(self):
        plan = {"blocks": [{"block_type": "strength", "exercises": [
            {"id": "keep_me", "name": "Squat", "type": "strength"},
        ]}]}
        _ensure_exercise_ids(plan)
        assert plan["blocks"][0]["exercises"][0]["id"] == "keep_me"

    def test_idempotent(self):
        plan = {"blocks": [{"block_type": "strength", "exercises": [
            {"name": "Squat", "type": "strength"},
        ]}]}
        _ensure_exercise_ids(plan)
        first = plan["blocks"][0]["exercises"][0]["id"]
        _ensure_exercise_ids(plan)
        assert plan["blocks"][0]["exercises"][0]["id"] == first

    def test_generated_id_avoids_collision(self):
        """A generated id never collides with an id already used in the block."""
        plan = {"blocks": [{"block_type": "strength", "exercises": [
            {"name": "A", "type": "strength"},
            {"id": "strength_0_1", "name": "B", "type": "strength"},
        ]}]}
        _ensure_exercise_ids(plan)
        ids = [ex["id"] for ex in plan["blocks"][0]["exercises"]]
        assert ids[1] == "strength_0_1"
        assert ids[0] != "strength_0_1"
        assert len(set(ids)) == 2


@pytest.mark.unit
class TestIsBodyweightOrBand:
    """Tests for _is_bodyweight_or_band keyword matching."""

    def test_pushup_variations(self):
        assert _is_bodyweight_or_band("Push-ups") is True
        assert _is_bodyweight_or_band("Diamond Pushup") is True

    def test_band_exercise(self):
        assert _is_bodyweight_or_band("Band Pull Apart") is True

    def test_weighted_exercise(self):
        assert _is_bodyweight_or_band("Bench Press") is False


@pytest.mark.unit
class TestInferEquipment:
    """_infer_equipment: 'assisted' outranks bodyweight/machine keywords — the
    logged weight on those moves is machine ASSISTANCE, and Trends scores them
    as body weight minus it (never as an unweighted or machine lift)."""

    def test_assisted_beats_bodyweight_and_machine_keywords(self):
        from coach_mcp.exercise_registry import _infer_equipment
        assert _infer_equipment({"name": "Assisted Pull-Up"}) == "assisted"
        assert _infer_equipment({"name": "Machine Assisted Dips"}) == "assisted"

    def test_explicit_equipment_still_wins(self):
        from coach_mcp.exercise_registry import _infer_equipment
        assert _infer_equipment(
            {"name": "Assisted Dips", "equipment": "machine"}) == "machine"

    def test_non_assisted_names_unaffected(self):
        from coach_mcp.exercise_registry import _infer_equipment
        assert _infer_equipment({"name": "Push-ups"}) == "bodyweight"
        assert _infer_equipment({"name": "KB Swings"}) == "kettlebell"

    def test_unassisted_is_not_assisted(self):
        # Word-boundary match: 'unassisted' contains the substring but is the
        # opposite semantics (review F16).
        from coach_mcp.exercise_registry import _infer_equipment
        assert _infer_equipment({"name": "Unassisted Dips"}) != "assisted"
        assert _infer_equipment({"name": "Band-Assisted Pull-Up"}) == "assisted"


@pytest.mark.unit
class TestTransformBlockToExercises:
    """Tests for _transform_block_to_exercises block-level transform."""

    def test_warmup_aggregates_to_checklist(self):
        block = {
            "block_type": "warmup",
            "title": "Warmup",
            "exercises": [
                {"name": "Arm Circles", "reps": 10},
                {"name": "Cat-Cow", "reps": "10 each"},
            ],
        }
        result = _transform_block_to_exercises(block, 0)
        assert len(result) == 1
        ex = result[0]
        assert ex["type"] == "checklist"
        assert ex["id"] == "warmup_0"
        assert "Arm Circles x10" in ex["items"]
        assert "Cat-Cow 10 each" in ex["items"]

    def test_warmup_preserves_preformed_checklist(self):
        """A pre-formed checklist in a warmup block keeps its `items` and
        metadata — it is not rebuilt from the exercise name."""
        block = {
            "block_type": "warmup",
            "title": "Warmup",
            "exercises": [{
                "name": "The Stability Start",
                "type": "checklist",
                "canonical_slug": "the_stability_start",
                "items": ["Cat-Cow x10", "Bird-Dog 5/side", "Dead Bug x10"],
            }],
        }
        result = _transform_block_to_exercises(block, 0)
        assert len(result) == 1
        ex = result[0]
        assert ex["type"] == "checklist"
        assert ex["items"] == ["Cat-Cow x10", "Bird-Dog 5/side", "Dead Bug x10"]
        assert ex["canonical_slug"] == "the_stability_start"

    def test_warmup_mixed_preformed_and_raw(self):
        """A warmup block mixing a pre-formed checklist with raw movements
        preserves the checklist and aggregates only the raw movements."""
        block = {
            "block_type": "warmup",
            "title": "Warmup",
            "exercises": [
                {"name": "Mobility", "type": "checklist", "items": ["Cat-Cow x10"]},
                {"name": "Arm Circles", "reps": 10},
                {"name": "Leg Swings", "reps": "8/side"},
            ],
        }
        result = _transform_block_to_exercises(block, 0)
        assert len(result) == 2
        assert result[0]["items"] == ["Cat-Cow x10"]
        assert result[1]["type"] == "checklist"
        assert result[1]["items"] == ["Arm Circles x10", "Leg Swings 8/side"]

    def test_strength_preserves_preformed_fields(self):
        """A formed strength exercise (missing only `id`) keeps target_sets/
        target_reps/canonical_slug/guidance_note through the transform."""
        block = {
            "block_type": "strength",
            "title": "Main",
            "exercises": [{
                "name": "Back Squat",
                "type": "strength",
                "target_sets": 5,
                "target_reps": "5",
                "canonical_slug": "back_squat",
                "guidance_note": "Belt on top sets",
            }],
        }
        result = _transform_block_to_exercises(block, 0)
        ex = result[0]
        assert ex["target_sets"] == 5
        assert ex["target_reps"] == "5"
        assert ex["canonical_slug"] == "back_squat"
        assert ex["guidance_note"] == "Belt on top sets"

    def test_strength_sets_and_reps(self):
        block = {
            "block_type": "strength",
            "title": "Main Lifts",
            "rest_guidance": "Rest 2 min",
            "exercises": [
                {"name": "Bench Press", "sets": 4, "reps": "6-8"},
            ],
        }
        result = _transform_block_to_exercises(block, 1)
        assert len(result) == 1
        ex = result[0]
        assert ex["type"] == "strength"
        assert ex["id"] == "strength_1_1"
        assert ex["target_sets"] == 4
        assert ex["target_reps"] == "6-8"
        # Block-level rest_guidance is not folded into the exercise note; with
        # no exercise-specific cues, guidance_note is absent entirely.
        assert "guidance_note" not in ex

    def test_block_rest_guidance_not_copied_to_exercise_note(self):
        """Block-level rest_guidance stays on the block — exercise notes carry
        only the free-form `notes` cue (tempo / RPE / load are structured fields)."""
        block = {
            "block_type": "strength",
            "title": "Main Lifts",
            "rest_guidance": "Rest 2 min",
            "exercises": [
                {"name": "Bench Press", "sets": 4, "reps": "6-8",
                 "notes": "Pause at chest"},
            ],
        }
        result = _transform_block_to_exercises(block, 1)
        ex = result[0]
        assert ex["guidance_note"] == "Pause at chest"
        assert "Rest 2 min" not in ex["guidance_note"]

    def test_circuit_block_type(self):
        block = {
            "block_type": "circuit",
            "title": "Finisher",
            "exercises": [{"name": "KB Swing", "reps": 15}],
        }
        result = _transform_block_to_exercises(block, 2)
        assert result[0]["type"] == "circuit"

    def test_bodyweight_hides_weight(self):
        block = {
            "block_type": "strength",
            "title": "Bodyweight",
            "exercises": [{"name": "Push-ups", "sets": 3, "reps": 15}],
        }
        result = _transform_block_to_exercises(block, 0)
        assert result[0]["hide_weight"] is True

    def test_explicit_equipment_bodyweight_hides_weight(self):
        block = {
            "block_type": "strength",
            "title": "Core",
            "exercises": [{"name": "Custom Move", "equipment": "bodyweight", "sets": 3, "reps": 10}],
        }
        result = _transform_block_to_exercises(block, 0)
        assert result[0]["hide_weight"] is True

    def test_instruction_block_duration(self):
        block = {
            "block_type": "cardio",
            "title": "Zone 2 Cardio",
            "duration_min": 30,
            "instructions": ["Keep HR 130-145", "Easy pace"],
        }
        result = _transform_block_to_exercises(block, 3)
        assert len(result) == 1
        ex = result[0]
        assert ex["type"] == "duration"
        assert ex["target_duration_min"] == 30
        assert "Keep HR 130-145" in ex["guidance_note"]

    def test_instruction_block_vo2max_interval(self):
        block = {
            "block_type": "cardio",
            "title": "VO2 Max",
            "duration_min": 20,
            "instructions": ["4x4 min HARD intervals", "VO2 effort"],
        }
        result = _transform_block_to_exercises(block, 0)
        ex = result[0]
        assert ex["type"] == "interval"
        assert ex["name"] == "VO2 Max Intervals"
        # Without block-level structured fields, only target_duration_min is set
        assert "rounds" not in ex
        assert "work_duration_sec" not in ex
        assert "rest_duration_sec" not in ex

    def test_instruction_block_structured_timing_stays_off_exercise(self):
        """Block-level rounds/work/rest are NOT copied onto the synthesized
        exercise; they remain block-level (see _transform_block_plan)."""
        block = {
            "block_type": "cardio",
            "title": "VO2 Max",
            "duration_min": 20,
            "rounds": 4,
            "work_duration_sec": 180,
            "rest_duration_sec": 120,
            "instructions": ["4 x (3 min HARD / 2 min easy)", "HR 160-175"],
        }
        result = _transform_block_to_exercises(block, 0)
        ex = result[0]
        assert ex["type"] == "interval"
        assert ex["target_duration_min"] == 20
        assert "rounds" not in ex
        assert "work_duration_sec" not in ex
        assert "rest_duration_sec" not in ex

    def test_superset_group_passes_through(self):
        """superset_group on input exercises is preserved in transform."""
        block = {
            "block_type": "strength",
            "title": "Antagonist",
            "exercises": [
                {"name": "Bench Press", "sets": 3, "reps": "8", "superset_group": "A"},
                {"name": "Bent Row", "sets": 3, "reps": "8", "superset_group": "A"},
                {"name": "Plank", "sets": 3, "reps": "30s"},
            ],
        }
        result = _transform_block_to_exercises(block, 0)
        assert result[0]["superset_group"] == "A"
        assert result[1]["superset_group"] == "A"
        assert "superset_group" not in result[2]


@pytest.mark.unit
class TestTransformBlockPlan:
    """Tests for _transform_block_plan full plan transform."""

    def test_full_plan_transform(self):
        raw = {
            "theme": "Upper Body",
            "location": "Gym",
            "phase": "Building",
            "total_duration_min": 60,
            "blocks": [
                {
                    "block_type": "warmup",
                    "title": "Warmup",
                    "exercises": [{"name": "Arm Circles", "reps": 10}],
                },
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [{"name": "Bench Press", "sets": 4, "reps": "6-8"}],
                },
            ],
        }
        result = _transform_block_plan(raw)
        assert result["day_name"] == "Upper Body"
        assert result["location"] == "Gym"
        assert result["phase"] == "Building"
        assert len(result["blocks"]) == 2
        # Warmup block has checklist exercise
        assert result["blocks"][0]["exercises"][0]["type"] == "checklist"
        # Strength block has strength exercise
        assert result["blocks"][1]["exercises"][0]["type"] == "strength"

    def test_theme_maps_to_day_name(self):
        raw = {
            "theme": "Lower Body Power",
            "blocks": [],
        }
        result = _transform_block_plan(raw)
        assert result["day_name"] == "Lower Body Power"
        # day_name not in raw, so theme is used
        assert "theme" not in result

    def test_transformed_cardio_passes_through(self):
        """Already-transformed cardio block survives re-ingest unchanged.

        Mixed plan: raw warmup + transformed Zone 2 cardio. Without idempotency
        the cardio block would route through the strength branch and lose
        type=duration / target_duration_min.
        """
        raw = {
            "theme": "Cardio Day",
            "blocks": [
                {
                    "block_type": "warmup",
                    "title": "Warmup",
                    "exercises": [{"name": "Arm Circles", "reps": 10}],
                },
                {
                    "block_type": "cardio",
                    "title": "Zone 2",
                    "duration_min": 15,
                    "exercises": [
                        {
                            "id": "cardio_1_1",
                            "name": "Zone 2 Bike",
                            "type": "duration",
                            "target_duration_min": 15,
                            "guidance_note": "HR 135-148",
                        }
                    ],
                },
            ],
        }
        result = _transform_block_plan(raw)
        cardio_ex = result["blocks"][1]["exercises"][0]
        assert cardio_ex["type"] == "duration"
        assert cardio_ex["target_duration_min"] == 15
        assert cardio_ex["name"] == "Zone 2 Bike"

    def test_transformed_warmup_passes_through(self):
        """Already-transformed warmup checklist survives re-ingest with items intact."""
        raw = {
            "theme": "Mixed",
            "blocks": [
                {
                    "block_type": "warmup",
                    "title": "Warmup",
                    "exercises": [
                        {
                            "id": "warmup_0",
                            "name": "Stability Start",
                            "type": "checklist",
                            "items": ["Cat-Cow x10", "Bird-Dog x5/side", "Glute Bridge x10"],
                        }
                    ],
                },
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [{"name": "Bench Press", "sets": 4, "reps": "6-8"}],
                },
            ],
        }
        result = _transform_block_plan(raw)
        warmup_ex = result["blocks"][0]["exercises"][0]
        assert warmup_ex["type"] == "checklist"
        assert warmup_ex["items"] == ["Cat-Cow x10", "Bird-Dog x5/side", "Glute Bridge x10"]
        assert warmup_ex["name"] == "Stability Start"

    def test_warmup_without_id_passes_through(self):
        """A pre-formed warmup checklist missing only `id` is preserved — its
        items are not collapsed (regression: bugfix_warmup_ingest_field_loss)."""
        raw = {
            "theme": "Mixed",
            "blocks": [
                {
                    "block_type": "warmup",
                    "title": "Warmup",
                    "exercises": [{
                        "name": "The Stability Start",
                        "type": "checklist",
                        "items": ["Cat-Cow x10", "Bird-Dog 5/side", "Dead Bug x10"],
                    }],
                },
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [{"name": "Bench Press", "sets": 4, "reps": "6-8"}],
                },
            ],
        }
        result = _transform_block_plan(raw)
        warmup_ex = result["blocks"][0]["exercises"][0]
        assert warmup_ex["type"] == "checklist"
        assert warmup_ex["items"] == ["Cat-Cow x10", "Bird-Dog 5/side", "Dead Bug x10"]

    def test_strength_without_id_passes_through(self):
        """A formed strength block missing only `id`s passes through with
        target_sets/target_reps/canonical_slug intact."""
        raw = {
            "theme": "Strength Day",
            "blocks": [{
                "block_type": "strength",
                "title": "Main",
                "exercises": [{
                    "name": "Back Squat",
                    "type": "strength",
                    "target_sets": 5,
                    "target_reps": "5",
                    "canonical_slug": "back_squat",
                }],
            }],
        }
        result = _transform_block_plan(raw)
        ex = result["blocks"][0]["exercises"][0]
        assert ex["target_sets"] == 5
        assert ex["target_reps"] == "5"
        assert ex["canonical_slug"] == "back_squat"

    def test_transformed_strength_passes_through(self):
        """Already-transformed strength block keeps target_sets/target_reps/superset_group."""
        raw = {
            "theme": "Mixed",
            "blocks": [
                {
                    "block_type": "cardio",
                    "title": "Zone 2",
                    "duration_min": 30,
                    "instructions": ["Keep HR 130-145"],
                },
                {
                    "block_type": "strength",
                    "title": "Antagonist",
                    "exercises": [
                        {
                            "id": "strength_1_1",
                            "name": "Bench Press",
                            "type": "strength",
                            "target_sets": 4,
                            "target_reps": "6-8",
                            "superset_group": "A",
                        },
                        {
                            "id": "strength_1_2",
                            "name": "Bent Row",
                            "type": "strength",
                            "target_sets": 4,
                            "target_reps": "6-8",
                            "superset_group": "A",
                        },
                    ],
                },
            ],
        }
        result = _transform_block_plan(raw)
        strength_block = result["blocks"][1]["exercises"]
        assert strength_block[0]["target_sets"] == 4
        assert strength_block[0]["target_reps"] == "6-8"
        assert strength_block[0]["superset_group"] == "A"
        assert strength_block[1]["target_sets"] == 4
        assert strength_block[1]["target_reps"] == "6-8"
        assert strength_block[1]["superset_group"] == "A"

    def test_block_level_timing_carried_on_block(self):
        """Interval timing on a cardio instructions block is canonical at the
        block level: it survives on the transformed block, not on the
        synthesized exercise."""
        raw = {
            "theme": "VO2 Day",
            "blocks": [
                {
                    "block_type": "cardio",
                    "title": "VO2 Max",
                    "duration_min": 20,
                    "rounds": 4,
                    "work_duration_sec": 180,
                    "rest_duration_sec": 120,
                    "instructions": ["4 x (3 min HARD / 2 min easy)"],
                },
            ],
        }
        result = _transform_block_plan(raw)
        block = result["blocks"][0]
        assert block["rounds"] == 4
        assert block["work_duration_sec"] == 180
        assert block["rest_duration_sec"] == 120
        ex = block["exercises"][0]
        assert ex["type"] == "interval"
        assert "rounds" not in ex
        assert "work_duration_sec" not in ex
        assert "rest_duration_sec" not in ex


# ==================== Unit 2: Read Tools Integration Tests ====================


@pytest.mark.integration
class TestReadTools:
    """Tests for read-only coach MCP tools against a seeded database."""

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db):
        self.seed = coach_seeded_database
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)

    def test_get_workout_plan_returns_seeded_plans(self):
        today = self.seed["dates"][0]
        yesterday = self.seed["dates"][1]
        result = self.tools["get_workout_plan"](
            start_date=yesterday, end_date=today
        )
        assert len(result) == 2
        dates = [r["date"] for r in result]
        assert today in dates
        assert yesterday in dates

    def test_get_workout_plan_empty_range(self):
        result = self.tools["get_workout_plan"](
            start_date="2099-01-01", end_date="2099-01-31"
        )
        assert result == []

    def test_get_workout_plan_structure(self):
        today = self.seed["dates"][0]
        result = self.tools["get_workout_plan"](
            start_date=today, end_date=today
        )
        assert len(result) == 1
        plan = result[0]["plan"]
        assert "day_name" in plan
        assert "location" in plan
        assert "phase" in plan
        assert "blocks" in plan
        assert len(plan["blocks"]) >= 1
        block = plan["blocks"][0]
        assert "block_type" in block
        assert "exercises" in block

    def test_get_workout_logs_returns_seeded_log(self):
        today = self.seed["dates"][0]
        result = self.tools["get_workout_logs"](
            start_date=today, end_date=today
        )
        assert len(result) == 1
        log = result[0]["log"]
        assert "session_feedback" in log
        assert log["session_feedback"]["general_notes"] == "Good session"
        # Check exercise log is present
        assert "ex_1" in log
        assert log["ex_1"]["sets"][0]["weight"] == 24

    def test_get_workout_logs_empty_range(self):
        result = self.tools["get_workout_logs"](
            start_date="2099-01-01", end_date="2099-01-31"
        )
        assert result == []

    def test_get_workout_summary(self):
        result = self.tools["get_workout_summary"](days=30)
        assert result["planned_workouts"] >= 2
        assert result["completed_workouts"] >= 1
        assert "completion_rate_percent" in result
        assert "exercise_types_in_recent_plans" in result

    def test_get_workout_summary_max_days(self):
        with pytest.raises(ValueError, match="cannot exceed 365"):
            self.tools["get_workout_summary"](days=366)

    def test_get_workout_logs_derives_completion(self):
        today = self.seed["dates"][0]
        result = self.tools["get_workout_logs"](start_date=today, end_date=today)
        log = result[0]["log"]
        # strength ex_1: 3 logged sets vs target 3
        assert log["ex_1"]["attempted"] is True
        assert log["ex_1"]["completed"] is True
        assert log["ex_1"]["progress"] == {"done": 3, "target": 3}
        # duration cardio_1: 16 min >= 15 min target
        assert log["cardio_1"]["completed"] is True
        # checklist warmup_0: both planned items logged
        assert log["warmup_0"]["completed"] is True
        # session rollup: all 3 planned exercises completed
        assert log["session_completion"]["completed"] is True
        assert log["session_completion"]["progress"] == {"done": 3, "target": 3}

    def test_get_workout_summary_reports_full_completion(self):
        result = self.tools["get_workout_summary"](days=30)
        assert "sessions_fully_completed" in result
        assert result["sessions_fully_completed"] >= 1
        assert "full_completion_rate_percent" in result
        # backward-compatible presence count still present
        assert result["completed_workouts"] >= 1

    def test_exercise_logs_has_no_completed_column(self, tmp_coach_db):
        # The legacy exercise-level flag column is dropped; completion is
        # derived. Confirm the column is gone and reads still derive completion.
        import sqlite3
        conn = sqlite3.connect(tmp_coach_db)
        cols = [r[1] for r in conn.execute("PRAGMA table_info(exercise_logs)").fetchall()]
        conn.close()
        assert "completed" not in cols

        today = self.seed["dates"][0]
        result = self.tools["get_workout_logs"](start_date=today, end_date=today)
        log = result[0]["log"]
        assert log["ex_1"]["completed"] is True       # derived from 3/3 sets
        assert log["session_completion"]["completed"] is True

    def test_list_scheduled_dates(self):
        today = self.seed["dates"][0]
        yesterday = self.seed["dates"][1]
        result = self.tools["list_scheduled_dates"](
            start_date=yesterday, end_date=today
        )
        assert today in result
        assert yesterday in result

    def test_list_scheduled_dates_defaults(self):
        # No args should use today..+6 weeks — should not error
        result = self.tools["list_scheduled_dates"]()
        assert isinstance(result, list)


# ==================== Off-plan (extra) sessions ====================


@pytest.mark.integration
class TestOffPlanSessions:
    """An ad-hoc extra session (rest-day Zone 2) must surface as off-plan in
    every read tool and never count toward plan completion."""

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db):
        from seeds import seed_extra_session

        self.seed = coach_seeded_database
        # A rest day: 3 days ago has no plan (seeds cover today + yesterday).
        # Local time, matching the coach_seeded_database convention.
        self.rest_day = (date.today() - timedelta(days=3)).isoformat()

        conn = sqlite3.connect(tmp_coach_db)
        conn.row_factory = sqlite3.Row
        seed_extra_session(conn, date=self.rest_day)
        conn.commit()
        conn.close()

        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)

    def test_summary_reports_extra_separately(self):
        result = self.tools["get_workout_summary"](days=30)
        assert result["extra_sessions"] == 1
        assert self.rest_day in result["extra_session_dates"]
        # The extra session must not inflate plan-based counts: 2 planned
        # (today + yesterday), 1 logged (today's sample_log).
        assert result["planned_workouts"] == 2
        assert result["completed_workouts"] == 1
        assert result["completion_rate_percent"] == 50.0

    def test_logs_carry_off_plan_flags(self):
        result = self.tools["get_workout_logs"](
            start_date=self.rest_day, end_date=self.rest_day
        )
        assert len(result) == 1
        assert result[0]["off_plan"] is True  # day-level wrapper
        entry = result[0]["log"]["extra_zone2"]
        assert entry["off_plan"] is True      # exercise-level flag
        assert entry["duration_min"] == 45
        assert entry["attempted"] is True
        assert entry["completed"] is None     # no target to judge against

    def test_planned_day_has_no_off_plan_flags(self):
        today = self.seed["dates"][0]
        result = self.tools["get_workout_logs"](start_date=today, end_date=today)
        assert "off_plan" not in result[0]
        assert "off_plan" not in result[0]["log"]["cardio_1"]

    def test_exercise_history_includes_extra_marked_off_plan(self):
        result = self.tools["get_exercise_history"](exercise_slug="zone_2")
        assert result["exercise"]["slug"] == "zone_2"
        by_date = {h["date"]: h for h in result["history"]}
        assert self.rest_day in by_date
        assert by_date[self.rest_day]["off_plan"] is True
        assert by_date[self.rest_day]["duration_min"] == 45

    def test_plan_creation_allowed_on_extra_session_date(self, tmp_coach_db):
        """An ad-hoc extra session must not block authoring the FIRST plan for
        that date (the guard is scoped to replacing a plan that has logs)."""
        plan = {
            "day_name": "Late Plan",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [{
                "block_type": "strength",
                "title": "Main",
                "exercises": [{
                    "id": "ex_late", "name": "Late Squat", "type": "strength",
                    "target_sets": 3, "target_reps": "10",
                }],
            }],
        }
        result = self.tools["set_workout_plan"](date=self.rest_day, plan=plan)
        assert result["success"] is True

        # The ad-hoc log survived plan creation untouched.
        conn = sqlite3.connect(tmp_coach_db)
        conn.row_factory = sqlite3.Row
        ex = conn.execute(
            """SELECT el.* FROM exercise_logs el
               JOIN workout_session_logs sl ON sl.id = el.session_log_id
               WHERE sl.date = ? AND el.exercise_key = 'extra_zone2'""",
            (self.rest_day,),
        ).fetchone()
        conn.close()
        assert ex is not None and ex["duration_min"] == 45

    def test_relinked_extra_day_stays_extra(self, tmp_coach_db):
        """A plan authored AFTER the extra session synced relinks the day's
        session_id on the next upload — the extra must stay an extra (not
        become a 'completed planned workout')."""
        plan = {
            "day_name": "Late Plan",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [{
                "block_type": "strength",
                "title": "Main",
                "exercises": [{
                    "id": "ex_late", "name": "Late Squat", "type": "strength",
                    "target_sets": 3, "target_reps": "10",
                }],
            }],
        }
        self.tools["set_workout_plan"](date=self.rest_day, plan=plan)

        # Simulate the sync relink (_store_log's feedback UPDATE sets session_id).
        conn = sqlite3.connect(tmp_coach_db)
        conn.execute(
            """UPDATE workout_session_logs
               SET session_id = (SELECT id FROM workout_sessions WHERE date = ?)
               WHERE date = ?""",
            (self.rest_day, self.rest_day),
        )
        conn.commit()
        conn.close()

        summary = self.tools["get_workout_summary"](days=30)
        assert self.rest_day in summary["extra_session_dates"]
        assert summary["extra_sessions"] == 1
        # Only today's real planned log counts completed — the extra-only
        # relinked day must not.
        assert summary["completed_workouts"] == 1

        logs = self.tools["get_workout_logs"](
            start_date=self.rest_day, end_date=self.rest_day
        )
        assert logs[0]["log"]["extra_zone2"]["off_plan"] is True

    def test_orphaned_planned_log_not_off_plan(self, tmp_coach_db):
        """A log entry whose planned exercise was later removed (exercise_id
        NULL, ordinary key, day HAS a plan) is an orphan — not an extra."""
        today = self.seed["dates"][0]
        conn = sqlite3.connect(tmp_coach_db)
        conn.execute(
            """INSERT INTO exercise_logs
               (session_log_id, exercise_id, exercise_key, duration_min, last_modified)
               SELECT id, NULL, 'removed_ex', 12, '2026-01-01T00:00:00Z'
               FROM workout_session_logs WHERE date = ?""",
            (today,),
        )
        conn.commit()
        conn.close()

        logs = self.tools["get_workout_logs"](start_date=today, end_date=today)
        assert "off_plan" not in logs[0]["log"]["removed_ex"]

        summary = self.tools["get_workout_summary"](days=30)
        assert today not in summary["extra_session_dates"]

    def test_feedback_only_planned_day_counts_completed(self, tmp_coach_db):
        """Presence semantics kept for planned days: session feedback alone
        (no exercise rows) still counts the day as a completed workout."""
        yesterday = self.seed["dates"][1]  # has a plan, no log yet
        conn = sqlite3.connect(tmp_coach_db)
        conn.execute(
            """INSERT INTO workout_session_logs
               (session_id, date, general_notes, last_modified, modified_by)
               SELECT id, ?, 'easy day', '2026-01-01T00:00:00Z', 'test'
               FROM workout_sessions WHERE date = ?""",
            (yesterday, yesterday),
        )
        conn.commit()
        conn.close()

        summary = self.tools["get_workout_summary"](days=30)
        assert summary["completed_workouts"] == 2  # today's log + feedback-only day

    def test_emptied_husk_day_is_not_an_extra_session(self, tmp_coach_db):
        """A rest-day log whose entries were all deleted (empty day row) must
        not count as an extra session."""
        husk_day = (date.today() - timedelta(days=4)).isoformat()  # in-window
        conn = sqlite3.connect(tmp_coach_db)
        conn.execute(
            "INSERT INTO workout_session_logs (session_id, date, last_modified, modified_by) "
            "VALUES (NULL, ?, '2026-01-01T00:00:00Z', 'test')", (husk_day,)
        )
        conn.commit()
        conn.close()

        result = self.tools["get_workout_summary"](days=30)
        assert result["extra_sessions"] == 1  # still only the content-bearing one
        assert husk_day not in result["extra_session_dates"]


# ==================== Unit 3: Write Tools Integration Tests ====================


@pytest.mark.integration
class TestWriteTools:
    """Tests for write coach MCP tools. Uses future dates to avoid seed collisions."""

    FUTURE = "2099-01-15"
    FUTURE2 = "2099-01-16"
    FUTURE3 = "2099-01-17"

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db):
        self.seed = coach_seeded_database
        self.db_path = tmp_coach_db
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)

    def _make_plan(self, **overrides):
        """Build a minimal valid plan dict."""
        plan = {
            "day_name": "Test Plan",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {
                            "id": "test_ex_1",
                            "name": "Test Exercise",
                            "type": "strength",
                            "target_sets": 3,
                            "target_reps": "10",
                        }
                    ],
                }
            ],
        }
        plan.update(overrides)
        return plan

    # --- set_workout_plan ---

    def test_set_workout_plan_creates(self):
        result = self.tools["set_workout_plan"](
            date=self.FUTURE, plan=self._make_plan()
        )
        assert result["success"] is True
        assert result["date"] == self.FUTURE
        assert result["plan"]["day_name"] == "Test Plan"

    def test_set_workout_plan_invalid_date(self):
        with pytest.raises(ValueError, match="Invalid date format"):
            self.tools["set_workout_plan"](
                date="not-a-date", plan=self._make_plan()
            )

    def test_set_workout_plan_missing_blocks(self):
        with pytest.raises(ValueError, match="must have 'blocks'"):
            self.tools["set_workout_plan"](
                date=self.FUTURE2, plan={"day_name": "No blocks"}
            )

    def test_set_workout_plan_invalid_block_type(self):
        plan = self._make_plan()
        plan["blocks"][0]["block_type"] = "yoga"
        with pytest.raises(ValueError, match="invalid block_type"):
            self.tools["set_workout_plan"](date=self.FUTURE2, plan=plan)

    def test_set_workout_plan_block_missing_type(self):
        plan = self._make_plan()
        del plan["blocks"][0]["block_type"]
        with pytest.raises(ValueError, match="missing 'block_type'"):
            self.tools["set_workout_plan"](date=self.FUTURE2, plan=plan)

    def test_set_workout_plan_auto_transform(self):
        """Raw LLM format (no id/type on exercises) should be auto-transformed."""
        raw_plan = {
            "theme": "Upper Body",
            "location": "Gym",
            "phase": "Building",
            "blocks": [
                {
                    "block_type": "warmup",
                    "title": "Warmup",
                    "exercises": [{"name": "Arm Circles", "reps": 10}],
                },
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {"name": "Bench Press", "sets": 4, "reps": "6-8"},
                    ],
                },
            ],
        }
        result = self.tools["set_workout_plan"](date=self.FUTURE2, plan=raw_plan)
        assert result["success"] is True
        plan = result["plan"]
        # Should have been transformed: exercises now have id and type
        for block in plan["blocks"]:
            for ex in block["exercises"]:
                assert "id" in ex
                assert "type" in ex

    def test_set_workout_plan_rejects_overwrite_with_log(self):
        """Cannot replace a plan that has a workout log."""
        today = self.seed["dates"][0]
        with pytest.raises(ValueError, match="workout log exists"):
            self.tools["set_workout_plan"](
                date=today, plan=self._make_plan()
            )

    def test_block_timing_round_trips(self):
        """Block-level rounds/work/rest timing survives store -> assemble."""
        plan = self._make_plan()
        plan["blocks"][0]["block_type"] = "circuit"
        plan["blocks"][0]["title"] = "Conditioning Circuit"
        plan["blocks"][0]["rounds"] = 4
        plan["blocks"][0]["work_duration_sec"] = 40
        plan["blocks"][0]["rest_duration_sec"] = 20
        plan["blocks"][0]["exercises"][0]["type"] = "circuit"
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=plan)
        result = self.tools["get_workout_plan"](
            start_date=self.FUTURE3, end_date=self.FUTURE3
        )
        block = result[0]["plan"]["blocks"][0]
        assert block["rounds"] == 4
        assert block["work_duration_sec"] == 40
        assert block["rest_duration_sec"] == 20

    def test_set_workout_plan_preserves_preformed_warmup_checklist(self):
        """Regression (bugfix_warmup_ingest_field_loss): a warmup checklist
        supplied with type/items but no id keeps every item through
        set_workout_plan -> get_workout_plan."""
        plan = {
            "day_name": "Warmup Test",
            "location": "Home",
            "phase": "Building",
            "blocks": [{
                "block_type": "warmup",
                "title": "Warmup",
                "duration_min": 10,
                "exercises": [{
                    "name": "The Stability Start",
                    "type": "checklist",
                    "items": ["Cat-Cow x10", "Bird-Dog 5/side", "Dead Bug x10"],
                }],
            }],
        }
        result = self.tools["set_workout_plan"](date=self.FUTURE2, plan=plan)
        assert result["success"] is True
        readback = self.tools["get_workout_plan"](
            start_date=self.FUTURE2, end_date=self.FUTURE2
        )
        ex = readback[0]["plan"]["blocks"][0]["exercises"][0]
        assert ex["type"] == "checklist"
        assert ex["items"] == ["Cat-Cow x10", "Bird-Dog 5/side", "Dead Bug x10"]
        assert ex.get("id")  # backfilled by _ensure_exercise_ids

    # --- update_exercise ---

    def test_update_exercise_success(self):
        # Create a plan first
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["update_exercise"](
            date=self.FUTURE3,
            exercise_id="test_ex_1",
            updates={"target_reps": "12", "guidance_note": "Slow tempo"},
        )
        assert result["success"] is True
        assert result["updated_exercise"]["target_reps"] == "12"
        assert result["updated_exercise"]["guidance_note"] == "Slow tempo"

    def test_update_exercise_not_found(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="not found"):
            self.tools["update_exercise"](
                date=self.FUTURE3,
                exercise_id="nonexistent",
                updates={"target_reps": "5"},
            )

    # --- add_exercise ---

    def test_add_exercise_success(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        new_ex = {
            "id": "added_ex",
            "name": "Lateral Raise",
            "type": "strength",
            "target_sets": 3,
            "target_reps": "12",
        }
        result = self.tools["add_exercise"](
            date=self.FUTURE3, exercise=new_ex, block_position=0
        )
        assert result["success"] is True
        assert result["total_exercises"] == 2

    def test_add_exercise_duplicate_id(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        dup_ex = {
            "id": "test_ex_1",
            "name": "Duplicate",
            "type": "strength",
        }
        with pytest.raises(ValueError, match="already exists"):
            self.tools["add_exercise"](
                date=self.FUTURE3, exercise=dup_ex, block_position=0
            )

    def test_add_exercise_invalid_type(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        bad_ex = {"id": "bad_type", "name": "Bad", "type": "yoga"}
        with pytest.raises(ValueError, match="Invalid exercise type"):
            self.tools["add_exercise"](
                date=self.FUTURE3, exercise=bad_ex, block_position=0
            )

    def test_add_exercise_missing_field(self):
        with pytest.raises(ValueError, match="missing required field"):
            self.tools["add_exercise"](
                date=self.FUTURE3,
                exercise={"id": "x", "name": "X"},  # missing type
                block_position=0,
            )

    # --- remove_exercise ---

    def test_remove_exercise_success(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["remove_exercise"](
            date=self.FUTURE3, exercise_id="test_ex_1"
        )
        assert result["success"] is True
        assert result["remaining_exercises"] == 0

    def test_remove_exercise_not_found(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="not found"):
            self.tools["remove_exercise"](
                date=self.FUTURE3, exercise_id="nonexistent"
            )

    # --- delete_workout_plan ---

    def test_delete_workout_plan_success(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["delete_workout_plan"](date=self.FUTURE3)
        assert result["success"] is True
        # Verify it's gone
        plans = self.tools["get_workout_plan"](
            start_date=self.FUTURE3, end_date=self.FUTURE3
        )
        assert plans == []

    def test_delete_workout_plan_guarded_by_log(self):
        today = self.seed["dates"][0]
        with pytest.raises(ValueError, match="workout log exists"):
            self.tools["delete_workout_plan"](date=today)

    def test_delete_workout_plan_not_found(self):
        with pytest.raises(ValueError, match="No plan found"):
            self.tools["delete_workout_plan"](date="2099-12-31")

    # --- update_plan_metadata ---

    def test_update_plan_metadata_success(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["update_plan_metadata"](
            date=self.FUTURE3,
            updates={"day_name": "Renamed", "location": "Home"},
        )
        assert result["success"] is True
        assert result["plan_metadata"]["day_name"] == "Renamed"
        assert result["plan_metadata"]["location"] == "Home"

    def test_update_plan_metadata_invalid_field(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="Invalid metadata fields"):
            self.tools["update_plan_metadata"](
                date=self.FUTURE3, updates={"bogus": "value"}
            )

    def test_update_plan_metadata_no_plan(self):
        with pytest.raises(ValueError, match="No plan found"):
            self.tools["update_plan_metadata"](
                date="2099-12-31", updates={"day_name": "X"}
            )

    # --- update_block ---

    def test_update_block_success(self):
        plan = self._make_plan()
        plan["blocks"][0]["block_type"] = "circuit"
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=plan)
        result = self.tools["update_block"](
            date=self.FUTURE3,
            block_position=0,
            updates={
                "title": "Metcon",
                "rounds": 5,
                "work_duration_sec": 40,
                "rest_duration_sec": 20,
            },
        )
        assert result["success"] is True
        block = result["block"]
        assert block["title"] == "Metcon"
        assert block["rounds"] == 5
        assert block["work_duration_sec"] == 40
        assert block["rest_duration_sec"] == 20

    def test_update_block_persists(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        self.tools["update_block"](
            date=self.FUTURE3, block_position=0,
            updates={"rest_guidance": "Rest 3 min"},
        )
        plan = self.tools["get_workout_plan"](
            start_date=self.FUTURE3, end_date=self.FUTURE3
        )[0]["plan"]
        assert plan["blocks"][0]["rest_guidance"] == "Rest 3 min"

    def test_update_block_invalid_field(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="Invalid block fields"):
            self.tools["update_block"](
                date=self.FUTURE3, block_position=0, updates={"bogus": 1}
            )

    def test_update_block_invalid_block_type(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="Invalid block_type"):
            self.tools["update_block"](
                date=self.FUTURE3, block_position=0,
                updates={"block_type": "yoga"},
            )

    def test_update_block_not_found(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="No block at position"):
            self.tools["update_block"](
                date=self.FUTURE3, block_position=7, updates={"title": "X"}
            )

    def test_update_block_empty_updates(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="No updates provided"):
            self.tools["update_block"](
                date=self.FUTURE3, block_position=0, updates={}
            )

    # --- add_block ---

    def test_add_block_append(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["add_block"](
            date=self.FUTURE3,
            block={
                "block_type": "accessory",
                "title": "Finisher",
                "exercises": [{"name": "Face Pulls", "sets": 3, "reps": "15"}],
            },
        )
        assert result["success"] is True
        assert result["block_index"] == 1
        assert result["total_blocks"] == 2
        block = result["block"]
        assert block["block_type"] == "accessory"
        assert block["title"] == "Finisher"
        assert len(block["exercises"]) == 1
        # The raw exercise was transformed: it now has an id and a type.
        assert block["exercises"][0]["id"]
        assert block["exercises"][0]["type"] == "strength"

    def test_add_block_at_position_shifts(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        self.tools["add_block"](
            date=self.FUTURE3,
            block={
                "block_type": "warmup",
                "title": "Warmup",
                "exercises": [{"name": "Arm Circles", "reps": 10}],
            },
            position=0,
        )
        plan = self.tools["get_workout_plan"](
            start_date=self.FUTURE3, end_date=self.FUTURE3
        )[0]["plan"]
        assert [b["title"] for b in plan["blocks"]] == ["Warmup", "Main"]
        assert [b["block_index"] for b in plan["blocks"]] == [0, 1]

    def test_add_block_empty(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["add_block"](
            date=self.FUTURE3, block={"block_type": "accessory", "title": "TBD"}
        )
        assert result["success"] is True
        assert result["block"]["exercises"] == []

    def test_add_block_carries_timing(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["add_block"](
            date=self.FUTURE3,
            block={
                "block_type": "circuit",
                "title": "AMRAP",
                "rounds": 5,
                "work_duration_sec": 40,
                "rest_duration_sec": 20,
                "exercises": [{"name": "Burpees", "reps": "10"}],
            },
        )
        block = result["block"]
        assert block["rounds"] == 5
        assert block["work_duration_sec"] == 40
        assert block["rest_duration_sec"] == 20

    def test_add_block_no_plan(self):
        with pytest.raises(ValueError, match="No plan found"):
            self.tools["add_block"](
                date="2099-12-31", block={"block_type": "strength"}
            )

    def test_add_block_invalid_block_type(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="Invalid block_type"):
            self.tools["add_block"](date=self.FUTURE3, block={"block_type": "yoga"})

    def test_add_block_missing_block_type(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="missing 'block_type'"):
            self.tools["add_block"](date=self.FUTURE3, block={"title": "X"})

    def test_add_block_dedups_exercise_keys(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        result = self.tools["add_block"](
            date=self.FUTURE3,
            block={
                "block_type": "strength",
                "title": "Extra",
                "exercises": [{
                    "id": "test_ex_1", "name": "Curl", "type": "strength",
                    "target_sets": 3, "target_reps": "10",
                }],
            },
        )
        new_key = result["block"]["exercises"][0]["id"]
        assert new_key != "test_ex_1"
        assert new_key.startswith("test_ex_1")

    # --- remove_block ---

    def _two_block_plan(self):
        return {
            "day_name": "Two Blocks", "location": "Gym", "phase": "Foundation",
            "blocks": [
                {
                    "block_type": "warmup", "title": "Warmup",
                    "exercises": [{
                        "id": "w_1", "name": "Arm Circles",
                        "type": "checklist", "items": ["Arm Circles x10"],
                    }],
                },
                {
                    "block_type": "strength", "title": "Main",
                    "exercises": [{
                        "id": "s_1", "name": "Bench Press", "type": "strength",
                        "target_sets": 3, "target_reps": "8",
                    }],
                },
            ],
        }

    def test_remove_block_requires_force_when_not_empty(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._two_block_plan())
        with pytest.raises(ValueError, match="pass force"):
            self.tools["remove_block"](date=self.FUTURE3, block_position=0)

    def test_remove_block_force_repacks_positions(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._two_block_plan())
        result = self.tools["remove_block"](
            date=self.FUTURE3, block_position=0, force=True
        )
        assert result["success"] is True
        assert result["removed_exercises"] == 1
        assert result["remaining_blocks"] == 1
        plan = self.tools["get_workout_plan"](
            start_date=self.FUTURE3, end_date=self.FUTURE3
        )[0]["plan"]
        assert len(plan["blocks"]) == 1
        assert plan["blocks"][0]["title"] == "Main"
        assert plan["blocks"][0]["block_index"] == 0

    def test_remove_block_empty_no_force_needed(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        self.tools["add_block"](
            date=self.FUTURE3, block={"block_type": "accessory", "title": "TBD"}
        )
        result = self.tools["remove_block"](date=self.FUTURE3, block_position=1)
        assert result["success"] is True
        assert result["removed_exercises"] == 0
        assert result["remaining_blocks"] == 1

    def test_remove_block_not_found(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="No block at position"):
            self.tools["remove_block"](date=self.FUTURE3, block_position=5)

    # --- reorder_blocks ---

    def test_reorder_blocks(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._two_block_plan())
        result = self.tools["reorder_blocks"](date=self.FUTURE3, order=[1, 0])
        assert result["success"] is True
        assert result["block_order"] == ["Main", "Warmup"]
        plan = self.tools["get_workout_plan"](
            start_date=self.FUTURE3, end_date=self.FUTURE3
        )[0]["plan"]
        assert [b["title"] for b in plan["blocks"]] == ["Main", "Warmup"]
        assert [b["block_index"] for b in plan["blocks"]] == [0, 1]

    def test_reorder_blocks_identity(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._two_block_plan())
        result = self.tools["reorder_blocks"](date=self.FUTURE3, order=[0, 1])
        assert result["block_order"] == ["Warmup", "Main"]

    def test_reorder_blocks_bad_permutation(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._two_block_plan())
        with pytest.raises(ValueError, match="permutation"):
            self.tools["reorder_blocks"](date=self.FUTURE3, order=[0, 0])
        with pytest.raises(ValueError, match="permutation"):
            self.tools["reorder_blocks"](date=self.FUTURE3, order=[0])

    def test_reorder_blocks_not_int(self):
        self.tools["set_workout_plan"](date=self.FUTURE3, plan=self._make_plan())
        with pytest.raises(ValueError, match="list of integers"):
            self.tools["reorder_blocks"](date=self.FUTURE3, order=["a", "b"])

    def test_reorder_blocks_no_plan(self):
        with pytest.raises(ValueError, match="No plan found"):
            self.tools["reorder_blocks"](date="2099-12-31", order=[0])

    # --- ingest_training_program ---

    def test_ingest_training_program_success(self):
        plans = {
            "2099-06-01": self._make_plan(day_name="Day 1"),
            "2099-06-02": self._make_plan(day_name="Day 2"),
        }
        result = self.tools["ingest_training_program"](plans=plans)
        assert result["success_count"] == 2
        assert result["failed_count"] == 0

    def test_ingest_training_program_mixed_results(self):
        plans = {
            "2099-07-01": self._make_plan(day_name="Good"),
            "bad-date": self._make_plan(day_name="Bad Date"),
        }
        result = self.tools["ingest_training_program"](plans=plans)
        assert result["success_count"] == 1
        assert result["failed_count"] == 1

    def test_ingest_validates_like_set_workout_plan(self):
        """The bulk path inherits store_plan's validation — it used to skip the
        block/exercise checks entirely, so the least-supervised writer was the
        least-validated one. An invalid block_type, a bad exercise type, and a
        legacy pair suffix must all be rejected (not silently stored)."""
        bad_block = self._make_plan(day_name="Bad Block")
        bad_block["blocks"][0]["block_type"] = "mobility"  # not in whitelist

        bad_type = self._make_plan(day_name="Bad Type")
        bad_type["blocks"][0]["exercises"][0]["type"] = "yoga"

        legacy = self._make_plan(day_name="Legacy Pair")
        legacy["blocks"][0]["exercises"][0]["name"] = "Bench Press (Pair A)"

        result = self.tools["ingest_training_program"](plans={
            "2099-08-01": bad_block,
            "2099-08-02": bad_type,
            "2099-08-03": legacy,
            "2099-08-04": self._make_plan(day_name="Fine"),
        })
        assert result["success_count"] == 1
        assert result["failed_count"] == 3

    def test_registry_self_heals_after_rolled_back_plan(self, tmp_coach_db):
        """A failed plan write rolls back its exercises rows but not the
        in-memory registry. Re-using the same exercise name afterwards must not
        produce a dangling canonical_slug (FK failure) — resolve_or_create
        re-INSERTs the row on every resolve."""
        # Force a mid-transaction failure AFTER resolve created the registry
        # entry: a plan that passes validation but trips store_plan's
        # log-exists guard.
        good = self._make_plan(day_name="First")
        good["blocks"][0]["exercises"][0]["name"] = "Phoenix Press"
        self.tools["set_workout_plan"](date=self.FUTURE, plan=good)
        # Log a workout on that date so a re-store fails inside the transaction.
        import sqlite3
        conn = sqlite3.connect(tmp_coach_db)
        conn.execute(
            "INSERT INTO workout_session_logs (date, last_modified) VALUES (?, ?)",
            (self.FUTURE, "2026-01-01T00:00:00Z"),
        )
        conn.commit()
        conn.close()
        retry = self._make_plan(day_name="Retry")
        retry["blocks"][0]["exercises"][0]["name"] = "Phoenix Riser"
        result = self.tools["ingest_training_program"](plans={self.FUTURE: retry})
        assert result["failed_count"] == 1  # rolled back (log exists)

        # Same NEW name on a fresh date must succeed — pre-fix this hit
        # 'FOREIGN KEY constraint failed' because the registry still held the
        # rolled-back slug and skipped the exercises INSERT.
        again = self._make_plan(day_name="Again")
        again["blocks"][0]["exercises"][0]["name"] = "Phoenix Riser"
        result2 = self.tools["ingest_training_program"](plans={"2099-09-09": again})
        assert result2["failed_count"] == 0, result2["failed"]
        assert result2["success_count"] == 1

    # --- superset_group support ---

    def _superset_plan(self, group_a="A", group_b="A"):
        return {
            "day_name": "Antagonist Day",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Pairs",
                    "exercises": [
                        {"id": "bench", "name": "Bench Press", "type": "strength",
                         "target_sets": 3, "target_reps": "8", "superset_group": group_a},
                        {"id": "row", "name": "Bent Row", "type": "strength",
                         "target_sets": 3, "target_reps": "8", "superset_group": group_b},
                        {"id": "plank", "name": "Plank", "type": "strength",
                         "target_sets": 3, "target_reps": "30s"},
                    ],
                }
            ],
        }

    def test_set_workout_plan_persists_superset_group(self):
        result = self.tools["set_workout_plan"](
            date="2099-08-01", plan=self._superset_plan()
        )
        exercises = result["plan"]["blocks"][0]["exercises"]
        by_id = {ex["id"]: ex for ex in exercises}
        assert by_id["bench"]["superset_group"] == "A"
        assert by_id["row"]["superset_group"] == "A"
        assert "superset_group" not in by_id["plank"]

    def test_set_workout_plan_freeform_label(self):
        result = self.tools["set_workout_plan"](
            date="2099-08-02", plan=self._superset_plan(group_a="Triplet A", group_b="Triplet A")
        )
        exercises = result["plan"]["blocks"][0]["exercises"]
        assert exercises[0]["superset_group"] == "Triplet A"
        assert exercises[1]["superset_group"] == "Triplet A"

    def test_set_workout_plan_rejects_legacy_pair_suffix(self):
        plan = self._make_plan()
        plan["blocks"][0]["exercises"][0]["name"] = "Bench Press (Pair A)"
        with pytest.raises(ValueError, match="legacy pair suffix"):
            self.tools["set_workout_plan"](date="2099-08-03", plan=plan)

    def test_set_workout_plan_rejects_legacy_superset_suffix(self):
        plan = self._make_plan()
        plan["blocks"][0]["exercises"][0]["name"] = "Squat (Superset B)"
        with pytest.raises(ValueError, match="legacy pair suffix"):
            self.tools["set_workout_plan"](date="2099-08-04", plan=plan)

    def test_set_workout_plan_rejects_legacy_triplet_suffix(self):
        plan = self._make_plan()
        plan["blocks"][0]["exercises"][0]["name"] = "Deadlift (Triplet A)"
        with pytest.raises(ValueError, match="legacy pair suffix"):
            self.tools["set_workout_plan"](date="2099-08-05", plan=plan)

    def test_add_exercise_persists_superset_group(self):
        self.tools["set_workout_plan"](date="2099-08-06", plan=self._make_plan())
        new_ex = {
            "id": "added",
            "name": "Pull-up",
            "type": "strength",
            "target_sets": 3,
            "target_reps": "8",
            "superset_group": "B",
        }
        self.tools["add_exercise"](
            date="2099-08-06", exercise=new_ex, block_position=0
        )
        plan = self.tools["get_workout_plan"](
            start_date="2099-08-06", end_date="2099-08-06"
        )[0]["plan"]
        added = next(ex for ex in plan["blocks"][0]["exercises"] if ex["id"] == "added")
        assert added["superset_group"] == "B"

    def test_add_exercise_rejects_legacy_pair_suffix(self):
        self.tools["set_workout_plan"](date="2099-08-07", plan=self._make_plan())
        bad = {"id": "bad", "name": "Curl (Pair A)", "type": "strength"}
        with pytest.raises(ValueError, match="legacy pair suffix"):
            self.tools["add_exercise"](
                date="2099-08-07", exercise=bad, block_position=0
            )

    def test_update_exercise_can_set_superset_group(self):
        self.tools["set_workout_plan"](date="2099-08-08", plan=self._make_plan())
        result = self.tools["update_exercise"](
            date="2099-08-08",
            exercise_id="test_ex_1",
            updates={"superset_group": "A"},
        )
        assert result["updated_exercise"]["superset_group"] == "A"

    def test_update_exercise_rejects_legacy_pair_suffix_in_name(self):
        self.tools["set_workout_plan"](date="2099-08-09", plan=self._make_plan())
        with pytest.raises(ValueError, match="legacy pair suffix"):
            self.tools["update_exercise"](
                date="2099-08-09",
                exercise_id="test_ex_1",
                updates={"name": "Renamed (Pair A)"},
            )

    # --- tempo support ---

    def _tempo_plan(self, tempo="3-1-2-0"):
        return {
            "day_name": "Tempo Day",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {"id": "squat", "name": "Back Squat", "type": "strength",
                         "target_sets": 3, "target_reps": "5", "tempo": tempo},
                        {"id": "dl", "name": "Deadlift", "type": "strength",
                         "target_sets": 1, "target_reps": "5"},
                    ],
                }
            ],
        }

    def test_set_workout_plan_persists_tempo(self):
        result = self.tools["set_workout_plan"](
            date="2099-09-01", plan=self._tempo_plan()
        )
        by_id = {ex["id"]: ex for ex in result["plan"]["blocks"][0]["exercises"]}
        assert by_id["squat"]["tempo"] == "3-1-2-0"
        assert "tempo" not in by_id["dl"]

    def test_set_workout_plan_freeform_tempo(self):
        result = self.tools["set_workout_plan"](
            date="2099-09-02", plan=self._tempo_plan(tempo="30X1")
        )
        assert result["plan"]["blocks"][0]["exercises"][0]["tempo"] == "30X1"

    def test_add_exercise_persists_tempo(self):
        self.tools["set_workout_plan"](date="2099-09-03", plan=self._make_plan())
        new_ex = {
            "id": "added", "name": "Front Squat", "type": "strength",
            "target_sets": 3, "target_reps": "6", "tempo": "4-0-1-0",
        }
        self.tools["add_exercise"](date="2099-09-03", exercise=new_ex, block_position=0)
        plan = self.tools["get_workout_plan"](
            start_date="2099-09-03", end_date="2099-09-03"
        )[0]["plan"]
        added = next(ex for ex in plan["blocks"][0]["exercises"] if ex["id"] == "added")
        assert added["tempo"] == "4-0-1-0"

    def test_update_exercise_can_set_tempo(self):
        self.tools["set_workout_plan"](date="2099-09-04", plan=self._make_plan())
        result = self.tools["update_exercise"](
            date="2099-09-04",
            exercise_id="test_ex_1",
            updates={"tempo": "2-1-2-0"},
        )
        assert result["updated_exercise"]["tempo"] == "2-1-2-0"

    # --- target_rpe / target_load support ---

    def _rx_plan(self, rpe="6-7", load="70%"):
        return {
            "day_name": "RX Day", "location": "Gym", "phase": "Foundation",
            "blocks": [{
                "block_type": "strength", "title": "Main",
                "exercises": [
                    {"id": "squat", "name": "Back Squat", "type": "strength",
                     "target_sets": 3, "target_reps": "5",
                     "target_rpe": rpe, "target_load": load},
                    {"id": "dl", "name": "Deadlift", "type": "strength",
                     "target_sets": 1, "target_reps": "5"},
                ],
            }],
        }

    def test_set_workout_plan_persists_intensity(self):
        result = self.tools["set_workout_plan"](
            date="2099-09-05", plan=self._rx_plan()
        )
        by_id = {ex["id"]: ex for ex in result["plan"]["blocks"][0]["exercises"]}
        assert by_id["squat"]["target_rpe"] == "6-7"
        assert by_id["squat"]["target_load"] == "70%"
        assert "target_rpe" not in by_id["dl"]
        assert "target_load" not in by_id["dl"]

    def test_add_exercise_persists_intensity(self):
        self.tools["set_workout_plan"](date="2099-09-06", plan=self._make_plan())
        new_ex = {
            "id": "added", "name": "Front Squat", "type": "strength",
            "target_sets": 3, "target_reps": "6", "target_rpe": "8", "target_load": "60kg",
        }
        self.tools["add_exercise"](date="2099-09-06", exercise=new_ex, block_position=0)
        plan = self.tools["get_workout_plan"](
            start_date="2099-09-06", end_date="2099-09-06"
        )[0]["plan"]
        added = next(ex for ex in plan["blocks"][0]["exercises"] if ex["id"] == "added")
        assert added["target_rpe"] == "8"
        assert added["target_load"] == "60kg"

    def test_update_exercise_can_set_intensity(self):
        self.tools["set_workout_plan"](date="2099-09-07", plan=self._make_plan())
        result = self.tools["update_exercise"](
            date="2099-09-07",
            exercise_id="test_ex_1",
            updates={"target_rpe": "8-9", "target_load": "RPE-based"},
        )
        assert result["updated_exercise"]["target_rpe"] == "8-9"
        assert result["updated_exercise"]["target_load"] == "RPE-based"

    # --- exposure support ---

    def _exposure_plan(self, exposure=" heavy "):
        """Two exposures of the SAME movement in one plan. They deliberately
        share a canonical slug, which is exactly what the key exists to tell
        apart; the second entry carries none (absence must stay cheap)."""
        return {
            "day_name": "Press Day", "location": "Gym", "phase": "Foundation",
            "blocks": [{
                "block_type": "strength", "title": "Main",
                "exercises": [
                    {"id": "op_heavy", "name": "Overhead Press", "type": "strength",
                     "target_sets": 5, "target_reps": "3", "exposure": exposure},
                    {"id": "op_plain", "name": "Overhead Press", "type": "strength",
                     "target_sets": 2, "target_reps": "12"},
                ],
            }],
        }

    def _planned_exposure(self, date, exercise_key):
        """The raw stored column — the only way to tell "cleared" (NULL) from
        "emitted as absent" in a read."""
        conn = sqlite3.connect(self.db_path)
        row = conn.execute(
            "SELECT pe.exposure FROM planned_exercises pe "
            "JOIN workout_sessions ws ON pe.session_id = ws.id "
            "WHERE ws.date = ? AND pe.exercise_key = ?",
            (date, exercise_key),
        ).fetchone()
        conn.close()
        return row[0]

    def _first_exercise(self, date):
        plan = self.tools["get_workout_plan"](start_date=date, end_date=date)[0]["plan"]
        return plan["blocks"][0]["exercises"][0]

    def test_set_workout_plan_persists_normalized_exposure(self):
        self.tools["set_workout_plan"](date="2099-09-08", plan=self._exposure_plan())
        plan = self.tools["get_workout_plan"](
            start_date="2099-09-08", end_date="2099-09-08"
        )[0]["plan"]
        by_id = {ex["id"]: ex for ex in plan["blocks"][0]["exercises"]}
        assert by_id["op_heavy"]["exposure"] == "HEAVY"
        assert "exposure" not in by_id["op_plain"]

    def test_add_exercise_normalizes_exposure(self):
        self.tools["set_workout_plan"](date="2099-09-09", plan=self._make_plan())
        new_ex = {
            "id": "added", "name": "Front Squat", "type": "strength",
            "target_sets": 3, "target_reps": "8", "exposure": " moderate ",
        }
        self.tools["add_exercise"](date="2099-09-09", exercise=new_ex, block_position=0)
        plan = self.tools["get_workout_plan"](
            start_date="2099-09-09", end_date="2099-09-09"
        )[0]["plan"]
        added = next(ex for ex in plan["blocks"][0]["exercises"] if ex["id"] == "added")
        assert added["exposure"] == "MODERATE"

    def test_update_exercise_adds_changes_and_clears_exposure(self):
        """The plan-side key is fully mutable: an exercise that started without
        one gains it, changes it, and loses it again. Clearing writes NULL, so
        reads go back to omitting the key entirely."""
        self.tools["set_workout_plan"](date="2099-09-10", plan=self._make_plan())
        assert "exposure" not in self._first_exercise("2099-09-10")

        added = self.tools["update_exercise"](
            date="2099-09-10", exercise_id="test_ex_1", updates={"exposure": "heavy"},
        )
        assert added["updated_exercise"]["exposure"] == "HEAVY"

        changed = self.tools["update_exercise"](
            date="2099-09-10", exercise_id="test_ex_1", updates={"exposure": "LIGHT"},
        )
        assert changed["updated_exercise"]["exposure"] == "LIGHT"

        cleared = self.tools["update_exercise"](
            date="2099-09-10", exercise_id="test_ex_1", updates={"exposure": None},
        )
        assert "exposure" not in cleared["updated_exercise"]
        assert self._planned_exposure("2099-09-10", "test_ex_1") is None
        assert "exposure" not in self._first_exercise("2099-09-10")

    def test_update_exercise_normalizes_exposure(self):
        """`"  heavy "` must edit the same key that `"HEAVY"` created elsewhere —
        one normalization authority across every write path."""
        self.tools["set_workout_plan"](date="2099-09-11", plan=self._make_plan())
        result = self.tools["update_exercise"](
            date="2099-09-11", exercise_id="test_ex_1", updates={"exposure": "  heavy "},
        )
        assert result["updated_exercise"]["exposure"] == "HEAVY"
        assert self._planned_exposure("2099-09-11", "test_ex_1") == "HEAVY"

    def test_update_exercise_blank_exposure_clears_it(self):
        """An empty string means "no exposure", not the key `""`."""
        self.tools["set_workout_plan"](date="2099-09-12", plan=self._make_plan())
        self.tools["update_exercise"](
            date="2099-09-12", exercise_id="test_ex_1", updates={"exposure": "TECHNIQUE"},
        )
        self.tools["update_exercise"](
            date="2099-09-12", exercise_id="test_ex_1", updates={"exposure": "   "},
        )
        assert self._planned_exposure("2099-09-12", "test_ex_1") is None

    @pytest.mark.parametrize("bad,match", [
        (7, "must be a string"),
        (["HEAVY"], "must be a string"),
        ("E" * 33, "maximum is 32"),
    ])
    def test_update_exercise_rejects_invalid_exposure(self, bad, match):
        """Over-long keys are rejected rather than truncated — truncating would
        silently merge two distinct exposures into one chain."""
        self.tools["set_workout_plan"](date="2099-09-13", plan=self._make_plan())
        with pytest.raises(ValueError, match=match):
            self.tools["update_exercise"](
                date="2099-09-13", exercise_id="test_ex_1", updates={"exposure": bad},
            )
        assert self._planned_exposure("2099-09-13", "test_ex_1") is None

    # --- segments (cardio target-HR timeline) support ---
    #
    # The MCP editors write their own SQL and keep their own `column_map`, whose
    # unlisted keys are silently DROPPED — so every one of these asserts the
    # value came back out of the database, not out of the argument dict.

    # The first segment carries a `role`, the other two do not: every assertion
    # against this timeline is therefore also a round trip for the role field
    # AND for its absence, through the editors' own SQL and back out of the
    # plan reader.
    TIMELINE = [
        {"duration_sec": 300, "hr_min": 121, "hr_max": 137, "label": "warmup",
         "role": "warmup"},
        {"duration_sec": 180, "hr_min": 159, "hr_max": 174, "label": "hard"},
        {"duration_sec": 120, "hr_max": 146, "label": "easy"},
    ]

    def _cardio_plan(self, segments=None):
        """A cardio block with a timeline-bearing exercise and a plain one."""
        cardio = {"id": "vo2", "name": "Bike Intervals", "type": "interval",
                  "target_duration_min": 16}
        if segments is not None:
            cardio["segments"] = segments
        return {
            "day_name": "Conditioning", "location": "Gym", "phase": "Foundation",
            "blocks": [{
                "block_type": "cardio", "title": "Conditioning",
                "exercises": [
                    cardio,
                    {"id": "walk", "name": "Easy Walk", "type": "duration",
                     "target_duration_min": 10},
                ],
            }],
        }

    def _stored_segments(self, date, exercise_key):
        """The timeline as the plan reader emits it, straight from the DB."""
        plans = self.tools["get_workout_plan"](start_date=date, end_date=date)
        exercises = plans[0]["plan"]["blocks"][0]["exercises"]
        return next(ex for ex in exercises if ex["id"] == exercise_key).get("segments")

    def test_set_workout_plan_persists_segments(self):
        self.tools["set_workout_plan"](
            date="2099-09-14", plan=self._cardio_plan(self.TIMELINE)
        )
        assert self._stored_segments("2099-09-14", "vo2") == self.TIMELINE
        assert self._stored_segments("2099-09-14", "walk") is None

    def test_add_exercise_persists_segments(self):
        self.tools["set_workout_plan"](date="2099-09-15", plan=self._cardio_plan())
        self.tools["add_exercise"](
            date="2099-09-15",
            exercise={"id": "added", "name": "Zone 2 Bike", "type": "duration",
                      "target_duration_min": 45,
                      "segments": [{"duration_sec": 2700, "hr_min": 118, "hr_max": 134}]},
            block_position=0,
        )
        assert self._stored_segments("2099-09-15", "added") == [
            {"duration_sec": 2700, "hr_min": 118, "hr_max": 134},
        ]

    def test_add_exercise_rejects_segments_on_a_strength_exercise(self):
        """`add_exercise` writes its own INSERT and never sees `validate_plan`,
        so it has to enforce the type rule itself."""
        self.tools["set_workout_plan"](date="2099-09-16", plan=self._cardio_plan())
        with pytest.raises(ValueError, match="only valid on"):
            self.tools["add_exercise"](
                date="2099-09-16",
                exercise={"id": "bad", "name": "Back Squat", "type": "strength",
                          "segments": [{"duration_sec": 60, "hr_max": 130}]},
                block_position=0,
            )

    def test_update_exercise_sets_and_clears_segments(self):
        self.tools["set_workout_plan"](date="2099-09-17", plan=self._cardio_plan())
        assert self._stored_segments("2099-09-17", "vo2") is None

        self.tools["update_exercise"](
            date="2099-09-17", exercise_id="vo2", updates={"segments": self.TIMELINE},
        )
        assert self._stored_segments("2099-09-17", "vo2") == self.TIMELINE

        self.tools["update_exercise"](
            date="2099-09-17", exercise_id="vo2", updates={"segments": None},
        )
        assert self._stored_segments("2099-09-17", "vo2") is None

    def test_update_exercise_empty_list_clears_segments(self):
        """An empty timeline is no timeline — it must never be stored as `[]`."""
        self.tools["set_workout_plan"](
            date="2099-09-18", plan=self._cardio_plan(self.TIMELINE)
        )
        self.tools["update_exercise"](
            date="2099-09-18", exercise_id="vo2", updates={"segments": []},
        )
        assert self._stored_segments("2099-09-18", "vo2") is None

    def test_update_exercise_rejects_segments_on_a_strength_exercise(self):
        self.tools["set_workout_plan"](date="2099-09-19", plan=self._make_plan())
        with pytest.raises(ValueError, match="only valid on"):
            self.tools["update_exercise"](
                date="2099-09-19", exercise_id="test_ex_1",
                updates={"segments": [{"duration_sec": 60, "hr_max": 130}]},
            )
        assert self._stored_segments("2099-09-19", "test_ex_1") is None

    def test_update_exercise_judges_the_type_the_row_will_have(self):
        """A single call may change `type` AND set the timeline; the rule has to
        be applied to the type the row ends up with, both ways round."""
        self.tools["set_workout_plan"](date="2099-09-20", plan=self._make_plan())
        self.tools["update_exercise"](
            date="2099-09-20", exercise_id="test_ex_1",
            updates={"type": "duration", "segments": self.TIMELINE},
        )
        assert self._stored_segments("2099-09-20", "test_ex_1") == self.TIMELINE

        self.tools["set_workout_plan"](
            date="2099-09-21", plan=self._cardio_plan(self.TIMELINE)
        )
        with pytest.raises(ValueError, match="only valid on"):
            self.tools["update_exercise"](
                date="2099-09-21", exercise_id="vo2",
                updates={"type": "strength", "segments": self.TIMELINE},
            )

    @pytest.mark.parametrize("bad,match", [
        ([{"duration_sec": 60}], "at least one"),
        ([{"hr_max": 130}], "missing 'duration_sec'"),
        ([{"duration_sec": 60, "hr_min": 150, "hr_max": 140}], "must be <="),
        ([{"duration_sec": 60, "hr_maxx": 140}], "unknown field"),
        ([{"duration_sec": 60, "hr_max": 140, "role": "sprint"}], "must be one of"),
    ])
    def test_update_exercise_rejects_invalid_segments(self, bad, match):
        self.tools["set_workout_plan"](date="2099-09-22", plan=self._cardio_plan())
        with pytest.raises(ValueError, match=match):
            self.tools["update_exercise"](
                date="2099-09-22", exercise_id="vo2", updates={"segments": bad},
            )
        assert self._stored_segments("2099-09-22", "vo2") is None

    def test_update_exercise_type_change_must_not_strand_a_timeline(self):
        """Changing `type` away from cardio on a row that carries segments is
        rejected unless the same call clears them — otherwise the stored row
        would violate the type rule with no write path ever having validated
        it, and the next assemble would emit segments on a strength exercise."""
        self.tools["set_workout_plan"](
            date="2099-09-23", plan=self._cardio_plan(self.TIMELINE)
        )
        with pytest.raises(ValueError, match="strand"):
            self.tools["update_exercise"](
                date="2099-09-23", exercise_id="vo2", updates={"type": "strength"},
            )
        assert self._stored_segments("2099-09-23", "vo2") == self.TIMELINE

    def test_update_exercise_type_change_with_a_clear_is_legal(self):
        """Both spellings of "no timeline" ride a cardio-to-strength change."""
        for date, clear in (("2099-09-24", None), ("2099-09-25", [])):
            self.tools["set_workout_plan"](
                date=date, plan=self._cardio_plan(self.TIMELINE)
            )
            self.tools["update_exercise"](
                date=date, exercise_id="vo2",
                updates={"type": "strength", "segments": clear},
            )
            assert self._stored_segments(date, "vo2") is None

    def test_add_block_carries_and_gates_segments(self):
        """`add_block` reaches `insert_block` without `validate_plan` — the
        same side door `add_exercise` uses. The belt-and-braces inside
        `insert_block` is what validates here, both directions."""
        self.tools["set_workout_plan"](date="2099-09-26", plan=self._make_plan())
        self.tools["add_block"](
            date="2099-09-26",
            block={"block_type": "cardio", "title": "Intervals",
                   "exercises": [{"id": "vo2b", "name": "Bike Intervals",
                                  "type": "interval", "target_duration_min": 20,
                                  "segments": self.TIMELINE}]},
        )
        plans = self.tools["get_workout_plan"](
            start_date="2099-09-26", end_date="2099-09-26"
        )
        added = plans[0]["plan"]["blocks"][-1]["exercises"][0]
        assert added["segments"] == self.TIMELINE

        with pytest.raises(ValueError, match="only valid on"):
            self.tools["add_block"](
                date="2099-09-26",
                block={"block_type": "strength", "title": "Bad",
                       "exercises": [{"id": "bad", "name": "Back Squat",
                                      "type": "strength",
                                      "segments": self.TIMELINE}]},
            )


# ==================== Unit 4: Exercise Registry + DB Classes ====================


@pytest.mark.integration
class TestSearchExercises:
    """Tests for search_exercises tool."""

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db):
        self.seed = coach_seeded_database
        self.db_path = tmp_coach_db
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)
        # Seed the exercises table by creating a plan via MCP tool
        plan = {
            "day_name": "Search Test",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {"id": "s1", "name": "DB Bench Press", "type": "strength",
                         "target_sets": 3, "target_reps": "10"},
                        {"id": "s2", "name": "KB Goblet Squat", "type": "strength",
                         "target_sets": 3, "target_reps": "10"},
                        {"id": "s3", "name": "Band Pull Apart", "type": "strength",
                         "target_sets": 3, "target_reps": "15"},
                    ],
                }
            ],
        }
        self.tools["set_workout_plan"](date="2099-03-01", plan=plan)

    def test_search_by_name(self):
        result = self.tools["search_exercises"](query="Bench")
        names = [r["name"] for r in result]
        assert any("Bench" in n for n in names)

    def test_search_with_equipment_filter(self):
        result = self.tools["search_exercises"](
            query="", equipment="kettlebell"
        )
        assert all(r["equipment"] == "kettlebell" for r in result)

    def test_search_fuzzy_match(self):
        result = self.tools["search_exercises"](query="goblet sqat")
        # Should fuzzy-match "KB Goblet Squat"
        names = [r["name"] for r in result]
        assert len(names) >= 1

    def test_search_with_limit(self):
        result = self.tools["search_exercises"](query="", limit=1)
        assert len(result) <= 1

    def test_search_empty_query_returns_all(self):
        result = self.tools["search_exercises"](query="")
        assert len(result) >= 3


@pytest.mark.integration
class TestGetExerciseHistory:
    """Tests for get_exercise_history tool."""

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db):
        self.seed = coach_seeded_database
        self.db_path = tmp_coach_db
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)
        # Seed an exercise into the registry via set_workout_plan
        plan = {
            "day_name": "History Test",
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {"id": "h1", "name": "Barbell Squat", "type": "strength",
                         "target_sets": 3, "target_reps": "5"},
                    ],
                }
            ],
        }
        self.tools["set_workout_plan"](date="2099-04-01", plan=plan)

    def test_history_returns_exercise_info(self):
        result = self.tools["get_exercise_history"](exercise_slug="barbell_squat")
        assert result["exercise"]["slug"] == "barbell_squat"
        assert result["exercise"]["name"] == "Barbell Squat"

    def test_history_not_found(self):
        with pytest.raises(ValueError, match="not found"):
            self.tools["get_exercise_history"](exercise_slug="nonexistent_slug")

    def test_history_respects_limit(self):
        result = self.tools["get_exercise_history"](
            exercise_slug="barbell_squat", limit=5
        )
        assert len(result["history"]) <= 5

    def test_history_derives_completion(self, client):
        # Log a fully-completed session for the registered squat, then confirm
        # get_exercise_history derives attempted/completed/progress (no flag).
        import sqlite3
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        row = conn.execute(
            "SELECT exercise_key FROM planned_exercises WHERE canonical_slug = ? LIMIT 1",
            ("barbell_squat",),
        ).fetchone()
        conn.close()
        assert row is not None, "planned squat should carry a canonical_slug"
        key = row["exercise_key"]

        client.post("/api/coach/sync", json={
            "clientId": self.seed["client_id"],
            "logs": {
                "2099-04-01": {
                    "_lastModifiedAt": "2099-04-01T10:00:00Z",
                    key: {"sets": [
                        {"set_num": 1, "weight": 100, "reps": 5},
                        {"set_num": 2, "weight": 100, "reps": 5},
                        {"set_num": 3, "weight": 100, "reps": 5},
                    ]},
                }
            },
        })

        result = self.tools["get_exercise_history"](exercise_slug="barbell_squat")
        assert result["history"], "expected a logged session"
        entry = result["history"][0]
        assert entry["attempted"] is True
        assert entry["completed"] is True
        assert entry["progress"] == {"done": 3, "target": 3}


@pytest.mark.integration
class TestExerciseHistoryExposure:
    """get_exercise_history partitioned by the exposure FROZEN on each log row."""

    HEAVY_DATE = "2099-04-10"
    LIGHT_DATE = "2099-04-11"
    SLUG = "overhead_press"

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db, client):
        self.seed = coach_seeded_database
        self.client = client
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)

        # One movement, two exposures across the week (they share a canonical
        # slug on purpose) plus an entry carrying none — the three shapes a
        # consumer has to tell apart.
        self.tools["set_workout_plan"](date=self.HEAVY_DATE, plan={
            "day_name": "Press A", "location": "Gym", "phase": "Foundation",
            "blocks": [{"block_type": "strength", "title": "Main", "exercises": [
                {"id": "op_heavy", "name": "Overhead Press", "type": "strength",
                 "target_sets": 5, "target_reps": "3", "exposure": "HEAVY"},
                {"id": "op_plain", "name": "Overhead Press", "type": "strength",
                 "target_sets": 2, "target_reps": "12"},
            ]}],
        })
        self.tools["set_workout_plan"](date=self.LIGHT_DATE, plan={
            "day_name": "Press B", "location": "Gym", "phase": "Foundation",
            "blocks": [{"block_type": "strength", "title": "Main", "exercises": [
                {"id": "op_light", "name": "Overhead Press", "type": "strength",
                 "target_sets": 3, "target_reps": "10", "exposure": "LIGHT"},
            ]}],
        })

        self._log(self.HEAVY_DATE, {
            "op_heavy": {"sets": [{"set_num": 1, "weight": 45, "reps": 3}]},
            "op_plain": {"sets": [{"set_num": 1, "weight": 20, "reps": 12}]},
        })
        self._log(self.LIGHT_DATE, {
            "op_light": {"sets": [{"set_num": 1, "weight": 25, "reps": 10}]},
        })

    def _log(self, date, entries):
        resp = self.client.post("/api/coach/sync", json={
            "clientId": self.seed["client_id"],
            "logs": {date: {"_lastModifiedAt": f"{date}T10:00:00Z", **entries}},
        })
        assert resp.status_code == 200

    def test_filter_returns_only_that_chain(self):
        result = self.tools["get_exercise_history"](
            exercise_slug=self.SLUG, exposure="HEAVY"
        )
        assert result["total_sessions"] == 1
        assert [e["date"] for e in result["history"]] == [self.HEAVY_DATE]
        assert result["history"][0]["exposure"] == "HEAVY"

    def test_filter_input_is_normalized(self):
        """`" heavy "` and `"HEAVY"` are the same key on the read path too."""
        loose = self.tools["get_exercise_history"](
            exercise_slug=self.SLUG, exposure=" heavy "
        )
        exact = self.tools["get_exercise_history"](
            exercise_slug=self.SLUG, exposure="HEAVY"
        )
        assert loose["history"] == exact["history"]

    def test_unfiltered_history_labels_every_entry(self):
        """No filter = the whole slug, each entry carrying its own exposure —
        and the entry logged without one simply omits the key."""
        result = self.tools["get_exercise_history"](exercise_slug=self.SLUG)
        assert result["total_sessions"] == 3
        assert {e.get("exposure") for e in result["history"]} == {"HEAVY", "LIGHT", None}
        assert sum("exposure" not in e for e in result["history"]) == 1

    def test_filtering_by_an_unused_exposure_is_empty(self):
        """A key with no logged entries yet (a new chain's first cycle) returns
        an empty history, not an error."""
        result = self.tools["get_exercise_history"](
            exercise_slug=self.SLUG, exposure="TECHNIQUE"
        )
        assert result["exercise"]["slug"] == self.SLUG
        assert result["history"] == []
        assert result["total_sessions"] == 0


@pytest.mark.integration
class TestExerciseLogsSchema:
    """exercise_logs has no completed column; set_logs keeps its per-set flag."""

    @pytest.fixture(autouse=True)
    def _setup(self, test_app, tmp_coach_db):
        self.db_path = tmp_coach_db

    def _exercise_log_columns(self):
        import sqlite3
        conn = sqlite3.connect(self.db_path)
        cols = [r[1] for r in conn.execute("PRAGMA table_info(exercise_logs)").fetchall()]
        conn.close()
        return cols

    def test_fresh_db_has_no_exercise_completed_but_keeps_set_completed(self):
        import sqlite3
        assert "completed" not in self._exercise_log_columns()
        conn = sqlite3.connect(self.db_path)
        set_cols = [r[1] for r in conn.execute("PRAGMA table_info(set_logs)").fetchall()]
        conn.close()
        assert "completed" in set_cols  # set-level flag is retained

    def test_init_tolerates_a_stray_legacy_completed_column(self):
        # The one-shot drop migration was retired after deployment. Confirm a DB
        # that somehow still has the legacy column doesn't break init — it is
        # simply ignored (writer omits it, read path never selects it).
        import sqlite3
        import modules.coach as coach_mod
        from modules.db import DbAccessor
        conn = sqlite3.connect(self.db_path)
        conn.execute("ALTER TABLE exercise_logs ADD COLUMN completed INTEGER DEFAULT 0")
        conn.commit()
        conn.close()

        # must not raise; no longer drops the column
        coach_mod.init_database(DbAccessor(self.db_path, foreign_keys=True))
        assert "completed" in self._exercise_log_columns()  # left as-is, harmless


@pytest.mark.unit
class TestDatabaseManager:
    """Tests for DatabaseManager query/write methods."""

    @pytest.fixture(autouse=True)
    def setup_db(self, test_app, tmp_coach_db):
        self.config = MCPConfig(db_path=tmp_coach_db)
        self.db = DatabaseManager(self.config)

    def test_execute_query_returns_dicts(self):
        result = self.db.execute_query("SELECT 1 AS val")
        assert result == [{"val": 1}]

    def test_execute_query_bad_sql(self):
        with pytest.raises(ValueError, match="Database error"):
            self.db.execute_query("SELECT * FROM nonexistent_table_xyz")

    def test_execute_write_returns_rowcount(self):
        # Insert into a real table and check rowcount
        count = self.db.execute_write(
            "INSERT INTO workout_sessions (date, day_name, location, phase, last_modified, modified_by) "
            "VALUES (?, ?, ?, ?, ?, ?)",
            ["2099-11-01", "DB Test", "Home", "Foundation", "2099-01-01T00:00:00Z", "test"],
        )
        assert count == 1

    def test_transaction_rollback_on_error(self):
        try:
            with self.db.transaction() as cursor:
                cursor.execute(
                    "INSERT INTO workout_sessions (date, day_name, location, phase, last_modified, modified_by) "
                    "VALUES (?, ?, ?, ?, ?, ?)",
                    ["2099-11-02", "Rollback Test", "Home", "Foundation", "2099-01-01T00:00:00Z", "test"],
                )
                raise RuntimeError("Trigger rollback")
        except RuntimeError:
            pass
        # Row should not exist after rollback
        result = self.db.execute_query(
            "SELECT * FROM workout_sessions WHERE date = '2099-11-02'"
        )
        assert result == []


@pytest.mark.unit
class TestSQLiteConnection:
    """Tests for SQLiteConnection context manager."""

    @pytest.fixture(autouse=True)
    def setup_db(self, test_app, tmp_coach_db):
        self.db_path = tmp_coach_db

    def test_read_only_rejects_writes(self):
        with SQLiteConnection(self.db_path, read_only=True) as conn:
            with pytest.raises(sqlite3.OperationalError):
                conn.execute(
                    "INSERT INTO workout_sessions (date, day_name, location, phase, last_modified, modified_by) "
                    "VALUES ('2099-12-01', 'RO Test', 'Home', 'Foundation', '2099-01-01T00:00:00Z', 'test')"
                )

    def test_read_write_works(self):
        with SQLiteConnection(self.db_path, read_only=False) as conn:
            conn.execute(
                "INSERT INTO workout_sessions (date, day_name, location, phase, last_modified, modified_by) "
                "VALUES ('2099-12-02', 'RW Test', 'Home', 'Foundation', '2099-01-01T00:00:00Z', 'test')"
            )
            conn.commit()
        # Verify it persisted
        with SQLiteConnection(self.db_path, read_only=True) as conn:
            row = conn.execute(
                "SELECT day_name FROM workout_sessions WHERE date = '2099-12-02'"
            ).fetchone()
            assert row["day_name"] == "RW Test"

    def test_foreign_keys_enabled(self):
        with SQLiteConnection(self.db_path, read_only=True) as conn:
            result = conn.execute("PRAGMA foreign_keys").fetchone()
            assert result[0] == 1

    def test_busy_timeout_set(self):
        with SQLiteConnection(self.db_path, read_only=True) as conn:
            result = conn.execute("PRAGMA busy_timeout").fetchone()
            assert result[0] == 5000


@pytest.mark.integration
class TestRemoveLoggedExercise:
    """Removing a logged exercise orphans its log row (exercise_id -> NULL)
    instead of dying with a raw 'FOREIGN KEY constraint failed' — the log keeps
    its identity via exercise_key/canonical_slug."""

    FUTURE = "2099-03-01"

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, tmp_coach_db):
        self.db_path = tmp_coach_db
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)

    def _plan_with_logged_exercise(self):
        """Create a plan and log a workout against its exercise; return the
        planned exercise's row id."""
        import sqlite3
        plan = {
            "day_name": "Logged Day",
            "blocks": [{"block_type": "strength", "title": "Main", "exercises": [
                {"id": "ex_logged", "name": "Logged Press", "type": "strength",
                 "target_sets": 3, "target_reps": "8"},
            ]}],
        }
        self.tools["set_workout_plan"](date=self.FUTURE, plan=plan)
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys = ON")
        pe = conn.execute(
            "SELECT pe.id, pe.session_id FROM planned_exercises pe "
            "JOIN workout_sessions ws ON pe.session_id = ws.id WHERE ws.date = ?",
            (self.FUTURE,)).fetchone()
        conn.execute(
            "INSERT INTO workout_session_logs (session_id, date, last_modified) VALUES (?, ?, ?)",
            (pe["session_id"], self.FUTURE, "2026-01-01T00:00:00Z"))
        log_id = conn.execute("SELECT last_insert_rowid()").fetchone()[0]
        conn.execute(
            "INSERT INTO exercise_logs (session_log_id, exercise_id, exercise_key, last_modified) "
            "VALUES (?, ?, 'ex_logged', '2026-01-01T00:00:00Z')",
            (log_id, pe["id"]))
        conn.commit()
        conn.close()
        return pe["id"]

    def _log_row(self):
        import sqlite3
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        row = conn.execute(
            "SELECT exercise_id, exercise_key FROM exercise_logs WHERE exercise_key = 'ex_logged'"
        ).fetchone()
        conn.close()
        return row

    def test_remove_exercise_orphans_the_log(self):
        self._plan_with_logged_exercise()
        result = self.tools["remove_exercise"](date=self.FUTURE, exercise_id="ex_logged")
        assert result["success"] is True
        row = self._log_row()
        assert row is not None, "log row vanished"
        assert row["exercise_id"] is None       # orphaned, not deleted
        assert row["exercise_key"] == "ex_logged"  # identity survives

    def test_remove_block_force_orphans_the_log(self):
        self._plan_with_logged_exercise()
        result = self.tools["remove_block"](date=self.FUTURE, block_position=0, force=True)
        assert result["success"] is True
        row = self._log_row()
        assert row is not None
        assert row["exercise_id"] is None
        assert row["exercise_key"] == "ex_logged"


# ==================== move_workout_plan ====================


@pytest.mark.integration
class TestMoveWorkoutPlan:
    """The one-call reschedule: identity-preserving date move, swap, and the
    guards that keep worked history pinned to the day it happened."""

    SRC, DST, THIRD = "2099-04-01", "2099-04-03", "2099-04-05"

    @pytest.fixture(autouse=True)
    def setup_mcp(self, test_app, coach_seeded_database, tmp_coach_db):
        self.db_path = tmp_coach_db
        config = MCPConfig(db_path=tmp_coach_db)
        mcp = create_mcp_server(config)
        self.tools = extract_tools(mcp)

    def _plan(self, day_name="Push"):
        return {
            "day_name": day_name,
            "location": "Gym",
            "phase": "Foundation",
            "blocks": [{
                "block_type": "strength",
                "title": "Main",
                "exercises": [
                    {"id": "m1", "name": "Move Bench", "type": "strength",
                     "target_sets": 3, "target_reps": "10"},
                ],
            }],
        }

    def _q(self, sql, *params):
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        try:
            return [dict(r) for r in conn.execute(sql, params).fetchall()]
        finally:
            conn.close()

    def _x(self, sql, *params):
        conn = sqlite3.connect(self.db_path)
        try:
            conn.execute(sql, params)
            conn.commit()
        finally:
            conn.close()

    def _session(self, date):
        rows = self._q(
            "SELECT id, day_name, last_modified, modified_by "
            "FROM workout_sessions WHERE date = ?", date)
        return rows[0] if rows else None

    # ---- the move itself -------------------------------------------------

    def test_move_relocates_plan_preserving_identity(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        before = self._session(self.SRC)
        child_ids = self._q(
            "SELECT b.id AS block_id, pe.id AS exercise_id FROM session_blocks b "
            "JOIN planned_exercises pe ON pe.block_id = b.id "
            "WHERE b.session_id = ?", before["id"])

        result = self.tools["move_workout_plan"](
            from_date=self.SRC, to_date=self.DST)

        assert result["success"] is True and result["swapped"] is False
        assert self._session(self.SRC) is None
        after = self._session(self.DST)
        # Same row moved — not a delete/recreate under a fresh id.
        assert after["id"] == before["id"]
        assert after["day_name"] == "Push"
        assert after["last_modified"] > before["last_modified"]
        assert after["modified_by"] == "mcp"
        assert self._q(
            "SELECT b.id AS block_id, pe.id AS exercise_id FROM session_blocks b "
            "JOIN planned_exercises pe ON pe.block_id = b.id "
            "WHERE b.session_id = ?", after["id"]) == child_ids

    def test_move_tombstones_source_and_clears_target(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        # The destination was deleted once: a stale tombstone sits there.
        self.tools["set_workout_plan"](date=self.DST, plan=self._plan("Doomed"))
        self.tools["delete_workout_plan"](date=self.DST)
        assert self._q("SELECT date FROM deleted_plans WHERE date = ?", self.DST)

        self.tools["move_workout_plan"](from_date=self.SRC, to_date=self.DST)

        # Vacated day tombstoned so incremental sync drops it on clients;
        # destination tombstone cleared so the arriving plan is not deleted
        # by its own history (store_plan's resurrection rule).
        assert self._q("SELECT date FROM deleted_plans WHERE date = ?", self.SRC)
        assert not self._q("SELECT date FROM deleted_plans WHERE date = ?", self.DST)

    # ---- guards ----------------------------------------------------------

    def test_move_refuses_missing_source(self):
        with pytest.raises(ValueError, match="No plan found"):
            self.tools["move_workout_plan"](from_date=self.SRC, to_date=self.DST)

    def test_move_refuses_worked_source(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        sid = self._session(self.SRC)["id"]
        self._x("INSERT INTO workout_session_logs (session_id, date, last_modified) "
                "VALUES (?, ?, ?)", sid, self.SRC, "2099-01-01T00:00:00Z")
        with pytest.raises(ValueError, match="workout log"):
            self.tools["move_workout_plan"](from_date=self.SRC, to_date=self.DST)

    def test_off_plan_logs_never_block(self):
        """An extra Zone 2 session is a resident of the DATE, not a child of
        the plan: session_id NULL, exercise rows unlinked. It must not pin the
        plan — unlike delete_workout_plan's deliberately broader date guard."""
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        for date in (self.SRC, self.DST):
            self._x("INSERT INTO workout_session_logs (session_id, date, last_modified) "
                    "VALUES (NULL, ?, ?)", date, "2099-01-01T00:00:00Z")
        log_id = self._q("SELECT id FROM workout_session_logs WHERE date = ?",
                         self.SRC)[0]["id"]
        self._x("INSERT INTO exercise_logs (session_log_id, exercise_id, exercise_key) "
                "VALUES (?, NULL, 'extra_zone2')", log_id)

        result = self.tools["move_workout_plan"](
            from_date=self.SRC, to_date=self.DST)
        assert result["success"] is True
        assert self._session(self.DST)["day_name"] == "Push"

    def test_move_refuses_occupied_target_and_names_swap(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        self.tools["set_workout_plan"](date=self.DST, plan=self._plan("Legs"))
        with pytest.raises(ValueError, match="swap"):
            self.tools["move_workout_plan"](from_date=self.SRC, to_date=self.DST)

    def test_rejects_malformed_and_same_dates(self):
        with pytest.raises(ValueError, match="YYYY-MM-DD"):
            self.tools["move_workout_plan"](from_date="04/01/2099", to_date=self.DST)
        with pytest.raises(ValueError, match="same day"):
            self.tools["move_workout_plan"](from_date=self.SRC, to_date=self.SRC)

    # ---- swap ------------------------------------------------------------

    def test_swap_exchanges_days_without_tombstones(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        self.tools["set_workout_plan"](date=self.DST, plan=self._plan("Legs"))
        push_id = self._session(self.SRC)["id"]
        legs_id = self._session(self.DST)["id"]

        result = self.tools["move_workout_plan"](
            from_date=self.SRC, to_date=self.DST, swap=True)

        assert result["swapped"] is True
        assert self._session(self.SRC)["id"] == legs_id
        assert self._session(self.DST)["id"] == push_id
        assert self._session(self.SRC)["modified_by"] == "mcp"
        assert self._session(self.DST)["modified_by"] == "mcp"
        # Neither day became empty: a tombstone on either would tell a
        # syncing client to drop a live plan.
        assert not self._q("SELECT date FROM deleted_plans WHERE date IN (?, ?)",
                           self.SRC, self.DST)

    def test_swap_clears_stale_tombstones_on_both_days(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        self.tools["set_workout_plan"](date=self.DST, plan=self._plan("Legs"))
        self._x("INSERT OR REPLACE INTO deleted_plans (date, deleted_at) VALUES (?, ?)",
                self.SRC, "2099-01-01T00:00:00Z")

        self.tools["move_workout_plan"](
            from_date=self.SRC, to_date=self.DST, swap=True)

        assert not self._q("SELECT date FROM deleted_plans WHERE date IN (?, ?)",
                           self.SRC, self.DST)

    def test_swap_refuses_empty_target(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        with pytest.raises(ValueError, match="no plan"):
            self.tools["move_workout_plan"](
                from_date=self.SRC, to_date=self.DST, swap=True)

    def test_swap_refuses_worked_target(self):
        self.tools["set_workout_plan"](date=self.SRC, plan=self._plan())
        self.tools["set_workout_plan"](date=self.DST, plan=self._plan("Legs"))
        sid = self._session(self.DST)["id"]
        self._x("INSERT INTO workout_session_logs (session_id, date, last_modified) "
                "VALUES (?, ?, ?)", sid, self.DST, "2099-01-01T00:00:00Z")
        with pytest.raises(ValueError, match="workout log"):
            self.tools["move_workout_plan"](
                from_date=self.SRC, to_date=self.DST, swap=True)


# ==================== COACH_MCP_READ_ONLY ====================


def _ro_plan(day_name: str = "Synthetic Upper Strength") -> dict:
    return {
        "day_name": day_name,
        "location": "Home",
        "phase": "Foundation",
        "blocks": [
            {
                "block_type": "warmup",
                "title": "Warmup",
                "exercises": [
                    {
                        "id": "warmup_0",
                        "name": "Mobility Prep",
                        "type": "checklist",
                        "items": ["Cat-Cow x10", "Bird-Dog x5/side"],
                    }
                ],
            },
            {
                "block_type": "strength",
                "title": "Main Lifts",
                "rest_guidance": "Rest 2 min",
                "exercises": [
                    {
                        "id": "ex_1",
                        "name": "KB Goblet Squat",
                        "type": "strength",
                        "target_sets": 3,
                        "target_reps": "10",
                    }
                ],
            },
        ],
    }


def _wire_tools(mcp_server) -> dict:
    """`{wire tool name: callable}`; fails if two listed tools share a name."""
    listed = list_tools(mcp_server)
    names = [tool.name for tool in listed]
    assert len(names) == len(set(names)), names
    return {tool.name: tool.fn for tool in listed}


@pytest.mark.integration
class TestCoachMcpReadOnly:
    """`MCPConfig(read_only=True)` refuses every write tool; reads keep working."""

    DATE_A = "2030-01-10"
    DATE_MOVE_DST = "2030-01-11"
    DATE_DELETE = "2030-01-12"
    DATE_LOGGED_EX = "2030-01-15"
    DATE_LOGGED_BLK = "2030-01-16"
    DATE_NEW_SET = "2030-01-20"
    DATE_NEW_INGEST = "2030-01-22"

    READ_TOOLS = frozenset({
        "get_workout_plan",
        "list_scheduled_dates",
        "get_workout_logs",
        "get_workout_summary",
        "search_exercises",
        "get_exercise_history",
    })

    @pytest.fixture(autouse=True)
    def setup_db(self, tmp_path):
        from modules.coach import init_database as init_coach_database
        from modules.db import DbAccessor

        self.db_path = tmp_path / "coach_read_only_test.db"
        init_coach_database(DbAccessor(self.db_path))
        seed = extract_tools(create_mcp_server(MCPConfig(db_path=self.db_path)))
        for d in (self.DATE_A, self.DATE_DELETE):
            assert seed["set_workout_plan"](date=d, plan=_ro_plan())["success"] is True
        self.pe_logged_ex_id = self._seed_logged_exercise(
            seed, self.DATE_LOGGED_EX, "ex_logged"
        )
        self.pe_logged_blk_id = self._seed_logged_exercise(
            seed, self.DATE_LOGGED_BLK, "ex_block_logged"
        )

    def _seed_logged_exercise(self, tools, date_str: str, ex_key: str) -> int:
        plan = {
            "day_name": f"Logged Day {date_str}",
            "blocks": [
                {
                    "block_type": "strength",
                    "title": "Main",
                    "exercises": [
                        {
                            "id": ex_key,
                            "name": "Barbell Bench Press",
                            "type": "strength",
                            "target_sets": 3,
                            "target_reps": "8",
                        }
                    ],
                }
            ],
        }
        assert tools["set_workout_plan"](date=date_str, plan=plan)["success"] is True
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys = ON")
        try:
            pe = conn.execute(
                "SELECT pe.id, pe.session_id FROM planned_exercises pe "
                "JOIN workout_sessions ws ON pe.session_id = ws.id "
                "WHERE ws.date = ? AND pe.exercise_key = ?",
                (date_str, ex_key),
            ).fetchone()
            assert pe is not None
            conn.execute(
                "INSERT INTO workout_session_logs (session_id, date, last_modified) "
                "VALUES (?, ?, ?)",
                (pe["session_id"], date_str, f"{date_str}T09:00:00Z"),
            )
            log_id = conn.execute("SELECT last_insert_rowid()").fetchone()[0]
            conn.execute(
                "INSERT INTO exercise_logs "
                "(session_log_id, exercise_id, exercise_key, last_modified) "
                "VALUES (?, ?, ?, ?)",
                (log_id, pe["id"], ex_key, f"{date_str}T09:00:00Z"),
            )
            conn.commit()
            return int(pe["id"])
        finally:
            conn.close()

    def _fetch_exercise_log(self, date_str: str, ex_key: str):
        conn = sqlite3.connect(self.db_path)
        conn.row_factory = sqlite3.Row
        try:
            return conn.execute(
                "SELECT el.exercise_id, el.exercise_key "
                "FROM exercise_logs el "
                "JOIN workout_session_logs sl ON el.session_log_id = sl.id "
                "WHERE sl.date = ? AND el.exercise_key = ?",
                (date_str, ex_key),
            ).fetchone()
        finally:
            conn.close()

    def _snapshot(self):
        conn = sqlite3.connect(f"file:{self.db_path}?mode=ro", uri=True)
        try:
            dump = list(conn.iterdump())
        finally:
            conn.close()
        return self.db_path.read_bytes(), dump

    def _write_calls(self, sequential: bool = False):
        """One call per write tool, each valid against the seed.

        `sequential=True` runs them in order on one db: `add_block` has already
        added a third block when `reorder_blocks` runs.
        """
        block_order = [1, 0, 2] if sequential else [1, 0]
        return {
            "set_workout_plan": lambda t: t["set_workout_plan"](
                date=self.DATE_NEW_SET, plan=_ro_plan("New Plan")),
            "update_exercise": lambda t: t["update_exercise"](
                date=self.DATE_A, exercise_id="ex_1", updates={"target_sets": 5}),
            "add_exercise": lambda t: t["add_exercise"](
                date=self.DATE_A,
                exercise={
                    "id": "ex_added",
                    "name": "DB Romanian Deadlift",
                    "type": "strength",
                    "target_sets": 3,
                    "target_reps": "10",
                },
                block_position=1),
            "update_plan_metadata": lambda t: t["update_plan_metadata"](
                date=self.DATE_A, updates={"day_name": "Renamed Day"}),
            "add_block": lambda t: t["add_block"](
                date=self.DATE_A, block={"block_type": "cardio", "title": "Finisher"}),
            "update_block": lambda t: t["update_block"](
                date=self.DATE_A, block_position=1, updates={"title": "Renamed Block"}),
            "reorder_blocks": lambda t: t["reorder_blocks"](
                date=self.DATE_A, order=block_order),
            "move_workout_plan": lambda t: t["move_workout_plan"](
                from_date=self.DATE_A, to_date=self.DATE_MOVE_DST),
            "delete_workout_plan": lambda t: t["delete_workout_plan"](date=self.DATE_DELETE),
            "remove_exercise": lambda t: t["remove_exercise"](
                date=self.DATE_LOGGED_EX, exercise_id="ex_logged"),
            "remove_block": lambda t: t["remove_block"](
                date=self.DATE_LOGGED_BLK, block_position=0, force=True),
            "ingest_training_program": lambda t: t["ingest_training_program"](
                plans={self.DATE_NEW_INGEST: _ro_plan("Ingested")}),
        }

    def _read_calls(self, tools):
        return {
            "get_workout_plan": tools["get_workout_plan"](
                start_date="2030-01-01", end_date="2030-01-31"),
            "list_scheduled_dates": tools["list_scheduled_dates"](
                start_date="2030-01-01", end_date="2030-01-31"),
            "get_workout_logs": tools["get_workout_logs"](
                start_date="2030-01-01", end_date="2030-01-31"),
            "get_workout_summary": tools["get_workout_summary"](days=30),
            "search_exercises": tools["search_exercises"](query="Goblet"),
            "get_exercise_history": tools["get_exercise_history"](
                exercise_slug="barbell_bench_press"),
        }

    def test_tool_set_is_fully_classified(self):
        tools = _wire_tools(create_mcp_server(MCPConfig(db_path=self.db_path)))
        assert set(self._write_calls()) | self.READ_TOOLS == set(tools)
        assert not set(self._write_calls()) & self.READ_TOOLS

    def test_read_only_probe_inputs_are_valid_on_the_seed(self, tmp_path):
        """Each probe used under the flag succeeds alone on a writable copy of the seed,
        so the read-only refusal is the flag's and never input validation."""
        seed_bytes = self.db_path.read_bytes()
        for name, call in self._write_calls().items():
            copy = tmp_path / f"probe_{name}.db"
            copy.write_bytes(seed_bytes)
            tools = _wire_tools(create_mcp_server(MCPConfig(db_path=copy)))
            res = call(tools)
            if name == "ingest_training_program":
                assert res["success_count"] == 1 and res["failed_count"] == 0, res
            else:
                assert res["success"] is True, (name, res)

    def test_read_only_refuses_every_write_tool_and_leaves_db_unchanged(self):
        before = self._snapshot()
        tools = _wire_tools(
            create_mcp_server(MCPConfig(db_path=self.db_path, read_only=True))
        )
        write_calls = self._write_calls()
        assert set(write_calls) == set(tools) - self.READ_TOOLS

        for name, call in write_calls.items():
            if name == "ingest_training_program":
                res = call(tools)
                assert res["success_count"] == 0
                assert res["failed_count"] == 1
                assert "COACH_MCP_READ_ONLY" in res["failed"][0]["error"]
                continue
            with pytest.raises((PermissionError, ValueError), match="COACH_MCP_READ_ONLY"):
                call(tools)

        after = self._snapshot()
        assert after[1] == before[1]
        assert after[0] == before[0]

        # Reads work under the flag and see the unchanged seed.
        reads = self._read_calls(tools)
        assert set(reads) == self.READ_TOOLS
        assert [p["date"] for p in reads["get_workout_plan"]] == [
            self.DATE_A, self.DATE_DELETE, self.DATE_LOGGED_EX, self.DATE_LOGGED_BLK,
        ]
        assert reads["list_scheduled_dates"] == [
            self.DATE_A, self.DATE_DELETE, self.DATE_LOGGED_EX, self.DATE_LOGGED_BLK,
        ]
        assert len(reads["get_workout_logs"]) == 2
        assert isinstance(reads["get_workout_summary"], dict)
        assert any(e["slug"] == "kb_goblet_squat" for e in reads["search_exercises"])
        assert isinstance(reads["get_exercise_history"], dict)
        plan_a = reads["get_workout_plan"][0]["plan"]
        assert plan_a["day_name"] == "Synthetic Upper Strength"
        assert plan_a["blocks"][1]["exercises"][0]["target_sets"] == 3
        assert self._fetch_exercise_log(self.DATE_LOGGED_EX, "ex_logged")[
            "exercise_id"] == self.pe_logged_ex_id
        assert self._fetch_exercise_log(self.DATE_LOGGED_BLK, "ex_block_logged")[
            "exercise_id"] == self.pe_logged_blk_id

        for config in (
            MCPConfig(db_path=self.db_path, read_only=True),
            MCPConfig(db_path=self.db_path),
        ):
            with DatabaseManager(config).get_connection(read_only=True) as conn:
                assert conn.execute("SELECT COUNT(*) FROM workout_sessions").fetchone()[0] == 4
                with pytest.raises(sqlite3.OperationalError) as ro_exc:
                    conn.execute("DELETE FROM workout_sessions")
                assert ro_exc.value.sqlite_errorname == "SQLITE_READONLY"

        # Reads and read-only connections left the database untouched too.
        after_reads = self._snapshot()
        assert after_reads[1] == before[1]
        assert after_reads[0] == before[0]

    def test_same_write_tools_succeed_with_flag_off(self):
        tools = _wire_tools(
            create_mcp_server(MCPConfig(db_path=self.db_path, read_only=False))
        )
        results = {
            name: call(tools) for name, call in self._write_calls(sequential=True).items()
        }
        assert results["update_exercise"]["updated_exercise"]["target_sets"] == 5

        ingest = results.pop("ingest_training_program")
        assert ingest["success_count"] == 1 and ingest["failed_count"] == 0
        for name, res in results.items():
            assert res["success"] is True, name

        assert tools["get_workout_plan"](start_date=self.DATE_A, end_date=self.DATE_A) == []
        assert tools["get_workout_plan"](
            start_date=self.DATE_DELETE, end_date=self.DATE_DELETE) == []
        moved = tools["get_workout_plan"](
            start_date=self.DATE_MOVE_DST, end_date=self.DATE_MOVE_DST)
        assert len(moved) == 1
        assert moved[0]["plan"]["day_name"] == "Renamed Day"
        moved_ex_1 = [
            ex for blk in moved[0]["plan"]["blocks"] for ex in blk.get("exercises", [])
            if ex["id"] == "ex_1"
        ]
        assert len(moved_ex_1) == 1
        assert moved_ex_1[0]["target_sets"] == 5
        assert [b["title"] for b in moved[0]["plan"]["blocks"]] == [
            "Renamed Block", "Warmup", "Finisher",
        ]
        assert tools["list_scheduled_dates"](
            start_date="2030-01-01", end_date="2030-01-31"
        ) == [
            self.DATE_MOVE_DST, self.DATE_LOGGED_EX, self.DATE_LOGGED_BLK,
            self.DATE_NEW_SET, self.DATE_NEW_INGEST,
        ]

        # Log-orphaning on remove_exercise / remove_block(force=True).
        ex_log = self._fetch_exercise_log(self.DATE_LOGGED_EX, "ex_logged")
        assert ex_log is not None
        assert ex_log["exercise_id"] is None
        assert ex_log["exercise_key"] == "ex_logged"
        blk_log = self._fetch_exercise_log(self.DATE_LOGGED_BLK, "ex_block_logged")
        assert blk_log is not None
        assert blk_log["exercise_id"] is None
        assert blk_log["exercise_key"] == "ex_block_logged"

    def test_server_starts_and_database_manager_refuses_writes_under_flag(self):
        config = MCPConfig(db_path=self.db_path, read_only=True)
        create_mcp_server(config)
        db = DatabaseManager(config)
        for attempt in (
            lambda: db.get_connection(read_only=False),
            lambda: db.execute_write(
                "UPDATE workout_sessions SET day_name = 'X' WHERE date = ?", [self.DATE_A]),
            lambda: db.execute_query(
                "DELETE FROM workout_sessions", read_only=False),
        ):
            with pytest.raises(PermissionError, match="COACH_MCP_READ_ONLY"):
                attempt()
        with pytest.raises(PermissionError, match="COACH_MCP_READ_ONLY"):
            with db.transaction():
                pass
        assert db.execute_query(
            "SELECT day_name FROM workout_sessions WHERE date = ?", [self.DATE_A]
        ) == [{"day_name": "Synthetic Upper Strength"}]


@pytest.mark.unit
class TestConfigFromEnv:
    """`config_from_env` reads `COACH_DB_PATH` and `COACH_MCP_READ_ONLY` ("1" only)."""

    def test_flag_values(self, tmp_path, monkeypatch):
        from coach_mcp.server import READ_ONLY_ENV_VAR, config_from_env

        assert READ_ONLY_ENV_VAR == "COACH_MCP_READ_ONLY"
        db_path = tmp_path / "coach_env_test.db"
        monkeypatch.setenv("COACH_DB_PATH", str(db_path))

        monkeypatch.delenv("COACH_MCP_READ_ONLY", raising=False)
        cfg = config_from_env()
        assert cfg.db_path == db_path
        assert cfg.read_only is False

        for value, expected in (("1", True), ("0", False), ("", False), ("true", False)):
            monkeypatch.setenv("COACH_MCP_READ_ONLY", value)
            assert config_from_env().read_only is expected, value

    def test_create_mcp_server_without_config_uses_env(self, tmp_path, monkeypatch):
        from modules.coach import init_database as init_coach_database
        from modules.db import DbAccessor

        db_path = tmp_path / "coach_env_server.db"
        init_coach_database(DbAccessor(db_path))
        monkeypatch.setenv("COACH_DB_PATH", str(db_path))
        monkeypatch.setenv("COACH_MCP_READ_ONLY", "1")
        tools = extract_tools(create_mcp_server())
        with pytest.raises((PermissionError, ValueError), match="COACH_MCP_READ_ONLY"):
            tools["set_workout_plan"](date="2030-01-05", plan=_ro_plan())

        monkeypatch.delenv("COACH_MCP_READ_ONLY")
        tools = extract_tools(create_mcp_server())
        assert tools["set_workout_plan"](date="2030-01-05", plan=_ro_plan())["success"] is True

    def test_default_db_path_when_unset(self, monkeypatch):
        from coach_mcp.server import _DEFAULT_DB_PATH, config_from_env

        monkeypatch.delenv("COACH_DB_PATH", raising=False)
        monkeypatch.delenv("COACH_MCP_READ_ONLY", raising=False)
        assert config_from_env().db_path == _DEFAULT_DB_PATH
