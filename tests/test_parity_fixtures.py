"""The Kotlin port's parity fixtures (android/digest/src/test/resources/parity/) match the Python code.

Each tools/parity_*.py script writes fixtures from the Python implementation; the Kotlin tests compare the
port against them. This test fails when the Python side changed and a script needs to be run again.
"""

from __future__ import annotations

import importlib.util
from pathlib import Path

import pytest

TOOLS = Path(__file__).resolve().parent.parent / "tools"
SCRIPTS = sorted(TOOLS.glob("parity_*.py"))


def _load(path: Path):
    spec = importlib.util.spec_from_file_location(path.stem, path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


@pytest.mark.parametrize("script", SCRIPTS, ids=[p.stem for p in SCRIPTS])
def test_parity_fixtures_are_up_to_date(script: Path):
    assert _load(script).main(["--check"]) == 0, f"Run: python tools/{script.name}"
