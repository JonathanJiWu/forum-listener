"""Check, prepare and package a release of Forum Listener.

The Release workflow (.github/workflows/release.yml) runs these; `bump` is for when you start on the
next version:

    python tools/release.py check                    print the version, after checking everything that has it
    python tools/release.py bump 0.3.0               set a new version everywhere, ready for its notes
    python tools/release.py signing DIR              the signing key from $ANDROID_SIGNING, for the build
    python tools/release.py apk APK --version 0.3.0 --out DIR      check the signed APK and name it
    python tools/release.py notes 0.3.0 --apk DIR/forum-listener-0.3.0.apk --cert-sha256 …

The version is in android/app/build.gradle.kts (versionName, next to versionCode), pyproject.toml and
listener/__init__.py. CHANGELOG.md has a section for it, and tools/android_page.py has the download
page's list of what's new in it.
"""

from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import importlib.util
import os
import re
import secrets
import shutil
import subprocess
import sys
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REPO = "https://github.com/JonathanJiWu/forum-listener"
DOWNLOAD_PAGE = "https://jonathanjiwu.github.io/forum-listener/android/"
PACKAGE = "app.forumlistener"
# The release key's certificate. Android installs an update only if it's signed with the same key as
# the installed app, so the workflow won't publish an APK signed with any other.
CERT_SHA256 = "7e286802ae797ee98a2b289506e05cac3cfcd455c02ecf244bde54e4e5bf21e8"

GRADLE = "android/app/build.gradle.kts"
CHANGELOG = "CHANGELOG.md"
ANDROID_PAGE = "tools/android_page.py"
# Where the version is, as a pattern whose first group is the version.
PLACES = {
    GRADLE: r'^\s*versionName\s*=\s*"([^"]*)"',
    "pyproject.toml": r'^version\s*=\s*"([^"]*)"',
    "listener/__init__.py": r'^__version__\s*=\s*"([^"]*)"',
}
VERSION_CODE = r"^\s*versionCode\s*=\s*(\d+)"
SIGNING_FIELDS = ("store_base64", "store_password", "key_alias", "key_password")


class ReleaseError(Exception):
    """Something to fix before the release can go out."""


def _key(version: str) -> tuple[int, ...]:
    return tuple(int(part) for part in version.split("."))


def _is_version(text: str) -> bool:
    return re.fullmatch(r"\d+\.\d+\.\d+", text) is not None


def _one(pattern: str, text: str, what: str) -> re.Match[str]:
    found = list(re.finditer(pattern, text, re.M))
    if len(found) != 1:
        raise ReleaseError(f"Expected one {what}, found {len(found)}.")
    return found[0]


def _read(root: Path, rel: str) -> str:
    return (root / rel).read_text(encoding="utf-8")


def _write(root: Path, rel: str, text: str) -> None:
    (root / rel).write_text(text, encoding="utf-8")


def versions(root: Path = ROOT) -> dict[str, str]:
    """The version in each place that has it."""
    return {rel: _one(pattern, _read(root, rel), f"version in {rel}").group(1) for rel, pattern in PLACES.items()}


def version_code(gradle: str) -> int:
    return int(_one(VERSION_CODE, gradle, "versionCode").group(1))


def changelog_section(changelog: str, version: str) -> str | None:
    """The changelog's text for a version, without its heading; None if it has no section."""
    heading = re.search(rf"^## {re.escape(version)}(?![\w.]).*$", changelog, re.M)
    if not heading:
        return None
    rest = changelog[heading.end():]
    end = re.search(r"^## ", rest, re.M)
    return (rest[: end.start()] if end else rest).strip()


def page_news(root: Path = ROOT) -> dict[str, list[str]]:
    """The download page's lists of what's new, by version."""
    spec = importlib.util.spec_from_file_location("android_page", root / ANDROID_PAGE)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.NEWS


