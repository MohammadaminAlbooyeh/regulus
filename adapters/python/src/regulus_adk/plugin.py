"""``RegulusPlugin``: the Regulus controls in a Google ADK Python ``Runner``."""

from __future__ import annotations

import logging
from typing import Any, Iterator

from google.adk.agents.base_agent import BaseAgent
from google.adk.agents.callback_context import CallbackContext
from google.adk.agents.invocation_context import InvocationContext
from google.adk.models.llm_request import LlmRequest
from google.adk.models.llm_response import LlmResponse
from google.adk.plugins.base_plugin import BasePlugin
from google.adk.tools.base_tool import BaseTool
from google.adk.tools.tool_context import ToolContext
from google.genai import types

from . import state as regulus_state
from .client import Decision, RegulusClient
from .gateway import GatewayRegionResolver, Resolution

log = logging.getLogger("regulus_adk")

RESULT_KEY = "regulus"
"""Key that marks a tool result or model response produced by a Regulus refusal."""


class RegulusPlugin(BasePlugin):
    """Enforces the Regulus controls by calling a Regulus control plane from ADK callbacks.

    One plugin covers what the six Java plugins do, because the decisions are made by the
    server, in the same order as the Java ``RegulusPlugins.ORDER``:

    * ``before_run_callback``: kill switch. A refusal ends the run.
    * ``before_agent_callback``: records ``agent.start``, then kill switch and data residency.
    * ``before_model_callback``: kill switch, identity expiry, policy, model risk, then PII
      redaction of every text part of the request and of every string in the tool results
      (``function_response``) going back to the model. Function-call arguments are left alone.
    * ``after_model_callback``: records ``model.call`` and redacts PII in the reply.
    * ``before_tool_callback``: kill switch, identity expiry and policy. A required
      confirmation goes through ADK's tool confirmation; the tool runs once a human confirms.
    * ``after_tool_callback``: records ``tool.call`` (argument names only).
    * error callbacks: record ``model.error``, ``tool.error`` and ``run.error``.

    It fails closed. If the control plane cannot be reached or answers with an error, every
    check is a block (code ``control_plane_unreachable``), and a failure to write an audit
    event raises ``RegulusUnavailableError``, which stops the run.

    With a ``gateway`` resolver, ``before_model_callback`` also checks every deployment behind
    the model name at the LLM gateway, and records each decision as ``residency.gateway``.
    This is in addition to the server's check of ``regulus.region``. The resolver does not
    verify that the agent's model really sends its calls through that gateway.

    Register it first in ``App(plugins=[...])`` so blocked calls never reach other plugins.
    """

    def __init__(
        self,
        client: RegulusClient | None = None,
        *,
        base_url: str | None = None,
        token: str | None = None,
        timeout: float | None = None,
        name: str = "regulus",
        gateway: GatewayRegionResolver | None = None,
    ) -> None:
        """Initialize the plugin with an existing client or connection settings.

        Raises ``ValueError`` if ``client`` is passed together with any of
        ``base_url``, ``token``, or ``timeout``; configure those options on the
        ``RegulusClient`` instance instead.
        """
        if client is not None:
            ignored = [
                param
                for param, value in (
                    ("base_url", base_url),
                    ("token", token),
                    ("timeout", timeout),
                )
                if value is not None
            ]
            if ignored:
                joined = ", ".join(ignored)
                raise ValueError(
                    f"Cannot pass {joined} when 'client' is already provided; "
                    "configure those options on the RegulusClient instance instead."
                )
        super().__init__(name=name)
        self.client = (
            client
            if client is not None
            else RegulusClient(base_url, token=token, timeout=timeout)
        )
        self.gateway = gateway

    # ── run and agent ────────────────────────────────────────────────────────

    async def before_run_callback(self, *, invocation_context: InvocationContext) -> types.Content | None:
        d = await self.client.check("run", _from_invocation(invocation_context),
                                    target=invocation_context.app_name)
        if d.allowed:
            return None
        if d.halts:
            invocation_context.end_invocation = True
        return _refusal_content(d)

    async def before_agent_callback(
        self, *, agent: BaseAgent, callback_context: CallbackContext
    ) -> types.Content | None:
        ctx = _from_callback(callback_context)
        await self.client.record(ctx, type="agent_invocation", operation="agent.start", resource=agent.name)
        d = await self.client.check("agent", ctx, target=agent.name)
        if d.allowed:
            return None
        if d.halts:
            _end_invocation(callback_context)
        return _refusal_content(d)

    # ── model ────────────────────────────────────────────────────────────────

    async def before_model_callback(
        self, *, callback_context: CallbackContext, llm_request: LlmRequest
    ) -> LlmResponse | None:
        parts = _text_parts(llm_request.contents)
        tool_parts = _function_response_parts(llm_request.contents)
        leaves = [_string_leaves(p.function_response.response) for p in tool_parts]
        # Tool results go to the control plane as extra ``texts`` entries after the text parts,
        # so they are redacted in the same scope (``<NINO_1>`` means one value per request).
        texts = [p.text for p in parts] + [s for strings in leaves for s in strings]
        ctx = _from_callback(callback_context)
        d = await self.client.check("model", ctx,
                                    target=_model_id(callback_context, llm_request), texts=texts)
        if d.allowed and len(d.texts) != len(texts):
            d = Decision.unreachable(
                f"/v1/check returned {len(d.texts)} texts for {len(texts)} sent", texts)
        if not d.allowed:
            if d.halts:
                _end_invocation(callback_context)
            return _refusal_response(d)
        if self.gateway is not None:
            refusal = await self._check_gateway(self.gateway, ctx, callback_context, llm_request)
            if refusal is not None:
                return _refusal_response(refusal)
        for part, text in zip(parts, d.texts):
            part.text = text
        redacted = iter(d.texts[len(parts):])
        for part, strings in zip(tool_parts, leaves):
            new = [next(redacted) for _ in strings]
            if new != strings:
                # Replace, never mutate: the tool's own result stays as it was in the session.
                fr = part.function_response
                part.function_response = fr.model_copy(
                    update={"response": _replace_leaves(fr.response, iter(new))})
        return None

    async def _check_gateway(
        self, gateway: GatewayRegionResolver, ctx: dict[str, Any], cb: CallbackContext,
        request: LlmRequest,
    ) -> Decision | None:
        """Checks and audits the gateway regions of the model; returns the refusal, if any."""
        model = _gateway_model_name(cb, request)
        r: Resolution = await gateway.check(model)
        details: dict[str, Any] = {
            "modelId": r.model_name, "regions": sorted(r.regions), "gatewayUrl": r.gateway_url,
        }
        if r.response_hash is not None:  # absent when the gateway could not be read
            details["modelInfoSha256"] = r.response_hash
        # Raises if it cannot be written, so no call goes out without a record.
        await self.client.record(
            ctx, type="policy_evaluation" if r.allowed else "policy_violation",
            operation="residency.gateway", resource=model,
            outcome="success" if r.allowed else "blocked", message=r.reason, details=details,
        )
        if r.allowed:
            return None
        return Decision(decision="block", control="regulus-data-residency",
                        code="residency_violation", reason=r.reason)

    async def after_model_callback(
        self, *, callback_context: CallbackContext, llm_response: LlmResponse
    ) -> LlmResponse | None:
        if _is_refusal_response(llm_response):
            return None  # the refusing control already recorded its decision
        ctx = _from_callback(callback_context)
        model = llm_response.model_version or _model_id(callback_context, None)
        details: dict[str, Any] = {}
        if model:
            details["model"] = model
        if llm_response.finish_reason is not None:
            details["finish_reason"] = str(llm_response.finish_reason)
        if llm_response.error_code is not None:
            details["error_code"] = str(llm_response.error_code)
        if llm_response.partial is not None:
            details["partial"] = llm_response.partial
        usage = llm_response.usage_metadata
        if usage is not None:
            if usage.prompt_token_count is not None:
                details["input_tokens"] = usage.prompt_token_count
            if usage.candidates_token_count is not None:
                details["output_tokens"] = usage.candidates_token_count
        await self.client.record(
            ctx, type="llm_call", operation="model.call", resource=model,
            outcome="failure" if llm_response.error_code is not None else "success",
            message=llm_response.error_message, details=details,
        )

        if llm_response.content is None:
            return None
        parts = _text_parts([llm_response.content])
        if not parts:
            return None
        d = await self.client.check("model_output", ctx, target=model, texts=[p.text for p in parts])
        if not d.allowed:
            if d.halts:
                _end_invocation(callback_context)
            return _refusal_response(d)
        if not d.redactions:
            return None
        redacted = llm_response.model_copy(deep=True)
        for part, text in zip(_text_parts([redacted.content]), d.texts):
            part.text = text
        return redacted

    async def on_model_error_callback(
        self, *, callback_context: CallbackContext, llm_request: LlmRequest, error: Exception
    ) -> LlmResponse | None:
        await self._record_error(_from_callback(callback_context), "model.error",
                                 _model_id(callback_context, llm_request), error)
        return None

    # ── tool ─────────────────────────────────────────────────────────────────

    async def before_tool_callback(
        self, *, tool: BaseTool, tool_args: dict[str, Any], tool_context: ToolContext
    ) -> dict | None:
        confirmation = None
        if tool_context.tool_confirmation is not None:
            confirmation = "confirmed" if tool_context.tool_confirmation.confirmed else "declined"
        d = await self.client.check("tool", _from_callback(tool_context), target=tool.name,
                                    confirmation=confirmation, args=tool_args)
        if d.allowed:
            return None
        if d.needs_confirmation and confirmation is None and tool_context.function_call_id:
            tool_context.request_confirmation(hint=d.refusal_message())
        if d.halts:
            _end_invocation(tool_context)
        return d.as_tool_result()

    async def after_tool_callback(
        self, *, tool: BaseTool, tool_args: dict[str, Any], tool_context: ToolContext, result: dict
    ) -> dict | None:
        if isinstance(result, dict) and isinstance(result.get(RESULT_KEY), dict):
            return None  # a Regulus refusal, already recorded
        await self.client.record(
            _from_callback(tool_context), type="tool_execution", operation="tool.call", resource=tool.name,
            details={"argument_names": sorted(tool_args or {})},
        )
        return None

    async def on_tool_error_callback(
        self, *, tool: BaseTool, tool_args: dict[str, Any], tool_context: ToolContext, error: Exception
    ) -> dict | None:
        await self._record_error(_from_callback(tool_context), "tool.error", tool.name, error)
        return None

    async def on_run_error_callback(self, *, invocation_context: InvocationContext, error: Exception) -> None:
        await self._record_error(_from_invocation(invocation_context), "run.error",
                                 invocation_context.app_name, error)

    async def close(self) -> None:
        await self.client.aclose()

    async def _record_error(self, ctx: dict[str, Any], operation: str, resource: str | None,
                            error: Exception) -> None:
        try:
            await self.client.record(ctx, type="error", operation=operation, resource=resource,
                                     outcome="failure", message=type(error).__name__)
        except Exception:  # never hide the original error
            log.exception("Could not record %s", operation)


