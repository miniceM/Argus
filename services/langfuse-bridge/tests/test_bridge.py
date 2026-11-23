from __future__ import annotations

import sys
from datetime import UTC, datetime
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.config import Settings  # noqa: E402
from app.gateway import LangfuseGateway, clear_candidates_cache  # noqa: E402
from app.main import app, get_gateway  # noqa: E402


class _Obj:
    """最小鸭子类型对象，模拟 SDK 返回的模型。"""

    def __init__(self, **kwargs):
        self.__dict__.update(kwargs)


class _Dto(_Obj):
    """带 model_dump 的对象，模拟 SDK 生成的 pydantic 模型。"""

    def model_dump(self):
        return dict(self.__dict__)


class _FakeApi:
    def __init__(self, projects=None, scores=None, error=None, rules=None, evaluators=None, observations=None):
        self._projects = projects or []
        self._scores = scores or []
        self._error = error
        self._rules = rules or []
        self._evaluators = evaluators or []
        self._observations = observations or []
        self.projects = _Obj(get=self._get_projects)
        self.scores_v3 = _Obj(get_many_v3=self._get_scores)
        self.evaluation_rules = _Obj(list=lambda **_: _Obj(data=self._rules, meta=_Obj(cursor=None)))
        self.evaluators = _Obj(list=lambda **_: _Obj(data=self._evaluators, meta=_Obj(cursor=None)))
        self.observations = _Obj(get_many=lambda **_: _Obj(data=self._observations))

    def _get_projects(self, **_):
        if self._error:
            raise self._error
        return _Obj(data=[_Obj(id=pid) for pid in self._projects])

    def _get_scores(self, **kwargs):
        if self._error:
            raise self._error
        return _Obj(data=self._scores)


class _FakeLangfuse:
    def __init__(self, api, dataset=None, dataset_error=None):
        self.api = api
        self._dataset = dataset
        self._dataset_error = dataset_error

    def get_dataset(self, name, version=None):
        if self._dataset_error:
            raise self._dataset_error
        return self._dataset


class _UpstreamHttpError(Exception):
    def __init__(self, status_code: int):
        super().__init__("upstream failed")
        self.status_code = status_code


def _settings(project_id: str | None = None) -> Settings:
    return Settings(
        base_url="https://langfuse.example",
        public_key="pk-lf-test",
        secret_key="sk-lf-test",
        project_id=project_id,
        timeout_seconds=5,
    )


def _client(gateway: LangfuseGateway) -> TestClient:
    app.dependency_overrides[get_gateway] = lambda: gateway
    return TestClient(app)


@pytest.fixture(autouse=True)
def _clear_overrides():
    clear_candidates_cache()
    yield
    app.dependency_overrides.clear()
    clear_candidates_cache()


def test_healthz_reports_configuration_state():
    unconfigured = LangfuseGateway(Settings(None, None, None, None, 5))
    with _client(unconfigured) as client:
        body = client.get("/healthz").json()
    assert body["status"] == "ok"
    assert body["configured"] is False


def test_connection_fails_closed_without_credentials():
    gateway = LangfuseGateway(Settings(None, None, None, None, 5))
    with _client(gateway) as client:
        response = client.get("/api/v1/connection")
    assert response.status_code == 503
    assert response.json()["error"]["code"] == "BRIDGE_NOT_CONFIGURED"


def test_connection_detects_project_mismatch():
    gateway = LangfuseGateway(_settings(project_id="p-expected"))
    gateway._client = _FakeLangfuse(_FakeApi(projects=["p-other"]))
    with _client(gateway) as client:
        response = client.get("/api/v1/connection")
    assert response.status_code == 409
    assert response.json()["error"]["code"] == "LANGFUSE_PROJECT_MISMATCH"


def test_connection_verifies_single_project():
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(projects=["p-1"]))
    with _client(gateway) as client:
        body = client.get("/api/v1/connection").json()
    assert body["verified"] is True
    assert body["project_id"] == "p-1"


def test_dataset_snapshot_is_sorted_and_digest_is_stable():
    items = [
        _Obj(id="b", input={"q": 2}, expected_output={"a": 2}, metadata=None),
        _Obj(id="a", input={"q": 1}, expected_output={"a": 1}, metadata={"k": "v"}),
    ]
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(), dataset=_Obj(id="ds-1", items=items))
    with _client(gateway) as client:
        first = client.get("/api/v1/datasets/demo").json()
    assert [item["id"] for item in first["items"]] == ["a", "b"]
    assert first["items_count"] == 2
    assert first["snapshot_digest"].startswith("")

    reversed_gateway = LangfuseGateway(_settings())
    reversed_gateway._client = _FakeLangfuse(_FakeApi(), dataset=_Obj(id="ds-1", items=list(reversed(items))))
    with _client(reversed_gateway) as client:
        second = client.get("/api/v1/datasets/demo").json()
    assert second["snapshot_digest"] == first["snapshot_digest"]


