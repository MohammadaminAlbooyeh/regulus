"""``google-adk`` is optional: the client imports without it, the plugin asks for the extra."""

from __future__ import annotations

import subprocess
import sys
import textwrap

import pytest


def test_client_imports_without_google_adk():
    # A fresh interpreter with google.adk blocked, the way a client-only install looks.
    script = textwrap.dedent(
        """
        import sys

        class Blocker:
            def find_spec(self, name, path=None, target=None):
                if name == "google.adk" or name.startswith("google.adk."):
                    raise ImportError("No module named 'google.adk'")
                return None

        sys.meta_path.insert(0, Blocker())
        for mod in [m for m in sys.modules if m == "google.adk" or m.startswith("google.adk.")]:
            del sys.modules[mod]

        from regulus_adk import Decision, RegulusClient, RegulusUnavailableError, state

        assert RegulusClient("http://127.0.0.1:8787").base_url == "http://127.0.0.1:8787"
        assert state.PURPOSE_CODE

        import regulus_adk

        assert "RegulusPlugin" in dir(regulus_adk)
        try:
            regulus_adk.RegulusPlugin
        except ImportError as exc:
            assert "regulus-adk[adk]" in str(exc), exc
        else:
            raise AssertionError("RegulusPlugin should need the adk extra")
        print("client-only ok")
        """
    )
    result = subprocess.run(
        [sys.executable, "-c", script], capture_output=True, text=True, timeout=60
    )
    assert result.returncode == 0, result.stderr
    assert "client-only ok" in result.stdout


def test_plugin_imports_with_google_adk():
    pytest.importorskip("google.adk")
    from regulus_adk import RegulusPlugin

    assert RegulusPlugin.__name__ == "RegulusPlugin"


def test_client_imports_without_pydantic_ai():
    # A fresh interpreter with pydantic_ai blocked, the way a client-only install looks.
    script = textwrap.dedent(
        """
        import sys

        class Blocker:
            def find_spec(self, name, path=None, target=None):
                if name == "pydantic_ai" or name.startswith("pydantic_ai."):
                    raise ImportError("No module named 'pydantic_ai'")
                return None

        sys.meta_path.insert(0, Blocker())
        for mod in [m for m in sys.modules if m == "pydantic_ai" or m.startswith("pydantic_ai.")]:
            del sys.modules[mod]

        from regulus_adk import Decision, RegulusClient, RegulusRefusedError, RegulusUnavailableError, state

        assert RegulusClient("http://127.0.0.1:8787").base_url == "http://127.0.0.1:8787"
        assert state.PURPOSE_CODE
        assert issubclass(RegulusRefusedError, RuntimeError)

        import regulus_adk

        assert "RegulusCapability" in dir(regulus_adk)
        try:
            regulus_adk.RegulusCapability
        except ImportError as exc:
            assert "regulus-adk[pydantic-ai]" in str(exc), exc
        else:
            raise AssertionError("RegulusCapability should need the pydantic-ai extra")
        print("client-only pydantic-ai ok")
        """
    )
    result = subprocess.run(
        [sys.executable, "-c", script], capture_output=True, text=True, timeout=60
    )
    assert result.returncode == 0, result.stderr
    assert "client-only pydantic-ai ok" in result.stdout


def test_capability_imports_with_pydantic_ai():
    pytest.importorskip("pydantic_ai")
    from regulus_adk import RegulusCapability

    assert RegulusCapability.__name__ == "RegulusCapability"
