"""A small async client for the Regulus control-plane API (``regulus-server serve``)."""

from __future__ import annotations

import logging
import math
import os
from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import quote, urlsplit

import httpx

log = logging.getLogger("regulus_adk")

DEFAULT_URL = "http://127.0.0.1:8787"
DEFAULT_TIMEOUT = 5.0
ADAPTER_CONTROL = "regulus-adapter"
UNREACHABLE = "control_plane_unreachable"
DECISIONS = ("allow", "block", "require_confirmation", "halt")



def _resolve_base_url(base_url: str | None) -> str:
    """Resolve and validate the server base URL, reading ``$REGULUS_SERVER_URL`` when unset."""
    if base_url is not None:
        raw, source = base_url, "base_url"
    elif env_url := os.environ.get("REGULUS_SERVER_URL"):
        raw, source = env_url, "REGULUS_SERVER_URL"
    else:
        raw, source = DEFAULT_URL, "base_url"
    url = raw.rstrip("/")
    parsed = urlsplit(url)
    if parsed.scheme not in ("http", "https") or not parsed.hostname:
        raise ValueError(f"{source} must be an http:// or https:// URL, got {raw!r}")
    try:
        port = parsed.port
    except ValueError as exc:
        raise ValueError(
            f"{source} must be an http:// or https:// URL with a valid port (1-65535), got {raw!r}"
        ) from exc
    if port == 0:
        raise ValueError(
            f"{source} must be an http:// or https:// URL with a valid port (1-65535), got {raw!r}"
        )
    return url


def _validate_timeout(value: object, *, name: str, display_value: object | None = None) -> float | int:
    """Validate a timeout supplied by a caller or environment variable."""
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not math.isfinite(value)
        or value <= 0
    ):
        shown = value if display_value is None else display_value
        raise ValueError(f"{name} must be a positive number of seconds, got {shown!r}")
    return value


def _validate_scope(scope: object) -> str:
    """Validate a kill-switch scope before any request is sent."""
    accepted = '"global", "app:<app_name>", "tenant:<tenant_id>", "agent:<agent_name>"'
    if not isinstance(scope, str):
        raise ValueError(f"invalid kill-switch scope {scope!r}; accepted forms: {accepted}")
    if scope.strip() != scope:
        raise ValueError(f"invalid kill-switch scope {scope!r}; accepted forms: {accepted}")
    if scope == "global":
        return scope
    prefix, sep, target = scope.partition(":")
    if sep and prefix in ("app", "tenant", "agent") and target and target.strip() == target:
        return scope
    raise ValueError(f"invalid kill-switch scope {scope!r}; accepted forms: {accepted}")


def _resolve_timeout(timeout: float | int | None) -> float | int:
    """Resolve the per-request timeout, reading ``$REGULUS_SERVER_TIMEOUT`` when unset.

    An explicit ``timeout`` wins. A set-but-invalid or non-positive environment value is an
    error rather than a silent fallback, so a bad deployment setting is noticed.
    """
    if timeout is not None:
        return _validate_timeout(timeout, name="timeout")
    raw = os.environ.get("REGULUS_SERVER_TIMEOUT")
    if raw is None:
        return DEFAULT_TIMEOUT
    try:
        value = float(raw)
    except ValueError as exc:
        raise ValueError(
            f"REGULUS_SERVER_TIMEOUT must be a positive number of seconds, got {raw!r}"
        ) from exc
    return _validate_timeout(value, name="REGULUS_SERVER_TIMEOUT", display_value=raw)


class RegulusUnavailableError(RuntimeError):
    """The control plane could not record an audit event. Raised so the run stops."""


class RegulusRefusedError(RuntimeError):
    """The control plane refused or halted a call where no safe return value exists."""

    def __init__(self, decision: "Decision") -> None:
        self.decision = decision
        super().__init__(decision.refusal_message())


