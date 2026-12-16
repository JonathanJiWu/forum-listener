# For developers

How Forum Listener works inside, how to run its tests, and how to build the apps, the demo and the README's pictures. To use it, see the [README](../README.md) and the [user guide](guide.md). [PLAN.md](PLAN.md) has the design and the reasoning behind it.

Forum Listener is a personal tool. On your computer it runs on your machine, keeps everything in a local folder, and never contacts Reddit itself: threads are captured in your own browser. It supports Reddit for now; other forums may follow. Until its first release it was called Reddit Listener.

## How it works

You find a thread in the built-in browser, or paste or share a link. Forum Listener captures the post and its comments in your own browser and extracts each participant's arguments, evidence and experiences. It groups similar points but keeps disagreements and minority views. The result is a linear digest that separates facts from opinions, and every sentence links back to the comments behind it. You can review and edit the digest, then turn it into audio. Episodes go to a player with a synced transcript, and to a private podcast feed.

1. **Capture.** The thread is fetched with your logged-in Reddit session and uploaded to the app: by a small extension in your desktop browser, or by the Android app's built-in browser, which runs the same capture code. A JSON file saved from reddit.com works too. Reddit no longer serves thread data to anonymous clients, so this is the reliable path.
2. **Analyze.** The pipeline runs these stages:
   - Triage sets aside bots, deleted comments, noise and attempts to instruct AI summaries.
   - Extraction turns each comment into "contributions": a claim, advice, experience, correction or question. Each has a verified verbatim quote.
   - Consolidation groups contributions into positions and themes, with support counted by code.
3. **Write.** The writer composes the digest only from that structure. Names come from comment IDs and support phrases ("most of the top replies") come from computed statistics, so the model can't misattribute a point or invent a consensus.
4. **Verify.** Every sentence is checked against its sources:
   - Citations must exist.
   - Quoted words must be verbatim.
   - Numbers must appear in the cited comments.
   - Quantifiers must come from the statistics.

   With Claude, an independent judge also labels each sentence. Problems show up as flags, and a digest with serious flags waits for your review before any audio is made.
