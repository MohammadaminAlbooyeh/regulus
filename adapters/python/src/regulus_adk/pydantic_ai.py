"""``RegulusCapability``: the Regulus controls in a Pydantic AI ``Agent``."""

from __future__ import annotations

import logging
from collections.abc import Callable, Iterator, Mapping, Sequence
from dataclasses import dataclass, replace
from typing import Any

from pydantic_ai.capabilities import AbstractCapability
from pydantic_ai.exceptions import ApprovalRequired, SkipModelRequest
from pydantic_ai.messages import (
    ModelMessage,
    ModelResponse,
    SystemPromptPart,
    TextPart,
    ToolCallPart,
    UserPromptPart,
)
from pydantic_ai.models import ModelRequestContext
from pydantic_ai.tools import RunContext, ToolDefinition
from pydantic_ai.toolsets import AbstractToolset, ToolsetTool, WrapperToolset

from . import state as regulus_state
from .client import Decision, RegulusClient, RegulusRefusedError

log = logging.getLogger("regulus_adk")

RESULT_KEY = "regulus"
"""Key that marks a tool result or model response produced by a Regulus refusal."""


@dataclass
class _RegulusToolset(WrapperToolset[Any]):
    """Wraps an agent's toolset so every tool call goes through ``regulus-server``."""

    capability: RegulusCapability

    async def call_tool(
        self,
        name: str,
        tool_args: dict[str, Any],
        ctx: RunContext[Any],
        tool: ToolsetTool[Any],
    ) -> Any:
        confirmation = "confirmed" if ctx.tool_call_approved else None
        call_ctx = self.capability._build_context(ctx)
        decision = await self.capability.client.check(
            "tool",
            call_ctx,
            target=name,
            confirmation=confirmation,
            args=tool_args,
        )
        if not decision.allowed:
            if decision.halts:
                raise RegulusRefusedError(decision)
            if decision.needs_confirmation and confirmation is None:
                raise ApprovalRequired(metadata=decision.as_tool_result()[RESULT_KEY])
            return decision.as_tool_result()

        result = await self.wrapped.call_tool(name, tool_args, ctx, tool)
        await self.capability.client.record(
            call_ctx,
            type="tool_execution",
            operation="tool.call",
            resource=name,
            details={"argument_names": sorted(tool_args or {})},
        )
        return result


