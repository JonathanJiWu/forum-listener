"""Write the fixtures that check the Kotlin data types read and write the same JSON as the Python models.

    python tools/parity_types.py          # (re)write android/digest/src/test/resources/parity/types/
    python tools/parity_types.py --check  # fail if the files are out of date (the tests run this)

A snapshot, an analysis and a digest from two golden threads, made with the offline engine. The Kotlin
test (TypesRoundTripTest) decodes each file and checks that encoding it again gives the same JSON.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "android/digest/src/test/resources/parity/types"
CASES = {"small_smoke": {}, "aita_car": {"style": "two_hosts", "length": "quick"}}


def build() -> dict[str, str]:
    from listener.llm.heuristic import HeuristicEngine
    from listener.pipeline.options import DigestOptions
    from listener.pipeline.runner import Pipeline
    from listener.reddit.fixtures import load_fixture_file
    from listener.reddit.normalize import normalize_bundle

    files: dict[str, str] = {}
    for name, options in CASES.items():
        bundle = load_fixture_file(ROOT / "evals/golden" / f"{name}.thread")
        snapshot = normalize_bundle(bundle)
        snapshot = snapshot.model_copy(update={"captured_at": "2024-01-01T00:00:00Z"})
        doc, analysis = Pipeline(HeuristicEngine()).run(snapshot, DigestOptions(**options))
        doc.created_at = "2024-01-01T00:00:00Z"
        if doc.verification:
            doc.verification.checked_at = "2024-01-01T00:00:00Z"
        for kind, model in (("snapshot", snapshot), ("analysis", analysis), ("digest", doc)):
            files[f"{name}.{kind}.json"] = json.dumps(model.model_dump(mode="json"), ensure_ascii=False, indent=1) + "\n"
    files["hashes.json"] = json.dumps(hashes(), ensure_ascii=False, indent=1) + "\n"
    return files


def hashes() -> dict:
    """stable_json, hash_obj and b32 of awkward values, so the Kotlin versions can be compared."""
    from listener.util import b32, hash_obj, sha256_hex, stable_json

    values = [
        1700000000.0, 1712345678.123, 0.1, 1e-05, 0.0001, 1e16, 1e15, 123.456, -0.0, 2.5e-07, 0.3333333333333333,
        5e-324, 1.7976931348623157e308, 100.0, 12345678901234567890, -42, True, False, None,
        "plain", "quote \" backslash \\ slash /", "tab\tnew\nline\rcr\x08\x0c\x01\x1f\x7f",
        "unicode é ü 中文 \u2028 \u2029 emoji 🎧 \U0001f600",
        {"b": 1, "a": [1, 2.5, "x"], "A": {"z": None, "é": True}, "_": [], "": {}},
        [[1, 2], (3, 4)],
    ]
    return {
        "values": [{"value": v, "stable_json": stable_json(v), "hash": hash_obj(v)} for v in values],
        "sha256_hex": {"parts": ["a", "é", ""], "hex": sha256_hex("a", "é", "")},
        "b32": [{"data": d, "length": n, "value": b32(d, n)} for d, n in
                (("alice", 6), ("Bob_99", 24), ("deleted:t1_abc", 4), ("中文", 10), ("", 52))],
    }


def main(argv: list[str]) -> int:
    files = build()
    if "--check" in argv:
        stale = [n for n, text in files.items() if not (OUT / n).is_file() or (OUT / n).read_text("utf-8") != text]
        if stale:
            print("Out of date (run python tools/parity_types.py):", ", ".join(stale))
            return 1
        return 0
    OUT.mkdir(parents=True, exist_ok=True)
    for name, text in files.items():
        (OUT / name).write_text(text, "utf-8")
    print(f"Wrote {len(files)} files to {OUT.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
