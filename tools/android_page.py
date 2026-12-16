"""Write the Android app's download page for GitHub Pages: the APK, its checksum and index.html.

The page lives in the `android/` folder of the gh-pages branch, next to the demo (which keeps that
folder when it is rebuilt). The Release workflow runs it; by hand:

    python tools/android_page.py forum-listener-0.2.0.apk --version 0.2.0 \\
        --cert-sha256 7e286802… --out ../gh-pages/android

Older APKs in the folder are removed, so the page always offers the latest one.
"""

from __future__ import annotations

import argparse
import hashlib
import html
import re
import shutil
import sys
from datetime import date
from pathlib import Path

REPO = "https://github.com/JonathanJiWu/forum-listener"

PAGE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Forum Listener for Android</title>
<meta name="description" content="Download the Forum Listener app for Android: Reddit threads as digests you can listen to.">
<style>
  :root {{ --bg: #f7f7f4; --fg: #1d1d1b; --muted: #5d5d58; --card: #ffffff; --line: #e2e2dc; --accent: #2f5d50; --on-accent: #ffffff; }}
  @media (prefers-color-scheme: dark) {{
    :root {{ --bg: #161615; --fg: #ececea; --muted: #a8a8a2; --card: #20201e; --line: #34342f; --accent: #8cc7b4; --on-accent: #10211b; }}
  }}
  * {{ box-sizing: border-box; }}
  body {{ margin: 0; background: var(--bg); color: var(--fg); font: 17px/1.55 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }}
  main {{ max-width: 42rem; margin: 0 auto; padding: 2rem 1rem 3rem; }}
  h1 {{ font-size: 1.9rem; line-height: 1.2; margin: 0 0 .5rem; }}
  h2 {{ font-size: 1.2rem; margin: 2rem 0 .5rem; }}
  p, li {{ color: var(--fg); }}
  .muted {{ color: var(--muted); font-size: .95rem; }}
  .card {{ background: var(--card); border: 1px solid var(--line); border-radius: 12px; padding: 1.25rem; margin: 1.25rem 0; }}
  .button {{ display: inline-block; background: var(--accent); color: var(--on-accent); text-decoration: none; font-weight: 600;
            padding: .8rem 1.2rem; border-radius: 999px; margin: .25rem 0 .5rem; }}
  .button:focus-visible {{ outline: 3px solid var(--fg); outline-offset: 2px; }}
  a {{ color: var(--accent); }}
  code {{ font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: .85rem; overflow-wrap: anywhere; }}
  ul {{ padding-left: 1.2rem; }}
  li {{ margin: .3rem 0; }}
</style>
</head>
<body>
<main>
  <h1>Forum Listener for Android</h1>
  <p>Turn a Reddit thread into an organized digest of who argued what, with every sentence linked to the comments behind it. Then listen to it like a podcast.</p>

  <div class="card">
    <a class="button" href="{apk}" download>Download the app ({size})</a>
    <p class="muted">Version {version}, {released}. It needs Android 8.0 or newer. Open the file on your phone; the first time, Android asks you to allow installs from your browser or file manager.</p>
  </div>

  <h2>Two ways to use it</h2>
  <ul>
    <li><strong>On this phone only.</strong> No computer needed. The phone captures threads in its built-in Reddit browser, writes digests with Claude using your own API key (roughly $0.50 to $2 a digest, shown before you start), and reads them aloud with the phone's text-to-speech voices. Get a key from the <a href="https://console.anthropic.com/settings/keys">Anthropic Console</a> and add it in the app's Settings.</li>
    <li><strong>With your computer.</strong> The app is a remote for your own Forum Listener server, with its offline engine and its natural voices. <a href="{repo}/blob/main/docs/guide.md#use-the-android-app-with-your-computer">The user guide</a> has the steps.</li>
  </ul>

  <h2>New in {version}</h2>
  <ul>
{news}
  </ul>
  <p class="muted"><a href="{repo}/blob/main/CHANGELOG.md">The changelog</a> lists everything.</p>

  <h2>Check the download</h2>
  <ul>
    <li>SHA-256 of the APK: <code>{sha256}</code> (also in <a href="{apk}.sha256">{apk}.sha256</a>)</li>
    <li>Signing certificate: <code>CN=Forum Listener</code>, SHA-256 <code>{cert}</code></li>
  </ul>
  <p class="muted"><code>sha256sum {apk}</code> and <code>apksigner verify --print-certs {apk}</code> show both. Updates signed with the same key install over the previous version and keep your library and settings.</p>

  <h2>More</h2>
  <ul>
    <li><a href="../">The demo</a>: a read-only copy of the web app with four made-up threads.</li>
    <li><a href="{repo}">The source code</a> and <a href="{repo}/releases">the releases</a>.</li>
    <li>It's a personal tool. Captured threads are other people's posts, so they're for your own use.</li>
  </ul>
</main>
</body>
</html>
"""

NEWS = {
    "0.2.0": [
        "<strong>On this phone only</strong>: the app now works without a computer. Digests are written by Claude with "
        "your API key, and episodes are read by the phone's own voices.",
        "The digest is the server's: the same pipeline, checks and listening script, with chapters and a synced transcript.",
        "Digests keep going with the screen off, with a progress notification.",
        "Deep answers on the Browse page: 18 subreddits where people answer questions properly.",
    ],
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def write_page(apk: Path, out: Path, *, version: str, cert_sha256: str, released: str | None = None) -> Path:
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError(f"{version!r} isn't a version like 0.2.0.")
    if not re.fullmatch(r"[0-9a-f]{64}", cert_sha256):
        raise ValueError("The certificate fingerprint must be 64 lowercase hex digits.")
    name = f"forum-listener-{version}.apk"
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("forum-listener-*.apk*"):
        if old.name not in (name, f"{name}.sha256"):
            old.unlink()
    target = out / name
    if apk.resolve() != target.resolve():
        shutil.copyfile(apk, target)
    checksum = sha256(target)
    (out / f"{name}.sha256").write_text(f"{checksum}  {name}\n", encoding="utf-8")
    size = f"{target.stat().st_size / 1_000_000:.1f} MB"
    news = "\n".join(f"    <li>{item}</li>" for item in NEWS.get(version, []))
    page = PAGE.format(apk=html.escape(name), size=size, version=html.escape(version),
                       released=html.escape(released or date.today().strftime("%B %Y")), news=news, repo=REPO,
                       sha256=checksum, cert=cert_sha256)
    index = out / "index.html"
    index.write_text(page, encoding="utf-8")
    return index


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk", type=Path, help="the signed release APK")
    parser.add_argument("--version", required=True, help="the app's version, such as 0.2.0")
    parser.add_argument("--cert-sha256", required=True, help="the signing certificate's SHA-256 (apksigner verify --print-certs)")
    parser.add_argument("--out", type=Path, required=True, help="the android/ folder of the gh-pages checkout")
    parser.add_argument("--released", help='the release month shown on the page, such as "December 2026"')
    args = parser.parse_args(argv)
    if not args.apk.is_file():
        print(f"{args.apk} doesn't exist.", file=sys.stderr)
        return 1
    try:
        index = write_page(args.apk, args.out, version=args.version, cert_sha256=args.cert_sha256.lower(),
                           released=args.released)
    except ValueError as exc:
        print(exc, file=sys.stderr)
        return 1
    print(f"Wrote {index} and the APK next to it.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
