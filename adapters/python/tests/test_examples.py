"""The install lines in the examples name the extra that the example needs."""

from __future__ import annotations

import re
from pathlib import Path

EXAMPLES = Path(__file__).resolve().parent.parent / "examples"


def test_quickstart_install_lines_name_the_adk_extra():
    text = (EXAMPLES / "quickstart.py").read_text(encoding="utf-8")
    installs = re.findall(r"pip install -e '?(adapters/python[^\s'`]*)", text)
    assert installs, "the example should say how to install the adapter"
    assert set(installs) == {"adapters/python[adk]"}
