"""tools/android_page.py writes the Android app's download page for GitHub Pages."""

from __future__ import annotations

import hashlib
import importlib.util
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parent.parent / "tools" / "android_page.py"
CERT = "7e286802ae797ee98a2b289506e05cac3cfcd455c02ecf244bde54e4e5bf21e8"


def _tool():
    spec = importlib.util.spec_from_file_location("android_page", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


def test_the_page_offers_the_apk_with_its_checksum(tmp_path):
    tool = _tool()
    apk = tmp_path / "app-release.apk"
    apk.write_bytes(b"PK\x03\x04 not really an apk" * 1000)
    out = tmp_path / "site" / "android"
    out.mkdir(parents=True)
    (out / "forum-listener-0.1.0.apk").write_bytes(b"old")
    (out / "forum-listener-0.1.0.apk.sha256").write_text("old")

    assert tool.main([str(apk), "--version", "0.2.0", "--cert-sha256", CERT.upper(), "--out", str(out),
                      "--released", "December 2026"]) == 0

    names = sorted(p.name for p in out.iterdir())
    assert names == ["forum-listener-0.2.0.apk", "forum-listener-0.2.0.apk.sha256", "index.html"]
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    assert (out / "forum-listener-0.2.0.apk.sha256").read_text() == f"{digest}  forum-listener-0.2.0.apk\n"
    page = (out / "index.html").read_text()
    assert 'href="forum-listener-0.2.0.apk" download' in page
    assert "Version 0.2.0, December 2026" in page
    assert digest in page and CERT in page
    assert "On this phone only" in page
    assert 'href="../"' in page  # the demo, one folder up


@pytest.mark.parametrize("args, message", [
    (["--version", "v2", "--cert-sha256", CERT], "isn't a version"),
    (["--version", "0.2.0", "--cert-sha256", "abc"], "64 lowercase hex"),
])
def test_bad_arguments_are_refused(tmp_path, capsys, args, message):
    apk = tmp_path / "a.apk"
    apk.write_bytes(b"x")
    assert _tool().main([str(apk), *args, "--out", str(tmp_path / "out")]) == 1
    assert message in capsys.readouterr().err
