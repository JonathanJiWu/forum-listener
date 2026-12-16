# User guide

Everything Forum Listener can do, on an Android phone and on your computer. New here? The [README](../README.md) is the short version.

- [The Android app](#the-android-app)
  - [On this phone only](#on-this-phone-only)
  - [Use the Android app with your computer](#use-the-android-app-with-your-computer)
  - [Browse and capture on the phone](#browse-and-capture-on-the-phone)
- [On your computer](#on-your-computer)
  - [Set it up](#set-it-up)
  - [The browser extension](#the-browser-extension)
  - [Update](#update)
- [Making and listening to digests](#making-and-listening-to-digests)
- [The command line](#the-command-line)
- [Privacy and Reddit content](#privacy-and-reddit-content)

## The Android app

**Install it.** Download the app from the [download page](https://jonathanjiwu.github.io/forum-listener/android/) or the [latest release](https://github.com/JonathanJiWu/forum-listener/releases/latest), and open the file on the phone. The first time, Android asks you to allow installs from your browser or file manager. It needs Android 8.0 or newer. The release notes give the file's SHA-256 checksum and the signing certificate's fingerprint, so you can check what you downloaded.

When you first open the app, it asks how you want to use it:

- **On this phone only.** No computer needed. The phone captures threads, writes digests with Claude using your own API key, and reads them aloud with Android's text-to-speech voices. The library stays on the phone.
- **With your computer.** The app is a remote for Forum Listener on your computer, with its free offline digests and its natural voices.

You can switch later in Settings.

### On this phone only

1. Choose **Use on this phone only**.
2. In **Settings → Digests and voices**, add a Claude API key. **Get a key** opens the Anthropic Console, where you create one. The key is sealed with a key kept in the phone's secure hardware, and it's sent only to Anthropic.
3. Browse to a thread and tap **Digest this thread**. Before it starts, you see the estimate: roughly $0.50 for a 100-comment thread and $1.50–2.00 for 500. The cost limit in Settings stops a digest that would cost more.
4. The digest is made in the background. A notification shows the progress, and it keeps going with the screen off. A standard digest takes a few minutes, then the episode is recorded with the phone's voice.

Pick the voice and the speed in Settings. **Text-to-speech settings** opens Android's page, where you can download more voices (most phones use Speech Services by Google).

Not on the phone yet: free offline digests (on the phone, digests need Claude), economy mode, the computer's natural voices, the podcast feed and the web app. The phone's library isn't shared with other devices.

### Use the Android app with your computer

Paired with Forum Listener on your computer, the app does everything the web app does:

- browse Reddit in a built-in browser and capture threads there;
- start digests and follow their progress, with a notification when one is ready;
- review and edit digests;
- listen with the screen off, or offline.

Digests, edits, favorite subreddits and listening positions are shared with the web app, so you can start on one and carry on with the other.

**Pair it with your computer:**

1. Start Forum Listener so the phone can reach it, on the same Wi-Fi or over [Tailscale](https://tailscale.com/). Choose a password for the web app, and use your computer's address:

   ```sh
   LISTENER_UI_PASSWORD=choose-one LISTENER_PUBLIC_URL=http://192.168.1.20:8000 listener serve --host 0.0.0.0
   ```

2. In the web app, open **Settings → Phones** and press **Pair a phone**. The page warns you if the address it shows can't be reached from a phone.
3. In the app, tap **Scan the QR code**, or type the address and the 8-digit code. A code works once, for 10 minutes.

Each phone gets its own token, kept encrypted on the phone. Remove a phone from the settings of either app.

### Browse and capture on the phone

- The **Browse** tab shows your subreddits, the Deep answers suggestions and recent threads. Reddit opens in the built-in browser.
- Log in to Reddit there with your username and password. Signing in with Google or Apple doesn't work inside apps.
- Logged out, Reddit refuses full captures. You can still capture the comments shown on the page.
- On a thread, tap **Digest this thread**. Or share a link to Forum Listener from the Reddit app, or from any other app.

**Listen.** Playback carries on in the background, with notification, lock-screen and headset controls. With your computer, download an episode to listen offline; a setting limits downloads to Wi-Fi.

## On your computer

### Set it up

You need Python 3.11 or newer and [ffmpeg](https://ffmpeg.org/) (`apt install ffmpeg` or `brew install ffmpeg`).

```sh
git clone https://github.com/JonathanJiWu/forum-listener.git && cd forum-listener
python3 -m venv .venv && . .venv/bin/activate
pip install -e '.[kokoro]'
listener tts setup            # downloads the free Kokoro voice model (about 200 MB, once)
cp .env.example .env          # optional: add ANTHROPIC_API_KEY for digests written by Claude
listener doctor               # checks ffmpeg, the voices, the engine and the data folder
listener serve                # open http://localhost:8000
```

To try it without Reddit, import one of the made-up test threads:

```sh
listener import evals/golden/aita_car.thread
```

Then open the link it prints and press **Make the digest**.

There are two ways to make digests:

| | With Claude (`ANTHROPIC_API_KEY` in `.env`) | Offline (no key) |
|---|---|---|
| The digest | Rewritten in plain sentences and organized, with facts kept apart from opinions, then checked by a second reading | Quotes the commenters' own words, checked word for word |
| Cost | Roughly $0.50 for a 100-comment thread and $1.50–2.00 for 500; you see an estimate before you start | Free |
| Good for | Real use | Trying the app, or working without a key |

Settings come from environment variables or the `.env` file. [.env.example](../.env.example) lists them all, including the cost limit per digest (`LISTENER_MAX_COST_USD`, $5 unless you change it).

### The browser extension

The browser extension, also called **Forum Listener**, captures threads in your own browser, where you're logged in to Reddit. It supports Reddit for now.

1. Load `extension/` as an unpacked extension in Chrome or Edge (`chrome://extensions` → Developer mode → Load unpacked), or in Firefox as a temporary add-on (`about:debugging` → This Firefox → Load Temporary Add-on).
2. Paste the device token from the app's **Settings** page into the extension.
3. Paste a thread link into the app's home page. The app asks the extension to capture it. Comment permalinks, `/s/` share links and `redd.it` links all work. The extension also adds a **Digest this thread** button to every thread page on Reddit.

[extension/README.md](../extension/README.md) has the details, including Firefox and the store packages.

Without the extension, open `https://www.reddit.com/comments/<id>.json` in your logged-in browser and save the page. Import it on the home page, or run `listener import FILE`.

### Update

Run `git pull`, then the same `pip install -e '.[kokoro]'`. The next start upgrades the database in place, after saving a copy next to it (`data/listener.sqlite3.v<old version>.bak`). If you use the capture extension, also click the reload icon on its card in `chrome://extensions`: the browser can keep running the old version, even after a restart, until you do. [CHANGELOG.md](../CHANGELOG.md) says what changed.

## Making and listening to digests

These work the same in the web app and the Android app.

- **Browse.** Your subreddits, recently captured threads, and a box that goes to a thread, a subreddit, a user or a search.
  - **Deep answers** suggests subreddits where people ask a real question and others take the time to answer it, such as r/AskHistorians, r/changemyview, r/askscience and r/NoStupidQuestions. Each one links to its top posts of the week, month, year or all time; the star adds it to your subreddits.
  - On the web, Reddit opens in a tab next to the app, and the extension adds a **Digest this thread** button to every thread page.
  - In the Android app, Reddit opens in the built-in browser.
- **Before you start**, you see:
  - the comment count and how much of the thread was captured;
  - a time and cost estimate;
  - the options:
    - length: quick 3 min, standard 8 min, deep 20 min;
    - one narrator or two hosts;
    - who gets named in the audio;
    - an optional focus ("the legal questions");
    - how many comments to read: the top 2,000 by default, or all of them.
- **Progress.** Digests are made in the background with live progress, and you can close the page. Cancel and retry are on the progress page.
- **Review and edit.**
  - Every sentence shows its sources: click it to see the quoted comments.
  - Edit or delete sentences, hide or reorder sections, or rewrite a section with an instruction (Claude only).
  - Edits are checked again, and every save is a new version you can restore.
  - Edited sentences in the listening script are marked, and the audio is recorded again only where the text changed.
- **Listen.** The player has:
  - chapters and a transcript that follows along, where you can click any line;
  - 0.75–2× speed, and buttons that go back 15 seconds or ahead 30;
  - a sleep timer (after a time, or at the end of a chapter);
  - resume, keyboard shortcuts and lock-screen controls.
- **Private podcast feed.** `listener token` (or the web app's Settings) shows the feed's address.
  - Add it to any podcast app that accepts an address.
  - Anyone with the address can listen, so don't share it.
  - To listen away from your computer, run Forum Listener somewhere your phone can reach (for example over Tailscale), and set `LISTENER_PUBLIC_URL` and `LISTENER_UI_PASSWORD`.
- **Install as an app.** The web app can be installed from the browser menu, and then shows up when you share a link. On systems with a share sheet, sharing a Reddit link to it opens the capture page. The capture itself still needs the extension in that browser. On Android, the app captures on its own.

## The command line

```text
listener serve [--host 127.0.0.1] [--port 8000]     the web app
listener import FILE...                             capture bundles, saved Reddit JSON, .thread fixtures
listener digest FILE|SNAPSHOT_ID [options]          a digest and audio without the web app
    --length quick|standard|deep  --style narrator|two_hosts  --names roles|main|always
    --focus TEXT  --all-comments  --engine auto|claude|heuristic  --max-cost USD  --no-audio  --out DIR
listener eval [NAME...] [--engine heuristic|claude] [--baseline summary.json]
listener tts setup [--quality small|standard|high] | tts voices | tts test [--voice V] [--text T]
listener doctor                                     check the setup
listener token [--rotate device|feed]               the extension token and the feed URL
listener demo-site FOLDER [--base-path PATH]        the read-only demo, as static files
```

## Privacy and Reddit content

- On your computer, everything stays in `data/`: the database, captured threads, audio and voice models. Nothing is sent anywhere except the Anthropic API, and only when you use Claude.
- The Android app talks to your computer, and to Reddit in its built-in browser. Your Reddit login stays in that browser on the phone; your computer never sees it. On this phone only, it sends the threads you digest to the Anthropic API with your key instead, and keeps everything else on the phone. Links to other sites open in your usual browser, and the pairing QR code is read by Google Play services' on-device scanner.
- Captured threads contain other people's posts, so they're for your own use. Keep them out of git: `data/`, `evals/captured/` and `.env` are ignored.
- Before you run Forum Listener anywhere other than your own machine, read Reddit's terms and §2 of the [plan](PLAN.md). A public version needs Reddit's permission.