class RegulusCapability(AbstractCapability[Any]):
    """Enforces the Regulus controls by calling ``regulus-server`` from Pydantic AI hooks.

    Matches the order and meaning of :class:`~regulus_adk.plugin.RegulusPlugin`:

    * ``before_run``: checks phase ``run`` (kill switch), then records ``agent.start``
      and checks phase ``agent`` (kill switch and data residency) with the agent name
      as target. A refusal at either phase raises :class:`~regulus_adk.RegulusRefusedError`.
    * ``before_model_request``: checks phase ``model`` with the text of every
      ``UserPromptPart`` (string content and text items), ``SystemPromptPart`` and
      ``TextPart``. On allow, replaces those texts with ``Decision.texts`` (failing
      closed if the count differs). On refusal, raises ``SkipModelRequest`` with a
      refusal ``ModelResponse``; on ``halt``, raises ``RegulusRefusedError``.
    * ``after_model_request``: records ``model.call``, then checks ``model_output``
      over the response's ``TextPart``s and returns redacted text or a refusal-only
      response.
    * ``get_wrapper_toolset``: checks phase ``tool`` before executing each tool,
      sending the tool arguments as ``args`` so ``when.args.<name>`` rules evaluate.
      ``require_confirmation`` (when not yet approved) raises ``ApprovalRequired``
      so the application's deferred approval flow handles it; ``halt`` raises
      ``RegulusRefusedError``; other refusals return ``decision.as_tool_result()``.
      Allowed calls execute the tool and record ``tool.call`` with argument names only.
    * ``on_run_error``, ``on_model_request_error``, ``on_tool_execute_error``:
      record ``run.error``, ``model.error`` and ``tool.error``, then re-raise.

    It fails closed: an unreachable or erroring control plane returns a ``block``
    decision (code ``control_plane_unreachable``), and a failed ``record`` raises
    :class:`~regulus_adk.RegulusUnavailableError`.
    """

    def __init__(
        self,
        client: RegulusClient,
        context: Mapping[str, Any] | None = None,
        context_from: Callable[[RunContext[Any]], Mapping[str, Any]] | None = None,
    ) -> None:
        self.client = client
        self._static_context: dict[str, Any] = dict(context or {})
        self._context_from = context_from

    def _build_context(self, ctx: RunContext[Any]) -> dict[str, Any]:
        merged: dict[str, Any] = dict(self._static_context)
        if self._context_from is not None:
            merged.update(self._context_from(ctx))
        call_ctx = regulus_state.read(merged)
        agent_name = _agent_name(ctx) or merged.get("agent_name")
        app_name = merged.get("app_name") or agent_name
        user_id = getattr(ctx, "user_id", None) or merged.get("user_id")
        session_id = getattr(ctx, "conversation_id", None) or merged.get("session_id")
        invocation_id = getattr(ctx, "run_id", None) or merged.get("invocation_id")
        call_ctx.update(
            app_name=app_name,
            agent_name=agent_name,
            user_id=user_id,
            session_id=session_id,
            invocation_id=invocation_id,
        )
        return {k: v for k, v in call_ctx.items() if v is not None}

    async def before_run(self, ctx: RunContext[Any]) -> None:
        call_ctx = self._build_context(ctx)
        decision = await self.client.check(
            "run",
            call_ctx,
            target=call_ctx.get("app_name"),
        )
        if not decision.allowed:
            raise RegulusRefusedError(decision)
        agent_name = call_ctx.get("agent_name")
        await self.client.record(
            call_ctx,
            type="agent_invocation",
            operation="agent.start",
            resource=agent_name,
        )
        decision = await self.client.check("agent", call_ctx, target=agent_name)
        if not decision.allowed:
            raise RegulusRefusedError(decision)

    async def before_model_request(
        self,
        ctx: RunContext[Any],
        request_context: ModelRequestContext,
    ) -> ModelRequestContext:
        texts = _extract_request_texts(request_context.messages)
        decision = await self.client.check(
            "model",
            self._build_context(ctx),
            target=_model_name(ctx),
            texts=texts,
        )
        if decision.allowed and len(decision.texts) != len(texts):
            decision = Decision.unreachable(
                f"/v1/check returned {len(decision.texts)} texts for {len(texts)} sent",
                texts,
            )
        if not decision.allowed:
            if decision.halts:
                raise RegulusRefusedError(decision)
            raise SkipModelRequest(_refusal_response(decision))
        if not texts:
            return request_context
        new_messages = _replace_request_texts(request_context.messages, iter(decision.texts))
        return replace(request_context, messages=new_messages)

    async def after_model_request(
        self,
        ctx: RunContext[Any],
        *,
        request_context: ModelRequestContext,
        response: ModelResponse,
    ) -> ModelResponse:
        if _is_refusal_response(response):
            return response
        call_ctx = self._build_context(ctx)
        model = response.model_name or _model_name(ctx)
        details: dict[str, Any] = {}
        if model:
            details["model"] = model
        if response.finish_reason is not None:
            details["finish_reason"] = str(response.finish_reason)
        usage = response.usage
        if usage is not None:
            input_tokens = getattr(usage, "input_tokens", None)
            output_tokens = getattr(usage, "output_tokens", None)
            if input_tokens is not None:
                details["input_tokens"] = input_tokens
            if output_tokens is not None:
                details["output_tokens"] = output_tokens
        await self.client.record(
            call_ctx,
            type="llm_call",
            operation="model.call",
            resource=model,
            details=details,
        )

        texts = _extract_response_texts(response)
        if not texts:
            return response
        decision = await self.client.check(
            "model_output",
            call_ctx,
            target=model,
            texts=texts,
        )
        if decision.allowed and len(decision.texts) != len(texts):
            decision = Decision.unreachable(
                f"/v1/check returned {len(decision.texts)} texts for {len(texts)} sent",
                texts,
            )
        if not decision.allowed:
            return _refusal_response(decision)
        if not decision.redactions:
            return response
        return _replace_response_texts(response, iter(decision.texts))

    def get_wrapper_toolset(
        self,
        toolset: AbstractToolset[Any],
    ) -> AbstractToolset[Any]:
        return _RegulusToolset(toolset, self)

    async def on_run_error(self, ctx: RunContext[Any], *, error: BaseException) -> Any:
        await self._record_error(self._build_context(ctx), "run.error", _agent_name(ctx), error)
        raise error

    async def on_model_request_error(
        self,
        ctx: RunContext[Any],
        *,
        request_context: ModelRequestContext,
        error: Exception,
    ) -> ModelResponse:
        await self._record_error(self._build_context(ctx), "model.error", _model_name(ctx), error)
        raise error

    async def on_tool_execute_error(
        self,
        ctx: RunContext[Any],
        *,
        call: ToolCallPart,
        tool_def: ToolDefinition,
        args: Any,
        error: Exception,
    ) -> Any:
        await self._record_error(self._build_context(ctx), "tool.error", call.tool_name, error)
        raise error

    async def _record_error(
        self,
        ctx: dict[str, Any],
        operation: str,
        resource: str | None,
        error: BaseException,
    ) -> None:
        try:
            await self.client.record(
                ctx,
                type="error",
                operation=operation,
                resource=resource,
                outcome="failure",
                message=type(error).__name__,
            )
        except Exception:  # never hide the original error
            log.exception("Could not record %s", operation)


