"""Gateway region checks, against the ``/model/info`` response recorded from a real LiteLLM proxy.

The recording is shared with the Java tests; its README in the same directory says how it was made.
"""

from __future__ import annotations

import hashlib
from pathlib import Path

import httpx
import pytest

from regulus_adk import GatewayRegionResolver, RegulusClient, RegulusPlugin, RegulusUnavailableError
from regulus_adk.gateway import UNKNOWN
from regulus_adk.plugin import _gateway_model_name

from conftest import FakeControlPlane, final_text, make_harness, text

FIXTURE = (Path(__file__).parents[3]
           / "platform/core/regulus-ai-policy/src/test/resources/gateway/litellm-model-info.json")
BODY = FIXTURE.read_bytes()
UK = {"eu-west-2", "europe-west2", "uksouth"}
URL = "http://gateway.test"


class FakeGateway:
    def __init__(self, body: bytes = BODY, path: str = "/model/info") -> None:
        self.body, self.path, self.status, self.requests = body, path, 200, []

    def handler(self, request: httpx.Request) -> httpx.Response:
        self.requests.append((request.url.path, request.headers.get("authorization")))
        if request.url.path != self.path:
            return httpx.Response(404)
        return httpx.Response(self.status, content=self.body)


def resolver(gateway: FakeGateway | None = None, **kwargs) -> GatewayRegionResolver:
    gateway = gateway or FakeGateway()
    return GatewayRegionResolver(URL, UK, api_key="test-key",
                                 transport=httpx.MockTransport(gateway.handler), **kwargs)


@pytest.mark.parametrize("model,region", [
    ("bedrock-london", "eu-west-2"), ("vertex-london", "europe-west2"), ("azure-uk", "uksouth")])
async def test_a_model_wholly_in_region_is_allowed(model, region):
    gateway = FakeGateway()
    r = await resolver(gateway).check(model)

    assert r.allowed and r.reason is None
    assert r.regions == (region,)
    assert r.gateway_url == URL
    assert r.response_hash == hashlib.sha256(BODY).hexdigest()
    assert gateway.requests == [("/model/info", "Bearer test-key")]


async def test_one_out_of_region_deployment_blocks_the_group_and_is_named():
    r = await resolver(overrides={"uk-chat": "europe-west2"}).check("uk-chat")

    assert not r.allowed
    assert r.regions == ("uksouth", "us-east-1")
    assert "bedrock/anthropic.claude-3-sonnet-20240229-v1:0 is in us-east-1" in r.reason
    assert "llm.uksouth.example.internal" not in r.reason


async def test_an_unknown_region_blocks_unless_overridden_with_an_allowed_one():
    blocked = await resolver().check("local-unknown")
    assert not blocked.allowed and blocked.regions == (UNKNOWN,)
    assert "openai/llama-3.1-8b at 10.0.0.5 is in an unknown region" in blocked.reason

    assert (await resolver(overrides={"local-unknown": "europe-west2"}).check("local-unknown")).allowed
    assert not (await resolver(overrides={"local-unknown": "us-east-1"}).check("local-unknown")).allowed


async def test_model_regions_replace_the_allowlist_for_that_model():
    r = await resolver(model_regions={"azure-uk": ["ukwest"]}).check("azure-uk")
    assert not r.allowed


async def test_an_unlisted_model_is_blocked():
    assert "not listed" in (await resolver().check("no-such-model")).reason


async def test_the_v1_path_is_used_when_the_first_is_missing():
    assert (await resolver(FakeGateway(path="/v1/model/info")).check("azure-uk")).allowed


async def test_a_response_is_reused_only_within_the_ttl():
    gateway, now = FakeGateway(), [0.0]
    r = resolver(gateway, ttl=60, clock=lambda: now[0])
    await r.check("azure-uk")
    now[0] = 59
    await r.check("azure-uk")
    assert len(gateway.requests) == 1

    now[0], gateway.status = 60, 500
    result = await r.check("azure-uk")
    assert not result.allowed and "HTTP 500" in result.reason and result.response_hash is None


@pytest.mark.parametrize("body", [b"{}", b"not json", b'{"data": [{"litellm_params": {}}]}'])
async def test_a_response_that_is_not_model_info_blocks(body):
    assert not (await resolver(FakeGateway(body)).check("azure-uk")).allowed


