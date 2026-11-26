from __future__ import annotations

import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import dataset_runs  # noqa: E402
from app.config import Settings  # noqa: E402
from app.gateway import BridgeError  # noqa: E402
from app.models import DatasetRunItemInput, DatasetRunRequest, ItemScoreInput  # noqa: E402
from app.run_traces import Emitted  # noqa: E402


class _Duplicate(Exception):
    status_code = 409


class _NotFound(Exception):
    status_code = 404


def _settings(configured: bool = True, project_id: str | None = "proj-1") -> Settings:
    return Settings(
        base_url="https://lf.example" if configured else None,
        public_key="pk" if configured else None,
        secret_key="sk" if configured else None,
        project_id=project_id,
        timeout_seconds=5,
    )


def _request(items: list[DatasetRunItemInput] | None = None, run_name: str = "argus-abc123456789"):
    return DatasetRunRequest(
        dataset_name="ds",
        run_name=run_name,
        items=items
        if items is not None
        else [
            DatasetRunItemInput(
                dataset_item_id="i-1",
                trace_id="a" * 32,
                name="i-1",
                output={"ok": True},
                expected_output={"ok": True},
                scores=[ItemScoreInput(name="intent_match", value=1.0)],
            ),
        ],
    )


class _FakeClient:
    """同时支持 v3（dataset run）与 v4（experiment）两条路径的桩客户端。"""

    def __init__(
        self,
        *,
        version: str = "3.20.0",
        run_exists: bool = True,
        duplicate: bool = False,
        dataset_exists: bool = True,
        health_fails: bool = False,
        experiment_visible: bool = True,
    ):
        self.created: list[dict] = []
        self.scores_created: list[dict] = []
        self.duplicate = duplicate
        self.run_exists = run_exists
        self.dataset_exists = dataset_exists
        self.health_fails = health_fails
        self.experiment_visible = experiment_visible
        self.version = version
        self.api = SimpleNamespace(
            dataset_run_items=SimpleNamespace(create=self._create),
            datasets=SimpleNamespace(get=self._dataset, get_runs=self._runs),
            projects=SimpleNamespace(get=lambda **_: SimpleNamespace(data=[SimpleNamespace(id="proj-1")])),
            health=SimpleNamespace(health=self._health),
            experiments=SimpleNamespace(list=self._experiments),
            scores=SimpleNamespace(create=self._score),
        )

    def _health(self, request_options=None):  # noqa: ARG002
        if self.health_fails:
            raise RuntimeError("health 不可用")
        return SimpleNamespace(version=self.version, status="OK")

    def _create(self, **kwargs):
        if self.duplicate:
            raise _Duplicate()
        self.created.append({"run_name": kwargs.get("run_name"), "trace_id": kwargs.get("trace_id")})
        return SimpleNamespace(id="run-item-1", dataset_run_id="85590fca-1301-489b-b486-f3fe504de2dd")

    def _score(self, **kwargs):
        self.scores_created.append(
            {"id": kwargs.get("id"), "name": kwargs.get("name"), "value": kwargs.get("value"),
             "trace_id": kwargs.get("trace_id"), "observation_id": kwargs.get("observation_id")}
        )
        return SimpleNamespace(id=kwargs.get("id"))

    def _experiments(self, **kwargs):  # noqa: ARG002
        data = [SimpleNamespace(id="7233493ad30a9243")] if self.experiment_visible else []
        return SimpleNamespace(data=data)

    def _dataset(self, dataset_name, request_options=None):  # noqa: ARG002
        if not self.dataset_exists:
            raise _NotFound()
        return SimpleNamespace(id="ds-id")

    def _runs(self, dataset_name, limit=100, request_options=None):  # noqa: ARG002
        data = [SimpleNamespace(id="run-1", name="argus-abc123456789")] if self.run_exists else []
        return SimpleNamespace(data=data)