# ── helpers ──────────────────────────────────────────────────────────────────


def _agent_name(ctx: RunContext[Any]) -> str | None:
    agent = getattr(ctx, "agent", None)
    name = getattr(agent, "name", None)
    return name if isinstance(name, str) and name else None


def _model_name(ctx: RunContext[Any]) -> str | None:
    model = getattr(ctx, "model", None)
    name = getattr(model, "model_name", None)
    return name if isinstance(name, str) and name else None


def _extract_request_texts(messages: Sequence[ModelMessage]) -> list[str]:
    texts: list[str] = []
    for msg in messages:
        for part in msg.parts:
            if isinstance(part, UserPromptPart):
                if isinstance(part.content, str):
                    texts.append(part.content)
                elif isinstance(part.content, Sequence) and not isinstance(
                    part.content, (bytes, bytearray)
                ):
                    for item in part.content:
                        if isinstance(item, str):
                            texts.append(item)
            elif isinstance(part, (SystemPromptPart, TextPart)):
                if isinstance(part.content, str):
                    texts.append(part.content)
    return texts


def _replace_request_texts(
    messages: Sequence[ModelMessage],
    replacements: Iterator[str],
) -> list[ModelMessage]:
    new_messages: list[ModelMessage] = []
    for msg in messages:
        new_parts = []
        changed = False
        for part in msg.parts:
            if isinstance(part, UserPromptPart):
                if isinstance(part.content, str):
                    new_text = next(replacements)
                    if new_text != part.content:
                        part = replace(part, content=new_text)
                        changed = True
                elif isinstance(part.content, Sequence) and not isinstance(
                    part.content, (bytes, bytearray)
                ):
                    new_items = []
                    items_changed = False
                    for item in part.content:
                        if isinstance(item, str):
                            new_item = next(replacements)
                            if new_item != item:
                                items_changed = True
                            new_items.append(new_item)
                        else:
                            new_items.append(item)
                    if items_changed:
                        part = replace(part, content=new_items)
                        changed = True
            elif isinstance(part, SystemPromptPart):
                if isinstance(part.content, str):
                    new_text = next(replacements)
                    if new_text != part.content:
                        part = replace(part, content=new_text)
                        changed = True
            elif isinstance(part, TextPart):
                if isinstance(part.content, str):
                    new_text = next(replacements)
                    if new_text != part.content:
                        part = replace(part, content=new_text, id=None)
                        changed = True
            new_parts.append(part)
        new_messages.append(replace(msg, parts=new_parts) if changed else msg)
    return new_messages


def _extract_response_texts(response: ModelResponse) -> list[str]:
    return [p.content for p in response.parts if isinstance(p, TextPart) and isinstance(p.content, str)]


def _replace_response_texts(
    response: ModelResponse,
    replacements: Iterator[str],
) -> ModelResponse:
    new_parts = []
    changed = False
    for part in response.parts:
        if isinstance(part, TextPart) and isinstance(part.content, str):
            new_text = next(replacements)
            if new_text != part.content:
                part = replace(part, content=new_text, id=None)
                changed = True
        new_parts.append(part)
    return replace(response, parts=new_parts) if changed else response


def _refusal_response(decision: Decision) -> ModelResponse:
    return ModelResponse(
        parts=[TextPart(decision.refusal_message())],
        metadata={RESULT_KEY: decision.as_tool_result()[RESULT_KEY]},
    )


def _is_refusal_response(response: ModelResponse) -> bool:
    return bool(response.metadata) and RESULT_KEY in response.metadata
