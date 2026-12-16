"""tools/release.py checks, prepares and packages a release for the Release workflow."""

from __future__ import annotations

import base64
import hashlib
import importlib.util
import os
import shutil
import stat
import subprocess
from datetime import date
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent
CERT = "7e286802ae797ee98a2b289506e05cac3cfcd455c02ecf244bde54e4e5bf21e8"
OTHER_CERT = "0" * 64


def _tool():
    spec = importlib.util.spec_from_file_location("release", ROOT / "tools" / "release.py")
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


release = _tool()


def _repo(tmp_path: Path, version: str = "0.2.0", code: int = 2, *, versions: dict[str, str] | None = None,
          changelog: str | None = None, news: str | None = None) -> Path:
    """A folder with just the files that have the version."""
    v = {"gradle": version, "pyproject": version, "init": version, **(versions or {})}
    files = {
        "android/app/build.gradle.kts": f'android {{\n    defaultConfig {{\n        versionCode = {code}\n'
                                        f'        versionName = "{v["gradle"]}"\n    }}\n}}\n',
        "pyproject.toml": f'[project]\nname = "forum-listener"\nversion = "{v["pyproject"]}"\n\n'
                          '[tool.ruff]\ntarget-version = "py311"\n',
        "listener/__init__.py": f'"""Forum Listener."""\n\n__version__ = "{v["init"]}"\n',
        "CHANGELOG.md": changelog if changelog is not None else
        f"# Changelog\n\n## {version} (December 2026)\n\n- Something new, see [the guide](docs/guide.md).\n\n"
        "## 0.1.0 (December 2026)\n\n- The first release.\n",
        "tools/android_page.py": news if news is not None else
        f'NEWS = {{\n    "{version}": [\n        "Something new.",\n    ],\n}}\n',
    }
    for rel, text in files.items():
        (tmp_path / rel).parent.mkdir(parents=True, exist_ok=True)
        (tmp_path / rel).write_text(text, encoding="utf-8")
    return tmp_path


def _git(root: Path, *args: str) -> None:
    subprocess.run(["git", "-c", "user.name=Test", "-c", "user.email=test@example.com", *args], cwd=root,
                   check=True, capture_output=True)


def test_the_version_is_the_same_everywhere_in_the_repository():
    assert len(set(release.versions(ROOT).values())) == 1


def test_the_download_page_script_has_news_for_the_released_versions():
    news = release.page_news(ROOT)
    assert news["0.2.0"]


def test_a_ready_release_passes_the_check(tmp_path):
    assert release.check(_repo(tmp_path)) == "0.2.0"


def test_the_check_names_each_place_when_the_versions_disagree(tmp_path):
    root = _repo(tmp_path, versions={"init": "0.1.9"})
    with pytest.raises(release.ReleaseError) as caught:
        release.check(root)
    message = str(caught.value)
    assert "0.2.0 in android/app/build.gradle.kts" in message
    assert "0.1.9 in listener/__init__.py" in message


def test_the_check_wants_the_changelog_and_the_page_news(tmp_path):
    root = _repo(tmp_path, changelog="# Changelog\n\n## 0.2.0 (December 2026)\n\n## 0.1.0\n\n- First.\n",
                 news='NEWS = {\n    "0.1.0": ["First."],\n}\n')
    with pytest.raises(release.ReleaseError) as caught:
        release.check(root)
    message = str(caught.value)
    assert "CHANGELOG.md has nothing for 0.2.0" in message
    assert "NEWS in tools/android_page.py has nothing for 0.2.0" in message


def test_the_version_code_must_be_higher_than_the_last_releases(tmp_path):
    root = _repo(tmp_path, "0.1.0", 2)
    _git(root, "init", "-q")
    _git(root, "add", ".")
    _git(root, "commit", "-q", "-m", "0.1.0")
    _git(root, "tag", "v0.1.0")
    _repo(tmp_path, "0.2.0", 2)
    with pytest.raises(release.ReleaseError, match="versionCode in android/app/build.gradle.kts is 2, and v0.1.0 had 2"):
        release.check(root)
    _repo(tmp_path, "0.2.0", 3)
    assert release.check(root) == "0.2.0"


