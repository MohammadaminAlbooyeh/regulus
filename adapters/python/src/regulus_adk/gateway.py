"""Works out which regions a model name can be routed to behind an LLM gateway.

The Python twin of the Java ``GatewayRegionResolver``: it reads the gateway's
LiteLLM-compatible ``GET /model/info`` and resolves every deployment the same way.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import re
import time
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from typing import Any, Callable
from urllib.parse import urlsplit

import httpx

UNKNOWN = "unknown"
"""Region of a deployment whose location cannot be determined."""

DEFAULT_TTL = 60.0
_TIMEOUT = 5.0

# The same names, in the same order, as Java's DataResidencyEnforcer.extractRegionFromEndpoint.
_HOST_REGIONS = (
    "europe-west2", "europe-west1", "us-central1",
    "eu-west-2", "us-east-1",
    "uksouth", "ukwest",
)
# java.net.URI reports no host for anything else (underscores, for example).
_HOST = re.compile(r"[A-Za-z0-9.-]+|\[[0-9A-Fa-f:.]+\]")


@dataclass(frozen=True)
class Resolution:
    """The outcome of a check.

    ``reason`` names each deployment at fault and is ``None`` when allowed.
    ``response_hash`` is the SHA-256 (hex) of the ``/model/info`` body used, or ``None`` if
    none was read.
    """

    model_name: str
    allowed: bool
    regions: tuple[str, ...]
    reason: str | None
    gateway_url: str
    response_hash: str | None


@dataclass(frozen=True)
class _Deployment:
    description: str
    region: str


@dataclass(frozen=True)
class _Snapshot:
    models: dict[str, list[_Deployment]]
    hash: str
    expires: float


class GatewayRegionResolver:
    """Allows a model name only if *every* deployment behind it is in an allowed region.

    A manual override for the model name stands in for unknown deployments only, never for a
    known out-of-region one. It fails closed: a gateway that cannot be read, or a model it
    does not list, is blocked. A response is reused for at most ``ttl`` seconds.

    Only what ``/model/info`` reports is checked. Router fallbacks from one model name to
    another are not part of that response.

    Args:
      gateway_url: Base URL of the gateway, without credentials or a query.
      allowed_regions: Regions a call may be processed in. The control plane does not share
        its own list, so it is set here.
      api_key: Bearer key for ``/model/info``, if the gateway needs one.
      ttl: Seconds a response is reused.
      overrides: Model name to region, for deployments that resolve to ``unknown``.
      model_regions: Model name to the regions allowed for it, in place of ``allowed_regions``.
      transport: An ``httpx`` transport, for tests.
      clock: A monotonic clock in seconds, for tests.
    """

    def __init__(
        self,
        gateway_url: str,
        allowed_regions: Iterable[str],
        *,
        api_key: str | None = None,
        ttl: float = DEFAULT_TTL,
        overrides: Mapping[str, str] | None = None,
        model_regions: Mapping[str, Iterable[str]] | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        parsed = urlsplit(gateway_url)
        if (parsed.scheme not in ("http", "https") or not parsed.hostname
                or "@" in parsed.netloc or parsed.query or parsed.fragment):
            # The URL is written to the audit trail, so it must not be able to carry a secret.
            raise ValueError("gateway_url must be an http(s) URL with a host and no credentials or query")
        if isinstance(allowed_regions, str) or not allowed_regions:
            raise ValueError("allowed_regions must be a non-empty collection of region names")
        self.gateway_url = gateway_url.rstrip("/")
        self._allowed = frozenset(allowed_regions)
        self._api_key = api_key
        self._ttl = ttl
        self._overrides = dict(overrides or {})
        self._model_regions = {m: frozenset(r) for m, r in (model_regions or {}).items() if r}
        self._transport = transport
        self._clock = clock
        self._cached: _Snapshot | None = None
        self._lock = asyncio.Lock()

    async def check(self, model_name: str) -> Resolution:
        """Checks every deployment behind ``model_name``. Never raises for a gateway failure."""
        try:
            snapshot = await self._snapshot()
        except Exception as e:  # fail closed, whatever went wrong
            why = str(e) if isinstance(e, _BadResponse) else type(e).__name__
            return self._blocked(model_name, (), f"Cannot read /model/info from the gateway: {why}", None)

        deployments = snapshot.models.get(model_name)
        if deployments is None:
            return self._blocked(model_name, (),
                                 f"Model {model_name} is not listed by the gateway", snapshot.hash)

        allowed = self._model_regions.get(model_name, self._allowed)
        regions: dict[str, None] = {}  # an ordered set
        problems = []
        for d in deployments:
            region = self._overrides.get(model_name, UNKNOWN) if d.region == UNKNOWN else d.region
            regions[region] = None
            if region == UNKNOWN:
                problems.append(f"{d.description} is in an unknown region")
            elif region not in allowed:
                problems.append(f"{d.description} is in {region}, which is not allowed")
        if problems:
            return self._blocked(model_name, tuple(regions),
                                 f"Model {model_name} is blocked: {'; '.join(problems)}", snapshot.hash)
        return Resolution(model_name, True, tuple(regions), None, self.gateway_url, snapshot.hash)

    def _blocked(self, model_name: str, regions: tuple[str, ...], reason: str,
                 response_hash: str | None) -> Resolution:
        return Resolution(model_name, False, regions, reason, self.gateway_url, response_hash)

    async def _snapshot(self) -> _Snapshot:
        async with self._lock:
            now = self._clock()
            if self._cached is None or now >= self._cached.expires:
                self._cached = None
                body = await self._fetch()
                self._cached = _Snapshot(_parse(body), hashlib.sha256(body).hexdigest(), now + self._ttl)
            return self._cached

    async def _fetch(self) -> bytes:
        headers = {}
        if self._api_key and self._api_key.strip():
            headers["Authorization"] = f"Bearer {self._api_key}"
        # A client per fetch: the resolver then has nothing to close, and fetches are one per TTL.
        async with httpx.AsyncClient(timeout=_TIMEOUT, headers=headers, transport=self._transport) as http:
            response = await http.get(self.gateway_url + "/model/info")
            if response.status_code == 404:
                response = await http.get(self.gateway_url + "/v1/model/info")
        if response.status_code != 200:
            raise _BadResponse(f"HTTP {response.status_code}")
        return response.content


class _BadResponse(Exception):
    """A gateway answer that cannot be used. Its message is safe to record."""


def _parse(body: bytes) -> dict[str, list[_Deployment]]:
    try:
        payload = json.loads(body)
    except ValueError:
        raise _BadResponse("response is not JSON") from None
    data = payload.get("data") if isinstance(payload, dict) else None
    if not isinstance(data, list):
        raise _BadResponse('response has no "data" array')
    models: dict[str, list[_Deployment]] = {}
    for entry in data:
        name = _text(entry.get("model_name")) if isinstance(entry, dict) else None
        if name is None:
            # Skipping it could hide an out-of-region deployment.
            raise _BadResponse('response has a deployment without a "model_name"')
        models.setdefault(name, []).append(_deployment(entry.get("litellm_params")))
    return models


def _deployment(params: Any) -> _Deployment:
    params = params if isinstance(params, dict) else {}
    model = _text(params.get("model")) or "unnamed model"
    host = _host(_text(params.get("api_base")))
    region = (_text(params.get("aws_region_name"))
              or _text(params.get("vertex_location"))
              or next((r for r in _HOST_REGIONS if host and r in host), None))
    # "os.environ/NAME" is an unexpanded reference, not a region.
    if region is None or region.startswith("os.environ/"):
        region = UNKNOWN
    return _Deployment(f"deployment {model}" + (f" at {host}" if host else ""), region)


def _host(api_base: str | None) -> str | None:
    """Only the host is used: a region name in a path or query says nothing about location."""
    if api_base is None:
        return None
    try:
        netloc = urlsplit(api_base).netloc.rpartition("@")[2]  # keeps the case, as Java does
    except ValueError:
        return None
    host = netloc[: netloc.find("]") + 1] if netloc.startswith("[") else netloc.partition(":")[0]
    return host if _HOST.fullmatch(host) else None


def _text(value: Any) -> str | None:
    return value if isinstance(value, str) and value.strip() else None