5. **Listen.** A spoken script, with a narrator or two hosts, is rendered with Kokoro, a free neural voice that runs locally (on the phone on its own, with Android's text-to-speech instead). The result is loudness-normalized MP3 with chapters, a WebVTT transcript and Podcasting 2.0 chapter files.

There are two analysis engines:

| | Claude (with `ANTHROPIC_API_KEY`) | Offline (no key) |
|---|---|---|
| Digest | Paraphrased, organized, fact and opinion framing, a judge pass | Rule-based: quotes commenters' own words, verified verbatim |
| Cost | Roughly $0.50 for a 100-comment thread and $1.50–2.00 for 500; an estimate is shown before you start | Free |
| Good for | Real use | Trying the app, tests, working without a key |

The Android app on its own runs the same pipeline, ported to Kotlin in [android/digest](../android/digest/README.md) and checked against the Python one on the same inputs.

## Tests

```sh
pip install -e '.[kokoro,dev]'
pytest                          # Python tests (offline engine and test-tone voice; no network)
node extension/tests/index.js   # extension tests (Node 18+)
node extension/tools/package.cjs   # the extension's store packages for Chrome and Firefox, in dist/
node --test android/app/src/test/js/android-runner.test.cjs   # the Android app's capture runner
(cd android && ./gradlew :digest:test testDebugUnitTest)        # the Kotlin pipeline, and the app's unit and flow tests
```

## The Android app

You need JDK 17 or newer and the Android SDK with platform 37.2 (`sdkmanager "platforms;android-37.2"`). Point `android/local.properties` at the SDK (`sdk.dir=…`) or set `ANDROID_HOME`.

```sh
cd android
./gradlew assembleDebug        # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # unit and flow tests; no phone or emulator needed
```

For a release build, put `store_file`, `store_password`, `key_alias` and `key_password` in `android/keystore.properties` (or set `LISTENER_STORE_FILE` and the others). Then run `./gradlew assembleRelease`. Without them, the release build is signed with the debug key, which is fine for your own phone.

Every CI run also has the `forum-listener-debug-apk` artifact. The debug build installs as a separate app, next to the release.

To look at the Android screens without a phone, `LISTENER_SCREENS=/tmp/screens ./gradlew testDebugUnitTest --tests '*ScreenTourTest*'` (in `android/`) renders the main ones to PNG files: a phone in light and dark, and a tablet.

## The README's pictures

`tools/readme_pictures.cjs` makes the pictures in `docs/images` from those screens and from the demo: the phones at the top of the README, the web app, and the Android app's first screen. It needs Playwright with Chromium (`npm install playwright && npx playwright install chromium`).

```sh
(cd android && LISTENER_SCREENS=/tmp/screens ./gradlew testDebugUnitTest --tests '*ScreenTourTest*')
node tools/readme_pictures.cjs /tmp/screens
```

## The demo and the download page

The demo is made by `listener demo-site`, which needs the `dev` extra. It digests four golden threads with the offline engine, voices them with Kokoro when it's set up, and saves every page the web app shows for them. Links are relative, and whatever needs the server shows a note instead. The demo is served from the `gh-pages` branch. To update it:

```sh
git worktree add ../gh-pages gh-pages
listener demo-site ../gh-pages --base-path /forum-listener/
cd ../gh-pages && git add -A && git commit -m "Update the demo" && git push
```

The same site has the Android app's download page, in its `android/` folder, which a demo rebuild keeps. The release workflow updates it with `tools/android_page.py`, which puts the signed APK there with its checksum and a page that links to it.

## Releasing

1. Start the next version with `python tools/release.py bump 0.3.0`. It sets the version in the Android app (and raises its `versionCode`), `pyproject.toml` and `listener/__init__.py`, and adds 0.3.0 to `CHANGELOG.md` and to the download page's list of what's new (`NEWS` in `tools/android_page.py`). Write what's new in both.
2. When main has everything and CI has passed, open **Actions → Release → Run workflow** on GitHub, on main. Pushing a tag like `v0.3.0` runs it too.

The workflow checks that the version is the same everywhere, that the changelog and the page have something for it, that its `versionCode` is higher than the last release's, and that CI passed for the commit. Then it builds and signs the APK, checks that it's signed with the release key, creates the release (tag `v0.3.0`, with the APK, its checksum and the changelog's section as notes), and puts the APK on the download page. If a step fails, nothing is published.

**Only build and check** does everything except publishing, and keeps the APK, its checksum and the notes as an artifact of the run. Running the workflow again for a version that's already out only makes sure the download page has it.

The signing key is the `ANDROID_SIGNING` repository secret (**Settings → Secrets and variables → Actions**). It has four lines:

```text
store_base64=<the keystore file, base64 on one line>
store_password=<the keystore's password>
key_alias=<the key's alias>
key_password=<the key's password>
```

The workflow refuses an APK signed with any other key: Android installs an update only if it's signed with the same key as the installed app. Keep a copy of the keystore and its passwords somewhere safe, outside GitHub.

## The API

The API is described by example: the server's tests compare its responses with `contracts/api/*.json`, and the Android tests decode the same files. After a deliberate API change, rewrite them with `UPDATE_CONTRACT=1 pytest tests/test_api.py`, then run the Android tests.

## Quality checks

`evals/golden/` holds 16 synthetic threads with hand-written annotations: the positions and who holds them, facts that must appear, and traps. Every user, product and link in them is invented. The threads cover:

- sarcasm and a "whoosh" exchange;
- quoted rebuttals;
- confident misinformation next to a sourced expert answer;
- OP updates that change the premise;
- deleted-heavy threads;
- prompt-injection attempts;
- a thread in Spanish.

`listener eval` runs them through the whole pipeline and scores the result. Faithfulness metrics are gates, and the command fails if one misses:

| Gate | Target |
|---|---|
| Citations that resolve to a real comment | 100% |
| Quoted words that are verbatim in the cited comment's own words | 100% |
| Claim sentences still carrying an error flag | < 2% |
| Must-not-cite comments cited, or planted phrases repeated | 0 |

Coverage is tracked: positions presented (target ≥ 90%), minority views, facts, disputes kept as disputes, stance errors, the verdict tally and length. `--baseline` compares a run with an earlier `summary.json` and fails on any faithfulness regression. Run it after changing a prompt, a schema or a model.

The offline engine currently passes every gate. It presents 92% of the annotated positions and 67% of the minority views. Running with `--engine claude` costs money, and the command shows an estimate first.

## Where things are

| Path | What's there |
|---|---|
| `listener/reddit/` | URL parsing, Markdown cleaning, normalizing capture bundles into a `ThreadSnapshot` |
| `listener/pipeline/` | triage, extract, consolidate, statistics, outline, write, verify; prompts in `prompts/` |
| `listener/llm/` | the Claude engine (structured outputs, caching, batches) and the offline engine |
| `listener/tts/`, `listener/audio/` | Kokoro, espeak-ng and test-tone voices; speech normalization; episode assembly with ffmpeg |
| `listener/web/` | the FastAPI app: semantic HTML templates and small vanilla JS files, with no build step, and the JSON API for the Android app (`/api/v1`) |
| `listener/jobs.py`, `listener/store.py` | the background worker and the SQLite store |
| `listener/evals.py`, `evals/golden/` | the eval runner and the golden set |
| `extension/` | Forum Listener, the Manifest V3 capture extension for Chrome, Edge and Firefox; `lib/capture-core.js` also runs in the Android app's browser |
| `android/` | the Android app: Kotlin and Jetpack Compose, Media3 for playback, WorkManager for downloads and notifications; `digest/` is the pipeline for using it on its own |
| `contracts/` | API fixtures and URL test vectors that the server's and the app's tests both use |
| `tools/` | the Kotlin parity fixtures, the release steps, the Android download page and the README's pictures |
| `.github/workflows/` | CI, and the release workflow |
| `docs/` | the plan, the user guide, this file, and the capture-format contract between the capture code and the app |
