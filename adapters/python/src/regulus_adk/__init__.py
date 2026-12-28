"""Regulus compliance controls for Google ADK and Pydantic AI Python agents.

The controls run in ``regulus-server`` (the Java core). ``RegulusClient`` calls it over HTTP
and needs only ``httpx``; ``RegulusPlugin`` is the ADK plugin and needs the ``adk`` extra
(``pip install 'regulus-adk[adk]'``); ``RegulusCapability`` is the Pydantic AI capability
and needs the ``pydantic-ai`` extra (``pip install 'regulus-adk[pydantic-ai]'``). Both are
imported lazily on first access.
"""

from typing import Any

from . import state
from .client import Decision, RegulusClient, RegulusRefusedError, RegulusUnavailableError
from .gateway import GatewayRegionResolver

__all__ = [
    "Decision",
    "GatewayRegionResolver",
    "RegulusCapability",
    "RegulusClient",
    "RegulusPlugin",
    "RegulusRefusedError",
    "RegulusUnavailableError",
    "state",
]
__version__ = "0.1.0.dev0"

_LAZY_EXPORTS = {
    "RegulusPlugin": (".plugin", "Google ADK", "adk"),
    "RegulusCapability": (".pydantic_ai", "Pydantic AI", "pydantic-ai"),
}


def __getattr__(name: str) -> Any:
    if name in _LAZY_EXPORTS:
        module_name, package_label, extra = _LAZY_EXPORTS[name]
        try:
            module = __import__(f"{__name__}{module_name}", fromlist=[name])
        except ImportError as exc:
            raise ImportError(
                f"{name} needs {package_label}: install the {extra} extra, "
                f"e.g. pip install 'regulus-adk[{extra}]'"
            ) from exc
        return getattr(module, name)
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")


def __dir__() -> list[str]:
    return sorted(__all__)