@dataclass(frozen=True)
class Decision:
    """The answer to ``POST /v1/check``."""

    decision: str
    control: str | None = None
    code: str | None = None
    reason: str | None = None
    clause: str | None = None
    message: str | None = None
    texts: list[str] = field(default_factory=list)
    redactions: dict[str, int] = field(default_factory=dict)
    audit: dict[str, Any] | None = None

    @property
    def allowed(self) -> bool:
        return self.decision == "allow"

    @property
    def halts(self) -> bool:
        return self.decision == "halt"

    @property
    def needs_confirmation(self) -> bool:
        return self.decision == "require_confirmation"

    def refusal_message(self) -> str:
        if self.message:
            return self.message
        return f"Regulus blocked this call ({self.control}: {self.code}). {self.reason or ''}".strip()

    def as_tool_result(self) -> dict[str, Any]:
        """The tool result for a refused call: the same shape as the Java plugins."""
        detail: dict[str, Any] = {"decision": self.decision, "control": self.control, "code": self.code}
        if self.reason is not None:
            detail["reason"] = self.reason
        if self.clause is not None:
            detail["clause"] = self.clause
        return {"error": self.refusal_message(), "regulus": detail}

    @classmethod
    def from_json(cls, body: dict[str, Any]) -> "Decision":
        # check() catches TypeError/KeyError/ValueError and fails closed, so reject
        # shapes that would otherwise be silently coerced into plausible-looking data.
        if not isinstance(body, Mapping):
            raise TypeError("a decision must be a JSON object")
        decision = body["decision"]
        if not isinstance(decision, str):
            raise TypeError("decision must be a string")
        if decision not in DECISIONS:
            raise ValueError(f"unknown decision {decision!r}")
        for field_name in ("control", "code", "reason", "clause", "message"):
            value = body.get(field_name)
            if value is not None and not isinstance(value, str):
                raise TypeError(f"{field_name} must be a string or None")
        texts = body.get("texts")
        if texts is not None and (
            not isinstance(texts, list) or not all(isinstance(t, str) for t in texts)
        ):
            raise TypeError("texts must be a list of strings")
        redactions = body.get("redactions")
        if redactions is not None and (
            not isinstance(redactions, Mapping)
            or not all(isinstance(k, str) and isinstance(v, int) and not isinstance(v, bool)
                       for k, v in redactions.items())
        ):
            raise TypeError("redactions must be a mapping of string to int")
        audit = body.get("audit")
        if audit is not None and not isinstance(audit, Mapping):
            raise TypeError("audit must be a mapping or None")
        return cls(
            decision=decision,
            control=body.get("control"),
            code=body.get("code"),
            reason=body.get("reason"),
            clause=body.get("clause"),
            message=body.get("message"),
            texts=list(texts or []),
            redactions=dict(redactions or {}),
            audit=dict(audit) if audit is not None else None,
        )

    @classmethod
    def unreachable(cls, why: str, texts: list[str] | None = None) -> "Decision":
        """Fail closed: the decision used when the control plane cannot answer."""
        reason = f"The Regulus control plane could not be reached ({why}); failing closed."
        return cls(
            decision="block",
            control=ADAPTER_CONTROL,
            code=UNREACHABLE,
            reason=reason,
            message=f"Regulus blocked this call ({ADAPTER_CONTROL}: {UNREACHABLE}). {reason}",
            texts=list(texts or []),
        )


_KILL_SWITCH_ACTIONS = {
    None: "read",
    "activate": "activate",
    "deactivate": "request deactivation of",
    "confirm": "confirm deactivation of",
}


