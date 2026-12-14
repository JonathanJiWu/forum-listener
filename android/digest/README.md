# The digest module

The Python server's digest engine (`listener/`), ported to Kotlin so the Android app can make digests on
the phone, without a server: it reads a capture, runs the analysis pipeline with Claude, and prepares the
text that Android's own voices read aloud. It is plain Kotlin (no Android code), so the tests run on any JVM:

```sh
cd android && ./gradlew :digest:test
```

## Layout

| Package | Python | What |
|---|---|---|
| `app.forumlistener.digest` | `listener/util.py` | hashing, `stable_json`, dates, Python-compatible text helpers |
| `…digest.thread` | `snapshot.py`, `reddit/capture.py`, `reddit/normalize.py`, `reddit/markdown.py` | capture bundle → `ThreadSnapshot` |
| `…digest.schema` | `schemas.py` | analysis and digest models |
| `…digest.pipeline` | `pipeline/` | triage → extract → consolidate → write → script → verify |
| `…digest.llm` | `llm/base.py`, `prompts.py`, `claude.py`, `pricing.py`, `text.py` | the engine interface and the Claude engine |
| `…digest.speech` | `tts/speech.py` | text as a voice should read it: numbers, links, names, the pronunciation lexicon |
| `…digest.audio` | `audio/` (without ffmpeg) | an episode spec → a WAV file, sentence timings, WebVTT and chapters JSON |

## Keeping it the same as the Python code

The JSON of every model is the same as the Python model's (`DigestJson`: snake_case names, defaults and
nulls written). A snapshot or digest made on the phone reads on the server, and the other way round.

The tests compare the port with fixtures that the Python code writes. Each `tools/parity_*.py` script writes
the fixtures for one part under `src/test/resources/parity/<part>/`; `tests/test_parity_fixtures.py` fails
when a script needs to be run again after a change to the Python code. Run them with Python 3.13: other
versions give some different values (float sums before 3.12, and each version's Unicode database), so the
check only runs on 3.13.

```sh
python tools/parity_types.py      # the models and hashes
python tools/parity_thread.py     # captures: loading, normalizing, Markdown cleaning
python tools/parity_pipeline.py   # the pipeline with a recording engine, prompts, pricing; generated Kotlin
python tools/parity_speech.py     # speech text rules, transcripts, chimes, WAV, the episode timeline
python tools/parity_episode.py    # the app's episode text (its port of episode.py)
```

When you change the Python pipeline, change the Kotlin port the same way, run the script, and run both test
suites.

## Porting rules

Python and Kotlin differ in ways that change results. `Util.kt` has the helpers:

- **Regular expressions:** don't use `\w`, `\s`, `\d` or `\b`; Python, the JVM and Android's ICU read them
  differently. Use `[$W]`, `[$S]`, `\p{Nd}` and `WB`.
- **String indices:** Python counts code points, Kotlin UTF-16 units. Stored offsets (spans) are code points;
  use `cpLen`, `cpSlice`, `cpToIndex`.
- **Rounding and formatting:** `round()` and `f"{x:.2f}"` round half to even on the exact value: `pyRound`,
  `pyRoundInt`, `pyFixed`. `f"{n:,}"` is `humanInt`.
- **`str.split()`, `str.strip()`:** `pySplit`, `pyStrip`. **Sorting strings:** `PY_STRING_ORDER`.
- **Hashes:** `hashObj` takes a `JsonElement` built with the same shape as the Python object (tuples are
  arrays), and writes it as `stable_json` does, floats included.
- `dict` keeps insertion order: use `mutableMapOf()` (a `LinkedHashMap`). Python sets have no order; where the
  Python code sorts a set, sort the same way.