def test_bump_sets_the_new_version_everywhere_and_waits_for_its_notes(tmp_path):
    root = _repo(tmp_path)
    release.bump(root, "0.3.0", today=date(2027, 1, 5))

    assert set(release.versions(root).values()) == {"0.3.0"}
    gradle = (root / "android/app/build.gradle.kts").read_text()
    assert release.version_code(gradle) == 3
    changelog = (root / "CHANGELOG.md").read_text()
    assert changelog.startswith("# Changelog\n\n## 0.3.0 (January 2027)\n\n## 0.2.0 (December 2026)")
    assert release.page_news(root)["0.3.0"] == []
    with pytest.raises(release.ReleaseError, match="nothing for 0.3.0"):
        release.check(root)

    (root / "CHANGELOG.md").write_text(changelog.replace("(January 2027)\n\n", "(January 2027)\n\n- Better.\n\n"))
    page = (root / "tools/android_page.py").read_text()
    (root / "tools/android_page.py").write_text(page.replace('"0.3.0": [\n', '"0.3.0": [\n        "Better.",\n'))
    assert release.check(root) == "0.3.0"


def test_bump_only_goes_forward(tmp_path):
    with pytest.raises(release.ReleaseError, match="isn't newer than 0.2.0"):
        release.bump(_repo(tmp_path), "0.2.0")
    with pytest.raises(release.ReleaseError, match="isn't a version"):
        release.bump(_repo(tmp_path), "v0.3")


def _secret(store: bytes, **overrides: str) -> str:
    fields = {"store_base64": base64.b64encode(store).decode(), "store_password": "s3cret pass",
              "key_alias": "forum-listener", "key_password": "k3y=pass", **overrides}
    return "".join(f"{name}={value}\n" for name, value in fields.items())


def test_signing_writes_the_keystore_and_masks_the_passwords(tmp_path, capsys):
    env = tmp_path / "github_env"
    store = os.urandom(2500)
    assert release.signing(tmp_path / "signing", _secret(store), env) is False

    assert (tmp_path / "signing" / "release.jks").read_bytes() == store
    assert env.read_text().splitlines() == [
        f"LISTENER_STORE_FILE={tmp_path / 'signing' / 'release.jks'}",
        "LISTENER_STORE_PASSWORD=s3cret pass",
        "LISTENER_KEY_ALIAS=forum-listener",
        "LISTENER_KEY_PASSWORD=k3y=pass",
        "TEST_KEY=false",
    ]
    assert capsys.readouterr().out.splitlines() == ["::add-mask::s3cret pass", "::add-mask::k3y=pass"]


def test_signing_says_what_is_wrong_with_the_secret(tmp_path):
    env = tmp_path / "github_env"
    with pytest.raises(release.ReleaseError, match="missing key_alias"):
        release.signing(tmp_path, _secret(b"x", key_alias=""), env)
    with pytest.raises(release.ReleaseError, match="isn't valid base64"):
        release.signing(tmp_path, _secret(b"x", store_base64="not base64!"), env)
    with pytest.raises(release.ReleaseError, match="name=value"):
        release.signing(tmp_path, "just some text", env)
    with pytest.raises(release.ReleaseError, match="secret isn't set"):
        release.signing(tmp_path, None, env)
    assert not env.exists()


def _keytool_works() -> bool:
    try:
        return subprocess.run(["keytool", "-help"], capture_output=True).returncode == 0
    except OSError:
        return False


@pytest.mark.skipif(not _keytool_works(), reason="needs keytool (a JDK)")
def test_a_dry_run_without_the_secret_can_sign_with_a_throwaway_key(tmp_path, capsys):
    env = tmp_path / "github_env"
    assert release.signing(tmp_path / "signing", None, env, test_key_if_missing=True) is True
    values = dict(line.split("=", 1) for line in env.read_text().splitlines())
    assert values["TEST_KEY"] == "true"
    assert values["LISTENER_KEY_ALIAS"] == "test"
    listing = subprocess.run(["keytool", "-list", "-keystore", values["LISTENER_STORE_FILE"],
                              "-storepass", values["LISTENER_STORE_PASSWORD"]], capture_output=True, text=True)
    assert listing.returncode == 0 and "test," in listing.stdout
    assert f"::add-mask::{values['LISTENER_STORE_PASSWORD']}" in capsys.readouterr().out


V2_OUTPUT = f"""V2 Signer: certificate DN: CN=Forum Listener
V2 Signer: certificate SHA-256 digest: {CERT}
V2 Signer: certificate SHA-1 digest: 90b80c676b96c69d755ea775a7eed38bb08e1420
"""
BADGING = ("package: name='app.forumlistener' versionCode='2' versionName='0.2.0' platformBuildVersionName='17'\n"
           "minSdkVersion:'26'\n")