# ── helpers ──────────────────────────────────────────────────────────────────


def _from_callback(cb: CallbackContext) -> dict[str, Any]:
    session = cb.session
    ctx = regulus_state.read(cb.state.to_dict())
    ctx.update(
        app_name=session.app_name,
        agent_name=cb.agent_name,
        user_id=cb.user_id,
        session_id=session.id,
        invocation_id=cb.invocation_id,
    )
    return {k: v for k, v in ctx.items() if v is not None}


def _from_invocation(ic: InvocationContext) -> dict[str, Any]:
    ctx = regulus_state.read(ic.session.state)
    ctx.update(
        app_name=ic.app_name,
        agent_name=ic.agent.name if ic.agent is not None else None,
        user_id=ic.user_id,
        session_id=ic.session.id,
        invocation_id=ic.invocation_id,
    )
    return {k: v for k, v in ctx.items() if v is not None}


def _end_invocation(cb: CallbackContext) -> None:
    # The public context has no setter for this; ADK's own callbacks use the same field.
    ic = getattr(cb, "_invocation_context", None)
    if ic is not None:
        ic.end_invocation = True


def _model_id(cb: CallbackContext, request: LlmRequest | None) -> str | None:
    if request is not None and request.model:
        return request.model
    ic = getattr(cb, "_invocation_context", None)
    model = getattr(getattr(ic, "agent", None), "model", None)
    if isinstance(model, str):
        return model or None
    return getattr(model, "model", None)