@pytest.fixture(autouse=True)
def _isolate(monkeypatch):
    """不打网络，且每个用例都清掉版本缓存（否则上一个用例的 3.x 会污染下一个）。"""
    # 后台再确认会起线程，让同步用例保持确定性；单独用例显式测它
    monkeypatch.setattr(dataset_runs, "_schedule_score_refine", lambda *a, **k: None)
    monkeypatch.setattr(
        dataset_runs,
        "emit_run_traces",
        lambda *args, **kwargs: Emitted(
            written=len(kwargs["items"]),
            span_ids={item.dataset_item_id: "0" * 15 + "1" for item in kwargs["items"]},
        ),
    )
    monkeypatch.setattr(dataset_runs, "_VERSION_CACHE", {})


# ---------------- v3：dataset run 路径 ----------------


def test_v3_returns_run_path_and_counts():
    result = dataset_runs.write_dataset_run(_settings(), _FakeClient(), _request())

    assert result.sync_mode == "DATASET_RUN"
    assert result.run_id == "run-1"
    assert result.run_url_path == "/project/proj-1/datasets/ds-id/runs/run-1"
    assert result.items_linked == 1 and result.items_skipped == 0
    assert result.traces == 1


def test_v3_duplicate_item_is_skipped_not_failed():
    result = dataset_runs.write_dataset_run(_settings(), _FakeClient(duplicate=True), _request())

    assert result.items_skipped == 1
    assert result.items_failed == 0


def test_v3_run_not_visible_after_linking_is_502():
    with pytest.raises(BridgeError) as caught:
        dataset_runs.write_dataset_run(_settings(), _FakeClient(run_exists=False), _request())
    assert caught.value.code == "DATASET_RUN_NOT_VISIBLE"


# ---------------- v4：experiment 路径 ----------------


def test_v4_builds_experiment_results_path():
    """内网 4.x：链接必须是 /experiments/results?c=<experiment id>，且不再调 v3 的 run item 接口。"""
    client = _FakeClient(version="4.68.0")
    result = dataset_runs.write_dataset_run(_settings(), client, _request())

    assert result.sync_mode == "EXPERIMENT"
    assert result.run_id == ""
    assert result.experiment_id and len(result.experiment_id) == 16
    assert result.run_url_path == (
        f"/project/proj-1/experiments/results?c={result.experiment_id}"
    )
    assert client.created == []  # v4 已废弃 dataset run item，不该再打
    assert result.experiment_visible is True
    assert result.items_linked == 1
    assert result.traces == 1


def test_v4_experiment_id_is_stable_across_resync():
    """同一次 Launch 重复同步必须落回同一个实验，否则重试会在 Langfuse 里堆重复实验。"""
    first = dataset_runs.write_dataset_run(_settings(), _FakeClient(version="4.68.0"), _request())
    second = dataset_runs.write_dataset_run(_settings(), _FakeClient(version="4.68.0"), _request())

    assert first.experiment_id == second.experiment_id


def test_v4_different_runs_get_different_experiment_ids():
    a = dataset_runs.write_dataset_run(
        _settings(), _FakeClient(version="4.68.0"), _request(run_name="argus-aaa")
    )
    b = dataset_runs.write_dataset_run(
        _settings(), _FakeClient(version="4.68.0"), _request(run_name="argus-bbb")
    )

    assert a.experiment_id != b.experiment_id


def test_v4_missing_dataset_still_syncs():
    """数据集在 Langfuse 不存在时不阻断：实验仍按 id 归组，只是少了条目强关联。"""
    result = dataset_runs.write_dataset_run(
        _settings(), _FakeClient(version="4.68.0", dataset_exists=False), _request()
    )

    assert result.sync_mode == "EXPERIMENT"
    assert result.dataset_id == ""
    assert result.run_url_path.endswith(f"c={result.experiment_id}")


def test_version_probe_failure_defaults_to_v4():
    """探测失败按 v4 处理（Cloud 与内网都是 v4，v3 才是少数）。"""
    result = dataset_runs.write_dataset_run(
        _settings(), _FakeClient(health_fails=True), _request()
    )

    assert result.sync_mode == "EXPERIMENT"


# ---------------- 公共校验 ----------------