def test_the_certificate_and_version_are_read_from_the_tools_output():
    assert release.certificate(V2_OUTPUT) == CERT
    assert release.certificate(V2_OUTPUT.replace("V2 Signer:", "Signer #1")) == CERT
    with pytest.raises(release.ReleaseError, match="found 2"):
        release.certificate(V2_OUTPUT + f"Signer #2 certificate SHA-256 digest: {OTHER_CERT}\n")
    assert release.badging(BADGING) == ("app.forumlistener", 2, "0.2.0")


def _fake_build_tools(tmp_path: Path, monkeypatch, apksigner_output: str, badging: str = BADGING) -> None:
    tools = tmp_path / "sdk" / "build-tools" / "37.0.0"
    tools.mkdir(parents=True)
    for name, output in (("apksigner", apksigner_output), ("aapt2", badging)):
        (tools / f"{name}.txt").write_text(output)
        script = tools / name
        script.write_text(f'#!/bin/sh\ncat "{tools / name}.txt"\n')
        script.chmod(script.stat().st_mode | stat.S_IEXEC)
    monkeypatch.setenv("ANDROID_HOME", str(tmp_path / "sdk"))


@pytest.mark.skipif(shutil.which("sh") is None, reason="the stand-in build tools are shell scripts")
def test_the_apk_is_checked_and_copied_with_its_checksum(tmp_path, monkeypatch):
    _fake_build_tools(tmp_path, monkeypatch, V2_OUTPUT)
    apk = tmp_path / "app-release.apk"
    apk.write_bytes(b"PK\x03\x04" + os.urandom(1000))

    target, checksum, cert = release.check_apk(apk, "0.2.0", tmp_path / "out")

    assert target == tmp_path / "out" / "forum-listener-0.2.0.apk"
    assert target.read_bytes() == apk.read_bytes()
    assert checksum == hashlib.sha256(apk.read_bytes()).hexdigest()
    assert (tmp_path / "out" / "forum-listener-0.2.0.apk.sha256").read_text() == f"{checksum}  {target.name}\n"
    assert cert == CERT
    # Checking the copy where it already is works too (a re-run checks the release's own APK).
    assert release.check_apk(target, "0.2.0", tmp_path / "out")[1] == checksum


@pytest.mark.skipif(shutil.which("sh") is None, reason="the stand-in build tools are shell scripts")
def test_an_apk_signed_with_another_key_or_version_is_refused(tmp_path, monkeypatch):
    _fake_build_tools(tmp_path, monkeypatch, V2_OUTPUT.replace(CERT, OTHER_CERT))
    apk = tmp_path / "app-release.apk"
    apk.write_bytes(b"PK")
    with pytest.raises(release.ReleaseError, match="signed with another key"):
        release.check_apk(apk, "0.2.0", tmp_path / "out")
    assert release.check_apk(apk, "0.2.0", tmp_path / "out", any_certificate=True)[2] == OTHER_CERT
    with pytest.raises(release.ReleaseError, match="versionName is 0.2.0, not 0.3.0"):
        release.check_apk(apk, "0.3.0", tmp_path / "out", any_certificate=True)


def test_the_notes_have_the_changelog_and_the_checksums(tmp_path):
    root = _repo(tmp_path)
    apk = tmp_path / "forum-listener-0.2.0.apk"
    apk.write_bytes(b"PK\x03\x04 apk")

    text = release.notes(root, "0.2.0", apk, CERT)

    assert text.startswith("**Download:** `forum-listener-0.2.0.apk` below, or from [the download page]("
                           "https://jonathanjiwu.github.io/forum-listener/android/)")
    assert ("- Something new, see [the guide]"
            "(https://github.com/JonathanJiWu/forum-listener/blob/v0.2.0/docs/guide.md).") in text
    assert "The first release" not in text
    assert f"- SHA-256 of the APK: `{hashlib.sha256(apk.read_bytes()).hexdigest()}`" in text
    assert f"SHA-256 `{CERT}`" in text


def test_the_command_line_reports_problems_without_a_traceback(capsys):
    assert release.main(["bump", "not-a-version"]) == 1
    assert "isn't a version" in capsys.readouterr().err