async def test_an_unreachable_gateway_blocks():
    def down(request):
        raise httpx.ConnectError("refused", request=request)

    r = await GatewayRegionResolver(URL, UK, transport=httpx.MockTransport(down)).check("azure-uk")
    assert not r.allowed and "ConnectError" in r.reason


@pytest.mark.parametrize("url", ["ftp://gw", "https://user:secret@gw", "https://gw?key=secret", "gw"])
def test_a_gateway_url_that_could_carry_a_secret_or_is_not_http_is_refused(url):
    with pytest.raises(ValueError) as raised:
        GatewayRegionResolver(url, UK)
    assert "secret" not in str(raised.value)


@pytest.mark.parametrize("allowed", [set(), "uksouth"])
def test_the_allowlist_must_be_a_non_empty_collection(allowed):
    with pytest.raises(ValueError, match="allowed_regions"):
        GatewayRegionResolver(URL, allowed)


# ── in a Runner ──────────────────────────────────────────────────────────────


def harness(model: str, plane: FakeControlPlane | None = None, gateway: FakeGateway | None = None):
    h = make_harness([text("hi")], plane)
    h.llm.model = model
    h.runner.app.plugins[0].gateway = resolver(gateway)
    return h


def gateway_event(h):
    return next(e for e in h.plane.events if e["operation"] == "residency.gateway")


async def test_the_plugin_allows_and_audits_a_model_in_region():
    h = harness("azure-uk")
    await h.run("hello")

    assert len(h.llm.requests) == 1
    event = gateway_event(h)
    assert event["type"] == "policy_evaluation" and event["outcome"] == "success"
    assert event["details"] == {
        "modelId": "azure-uk", "regions": ["uksouth"], "gatewayUrl": URL,
        "modelInfoSha256": hashlib.sha256(BODY).hexdigest()}


async def test_the_plugin_blocks_a_mixed_model_although_the_session_region_is_allowed():
    h = harness("uk-chat")
    events, _ = await h.run("hello")

    assert h.llm.requests == []
    assert "residency_violation" in final_text(events) and "us-east-1" in final_text(events)
    event = gateway_event(h)
    assert event["type"] == "policy_violation" and event["outcome"] == "blocked"
    assert "us-east-1" in event["message"]
    assert "model.call" not in h.plane.operations()


async def test_the_plugin_blocks_when_the_gateway_fails():
    gateway = FakeGateway()
    gateway.status = 503
    h = harness("azure-uk", gateway=gateway)
    await h.run("hello")

    assert h.llm.requests == []
    assert "modelInfoSha256" not in gateway_event(h)["details"]


async def test_a_decision_that_cannot_be_audited_stops_the_call():
    class GatewayAuditFails(FakeControlPlane):
        def handler(self, request):
            if b"residency.gateway" in request.content:
                return httpx.Response(503)
            return super().handler(request)

    h = harness("azure-uk", plane=GatewayAuditFails())
    with pytest.raises(RuntimeError) as raised:
        await h.run("hello")
    assert isinstance(raised.value.__cause__, RegulusUnavailableError)
    assert h.llm.requests == []


async def test_without_a_gateway_nothing_changes():
    h = make_harness([text("hi")])
    await h.run("hello")

    assert RegulusPlugin(RegulusClient("http://x")).gateway is None
    assert len(h.llm.requests) == 1
    assert "residency.gateway" not in h.plane.operations()


@pytest.mark.parametrize("sent,expected", [
    ("litellm_proxy/uk-chat", "uk-chat"), ("openai/uk-chat", "uk-chat"), ("uk-chat", "uk-chat")])
def test_the_litellm_prefix_is_removed_only_for_litellm_models(sent, expected):
    class Cb:
        def __init__(self, model):
            self._invocation_context = type("IC", (), {})()
            self._invocation_context.agent = type("Agent", (), {"model": model})()

    request = type("Request", (), {"model": sent})()
    lite = type("LiteLlm", (), {})()  # the real class needs litellm, which CI does not install
    assert _gateway_model_name(Cb(lite), request) == expected
    assert _gateway_model_name(Cb("plain"), request) == sent