def previous_release(root: Path, version: str) -> tuple[str, int] | None:
    """The newest release tag before this version and its versionCode, if git has the tags."""
    def git(*args: str) -> str:
        return subprocess.run(["git", *args], cwd=root, capture_output=True, text=True, check=True).stdout

    try:
        tags = [t for t in git("tag", "--list", "v*").split() if _is_version(t[1:]) and _key(t[1:]) < _key(version)]
        if not tags:
            return None
        tag = max(tags, key=lambda t: _key(t[1:]))
        return tag, version_code(git("show", f"{tag}:{GRADLE}"))
    except (OSError, subprocess.CalledProcessError, ReleaseError):
        return None


def check(root: Path = ROOT) -> str:
    """The version, after checking that every place agrees and the release has its notes."""
    found = versions(root)
    version = found[GRADLE]
    problems = []
    if len(set(found.values())) > 1:
        problems.append("The version isn't the same everywhere: "
                        + ", ".join(f"{v} in {rel}" for rel, v in found.items()) + ".")
    if not _is_version(version):
        problems.append(f"{version!r} in {GRADLE} isn't a version like 0.3.0.")
        raise ReleaseError("\n".join(problems))
    if not changelog_section(_read(root, CHANGELOG), version):
        problems.append(f"{CHANGELOG} has nothing for {version} under a heading like \"## {version} (December 2026)\".")
    if not page_news(root).get(version):
        problems.append(f"NEWS in {ANDROID_PAGE} has nothing for {version}: the download page lists what's new in it.")
    previous = previous_release(root, version)
    code = version_code(_read(root, GRADLE))
    if previous and code <= previous[1]:
        problems.append(f"versionCode in {GRADLE} is {code}, and {previous[0]} had {previous[1]}. "
                        "Android installs an update only if its versionCode is higher.")
    if problems:
        raise ReleaseError("\n".join(problems))
    return version


def bump(root: Path, new: str, today: date | None = None) -> None:
    """Set a new version everywhere, raise versionCode, and start its changelog section and page news."""
    if not _is_version(new):
        raise ReleaseError(f"{new!r} isn't a version like 0.3.0.")
    current = versions(root)[GRADLE]
    if _is_version(current) and _key(new) <= _key(current):
        raise ReleaseError(f"{new} isn't newer than {current}.")
    for rel, pattern in PLACES.items():
        text = _read(root, rel)
        found = _one(pattern, text, f"version in {rel}")
        _write(root, rel, text[: found.start(1)] + new + text[found.end(1):])
    gradle = _read(root, GRADLE)
    found = _one(VERSION_CODE, gradle, "versionCode")
    _write(root, GRADLE, gradle[: found.start(1)] + str(int(found.group(1)) + 1) + gradle[found.end(1):])

    changelog = _read(root, CHANGELOG)
    if changelog_section(changelog, new) is None:
        month = (today or date.today()).strftime("%B %Y")
        first = re.search(r"^## ", changelog, re.M)
        at = first.start() if first else len(changelog)
        _write(root, CHANGELOG, changelog[:at] + f"## {new} ({month})\n\n" + changelog[at:])
    page = _read(root, ANDROID_PAGE)
    if new not in page_news(root):
        start = _one(r"^NEWS = \{\n", page, "NEWS in the download page script")
        _write(root, ANDROID_PAGE, page[: start.end()] + f'    "{new}": [\n    ],\n' + page[start.end():])


def parse_signing(secret: str) -> dict[str, str]:
    """The fields of the ANDROID_SIGNING secret: one `name=value` line each."""
    fields: dict[str, str] = {}
    for line in secret.splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            name, sep, value = line.partition("=")
            if not sep:
                raise ReleaseError("Each line of ANDROID_SIGNING should look like name=value.")
            fields[name.strip()] = value.strip()
    missing = [f for f in SIGNING_FIELDS if not fields.get(f)]
    if missing:
        raise ReleaseError("ANDROID_SIGNING is missing " + ", ".join(missing) + ".")
    return fields


