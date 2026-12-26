"""Regulus compliance controls for Google ADK Python agents.

The controls run in ``regulus-server`` (the Java core). ``RegulusClient`` calls it over HTTP
and needs only ``httpx``; ``RegulusPlugin`` is the ADK plugin and needs the ``adk`` extra
(``pip install 'regulus-adk[adk]'``), so it is imported lazily on first access.
"""

from typing import Any

from . import state
from .client import Decision, RegulusClient, RegulusUnavailableError
from .gateway import GatewayRegionResolver

__all__ = ["Decision", "GatewayRegionResolver", "RegulusClient", "RegulusPlugin", "RegulusUnavailableError", "state"]
__version__ = "0.1.0.dev0"


def __getattr__(name: str) -> Any:
    if name == "RegulusPlugin":
        try:
            from .plugin import RegulusPlugin
        except ImportError as exc:
            raise ImportError(
                "RegulusPlugin needs Google ADK: install the adk extra, "
                "e.g. pip install 'regulus-adk[adk]'"
            ) from exc
        return RegulusPlugin
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")


def __dir__() -> list[str]:
    return sorted(__all__)
