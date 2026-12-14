"""The Kotlin port's parity fixtures (android/digest/src/test/resources/parity/) match the Python code.

Each tools/parity_*.py script writes fixtures from the Python implementation; the Kotlin tests compare the
port against them. This test fails when the Python side changed and a script needs to be run again.
"""

from __future__ import annotations

import importlib.util
import math
import sys
from pathlib import Path

import pytest

TOOLS = Path(__file__).resolve().parent.parent / "tools"
SCRIPTS = sorted(TOOLS.glob("parity_*.py"))

# The Python the fixtures are written with. Others give some different values: before 3.12, sum() of floats
# isn't compensated (units.json's totals), and each version has its own Unicode database (the speech rules).
FIXTURE_PYTHON = (3, 13)


def _load(path: Path):
    spec = importlib.util.spec_from_file_location(path.stem, path)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


@pytest.mark.skipif(sys.version_info[:2] != FIXTURE_PYTHON, reason="the fixtures are written with Python 3.13")
@pytest.mark.parametrize("script", SCRIPTS, ids=[p.stem for p in SCRIPTS])
def test_parity_fixtures_are_up_to_date(script: Path):
    assert _load(script).main(["--check"]) == 0, f"Run: python tools/{script.name}"


def test_log1p_values_may_differ_by_one_ulp(tmp_path: Path):
    # macOS's libm and glibc (with or without FMA) round some log1p results differently in the last bit.
    script = _load(TOOLS / "parity_pipeline.py")
    path = tmp_path / "units.json"
    stored = {"count_words": [[1, "one word", "one", "one reply"]], "log1p": [[1, repr(0.6931471805599453)]]}
    path.write_text(script.dumps(stored), "utf-8")

    def units(log1p: float, words: str = "one word") -> str:
        return script.dumps({"count_words": [[1, words, "one", "one reply"]], "log1p": [[1, repr(log1p)]]})

    x = 0.6931471805599453
    above, below = math.nextafter(x, math.inf), math.nextafter(x, 0)
    assert script.up_to_date(path, units(x))
    assert script.up_to_date(path, units(above))
    assert script.up_to_date(path, units(below))
    assert not script.up_to_date(path, units(math.nextafter(above, math.inf)))
    assert not script.up_to_date(path, units(x, "1 word"))
    other = tmp_path / "quotes.json"
    other.write_text(units(x), "utf-8")
    assert not script.up_to_date(other, units(above))