def signing(directory: Path, secret: str | None, env_file: Path, *, test_key_if_missing: bool = False) -> bool:
    """Write the keystore and point the build at it through env_file ($GITHUB_ENV).

    The passwords are masked in the workflow's log first. Without a secret, a dry run can sign with a
    throwaway key instead, to check every other step. Returns whether it did.
    """
    directory.mkdir(parents=True, exist_ok=True)
    store = directory / "release.jks"
    test_key = not secret
    if secret:
        fields = parse_signing(secret)
        try:
            store.write_bytes(base64.b64decode(re.sub(r"\s", "", fields["store_base64"]), validate=True))
        except binascii.Error as exc:
            raise ReleaseError("store_base64 in ANDROID_SIGNING isn't valid base64.") from exc
        values = {name: fields[name] for name in SIGNING_FIELDS[1:]}
    elif test_key_if_missing:
        password = secrets.token_hex(16)
        subprocess.run(["keytool", "-genkeypair", "-keystore", str(store), "-storetype", "PKCS12",
                        "-storepass", password, "-keypass", password, "-alias", "test", "-keyalg", "RSA",
                        "-keysize", "2048", "-validity", "2", "-dname", "CN=Forum Listener test key"],
                       check=True, capture_output=True)
        values = {"store_password": password, "key_alias": "test", "key_password": password}
    else:
        raise ReleaseError("The ANDROID_SIGNING secret isn't set, so the app can't be signed. "
                           "docs/development.md (Releasing) says what goes in it.")
    if any("\n" in v or "\r" in v for v in values.values()):
        raise ReleaseError("A value in ANDROID_SIGNING has a line break in it.")
    for name in ("store_password", "key_password"):
        print(f"::add-mask::{values[name]}")
    with env_file.open("a", encoding="utf-8") as env:
        env.write(f"LISTENER_STORE_FILE={store}\n")
        for name, value in values.items():
            env.write(f"LISTENER_{name.upper()}={value}\n")
        env.write(f"TEST_KEY={'true' if test_key else 'false'}\n")
    return test_key


def build_tool(name: str) -> str:
    """A tool from the newest Android build-tools, or from PATH."""
    home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if home:
        found = [p for p in (Path(home) / "build-tools").glob(f"*/{name}") if p.is_file()]
        if found:
            return str(max(found, key=lambda p: [int(x) for x in re.findall(r"\d+", p.parent.name)]))
    on_path = shutil.which(name)
    if on_path:
        return on_path
    raise ReleaseError(f"Can't find {name}. Set ANDROID_HOME to the Android SDK, with build-tools installed.")


def certificate(apksigner_output: str) -> str:
    """The signing certificate's SHA-256, from `apksigner verify --print-certs`."""
    digests = set(re.findall(r"^(?:V\d+ Signer|Signer #\d+):? certificate SHA-256 digest: ([0-9a-f]{64})\s*$",
                             apksigner_output, re.M))
    if len(digests) != 1:
        raise ReleaseError(f"Expected the APK to have one signing certificate, found {len(digests)}.")
    return digests.pop()


def badging(aapt_output: str) -> tuple[str, int, str]:
    """The package name, versionCode and versionName, from `aapt2 dump badging`."""
    found = re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'", aapt_output, re.M)
    if not found:
        raise ReleaseError("aapt2 didn't show the APK's package and version.")
    return found.group(1), int(found.group(2)), found.group(3)


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def check_apk(apk: Path, version: str, out: Path, *, any_certificate: bool = False) -> tuple[Path, str, str]:
    """Check the APK's signature, key and version; copy it to out as forum-listener-VERSION.apk with
    its checksum. Returns the copy, its SHA-256 and the certificate's."""
    verify = subprocess.run([build_tool("apksigner"), "verify", "--print-certs", str(apk)],
                            capture_output=True, text=True)
    if verify.returncode != 0:
        raise ReleaseError(f"apksigner doesn't accept the APK's signature:\n{verify.stdout}{verify.stderr}".strip())
    cert = certificate(verify.stdout)
    if cert != CERT_SHA256 and not any_certificate:
        raise ReleaseError(f"The APK is signed with another key (certificate {cert}). It must be the release key "
                           f"({CERT_SHA256}), or it can't update the app people have installed.")
    badge = subprocess.run([build_tool("aapt2"), "dump", "badging", str(apk)], capture_output=True, text=True)
    if badge.returncode != 0:
        raise ReleaseError(f"aapt2 can't read the APK:\n{badge.stderr}".strip())
    package, _, name = badging(badge.stdout)
    if package != PACKAGE:
        raise ReleaseError(f"The APK's package is {package}, not {PACKAGE}.")
    if name != version:
        raise ReleaseError(f"The APK's versionName is {name}, not {version}.")
    out.mkdir(parents=True, exist_ok=True)
    target = out / f"forum-listener-{version}.apk"
    if apk.resolve() != target.resolve():
        shutil.copyfile(apk, target)
    checksum = sha256(target)
    (out / f"{target.name}.sha256").write_text(f"{checksum}  {target.name}\n", encoding="utf-8")
    return target, checksum, cert


