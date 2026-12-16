# Changelog

## 0.2.0 (December 2026)

### The Android app: on this phone only

- **The app works without a computer.** When you first open it, choose **Use on this phone only**. The phone then captures threads, writes digests with Claude using your own API key, and reads them aloud with Android's text-to-speech voices. The library stays on the phone.
- Add the key in **Settings → Digests and voices**. It is sealed with a key kept in the phone's secure hardware (the Android Keystore) and sent only to Anthropic's API.
- The digest is the server's: the same pipeline, prompts, checks and listening script, ported to Kotlin. Its tests compare it with the Python pipeline on the same inputs.
- Digests run in the background with a progress notification, and keep going with the screen off. A job that was running when the app was stopped starts again.
- Episodes have chapters and a synced transcript, as on the server. Pick the voice and the speed in Settings; **Text-to-speech settings** opens Android's page for more voices.
- Episodes are saved as AAC (.m4a), about 0.5 MB a minute, with the phone's own encoder. A phone that can't encode AAC keeps the recording as WAV, about ten times the size.
- Review and editing, section rewrites, versions, the library and the player work as with a server. **Use with a computer instead** in Settings switches to pairing; the phone's library is kept.
- Not on the phone: the offline engine, economy mode (the Batch API can take an hour), the Kokoro voices, the podcast feed, the web app and downloads (episodes are already on the phone).

Known limits of this alpha:

- It hasn't been tested on a physical phone yet. Its tests run on the JVM: the phone's API, storage, jobs and screens, and the ported pipeline against the Python one.
- A phone-made digest hasn't been run against the live Claude API yet; the tests use canned replies instead. The cost estimate is the server's.
- How the episodes sound depends on the phone's voices. Some phones have no English voice until you download one in Android's text-to-speech settings.

### Web and Android

- **Deep answers on the Browse page** (web and Android): 18 subreddits where people ask a real question and others take the time to answer it properly, grouped by topic. Among them are r/AskHistorians, r/changemyview, r/askscience and r/NoStupidQuestions. Each one links to its top posts of the week, month, year or all time, and a star adds it to your subreddits. The period you choose is remembered. The API's `GET /api/v1/browse` sends the picks as `deep_answers`; `suggestions` stays, with the same names, for the 0.1.0 app.

### Documentation

- A shorter README in plain words, with pictures of both apps. The details moved to the [user guide](docs/guide.md) and the [notes for developers](docs/development.md).

### Fixed

- Android: a settings change is no longer lost when you make another one straight after it, or leave the screen right away.

## 0.1.0 (December 2026)

The first release of Forum Listener: the web app, the capture extension and the Android app. It supports Reddit; other forums may follow.

### The web app

- Capture a thread with the extension, which uses your logged-in browser, or import a JSON file saved from reddit.com. Thread, comment, `/s/` share and `redd.it` links all work.
- If Reddit refuses the extension's requests, the capture page offers to capture just the comments the page shows. Reddit's “blocked by network security” and “prove your humanity” pages get a message of their own.
- Browse your subreddits, suggestions and recently captured threads.
- Preflight shows the coverage, a time and cost estimate, and the options: length, narrator or two hosts, who gets named, an optional focus and the comment budget.
- Jobs run in the background with live progress, cancel and retry, and resume after a restart.
- The digest separates facts from opinions, and every sentence links to the comments behind it. Edits are re-checked and saved as versions you can restore.
- Audio uses Kokoro, a free voice that runs locally. You get an MP3 with chapters and a WebVTT transcript, a player with a synced transcript, and a private podcast feed.
- Two analysis engines: Claude, with an API key, and an offline engine that needs no key.
- The command line: `serve`, `import`, `digest`, `eval`, `tts`, `doctor`, `token` and `demo-site`.

### The browser extension

- One manifest works in Chrome and Edge 121+ and in Firefox 140+. `node extension/tools/package.cjs` builds the packages for the Chrome Web Store and addons.mozilla.org, and [extension/PRIVACY.md](extension/PRIVACY.md) is its privacy policy.
- Captures wait out Reddit's blank browser-check page, and start again when Reddit reloads the thread's page or moves it to the thread's full address.

### The Android app

- A built-in Reddit browser that captures threads. Links shared from other apps work too.
- Every screen of the web flow, against the same server: preflight, progress with notifications, review and editing, the library and settings.
- A player with background playback, lock-screen controls, a sleep timer and offline downloads.
- Pairing with a single-use code or a QR code. Listening positions sync with the web app.

### Data

- Everything stays in the data folder. The only thing that leaves it is requests to the Anthropic API, when you use Claude.
- The database records its schema version. A later release upgrades a 0.1.0 database in place, after saving a copy next to it (`listener.sqlite3.v1.bak`). A database from a newer release is refused rather than changed.
- The voice model download checks each file against its published SHA-256, and resumes where it stopped.

### Known limits

- Capture is tested against a simulated Reddit. On reddit.com itself it has only been tried from a cloud server. There Reddit blocks full captures, and the extension recognises the block page and says so; a visible-mode capture of a public thread worked in Firefox. A logged-in capture from a home connection hasn't been tried yet.
- The Claude engine's requests follow the current API documentation, but no full digest has been run against the live API yet. The cost estimates come from published prices.
- The Android app's tests run on a computer (Robolectric). It hasn't been run on a physical phone yet.
- The extension isn't in the browser stores yet, so you load it unpacked (Chrome, Edge) or as a temporary add-on (Firefox).
- The Python tests run on Linux and macOS. Windows isn't tested.
- It's a personal tool. Running it for other people needs Reddit's permission.