def test_not_configured_is_503():
    with pytest.raises(BridgeError) as caught:
        dataset_runs.write_dataset_run(_settings(configured=False), _FakeClient(), _request())
    assert caught.value.status_code == 503


def test_empty_items_rejected_by_schema():
    """条目为空在模型层就被拒（min_length=1），不会走到写 trace 那一步。"""
    from pydantic import ValidationError

    with pytest.raises(ValidationError):
        DatasetRunRequest(dataset_name="ds", run_name="r", items=[])


def test_v4_writes_item_scores_onto_root_observation():
    """没有分数，Langfuse 实验对比页只会显示 No scores selected —— 必须挂到条目根 observation 上。"""
    client = _FakeClient(version="4.68.0")
    result = dataset_runs.write_dataset_run(_settings(), client, _request())

    assert result.scores_written == 1
    score = client.scores_created[0]
    assert score["name"] == "intent_match"
    assert score["value"] == 1.0
    assert score["trace_id"] == "a" * 32
    assert score["observation_id"] == "0" * 15 + "1"
    assert score["id"].startswith("score:argus-abc123456789:i-1:")


def test_v4_score_id_is_stable_across_resync():
    """同一条分数重复同步必须落到同一个 id（upsert），否则对比页会出现重复列。"""
    first = _FakeClient(version="4.68.0")
    second = _FakeClient(version="4.68.0")
    dataset_runs.write_dataset_run(_settings(), first, _request())
    dataset_runs.write_dataset_run(_settings(), second, _request())

    assert first.scores_created[0]["id"] == second.scores_created[0]["id"]


def test_v4_item_without_scores_writes_nothing():
    """没分数的条目就写 0 条：不为了"看起来有数据"造一个假分数。"""
    items = [
        DatasetRunItemInput(dataset_item_id="i-1", trace_id="a" * 32, name="i-1", output={"ok": True})
    ]
    client = _FakeClient(version="4.68.0")
    result = dataset_runs.write_dataset_run(_settings(), client, _request(items=items))

    assert result.scores_written == 0
    assert client.scores_created == []


def test_refine_rewrites_scores_once_experiment_is_visible():
    """摄入完成后重写一遍分数：此时 observation 一定已落地，绑定更稳。"""
    client = _FakeClient(version="4.68.0", experiment_visible=True)
    request = _request()

    result = dataset_runs._refine_scores(
        client=client,
        request=request,
        experiment_id="7233493ad30a9243",
        span_ids={"i-1": "0" * 15 + "1"},
        total_seconds=1.0,
        interval_seconds=0.01,
    )

    assert result == (1, 0)
    assert client.scores_created[0]["observation_id"] == "0" * 15 + "1"
    assert client.scores_created[0]["id"] == "score:argus-abc123456789:i-1:intent_match"


def test_refine_skips_when_experiment_never_becomes_visible():
    """一直不可见就放弃，不能无限重试把线程挂住。"""
    client = _FakeClient(version="4.68.0", experiment_visible=False)

    result = dataset_runs._refine_scores(
        client=client,
        request=_request(),
        experiment_id="7233493ad30a9243",
        span_ids={"i-1": "0" * 15 + "1"},
        total_seconds=0.05,
        interval_seconds=0.01,
    )

    assert result is None
    assert client.scores_created == []


def test_refine_swallows_errors_and_keeps_first_write(monkeypatch):
    """后台 daemon 线程里任何异常都必须被吞掉，不能打到 stderr / 影响首次写入结果。"""
    client = _FakeClient(version="4.68.0", experiment_visible=True)

    def _boom(*_args, **_kwargs):
        raise RuntimeError("upstream closed")

    monkeypatch.setattr(dataset_runs, "write_item_scores", _boom)

    result = dataset_runs._refine_scores(
        client=client,
        request=_request(),
        experiment_id="7233493ad30a9243",
        span_ids={"i-1": "0" * 15 + "1"},
        total_seconds=1.0,
        interval_seconds=0.01,
    )

    assert result is None
