from __future__ import annotations

import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app import dataset_runs  # noqa: E402
from app.config import Settings  # noqa: E402
from app.gateway import BridgeError  # noqa: E402
from app.models import DatasetRunItemInput, DatasetRunRequest  # noqa: E402


class _Duplicate(Exception):
    status_code = 409


def _settings(configured: bool = True, project_id: str | None = "proj-1") -> Settings:
    return Settings(
        base_url="https://lf.example" if configured else None,
        public_key="pk" if configured else None,
        secret_key="sk" if configured else None,
        project_id=project_id,
        timeout_seconds=5,
    )


def _request(items: list[DatasetRunItemInput] | None = None) -> DatasetRunRequest:
    return DatasetRunRequest(
        dataset_name="ds",
        run_name="argus-abc123456789",
        items=items
        if items is not None
        else [
            DatasetRunItemInput(dataset_item_id="i-1", trace_id="a" * 32, name="i-1", output={"ok": True}),
        ],
    )


class _FakeClient:
    def __init__(self, *, run_exists: bool = True, duplicate: bool = False):
        self.created: list[dict] = []
        self.duplicate = duplicate
        self.run_exists = run_exists
        self.api = SimpleNamespace(
            dataset_run_items=SimpleNamespace(create=self._create),
            datasets=SimpleNamespace(get=self._dataset, get_runs=self._runs),
            projects=SimpleNamespace(get=lambda **_: SimpleNamespace(data=[SimpleNamespace(id="proj-1")])),
        )

    def _create(self, **kwargs):
        if self.duplicate:
            raise _Duplicate()
        self.created.append({"run_name": kwargs.get("run_name"), "trace_id": kwargs.get("trace_id")})
        return SimpleNamespace(id="run-item-1")

    def _dataset(self, dataset_name, request_options=None):  # noqa: ARG002
        return SimpleNamespace(id="ds-id")

    def _runs(self, dataset_name, limit=100, request_options=None):  # noqa: ARG002
        data = [SimpleNamespace(id="run-1", name="argus-abc123456789")] if self.run_exists else []
        return SimpleNamespace(data=data)


@pytest.fixture(autouse=True)
def _no_network(monkeypatch):
    monkeypatch.setattr(dataset_runs, "emit_run_traces", lambda *args, **kwargs: len(kwargs["items"]))


def test_returns_run_path_and_counts():
    client = _FakeClient()
    result = dataset_runs.write_dataset_run(_settings(), client, _request())

    assert result.run_id == "run-1"
    assert result.run_url_path == "/project/proj-1/datasets/ds-id/runs/run-1"
    assert result.items_linked == 1 and result.items_skipped == 0
    assert result.traces == 1


def test_duplicate_item_is_skipped_not_failed():
    client = _FakeClient(duplicate=True)
    result = dataset_runs.write_dataset_run(_settings(), client, _request())

    assert result.items_skipped == 1
    assert result.items_failed == 0


def test_not_configured_is_503():
    with pytest.raises(BridgeError) as caught:
        dataset_runs.write_dataset_run(_settings(configured=False), _FakeClient(), _request())
    assert caught.value.status_code == 503


def test_empty_items_rejected_by_schema():
    """条目为空在模型层就被拒（min_length=1），不会走到写 trace 那一步。"""
    from pydantic import ValidationError

    with pytest.raises(ValidationError):
        DatasetRunRequest(dataset_name="ds", run_name="r", items=[])


def test_run_not_visible_after_linking_is_502():
    client = _FakeClient(run_exists=False)
    with pytest.raises(BridgeError) as caught:
        dataset_runs.write_dataset_run(_settings(), client, _request())
    assert caught.value.code == "DATASET_RUN_NOT_VISIBLE"
