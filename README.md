<div align="center">

<img src="listener/web/static/icon.svg" width="88" height="88" alt="">

# Forum Listener

**Listen to long Reddit threads instead of scrolling through them.**

Forum Listener reads every comment, writes a short summary of who said what, and reads it to you like a podcast.

📱 [**Get the Android app**](https://jonathanjiwu.github.io/forum-listener/android/) &nbsp;&nbsp; ▶️ [**Try the demo**](https://jonathanjiwu.github.io/forum-listener/) &nbsp;&nbsp; 💻 [**Run it on your computer**](#on-your-computer)

</div>

<br>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/hero-dark.png">
  <img src="docs/images/hero.png" alt="Forum Listener on a phone: the home screen, a digest of a thread asking whether to pay off a car loan early, and the player with its transcript">
</picture>

## What it does

Some threads have hundreds of comments. Forum Listener reads them all and writes a digest: what people actually said, where they disagree, and the views that are easy to miss. Then it reads the digest to you.

- 🎧 **Listen instead of scrolling.** Choose 3, 8 or 20 minutes, and keep listening with the screen off.
- ⚖️ **Every side, not just the loudest.** Similar points are grouped together, disagreements stay disagreements, and less popular views still get a mention.
- 🔗 **Check anything.** Every sentence links to the comments it came from.
- 🔒 **Private.** Your threads and digests stay on your phone or computer. Forum Listener has no accounts, ads or tracking.

## How it works

1. **Find a thread.** Browse Reddit in the app, or share a thread to it from the Reddit app.
2. **Make the digest.** Pick a length and see the price before you start. The digest is made in the background.
3. **Listen or read.** Play it with chapters and a transcript that follows along, or read it and change anything you'd put differently.

## Get started

Use Forum Listener on its own on an Android phone, or on your computer.

<a name="the-android-app"></a>

### On your Android phone

No computer needed: the phone does everything.

1. **Install the app.** On your phone, open the [download page](https://jonathanjiwu.github.io/forum-listener/android/) and download the app. Open the file, and let your browser install it when Android asks. You need Android 8 or newer.
2. **Choose “Use on this phone only”.**
3. **Add a Claude key.** Claude is the AI that writes the digests. Create a key at [console.anthropic.com](https://console.anthropic.com/) (it works like a password for apps), and paste it in **Settings → Digests and voices**. Anthropic charges you for what you use: about 50¢ for a thread with 100 comments.
4. **Make your first digest.** Tap **Browse**, open a thread, and tap **Digest this thread**.

<p align="center">
  <img src="docs/images/choose.png" width="250" alt="The app's first screen asks how you want to use it: on this phone only, or with your computer">
</p>

The phone reads digests aloud with its own voices. You can download better ones in **Settings → Text-to-speech settings**.

Already running Forum Listener on your computer? Choose **With your computer** instead and connect the two: [here's how](docs/guide.md#use-the-android-app-with-your-computer).

<a name="quick-start"></a>

### On your computer

On a Mac or Linux computer, Forum Listener runs in your web browser. There it's free: without a Claude key it makes simpler digests from the commenters' own words, and its voices sound more natural.

You need [Python](https://www.python.org/downloads/) 3.11 or newer and [ffmpeg](https://ffmpeg.org/download.html). Then, in a terminal:

```sh
git clone https://github.com/JonathanJiWu/forum-listener.git
cd forum-listener
python3 -m venv .venv && . .venv/bin/activate
pip install -e '.[kokoro]'
listener tts setup     # downloads the voices (about 200 MB, once)
listener serve         # then open http://localhost:8000
```

To capture threads, add the Forum Listener extension to Chrome, Edge or Firefox: the [user guide](docs/guide.md#the-browser-extension) shows how. To use Claude, put your key in a `.env` file ([here's how](docs/guide.md#set-it-up)).

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/web-dark.png">
  <img src="docs/images/web.png" alt="The web app playing a digest, with its chapters and a transcript that follows along">
</picture>

## What it costs

| | On your phone | On your computer |
|---|---|---|
| **The app** | Free | Free |
| **Digests** | Written by Claude: about $0.50 for 100 comments and $1.50–2 for 500, paid to Anthropic | Free, or written by Claude at the same price |
| **Voices** | Your phone's own, free | Natural voices that run on your computer, free |

You see the price before every digest, and a limit in Settings stops any digest that would cost more.

## Privacy

- Your threads, digests and episodes stay on your phone or computer.
- When Claude writes a digest, the thread's text is sent to Anthropic, the company that makes Claude. Nothing else is sent anywhere.
- You log in to Reddit in your own browser, or in the app's built-in one, and the login stays there.
- Threads are other people's posts, so keep your digests to yourself.

## Questions

**Does it work with other forums?** Reddit only, for now. Others may come later.

**Is there an iPhone app?** Not yet. If Forum Listener runs on your computer, an iPhone can open its web app, or play its episodes in any podcast app through a private feed. The [user guide](docs/guide.md#making-and-listening-to-digests) explains how.

**Can I trust a digest?** Every sentence is checked against the comments it cites: quotes must match word for word, and numbers must appear in the comments. Anything doubtful is flagged for you to look at.

**Is it made by Reddit or Anthropic?** No. It's an independent, personal project.

## Learn more

- 📖 [User guide](docs/guide.md): everything the apps can do, the browser extension, and using your phone with your computer
- 🛠️ [For developers](docs/development.md): how it works inside, the tests, and building the apps
- 📝 [What's new](CHANGELOG.md)

## License

MIT. See [LICENSE](LICENSE).