def absolute_links(markdown: str, base: str) -> str:
    """Relative Markdown links made absolute, since they'd break on the release page."""
    return re.sub(r"\]\((?![a-z][a-z0-9+.-]*:|#)([^)\s]+)\)", lambda m: f"]({base}{m.group(1)})", markdown)


def notes(root: Path, version: str, apk: Path, cert_sha256: str) -> str:
    """The release's notes: where to get it, the changelog's section, and how to check the download."""
    section = changelog_section(_read(root, CHANGELOG), version)
    if not section:
        raise ReleaseError(f"{CHANGELOG} has nothing for {version}.")
    blob = f"{REPO}/blob/v{version}/"
    return (
        f"**Download:** `{apk.name}` below, or from [the download page]({DOWNLOAD_PAGE}). It needs Android 8.0 or "
        "newer, and installs over an earlier version, keeping your library and settings.\n\n"
        f"{absolute_links(section, blob)}\n\n"
        "## Check the download\n\n"
        f"- SHA-256 of the APK: `{sha256(apk)}` (also in `{apk.name}.sha256`)\n"
        f"- Signing certificate: `CN=Forum Listener`, SHA-256 `{cert_sha256}`\n\n"
        "To update Forum Listener on your computer, run `git pull`, then `pip install -e '.[kokoro]'`. "
        f"[CHANGELOG.md]({blob}CHANGELOG.md) lists every release.\n"
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check", help="print the version, after checking everything that has it")
    p = commands.add_parser("bump", help="set a new version everywhere")
    p.add_argument("version")
    p = commands.add_parser("signing", help="write the keystore from $ANDROID_SIGNING and point the build at it")
    p.add_argument("directory", type=Path)
    p.add_argument("--env-file", type=Path, default=os.environ.get("GITHUB_ENV"),
                   help="where the build's variables go (default: $GITHUB_ENV)")
    p.add_argument("--test-key-if-missing", action="store_true", help="sign with a throwaway key if there's no secret")
    p = commands.add_parser("apk", help="check the signed APK, and copy it with its checksum")
    p.add_argument("apk", type=Path)
    p.add_argument("--version", required=True)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--any-certificate", action="store_true", help="accept any signing key (dry runs)")
    p = commands.add_parser("notes", help="print the release notes")
    p.add_argument("version")
    p.add_argument("--apk", type=Path, required=True)
    p.add_argument("--cert-sha256", default=CERT_SHA256)
    args = parser.parse_args(argv)

    try:
        if args.command == "check":
            print(check())
        elif args.command == "bump":
            bump(ROOT, args.version)
            print(f"Now {args.version}. Write what's new in {CHANGELOG} and in NEWS in {ANDROID_PAGE}.", file=sys.stderr)
        elif args.command == "signing":
            if args.env_file is None:
                raise ReleaseError("Give --env-file, or run it in GitHub Actions.")
            if signing(args.directory, os.environ.get("ANDROID_SIGNING"), args.env_file,
                       test_key_if_missing=args.test_key_if_missing):
                print("::warning::No ANDROID_SIGNING secret, so this dry run signs with a throwaway key.")
        elif args.command == "apk":
            target, checksum, cert = check_apk(args.apk, args.version, args.out, any_certificate=args.any_certificate)
            print(f"sha256={checksum}\ncertificate={cert}")
            print(f"{target.name}: SHA-256 {checksum}, certificate {cert}", file=sys.stderr)
        elif args.command == "notes":
            print(notes(ROOT, args.version, args.apk, args.cert_sha256), end="")
    except ReleaseError as exc:
        for line in str(exc).splitlines():
            print(f"::error::{line}" if os.environ.get("GITHUB_ACTIONS") == "true" else line, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
