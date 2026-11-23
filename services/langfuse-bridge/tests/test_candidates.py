from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.candidates import build_candidates, column_filter_matches, latest_verified_score, normalize_data_type  # noqa: E402

ENV = "poc"


def _rule(**overrides):
    rule = {
        "id": "rule-1",
        "enabled": True,
        "sampling": 1.0,
        "filter": [
            {"column": "environment", "operator": "any of", "value": [ENV]},
            {"column": "name", "operator": "any of", "value": ["remote-agent-http"]},
        ],
        "evaluator_assignments": [{"evaluator_id": "eval-1"}],
    }
    rule.update(overrides)
    return rule


def _evaluator(**overrides):
    evaluator = {
        "id": "eval-1",
        "name": "answer judge",
        "type": "llm_as_judge",
        "status": "active",
        "paused_at": None,
        "output_definition": {"data_type": "BOOLEAN"},
    }
    evaluator.update(overrides)
    return evaluator


def _score(**overrides):
    score = {
        "name": "answer_ok",
        "data_type": "BOOLEAN",
        "source": "EVAL",
        "environment": ENV,
        "timestamp": "2026-11-01T00:00:00+00:00",
        "metadata": {"evaluation_rule_id": "rule-1", "evaluator_id": "eval-1"},
    }
    score.update(overrides)
    return score


def test_normalize_data_type_is_strict():
    assert normalize_data_type("BOOLEAN") == "boolean"
    assert normalize_data_type("  Numeric ") == "numeric"
    assert normalize_data_type("booleanish") is None
    assert normalize_data_type(None) is None


def test_column_filter_requires_every_condition_to_match():
    filters = [{"column": "name", "operator": "any of", "value": ["remote-agent-http", "other"]}]
    assert column_filter_matches(filters, "name", "remote-agent-http")
    assert not column_filter_matches(filters, "name", "missing")
    assert not column_filter_matches([{"column": "name", "operator": "none of", "value": ["x"]}], "name", "x")


def test_candidate_is_unverified_without_real_score():
    rows = build_candidates(rules=[_rule()], evaluators=[_evaluator()], scores=[], environment=ENV)
    assert len(rows) == 1
    candidate = rows[0]
    assert candidate["verified"] is False
    assert candidate["score_name"] is None
    # 名称未验证时，类型退回 Evaluator 声明的 outputDefinition
    assert candidate["data_type"] == "boolean"


def test_candidate_becomes_verified_from_latest_matching_score():
    scores = [
        _score(name="old_name", timestamp="2026-11-01T00:00:00+00:00"),
        _score(name="new_name", timestamp="2026-11-05T00:00:00+00:00"),
    ]
    rows = build_candidates(rules=[_rule()], evaluators=[_evaluator()], scores=scores, environment=ENV)
    candidate = rows[0]
    assert candidate["verified"] is True
    assert candidate["score_name"] == "new_name"
    assert candidate["data_type"] == "boolean"


def test_code_evaluator_without_output_definition_relies_on_score():
    evaluator = _evaluator(type="code", output_definition=None, name="")
    unverified = build_candidates(rules=[_rule()], evaluators=[evaluator], scores=[], environment=ENV)
    assert unverified[0]["data_type"] is None
    assert unverified[0]["evaluator_name"] == "eval-1"  # 名称缺失时回退到 ID

    verified = build_candidates(rules=[_rule()], evaluators=[evaluator], scores=[_score()], environment=ENV)
    assert verified[0]["verified"] is True
    assert verified[0]["data_type"] == "boolean"


def test_filters_exclude_disabled_zero_sampling_and_wrong_targets():
    evaluators = [_evaluator()]
    assert build_candidates(rules=[_rule(enabled=False)], evaluators=evaluators, scores=[], environment=ENV) == []
    assert build_candidates(rules=[_rule(sampling=0)], evaluators=evaluators, scores=[], environment=ENV) == []
    assert build_candidates(rules=[_rule(sampling=True)], evaluators=evaluators, scores=[], environment=ENV) == []
    wrong_name = _rule(filter=[{"column": "name", "operator": "any of", "value": ["replay-span"]}])
    assert build_candidates(rules=[wrong_name], evaluators=evaluators, scores=[], environment=ENV) == []
    wrong_env = _rule(filter=[{"column": "environment", "operator": "any of", "value": ["production"]}])
    assert build_candidates(rules=[wrong_env], evaluators=evaluators, scores=[], environment=ENV) == []


def test_paused_or_inactive_evaluator_is_excluded():
    rules = [_rule()]
    assert build_candidates(
        rules=rules, evaluators=[_evaluator(status="paused")], scores=[], environment=ENV
    ) == []
    assert build_candidates(
        rules=rules, evaluators=[_evaluator(paused_at="2026-11-01T00:00:00Z")], scores=[], environment=ENV
    ) == []


def test_score_must_match_rule_environment_and_source():
    rules = [_rule()]
    evaluators = [_evaluator()]
    wrong_env = [_score(environment="production")]
    wrong_source = [_score(source="API")]
    wrong_rule = [_score(metadata={"evaluation_rule_id": "other", "evaluator_id": "eval-1"})]
    for scores in (wrong_env, wrong_source, wrong_rule):
        rows = build_candidates(rules=rules, evaluators=evaluators, scores=scores, environment=ENV)
        assert rows[0]["verified"] is False


def test_latest_verified_score_ignores_blank_names():
    _, _, verified = latest_verified_score(
        [_score(name="   ", timestamp="2026-11-09T00:00:00+00:00")],
        rule_id="rule-1",
        evaluator_id="eval-1",
        environment=ENV,
    )
    assert verified is False