def test_dataset_rejects_non_utc_version():
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(), dataset=_Obj(id="ds", items=[]))
    with _client(gateway) as client:
        response = client.get("/api/v1/datasets/demo", params={"version": "2026-11-01T00:00:00+08:00"})
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "INVALID_DATASET_VERSION"


def test_dataset_not_found_maps_to_404():
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(), dataset_error=_UpstreamHttpError(404))
    with _client(gateway) as client:
        response = client.get("/api/v1/datasets/missing")
    assert response.status_code == 404
    assert response.json()["error"]["code"] == "LANGFUSE_NOT_FOUND"


def test_scores_are_normalized_with_provenance():
    row = _Obj(
        id="s-1",
        name="answer_ok",
        data_type="BOOLEAN",
        value=True,
        source="EVAL",
        comment=None,
        metadata={"evaluation_rule_id": "rule-1", "evaluator_id": "eval-1", "evaluator_version_id": "v3"},
        subject=_Obj(kind="observation", id="obs-1", trace_id="trace-1"),
    )
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(scores=[row]))
    with _client(gateway) as client:
        body = client.get("/api/v1/scores", params={"trace_id": "trace-1", "source": "EVAL"}).json()
    assert body["count"] == 1
    score = body["scores"][0]
    assert score["data_type"] == "BOOLEAN"
    assert score["value"] is True
    assert score["evaluation_rule_id"] == "rule-1"
    assert score["observation_id"] == "obs-1"



    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(error=_UpstreamHttpError(401)))
    with _client(gateway) as client:
        response = client.get("/api/v1/scores", params={"trace_id": "t"})
    assert response.status_code == 502
    body = response.json()
    assert body["error"]["code"] == "LANGFUSE_AUTH_FAILED"
    assert "sk-lf-test" not in response.text


def _managed_rule(**overrides):
    rule = {
        "id": "rule-1",
        "enabled": True,
        "sampling": 1.0,
        "filter": [
            {"column": "environment", "operator": "any of", "value": ["poc"]},
            {"column": "name", "operator": "any of", "value": ["remote-agent-http"]},
        ],
        "evaluator_assignments": [{"evaluator_id": "eval-1"}],
    }
    rule.update(overrides)
    return _Dto(**rule)


def test_candidates_endpoint_reports_verified_and_unverified():
    evaluators = [
        _Dto(
            id="eval-1",
            name="answer judge",
            type="llm_as_judge",
            status="active",
            paused_at=None,
            output_definition={"data_type": "BOOLEAN"},
        )
    ]
    scores = [
        _Dto(
            name="answer_ok",
            data_type="BOOLEAN",
            source="EVAL",
            environment="poc",
            timestamp="2026-11-01T00:00:00+00:00",
            metadata={"evaluation_rule_id": "rule-1", "evaluator_id": "eval-1"},
        )
    ]
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(rules=[_managed_rule()], evaluators=evaluators, scores=scores))
    with _client(gateway) as client:
        body = client.get("/api/v1/managed-score-candidates", params={"environment": "poc"}).json()
    assert body["count"] == 1
    candidate = body["candidates"][0]
    assert candidate["verified"] is True
    assert candidate["score_name"] == "answer_ok"
    assert candidate["data_type"] == "boolean"


def test_candidates_endpoint_requires_environment():
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi())
    with _client(gateway) as client:
        response = client.get("/api/v1/managed-score-candidates", params={"environment": "  "})
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "INVALID_ENVIRONMENT"


def test_observations_endpoint_hides_payloads():
    item = _Dto(
        id="obs-1",
        trace_id="trace-1",
        name="remote-agent-http",
        type="TOOL",
        parent_observation_id=None,
        start_time=datetime(2026, 11, 1, tzinfo=UTC),
        end_time=None,
        level=None,
        environment="poc",
        input={"secret": "should-not-leak"},
        output={"answer": "should-not-leak"},
    )
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(observations=[item]))
    with _client(gateway) as client:
        response = client.get("/api/v1/observations", params={"trace_id": "trace-1"})
    body = response.json()
    assert body["count"] == 1
    assert body["observations"][0]["name"] == "remote-agent-http"
    assert "should-not-leak" not in response.text


def test_upstream_auth_failure_is_mapped_without_leaking_details():
    gateway = LangfuseGateway(_settings())
    gateway._client = _FakeLangfuse(_FakeApi(error=_UpstreamHttpError(401)))
    with _client(gateway) as client:
        response = client.get("/api/v1/scores", params={"trace_id": "t"})
    assert response.status_code == 502
    body = response.json()
    assert body["error"]["code"] == "LANGFUSE_AUTH_FAILED"
    assert "sk-lf-test" not in response.text