def _gateway_model_name(cb: CallbackContext, request: LlmRequest) -> str:
    """The ``model_name`` the gateway will receive for this request."""
    name = _model_id(cb, request) or ""
    agent = getattr(getattr(cb, "_invocation_context", None), "agent", None)
    # The LiteLLM SDK behind ADK's LiteLlm strips its own provider prefix before sending.
    # Matched by class name so that litellm does not have to be installed.
    if any(c.__name__ == "LiteLlm" for c in type(getattr(agent, "model", None)).__mro__):
        for prefix in ("litellm_proxy/", "openai/"):
            if name.startswith(prefix):
                return name[len(prefix):]
    return name


def _text_parts(contents: list[types.Content] | None) -> list[types.Part]:
    parts: list[types.Part] = []
    for content in contents or []:
        for part in content.parts or []:
            if part.text is not None and not part.thought:
                parts.append(part)
    return parts


def _function_response_parts(contents: list[types.Content] | None) -> list[types.Part]:
    parts: list[types.Part] = []
    for content in contents or []:
        for part in content.parts or []:
            if part.function_response is not None and part.function_response.response:
                parts.append(part)
    return parts


def _string_leaves(value: Any) -> list[str]:
    """The strings in a tool result, depth first, in nested dicts and lists too."""
    if isinstance(value, str):
        return [value]
    if isinstance(value, dict):
        return [s for v in value.values() for s in _string_leaves(v)]
    if isinstance(value, (list, tuple)):
        return [s for v in value for s in _string_leaves(v)]
    return []


def _replace_leaves(value: Any, strings: Iterator[str]) -> Any:
    """A copy of ``value`` with its strings taken, in ``_string_leaves`` order, from ``strings``."""
    if isinstance(value, str):
        return next(strings)
    if isinstance(value, dict):
        return {k: _replace_leaves(v, strings) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_replace_leaves(v, strings) for v in value]
    return value


def _refusal_content(d: Decision) -> types.Content:
    return types.Content(role="model", parts=[types.Part(text=d.refusal_message())])


def _refusal_response(d: Decision) -> LlmResponse:
    return LlmResponse(
        content=_refusal_content(d),
        turn_complete=True,
        custom_metadata={RESULT_KEY: d.as_tool_result()[RESULT_KEY]},
    )


def _is_refusal_response(response: LlmResponse) -> bool:
    return bool(response.custom_metadata) and RESULT_KEY in response.custom_metadata