class RegulusClient:
    """Calls a Regulus control plane. Every failure becomes a ``block`` decision.

    Args:
      base_url: The server, ``$REGULUS_SERVER_URL`` or ``http://127.0.0.1:8787`` by default.
        Must be an ``http://`` or ``https://`` URL with a host, or ``ValueError`` is raised.
      token: Bearer token, ``$REGULUS_SERVER_TOKEN`` by default.
      timeout: Seconds per request; ``$REGULUS_SERVER_TIMEOUT`` or 5.0 by default. An
        explicit value overrides the environment variable.
      transport: An ``httpx`` transport, for tests.
    """

    def __init__(
        self,
        base_url: str | None = None,
        *,
        token: str | None = None,
        timeout: float | int | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        self.base_url = _resolve_base_url(base_url)
        token = token if token is not None else os.environ.get("REGULUS_SERVER_TOKEN")
        headers = {"Authorization": f"Bearer {token}"} if token else {}
        self.timeout = _resolve_timeout(timeout)
        self._http = httpx.AsyncClient(
            base_url=self.base_url, headers=headers, timeout=self.timeout, transport=transport
        )

    async def health(self) -> dict[str, Any]:
        """Returns the control plane's ``/v1/health`` answer.

        Raises ``httpx.HTTPError`` if the server cannot be reached or answers with an error
        status, and ``RegulusUnavailableError`` if it answers 200 with a body that is not a
        JSON object.
        """
        r = await self._http.get("/v1/health")
        r.raise_for_status()
        try:
            body = r.json()
        except ValueError as e:
            raise RegulusUnavailableError("Could not read health: unreadable response") from e
        if not isinstance(body, dict):
            raise RegulusUnavailableError("Could not read health: unexpected response")
        return body

    async def check(
        self,
        phase: str,
        context: dict[str, Any],
        *,
        target: str | None = None,
        texts: list[str] | None = None,
        confirmation: str | None = None,
        args: Mapping[str, Any] | None = None,
    ) -> Decision:
        """Runs the controls for one step. Never raises: on any failure it returns a block."""
        body: dict[str, Any] = {"phase": phase, "context": context}
        if target is not None:
            body["target"] = target
        if texts:
            body["texts"] = texts
        if confirmation:
            body["confirmation"] = confirmation
        if args is not None:
            body["args"] = dict(args)
        try:
            r = await self._http.post("/v1/check", json=body)
        except httpx.HTTPError as e:
            log.error("Regulus control plane unreachable at %s: %s", self.base_url, e)
            return Decision.unreachable(type(e).__name__, texts)
        if r.status_code != 200:
            log.error("Regulus control plane answered %s: %s", r.status_code, r.text[:500])
            return Decision.unreachable(f"HTTP {r.status_code}", texts)
        try:
            decision = Decision.from_json(r.json())
        except (ValueError, KeyError, TypeError) as e:
            log.error("Regulus control plane sent an unreadable answer: %s", e)
            return Decision.unreachable("unreadable response", texts)
        if decision.allowed and texts and len(decision.texts) != len(texts):
            return Decision.unreachable("redacted text count mismatch", texts)
        return decision

    async def record(
        self,
        context: dict[str, Any],
        *,
        type: str,
        operation: str,
        resource: str | None = None,
        outcome: str = "success",
        message: str | None = None,
        details: dict[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Appends an action to the audit chain. Raises ``RegulusUnavailableError`` on failure,
        including a 200 answer whose JSON body is not an object."""
        body: dict[str, Any] = {"context": context, "type": type, "operation": operation, "outcome": outcome}
        if resource is not None:
            body["resource"] = resource
        if message is not None:
            body["message"] = message
        if details:
            body["details"] = details
        try:
            r = await self._http.post("/v1/audit/events", json=body)
        except httpx.HTTPError as e:
            raise RegulusUnavailableError(f"Could not record {operation}: {e}") from e
        if r.status_code != 200:
            raise RegulusUnavailableError(f"Could not record {operation}: HTTP {r.status_code} {r.text[:200]}")
        try:
            payload = r.json()
        except ValueError as e:
            raise RegulusUnavailableError(f"Could not record {operation}: unreadable response") from e
        if not isinstance(payload, dict):
            raise RegulusUnavailableError(f"Could not record {operation}: unexpected response")
        return payload

    # ── kill switch (operators) ──────────────────────────────────────────────
    # Scopes: "global", "app:<app_name>", "tenant:<tenant_id>", "agent:<agent_name>".
    # Changing the switch needs a server started with a token. These raise on failure.

    async def kill_switch(self, scope: str) -> dict[str, Any]:
        return await self._kill_switch("GET", scope, None, None)

    async def activate_kill_switch(self, scope: str, operator: str, reason: str | None = None) -> dict[str, Any]:
        return await self._kill_switch("POST", scope, "activate", {"operator": operator, "reason": reason})

    async def request_kill_switch_deactivation(
        self, scope: str, operator: str, reason: str | None = None
    ) -> dict[str, Any]:
        """Asks to lift the switch; a different operator must confirm."""
        return await self._kill_switch("POST", scope, "deactivate", {"operator": operator, "reason": reason})

    async def confirm_kill_switch_deactivation(self, scope: str, operator: str) -> dict[str, Any]:
        return await self._kill_switch("POST", scope, "confirm", {"operator": operator})

    async def _kill_switch(self, method: str, scope: str, action: str | None,
                           body: dict[str, Any] | None) -> dict[str, Any]:
        _validate_scope(scope)
        path = f"/v1/kill-switch/{quote(scope, safe=':')}" + (f"/{action}" if action else "")
        r = await self._http.request(method, path, json=body)
        r.raise_for_status()
        try:
            payload = r.json()
        except ValueError as e:
            raise RegulusUnavailableError(
                f"Could not {_KILL_SWITCH_ACTIONS[action]} kill switch {scope}: unreadable response"
            ) from e
        if not isinstance(payload, dict):
            raise RegulusUnavailableError(
                f"Could not {_KILL_SWITCH_ACTIONS[action]} kill switch {scope}: unexpected response"
            )
        return payload

    async def __aenter__(self) -> "RegulusClient":
        return self

    async def __aexit__(self, exc_type, exc, tb) -> None:
        await self.aclose()

    async def aclose(self) -> None:
        await self._http.aclose()
