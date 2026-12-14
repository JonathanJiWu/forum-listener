"""Write the fixture that checks the Android app's episode text against listener/episode.py.

    python tools/parity_episode.py          # (re)write android/digest/src/test/resources/parity/episode/
    python tools/parity_episode.py --check  # fail if the file is out of date (the tests run this)

The app makes episodes on the phone with its own port of episode.py (episodeTitle, episodeDescription and
episodeSpec in android/app/.../local/LocalJobRunner.kt). For the two digests in parity/types/ (the offline
engine's, from golden threads), the file has the title, the description and the spec that Python makes, with
voices for two hosts and a speed. The app's EpisodeParityTest compares its own with them.
"""

from __future__ import annotations

import json
import sys
from dataclasses import asdict
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TYPES = ROOT / "android/digest/src/test/resources/parity/types"
OUT = ROOT / "android/digest/src/test/resources/parity/episode"
CASES = ("small_smoke", "aita_car")
VOICES = {"narrator": "voice-a", "host_a": "voice-a", "host_b": "voice-b"}
SPEED = 1.1


def build() -> dict[str, str]:
    from listener.episode import episode_description, episode_spec, episode_title
    from listener.schemas import DigestDoc

    cases = []
    for name in CASES:
        doc = DigestDoc.model_validate_json((TYPES / f"{name}.digest.json").read_text("utf-8"))
        spec = episode_spec(doc, voices=VOICES, speed=SPEED)
        cases.append({"doc": f"types/{name}.digest.json", "voices": VOICES, "speed": SPEED,
                      "title": episode_title(doc), "description": episode_description(doc), "spec": asdict(spec)})
    return {"episodes.json": json.dumps({"cases": cases}, ensure_ascii=False, indent=1) + "\n"}


def main(argv: list[str]) -> int:
    files = build()
    if "--check" in argv:
        stale = [n for n, text in files.items() if not (OUT / n).is_file() or (OUT / n).read_text("utf-8") != text]
        if stale:
            print("Out of date (run python tools/parity_episode.py):", ", ".join(stale))
            return 1
        return 0
    OUT.mkdir(parents=True, exist_ok=True)
    for name, text in files.items():
        (OUT / name).write_text(text, "utf-8")
    print(f"Wrote {len(files)} file to {OUT.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
