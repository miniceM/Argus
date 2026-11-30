from __future__ import annotations

import sys
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from app.credentials import CredentialHeaderError, RequestCredentials, from_headers  # noqa: E402
from app.gateway import BridgeError, LangfuseGateway  # noqa: E402
from app.main import app, get_gateway  # noqa: E402


def _headers(**values: str) -> dict[str, str]:
    return {key.replace("_", "-"): value for key, value in values.items()}


def _get(headers: dict[str, str]):
    return lambda name: headers.get(name)


@pytest.fixture(autouse=True)
def _clear_overrides():
    yield
    app.dependency_overrides.clear()


def test_no_headers_means_use_server_configuration():
    assert from_headers(_get({})) is None


def test_partial_headers_are_rejected_instead_of_guessed():
    headers = _headers(**{"x-langfuse-base-url": "https://lf.example", "x-langfuse-public-key": "pk-1"})
    with pytest.raises(CredentialHeaderError):
        from_headers(_get(headers))


def test_base_url_must_be_origin_only():
    headers = _headers(
        **{
            "x-langfuse-base-url": "https://lf.example/some/path",
            "x-langfuse-public-key": "pk-1",
            "x-langfuse-secret-key": "sk-1",
        }
    )
    with pytest.raises(CredentialHeaderError):
        from_headers(_get(headers))


def test_complete_headers_produce_credentials_without_secret_in_fingerprint():
    headers = _headers(
        **{
            "x-langfuse-base-url": "https://lf.example/",
            "x-langfuse-public-key": "pk-1",
            "x-langfuse-secret-key": "sk-1",
            "x-langfuse-project-id": "p-1",
        }
    )
    credentials = from_headers(_get(headers))
    assert credentials is not None
    assert credentials.base_url == "https://lf.example"
    assert credentials.project_id == "p-1"
    assert "sk-1" not in credentials.fingerprint()
    other = RequestCredentials("https://lf.example", "pk-2", "sk-1")
    assert other.fingerprint() != credentials.fingerprint()


def test_incomplete_credential_headers_return_400():
    # 不覆盖依赖，走真实解析路径：缺头必须明确报错，而不是悄悄回退到环境配置。
    with TestClient(app) as client:
        response = client.get("/api/v1/connection", headers={"X-Langfuse-Base-Url": "https://lf.example"})
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "INVALID_CREDENTIAL_HEADERS"


def test_missing_all_credentials_return_400():
    """Bridge 不读环境变量：三个头全缺也必须明确拒绝。"""
    with TestClient(app) as client:
        response = client.get("/api/v1/connection")
    assert response.status_code == 400
    assert response.json()["error"]["code"] == "LANGFUSE_CREDENTIAL_REQUIRED"


def _credentials() -> RequestCredentials:
    return RequestCredentials(
        base_url="https://lf.example",
        public_key="pk-1",
        secret_key="sk-1",
        project_id="p-1",
    )


def test_otlp_projection_posts_with_basic_auth_and_ingestion_version():
    captured: dict[str, object] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["url"] = str(request.url)
        captured["auth"] = request.headers.get("authorization")
        captured["version"] = request.headers.get("x-langfuse-ingestion-version")
        captured["body"] = request.content
        return httpx.Response(202)

    gateway = LangfuseGateway(_credentials(), otlp_transport=httpx.MockTransport(handler))
    status = gateway.post_otlp(b"\x08\x01")

    assert status == 202
    assert captured["url"] == "https://lf.example/api/public/otel/v1/traces"
    assert str(captured["auth"]).startswith("Basic ")
    assert captured["version"] == "4"
    assert captured["body"] == b"\x08\x01"


def test_otlp_projection_maps_upstream_auth_failure():
    gateway = LangfuseGateway(
        _credentials(), otlp_transport=httpx.MockTransport(lambda request: httpx.Response(401))
    )
    with pytest.raises(BridgeError) as exc:
        gateway.post_otlp(b"payload")
    assert exc.value.code == "LANGFUSE_AUTH_FAILED"


def test_otlp_projection_rejects_empty_and_oversized_payload():
    gateway = LangfuseGateway(_credentials(), otlp_transport=httpx.MockTransport(lambda r: httpx.Response(202)))
    with pytest.raises(BridgeError) as empty:
        gateway.post_otlp(b"")
    assert empty.value.code == "EMPTY_OTLP_PAYLOAD"
    with pytest.raises(BridgeError) as oversized:
        gateway.post_otlp(b"x" * (8 * 1024 * 1024 + 1))
    assert oversized.value.code == "OTLP_PAYLOAD_TOO_LARGE"


class _StubGateway:
    def __init__(self) -> None:
        self.payload: bytes | None = None

    @property
    def configured(self) -> bool:
        return True

    def post_otlp(self, payload: bytes) -> int:
        self.payload = payload
        return 202


def test_otlp_endpoint_returns_accepted():
    stub = _StubGateway()
    app.dependency_overrides[get_gateway] = lambda: stub
    with TestClient(app) as client:
        response = client.post(
            "/api/v1/otlp/projections",
            content=b"protobuf-bytes",
            headers={"content-type": "application/x-protobuf"},
        )
    assert response.status_code == 202
    assert response.json() == {"accepted": True, "upstream_status": 202}
    assert stub.payload == b"protobuf-bytes"
