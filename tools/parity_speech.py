"""Write the fixtures that check the Kotlin port of the speech text rules and the episode timeline.

    python tools/parity_speech.py          # (re)write the fixtures and the speech package's data files
    python tools/parity_speech.py --check  # fail if any of them is out of date (the tests run this)
    python tools/parity_speech.py --ffmpeg # also run the ffmpeg steps of render_episode() (slow)

Fixtures go to android/digest/src/test/resources/parity/speech/:

- normalize.json: normalize_for_speech() over a large corpus: every string in tests/test_speech.py, the
  speech and transcript text of the listening scripts of every golden thread (four option variants), every
  comment and post of those threads, and hand-written edge cases. Some cases use a caller's lexicon.
- split.json, names.json, html.json: split_for_synthesis(), speakable_username(), speakable_subreddit(),
  spoken_domain() and html.unescape().
- tables.json: the data tables of listener/tts/speech.py, compared one by one with the Kotlin ones.
- unicode.json: what the rules depend on in Python's Unicode database (general categories, case mappings,
  and the Unicode cleanup step applied to every assigned code point), so that differences between
  Python's and the JVM's Unicode versions show up as numbers rather than as surprises.
- transcript.json, chime.json, wav.json: listener/audio/transcript.py, chime.py and wav.py.
- errors.json: the messages of the errors render_episode() raises for a bad voice, speed or basename.
- timeline_*.json: listener/audio/assemble.render_episode() run with the tone engine on a few episodes
  (two of them made from golden digests): every sentence and chapter time, the WebVTT and chapters files,
  the speech level and gain, and a digest of the 16-bit mix that Python hands to ffmpeg. Nothing recorded
  depends on what ffmpeg does afterwards (loudness normalization, MP3, tags), so those steps are stubbed
  out, which keeps --check fast; add --ffmpeg to run them for real (the output is the same).

It also writes three data files of the Kotlin package app.forumlistener.digest.speech
(android/digest/src/main/resources/app/forumlistener/digest/speech/): lexicon.json, a byte-for-byte copy of
listener/data/lexicon.json; html5_entities.json, Python's html.entities.html5; and case_exceptions.json,
Python's case mappings where they differ from the JVM's simple per-character ones.
"""

from __future__ import annotations

import ast
import base64
import functools
import hashlib
import html
import html.entities
import json
import shutil
import struct
import sys
import tempfile
import unicodedata
from dataclasses import asdict
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))  # this checkout's listener package, not an installed one

OUT = ROOT / "android/digest/src/test/resources/parity/speech"
RESOURCES = ROOT / "android/digest/src/main/resources/app/forumlistener/digest/speech"
GOLDEN = ROOT / "evals/golden"
VARIANTS = [{}, {"style": "two_hosts"}, {"length": "quick", "names": "always"},
            {"length": "deep", "names": "roles", "coverage": "all"}]
USE_FFMPEG = False  # --ffmpeg: run render_episode()'s ffmpeg steps instead of stubs


def _dumps(value) -> str:
    return json.dumps(value, ensure_ascii=False, indent=1) + "\n"


def _lines(items) -> str:
    """A JSON array with one item per line (smaller than indent=1 and easy to diff)."""
    return "[\n" + ",\n".join(json.dumps(item, ensure_ascii=False) for item in items) + "\n]\n"


def _unique(items):
    seen, out = set(), []
    for item in items:
        if item not in seen:
            seen.add(item)
            out.append(item)
    return out


# --- Corpus ---------------------------------------------------------------------------------------

def _test_speech_strings() -> tuple[list[str], list[tuple[str, dict]]]:
    """Every string constant in tests/test_speech.py, and its normalize_for_speech(text, lexicon) calls."""
    tree = ast.parse((ROOT / "tests/test_speech.py").read_text("utf-8"))
    strings, lexicon_calls = [], []
    for node in ast.walk(tree):
        if isinstance(node, ast.Constant) and isinstance(node.value, str):
            strings.append(node.value)
        elif (isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
              and node.func.id == "normalize_for_speech" and len(node.args) == 2):
            try:
                lexicon_calls.append((ast.literal_eval(node.args[0]), ast.literal_eval(node.args[1])))
            except ValueError:
                pass
    return _unique(strings), lexicon_calls


def _episode_spec(snapshot, options: dict):
    """The episode spec of the offline engine's digest of a snapshot."""
    from listener.episode import episode_spec
    from listener.llm.heuristic import HeuristicEngine
    from listener.pipeline.options import DigestOptions
    from listener.pipeline.runner import Pipeline

    doc, _ = Pipeline(HeuristicEngine()).run(snapshot, DigestOptions(**options))
    return episode_spec(doc)


def _golden() -> list[tuple[str, object, list]]:
    """(name, snapshot, [(options, episode spec)]) for every golden thread."""
    from listener.reddit.fixtures import load_fixture_file
    from listener.reddit.normalize import normalize_bundle

    out = []
    for path in sorted(GOLDEN.glob("*.thread")):
        snapshot = normalize_bundle(load_fixture_file(path))
        out.append((path.stem, snapshot, [(options, _episode_spec(snapshot, options)) for options in VARIANTS]))
    return out


# Hand-written edge cases, by topic.
EDGE_CASES = [
    # Money
    "$5", "$1", "$0.99", "$1.00", "$1.01", "$12.50", "$1,234.56", "$10k", "$10K bonus", "a $10k bonus",
    "a $100 a month", "an $80 dinner", "A $5 tip", "a $1.5M house", "$1.5M", "$2 million", "$3 billion",
    "$4bn", "$7tn", "$12mil", "$5MM", "$5mm", "$3-5", "$3 - $5", "$3 to $5", "$3–5k", "$3k-5k", "$1.2-3.4M",
    "$1k-$2M", "$5 to 10k", "US$5", "US$ 5", "CA$20", "C$20", "AU$30", "A$30", "NZ$40", "HK$50", "S$60",
    "€3.50", "€1", "€0.01", "£0.99", "£1.05", "£2", "¥1000", "¥1.5", "₹500", "₹1", "₩1,000,000", "5$", "10€",
    "3.99£", "1$", "100 USD", "USD 100", "EUR5.20", "5 GBP", "CAD 7", "AUD8", "$$$", "$", "a $5 or $6 thing",
    "($5)", "$5.", "$5.5", "$5.555", "$05", "$0", "$0.00", "$0.05", "$1.10", "$100.001", "it cost $3.50/month",
    "$20/hr", "$15 per hour", "an $8 k", "$8 K", "$5 thousand", "$ 5", "$ 5",
    # Ranges, numbers and symbols
    "3-5 people", "3 - 5", "3–5", "3—5", "10-15%", "5%", "5 %", "%", "100%!", "1-2-3", "2019-2020",
    "pages 10-20", "-5", "5-", "a 3x4 grid", "3 x 4", "3×4 m", "2x faster", "10X", "x2", "1.5x", "3x",
    "12,345", "1,234,567", "1,23", "12,3456", "1,234.5678", "0.5", ".5", "5.", "1e5", "2^10", "3^2",
    "10k", "10K", "5M", "5MM", "2B", "3bn", "1.5k", "10 k", "thousand-million", "million - 5",
    "#1", "# 1", "#hashtag", "#CamelCaseTag", "#TIL", "#2024goals", "a & b", "R&D", "x ~ 5", "~5", "5~10",
    "5 ~ 10", "3*4", "3 * 4", "@home", "email@", "@user", ">5", ">= 5", "<5", "<=5", "a > b", "5+", "5+ years",
    "C++", "c++", "+5", "1+1", "1 + 1 = 2", "a == b", "x != y", "a => b", "++", "--", "---", "a -- b", "a - b",
    "co-op", "e-mail", "well-known", "-hyphen", "hyphen-", "- dash", "a – b", "a — b", "5 — 6",
    "24/7", "24 / 7", "50/50", "and/or", "he/she", "w/", "w/o", "b/c", "w/e", "n/a", "N/A", "1/2", "3/4",
    "1/3 of", "5/16", "7/8", "2/5", "9/10", "4.5/5", "8/10", "95/100", "3/7", "10/3", "1/2/3", "km/h",
    "y/o", "40 km/h", "/r/", "a/b/c", "TCP/IP", "I/O", "yes/no",
    # Times and dates
    "3:30", "3:30pm", "3:30 PM", "3:30 p.m.", "3:30 p.m. Then", "at 3 p.m.", "at 3pm", "at 3 PM.",
    "12:00", "12:00 am", "0:05", "23:59", "24:00", "9:05", "1:02:03", "0:00:05", "10:00:00", "2:3",
    "a 16:9 screen", "ratio 3:2", "the 2-1 win", "2024-03-15", "2024-13-45", "1999-12-31", "2024-02-30",
    "12/25/2026", "25/12/2026", "13/13/2026", "1/2/2003", "05/06/2007", "on 3/4/2021.", "2/30/2020",
    "Jan 5", "Jan. 5", "Sept 10", "Sep 10", "Dec 25, 2020", "Mar 3rd", "May 5", "Feb.", "in Jan",
    "(555) 123-4567", "555-123-4567", "555.123.4567", "+1 555-123-4567", "1-555-123-4567",
    "call 555-1234", "12345-6789", "555-123-45678",
    # Years and decades
    "in 1984", "In 1905, it", "since 1900", "from 1850 to 1900", "1850 to 1900", "the year 1066",
    "born 1950", "summer of 1969", "Class of 1999", "January 1984", "January 5, 1984", "March 3rd, 1999",
    "1984", "in 2008", "in 1000", "in 999", "in 1999.", "in 1999,5", "in 1,999", "1500 AD", "1500AD",
    "AD 1500", "CE 500", "500 BC", "44 BCE", "300 CE", "AD 2000", "the 1980s", "the 1980's", "1980’s",
    "the '80s", "the 80s", "80's", "the 2000s", "the 1900s", "the 1000s", "the 100s", "1100s", "the 00s",
    "in the 2010s", "mid-1990s", "the 1990s-era",
    # Units and quantities
    "5 km", "5km", "1 km", "10kg", "2 lbs", "1 lb", "8 oz", "60 mph", "100 kph", "30 mpg", "10cm", "5 mm",
    "500mg", "250 ml", "250 mL", "6 ft", "1 ft", "500 sqft", "500 sq ft", "16GB", "512 MB", "2 TB", "5 kWh",
    "3 hrs", "1 hr", "5 min", "10 mins", "30 sec", "2 yrs", "1 yr", "3 wks", "25 yo", "25 y/o", "60 fps",
    "5'10\"", "6' 2''", "5'1\"", "4K TV", "8K monitors", "in 4K", "4K", "in 8K.", "2K resolution",
    "(25M)", "(25 F)", "(f25)", "(NB 30)", "(30nb)", "(M)", "(25)", "I (32F) and my husband (34M)",
    "-5°C", "20 °C", "70°F", "100℃", "212℉", "90°", "a 45° angle", "°", "20° C", "x²", "x³", "m²", "5 m²",
    "²", "𝑥²", "H₂O", "E=mc²", "½", "1½", "1 ½ cups", "⅓", "2⅔", "¼ mile", "¾", "⅛", "a ½",
    # URLs, emails and domains
    "https://example.com", "http://example.com/path", "HTTPS://EXAMPLE.COM/X", "ftp://files.example.org/a",
    "www.example.com", "WWW.Example.com/page", "see https://example.com.", "(https://example.com)",
    "(see https://en.wikipedia.org/wiki/Foo_(bar))", "https://example.com/a_(b)_c).", "https://x.com/y?z=1&w=2",
    "https://example.com/'quoted'", "<https://example.com>", "[https://example.com](https://example.com)",
    "[example](https://example.com)", "[](https://example.com)", "![alt text](https://i.imgur.com/x.png)",
    "![](https://i.imgur.com/x.png)", "[link]", "[LINK]", "[ link : example.com/x ]", "[link: https://y.org]",
    "example.com", "Example.COM", "sub.example.co.uk", "a.b.c.d.io", "github.com/user/repo", "github.com/",
    "my-site.dev", "foo.bar", "file.txt", "script.py", "node.js", "v1.2.3", "3.14", "e.g.com", "x.ai",
    "user@example.com", "first.last+tag@mail.example.org", "@example.com", "a@b", "a@b.c",
    "youtube.com/watch?v=x", "https://youtu.be/abc", "old.reddit.com/r/x", "https://www.reddit.com/r/AskReddit/",
    "https://www.bbc.co.uk/news", "nytimes.com", "İnstagram.com", "https://ſtackoverflow.com",
    # Mentions
    "r/AskReddit", "/r/AskReddit", "R/AskReddit", "r/askreddit", "r/AmItheAsshole", "r/amitheasshole",
    "r/explainlikeimfive", "r/personalfinance", "r/relationship_advice", "r/TwoXChromosomes", "r/x",
    "r/IAmA", "r/NoStupidQuestions", "r/LifeProTips", "r/TIL", "r/todayilearned", "r/a_b_c", "r/123abc",
    "r/ab", "r/abcdefghijklmnopqrstuv", "on r/Fitness.", "this r/Fitness thread", "that r/Fitness sub",
    "an r/Fitness post", "a r/AskHistorians answer", "A r/AskHistorians answer", "An r/Fitness post",
    "The r/Fitness subreddit", "the r/Fitness sub", "THE r/Fitness subreddit", "their r/Fitness posts",
    "x/r/Fitness", "r/Fitness/top", "r/Fitness's", "(r/Fitness)", "\"r/Fitness\"", "r/Fitness\nnext",
    "u/Some_User123", "/u/Some_User123", "U/Some_User123", "u/xkq7vzp", "u/AutoModerator", "u/ab",
    "u/a", "u/" + "a" * 30, "u/" + "a" * 31, "user u/Some_User123 said", "the user u/Some_User123",
    "redditor u/xkq7vzp said", "The commenter u/jfkdlsa", "poster u/Agent47", "u/Agent47's take",
    "(u/xkq7vzp)", "u/Some-User", "u/some_user-", "u/-x-", "x/u/y", "u/Some_User123/", "Thanks u/TheRealDJ!",
    "u/xXx_Gamer_xXx", "u/Sn1per", "u/MrBean said", "u/DJ_Khaled", "u/throwaway83726", "u/Ok-Seaweed-5678",
    "Hi u/Embarrassed_Ad5387. You", "u/ÉmileZ", "u/__init__", "every r/Fitness user", "each u/x_y",
    # Markdown leftovers
    "**bold**", "__bold__", "*italic*", "_italic_", "***both***", "**_nested_**", "*a* *b*", "a*b*c",
    "snake_case_name", "__dunder__", "~~strike~~", ">!spoiler!<", ">! spoiler with space !<", "`code`",
    "``double`` ticks", "```fenced```", "```\ncode\n```", "~~~\ncode\n~~~", "   ```py\nx\n   ```\nafter",
    "```\nunclosed", "^superscript", "^(paren super)", "x^2", "^^^tiny", "<br>", "<br/>", "<BR />",
    "<b>bold</b>", "<span class=\"x\">s</span>", "<h2>Title</h2>", "<unknown>tag</unknown>", "a <b c",
    "\\*escaped\\*", "\\_x\\_", "\\# not a heading", "\\\\ backslash", "# H1", "### H3 title", "#######",
    "#no space", "> quote", ">> nested quote", "> > spaced", "- item", "* item", "+ item", "1. item",
    "1) item", "---", "***", "___", "- - -", "===", "| a | b |\n|---|---|\n| 1 | 2 |", "a | b | c",
    "|x|", "line one\nline two", "line one.\nline two", "ends with colon:\nnext", "a\n\n\nb",
    "trailing spaces   \nnext", "tab\tseparated", "cr\rcarriage", "crlf\r\nline", "ff\fform", "vt\vtab",
    "nel\x85line", "ls sep", "ps sep", "/s", "Sure, great idea /s", "great idea /s.", "\"great\" /s",
    "great /sarcasm", "/s at start", "really?/s", "x /s\ny", "&amp;", "&lt;b&gt;", "&#39;", "&quot;hi&quot;",
    "&nbsp;x", "&copy; 2024", "&notin;", "&ampx", "&#x1F600;", "&#128512;", "&#0;", "&bogus;",
    # Emoji and symbols
    "😂", "😂😂😂", "great 😂", "👍🏽", "👨‍👩‍👧", "🇺🇸", "1️⃣", "❤️", "☕", "★★★★☆", "→", "a → b", "a ← b",
    "≈5", "≥5", "≤ 5", "±2", "6÷3", "a ≠ b", "∞", "№5", "• bullet", "a · b", "™", "®", "©", "℠", "§5",
    "¶", "†", "‡", "‰", "′", "″", "‹a›", "«a»", "„a“", "‚a‘", "ʼa", "`a`", "‐", "‑", "‒", "−5", "﹣", "－",
    "―", "⸺", "⸻", "a­b", "zero​width", "a‌b", "a‍b", "a⁠b", "﻿bom",
    "non breaking", "thin space", "ideographic　space", " figure", "narrow nbsp",
    "a…b", "a...b", "a....", "wait…", "!!", "?!", "!?!?", "???", "a,,b", "a;;b", "a,;b", "a ,b", "( a )",
    "()", "( , )", "\"\"", "\" \"", "a.,b", "end,.", "x.!", "a: .", "—start", "end—", ") start", "...start",
    ":) smile", ":-) smile", ";) wink", ":D", "XD", "xD", "<3", "</3", "<333", "^_^", "^.^", "o_O", "O_o",
    "-_-", "T_T", ";_;", "D:", ":P", ":p", ":/", ":\\", ":|", ":*", "8)", "=)", "(:", "):", "¯\\_(ツ)_/¯",
    "¯\\\\_(ツ)_/¯", "a:)", ":)a", "(:)", "3:)",
    # Non-Latin scripts and diacritics
    "Привет", "Ελλάδα", "α", "π r²", "Δ", "αβγ δ", "μ", "Ω", "Ω", "ΟΔΟΣ", "שלום", "مرحبا", "नमस्ते",
    "你好", "東京", "こんにちは", "한국어", "ไทย", "Ἀθῆναι", "Nguyễn", "Đặng", "Trần", "café", "naïve",
    "Zoë", "Ünïcödé", "Ærø", "Øresund", "Łódź", "straße", "STRASSE", "ẞ", "ﬁne", "ﬀ", "Ǆ", "ǅ", "ǆ", "ŉ",
    "İstanbul", "ıi", "ſ", "K", "Å", "ƒ", "ǝ", "ə", "ɛ", "ɔ", "ɐ", "ʃ", "ŋ", "þ", "ð", "ĳ", "Ǳ",
    "é", "äb", "́alone", "x⃝", "1️⃣", "ά", "ä̀", "Z̶",
    "١٢٣", "٣ apples", "३४", "１２３", "１２:３０", "${}", "𝟏𝟐", "𝐁𝐨𝐥𝐝", "𝑥 + 𝑦", "ℌ", "ℕ", "①②",
    "Ⅻ", "ⅻ", "¹²³", "₁₂", "ª", "º", "µ", "µs", "ﾊﾝｶｸ", "ｶﾀｶﾅ", "\U0002ebf0", "\U00031350", "\U000e0001",
    "", "\U000f0000", "\U0010ffff", "�", "￾", "\x00", "\x01", "\x7f", "\x9f",
    # Abbreviations
    "e.g. this", "E.g., that", "eg this", "e. g. that", "i.e. this", "I.E. that", "ie", "etc.", "etc. The",
    "etc.\"", "etc", "Etc.", "and so on etc", "vs", "vs.", "Vs. them", "Smith v. Jones", "v. low", "aka",
    "a.k.a.", "a.k.a", "AKA", "approx", "approx.", "Approx. 5", "esp. this", "incl. tax", "Mr. Smith",
    "Mrs. Smith", "Ms. Smith", "Dr. Who", "dr. who", "Dr. no", "Prof. X", "Martin Luther King Jr., who",
    "Jr. said", "Sr. citizens", "St. Louis", "Mt. Everest", "No. 5", "no. 5", "No.5", "number no.",
    "Ph.D.", "Ph. D.", "PhD", "a Ph.D. student", "Ph.D", "U.S.", "the U.S. Army", "U.S.A.", "e.g.", "i.e.",
    "U.K.", "the U.S.", "in the U.S. The", "U.S.\nNext", "a.m.", "5 a.m.", "5 a.m. Then", "5am", "5 AM", "5a",
    "5 p.m.", "5p.m.", "noon", "OP", "the OP", "OP's", "TIL", "TL;DR", "tl;dr", "TLDR", "AITA", "NTA",
    "YTA", "ESH", "NAH", "INFO", "ELI5", "IMO", "IMHO", "IIRC", "AFAIK", "CMV", "PSA", "FWIW", "IANAL",
    "YMMV", "ETA", "DM", "MIL", "FIL", "SIL", "BIL", "OOP", "SO", "TIFU", "WIBTA", "LPT", "PSA:", "nta",
    "NTA.", "NTA,", "(NTA)", "NTA-ish", "ESH-style", "Edit:", "EDIT:", "Update:", "UPDATE 2:",
    # All caps and camelCase
    "THIS IS ALL CAPS", "WHY WOULD YOU DO THAT?!", "NASA and the FBI", "iPhone", "eBay", "YouTube",
    "McDonald's", "MacBook", "JavaScript", "camelCaseWord", "PascalCaseWord", "HTTPServer", "XMLHttpRequest",
    "getHTTPResponseCode", "ABCdef", "TheRealDJ", "iOS17", "R2D2", "C3PO", "4chan", "9gag", "a1b2c3",
    # Whitespace and empties
    "", " ", "\n", "\t", "　", " ", " ", ".", "...", "—", "!?", "- ", "* ", "> ", "#",
    "a", "A", "I", "1", "0", "a.", "A.", "ok", "OK.", "x" * 500, "word " * 120, "a. " * 50,
    # Regex engine edges (supplementary characters, line ends, IGNORECASE)
    "𝑥² and x²", "𝑥³", "𝟎²", "🎧²", "a𝟎b", "𝐀𝐁 r/AskReddit", "😀 r/AskReddit", "r/AskReddit😀",
    "😀u/Some_User123", "u/Some_User123😀", "𝑥𝑦 u/Some_User123", "😀 e.g. this", "𝑥 vs 𝑦", "𝑥-𝑦",
    "a 😀-😀 b", "😀 5%", "😀$5", "5😀", "😀**bold**😀", "**😀**", "*😀*", "_😀_", "x\ry", "/s\r", "a\r\nb",
    "HTTP://X.ORG", "Https://x.org", "hTtP://x.org", "WWW.X.ORG", "www.x.org", "wWw.x.org", "[Link]",
    "[LİNK]", "[lınk]", "the LİNK", "<BR>", "<Br>", "<İ>", "<ı>", "<ſ>", "<SPAN>x</SPAN>", "<H1>x</H1>",
    "ThE r/Fitness SUBREDDIT", "tHe r/Fitness sUb", "thİs r/Fitness", "thıs r/Fitness", "the r/Fitness ſub",
    "uſer u/Some_User123", "USER u/Some_User123", "REDDITOR u/Some_User123", "Poster u/Some_User123",
    "an r/Fitness", "AN r/Fitness", "aN r/Fitness", "An r/AskReddit", "a r/explainlikeimfive",
    "A r/explainlikeimfive", "K r/x", "4K TVs", "in 4K", "In 4K", "sin 4K", "win 4K", "in 4K-ish",
    "(in 4K)", "in\t4K", "in  4K", "𝑥in 4K", "😀in 4K",
]

# A few cases with a caller's lexicon (merged over the default one).
LEXICON_CASES = [
    ({"Kubernetes": "koo ber net ease", "cat": "dog"},
     ["We run Kubernetes.", "we run kubernetes.", "concatenate the cat", "Kubernetes is fun", "cat. Cat."]),
    ({"NTA": "not the jerk"}, ["Verdict: NTA.", "NTA. Clearly.", "NTA", "nta"]),
    ({"GPU": "G P U ($500)", "r/LPT": "Life Pro Tips", "u/xkq7vzp": "the nurse"},
     ["the GPU", "GPU prices", "on r/LPT", "r/LPT says", "u/xkq7vzp said", "u/XKQ7VZP said", "r/lpt"]),
    ({"xkq7vzp": "the nurse", "AskHistorians": "the history experts"},
     ["u/xkq7vzp said", "r/AskHistorians is great", "r/askhistorians", "an r/AskHistorians answer"]),
    ({"straße": "the street", "İstanbul": "Istanbul city", "C++": "C plus plus", "TL;DR": "too long"},
     ["u/STRASSE", "r/Straße", "the straße", "İstanbul", "I like C++.", "TL;DR: yes", "r/STRASSE"]),
    ({"": "nothing", "x": "", "Dr.": "Doctor Doctor", "e.g.": "for instance"},
     ["x marks", "Dr. Who", "e.g. this", "u/x"]),
    ({"r/x": "", "u/ab": "Ab"}, ["on r/x", "an r/x post", "u/ab said", "the r/x sub"]),
]


def build_corpus(golden) -> tuple[list[str], list[str], list[str]]:
    """(texts to normalize, names, subreddit names)."""
    strings, _ = _test_speech_strings()
    texts = list(strings) + EDGE_CASES
    names, subreddits = list(strings), list(strings)
    for _, snapshot, specs in golden:
        for _, spec in specs:
            for chapter in spec.chapters:
                texts.append(chapter.title)
                for segment in chapter.segments:
                    for sentence in segment.sentences:
                        texts += [sentence.speak, sentence.text]
        post = snapshot.post
        texts += [post.title, post.body_md, post.text]
        names.append(post.author)
        subreddits.append(post.subreddit)
        for comment in snapshot.comments.values():
            texts += [comment.body_md, comment.text]
            names.append(comment.author)
    return _unique(texts), _unique(names), _unique(subreddits)


# --- Speech fixtures ------------------------------------------------------------------------------

def normalize_fixture(texts: list[str], normalized: list[str]) -> str:
    from listener.tts.speech import normalize_for_speech

    _, calls = _test_speech_strings()
    groups = [(lexicon, [text]) for text, lexicon in calls] + LEXICON_CASES
    doc = {
        "default": [[t, n] for t, n in zip(texts, normalized, strict=True)],
        "with_lexicon": [{"lexicon": lexicon, "cases": [[t, normalize_for_speech(t, lexicon)] for t in cases]}
                         for lexicon, cases in groups],
    }
    return ("{\n\"default\": " + _lines(doc["default"]).rstrip("\n") + ",\n\"with_lexicon\": "
            + json.dumps(doc["with_lexicon"], ensure_ascii=False, indent=1) + "\n}\n")


SPLIT_TEXTS = [
    ("The thread split into two camps, and the first camp argued at considerable length that a "
     "guaranteed four percent return is nothing to sneeze at, because paying off the loan removes a "
     "monthly bill, frees up cash flow and lets you sleep better at night; the second camp, which was "
     "larger and louder, pointed out that broad index funds have historically averaged more than that "
     "over long periods, although several careful commenters stressed that past returns are not a "
     "promise and that five years is a short horizon for the stock market."),
    ("The first camp argued, at considerable length and with many examples, that paying off the loan "
     "early is a guaranteed return; the second camp, which was larger, said that index funds have "
     "historically done better over long periods, although several people stressed that past returns "
     "are not a promise. ") * 4,
    "x" * 1000, "😀" * 300, "a😀" * 250, "word " * 200, "short", "   ", "", " padded text \n",
    "One. Two! Three? Four… Five; six: seven — eight, nine ten. " * 20,
    "Commas, only, here, and, there, " * 40, "semi; colons; " * 60, "tabs\tand\nnewlines　and nbsp " * 40,
    "end." + "y" * 450, "a " * 3 + "b" * 900 + " c", "First sentence. " + "z" * 800 + ". Last sentence.",
]
SPLIT_LIMITS = (400, 200, 80, 30, 7)
SPLIT_TINY = ["a b", "ab", "😀😀", "a. b", "x" * 5, "a😀 b", "", " ", "a\tb"]


def split_fixture(normalized: list[str]) -> str:
    from listener.tts.speech import split_for_synthesis

    long_ones = sorted((t for t in normalized if len(t) > 400), key=lambda t: (-len(t), t))[:25]
    cases = []
    for text in SPLIT_TEXTS:
        for limit in SPLIT_LIMITS:
            cases.append({"text": text, "max_chars": limit,
                          "pieces": [list(p) for p in split_for_synthesis(text, limit)]})
    for text in SPLIT_TINY:
        for limit in (1, 2, 3):
            cases.append({"text": text, "max_chars": limit,
                          "pieces": [list(p) for p in split_for_synthesis(text, limit)]})
    for text in long_ones:
        for limit in (400, 120):
            cases.append({"text": text, "max_chars": limit,
                          "pieces": [list(p) for p in split_for_synthesis(text, limit)]})
    cases.append({"text": "   ", "max_chars": 0, "pieces": split_for_synthesis("   ", 0)})
    return _lines(cases)


DOMAINS = [
    "www.example.com", "docs.python.org", "m.youtube.com", "en.wikipedia.org", "old.reddit.com",
    "WWW.EXAMPLE.COM", "example.com.", ".example.com", "user@example.com", "example.com:8080",
    "user:pw@host.example.org:443", "a.b.c.d.e", "my-site.co.uk", "news.bbc.co.uk", "bbc.co.uk", "co.uk",
    "localhost", "", ".", "...", "www.www.com", "www.m.example.com", "i.imgur.com", "v.redd.it",
    "np.reddit.com", "amp.theguardian.com", "mobile.twitter.com", "x.com", "www.x.com", "foo.x.com",
    "www.google.co.jp", "ÉXAMPLE.com", "İstanbul.com", "ΟΔΟΣ.gr", "Straße.de", "xn--bcher-kva.example",
    "a--b.example", "-lead.example", " spaced.example.com ", "\texample.com\n", "example..com",
    "www.youtube.com", "youtube.com.evil.example", "evil.example.youtube.com", "www.nytimes.com",
    "washingtonpost.com", "github.com", "stackoverflow.com", "archive.org", "web.archive.org",
]
NAME_EDGES = [
    "Some_User123", "u/Some_User123", "/u/Some_User123", "U/Some_User123", "/U/x_y", "Agent47",
    "throwaway83726", "Ok-Seaweed-5678", "Embarrassed_Ad5387", "TheRealDJ", "DJ_Khaled", "MrBean",
    "AutoModerator", "poem_for_your_sprog", "xkq7vzp", "jfkdlsa", "Zxq_Kjfh", "asdfghjkl", "xXx_Gamer_xXx",
    "a_b_c", "Sn1per", "l33t", "[deleted]", "", "12345", "bcdfgh_lol", "u/", "name with spaces", "a", "ab",
    "a" * 30, "a" * 31, "ABCDE", "ABCDEF", "NASA_fan", "hmm_ok", "Mr_Mrs_Ms", "nyc_bbq", "tsk_tsk",
    "strength", "rhythm", "psst", "sch", "schmidt", "tchotchke", "angsts", "mx_pz", "Agent_007",
    "Agent_0071", "Agent_00712", "r2d2", "R2D2_fan", "user_1234", "user_12345", "word_12_word",
    "word12word", "wo12rd", "a1", "1a", "_", "__", "-", "--x--", "x--", "Abc_", "_Abc", "ÉmileZ", "Zoë_x",
    "über_user", "日本", "a.b", "a b", " padded ", "\tTab", "x" * 2, "QQ", "qq", "Qq", "yY", "ok_ok_ok",
    "I_I_I", "A_b_C_d", "x_y", "OK_Y_Z", "abc_d_e", "camelCaseName", "PascalCaseName", "HTTPServer",
    "getHTTPResponse", "iPhoneUser", "eBayer", "McDonald", "IAmA_bot", "BotFather9000", "B0b", "Bob0",
    "Bob_0", "Bob1", "Bob12", "Bob123", "Bob1234", "Bob12345", "1234_Bob", "Bob_1234_Smith",
]
SUBREDDIT_EDGES = [
    "AskHistorians", "r/relationship_advice", "TwoXChromosomes", "explainlikeimfive", "r/AskReddit",
    "/r/AskReddit", "R/AskReddit", "/R/x", "r/", "", "amitheasshole", "AMITHEASSHOLE", "r/AmItheAsshole",
    "personalfinance", "IAmA", "NoStupidQuestions", "a_b__c", "___", "123", "abc123def", "ABC", "ABCdef",
    "Ελλάδα", "日本", "ÆØÅ", "straße", "STRASSE", "İstanbul", "x", " padded ", "LPT", "lpt", "TIL",
    "todayilearned", "r/IAmA_", "_x_", "HTTPServer", "iOS", "MacOS", "r2d2", "Ab12Cd",
]
SUBREDDIT_LEXICONS = [
    {"r/LPT": "Life Pro Tips", "AskHistorians": "the history experts"},
    {"straße": "the street", "R/İstanbul": "the city"},
]


def names_fixture(names: list[str], subreddits: list[str]) -> str:
    from listener.tts.speech import speakable_subreddit, speakable_username, spoken_domain

    names = _unique(NAME_EDGES + names)
    subreddits = _unique(SUBREDDIT_EDGES + subreddits)
    doc = {
        "usernames": [[n, speakable_username(n)] for n in names],
        "subreddits": [[n, speakable_subreddit(n)] for n in subreddits],
        "subreddits_with_lexicon": [
            {"lexicon": lex, "cases": [[n, speakable_subreddit(n, lex)] for n in SUBREDDIT_EDGES + list(lex)]}
            for lex in SUBREDDIT_LEXICONS],
        "domains": [[h, spoken_domain(h)] for h in _unique(DOMAINS + names[:200])],
    }
    return _dumps(doc)


def html_fixture() -> str:
    cases = [
        "&amp;", "&amp", "&AMP;", "&AMP", "&ampx", "&amp;x", "&lt;&gt;", "&quot;", "&apos;", "&nbsp;",
        "&notin;", "&notit;", "&not", "&noti", "&#38;", "&#38", "&#x26;", "&#X26;", "&#x;", "&#;", "&#",
        "&#x", "&;", "& ", "&", "&&", "&#0;", "&#x0;", "&#13;", "&#128;", "&#129;", "&#130;", "&#141;",
        "&#150;", "&#159;", "&#160;", "&#xD800;", "&#xDFFF;", "&#x10FFFF;", "&#x110000;", "&#1114111;",
        "&#1114112;", "&#99999999999999999999;", "&#65535;", "&#xFFFE;", "&#x1FFFF;", "&#xFDD0;", "&#1;",
        "&#8;", "&#9;", "&#10;", "&#11;", "&#12;", "&#14;", "&#31;", "&#32;", "&#127;", "&#38;#38;",
        "&#128512;", "&#x1F600;", "a &amp; b &lt; c", "&amp;amp;", "&abcdefghijklmnopqrstuvwxyzabcdefg;",
        "&lt", "&LT", "&gt", "&copy", "&copy;", "&COPY", "&reg", "&eacute", "&eacute;", "&Eacute;",
        "&ecirc", "&yuml;", "&thetasym;", "&NotNestedLessLess;", "&acE;", "&bne;", "&fjlig;", "&\t;",
        "&é;", "&😀;", "&amp😀", "&lt;😀&gt;",
    ]
    # Every named reference, followed by a letter, with and without its ";".
    for name in sorted(html.entities.html5):
        cases.append("&" + name + "x")
    cases = _unique(cases)
    return _lines([[c, html.unescape(c)] for c in cases])


def tables_fixture() -> str:
    from listener.tts import speech as sp

    def pairs(d):
        return {str(k): (list(v) if isinstance(v, tuple) else v) for k, v in d.items()}

    doc = {
        "char_map": {str(k): v for k, v in sorted(sp._CHAR_MAP.items())},
        "fractions": pairs(sp._FRACTIONS),
        "latin_special": sp._LATIN_SPECIAL,
        "domain_names": sp._DOMAIN_NAMES,
        "strip_subdomains": sorted(sp._STRIP_SUBDOMAINS),
        "url_trailing": sp._URL_TRAILING,
        "tlds": sp._TLDS,
        "vowels": sorted(sp._VOWELS),
        "digraphs": list(sp._DIGRAPHS),
        "no_vowel_words": sorted(sp._NO_VOWEL_WORDS),
        "impossible_bigrams": sorted(sp._IMPOSSIBLE_BIGRAMS),
        "month_abbreviations": sp._MONTH_ABBREVIATIONS,
        "ones": list(sp._ONES),
        "tens": list(sp._TENS),
        "decade_plural": list(sp._DECADE_PLURAL),
        "months": list(sp._MONTHS),
        "genders": sp._GENDERS,
        "currencies": pairs(sp._CURRENCIES),
        "currency_prefixes": sp._CURRENCY_PREFIXES,
        "magnitudes": sp._MAGNITUDES,
        "iso_codes": sp._ISO_CODES,
        "units": pairs(sp._UNITS),
        "per_words": sp._PER_WORDS,
        "fraction_words": pairs(sp._FRACTION_WORDS),
        "not_a_noun": sorted(sp._NOT_A_NOUN),
        "allowed_punct": "".join(sorted(sp._ALLOWED_PUNCT)),
        "split_pauses": [pause for _, pause in sp._SPLIT_LEVELS],
    }
    return _dumps(doc)


def unicode_fixture() -> str:
    """Python's Unicode data, as far as the rules use it."""
    from listener.tts.speech import _unicode_cleanup

    categories, previous = [], None
    upper, lower, prev_upper, prev_lower = [], [], False, False
    for cp in range(0x110000):
        ch = chr(cp)
        cat = unicodedata.category(ch)
        if cat != previous:
            categories.append([cp, cat])
            previous = cat
        if ch.isupper() != prev_upper:
            upper.append(cp)
            prev_upper = not prev_upper
        if ch.islower() != prev_lower:
            lower.append(cp)
            prev_lower = not prev_lower

    # _unicode_cleanup() of every assigned code point except private use and surrogates, as runs:
    # [first, count, output] where output null means the code point itself.
    cleanup: list[list] = []
    for cp in range(0x110000):
        cat = unicodedata.category(chr(cp))
        if cat in ("Cn", "Co", "Cs"):
            continue
        out = _unicode_cleanup(chr(cp))
        value = None if out == chr(cp) else out
        last = cleanup[-1] if cleanup else None
        if last and last[2] == value and last[0] + last[1] == cp and value in (None, "", " "):
            last[1] += 1
        else:
            cleanup.append([cp, 1, value])

    cases = []
    for cp in range(0x110000):
        ch = chr(cp)
        if unicodedata.category(ch) in ("Cn", "Cs"):
            continue
        maps = [ch.lower(), ch.upper(), ch.casefold(), ch.title()]
        if any(m != ch for m in maps):
            cases.append([cp] + [None if m == ch else m for m in maps])
    ignorable: list[list[int]] = []  # Case_Ignorable as [first, last] ranges
    for cp in _case_ignorable():
        if ignorable and ignorable[-1][1] == cp - 1:
            ignorable[-1][1] = cp
        else:
            ignorable.append([cp, cp])
    # lower() and title() of a capital sigma depend on the letters around it.
    sigma = ["Σ", "ΑΣ", "ΣΑ", "ΑΣΑ", "ΑΣΣ", "ΣΣ", "ΑΣΣΑ", "ΑΣ'Α", "Α'Σ", "ΑΣ.Α", "Α.Σ", "ΑΣ.", "ΑΣ:Α", "ΑΣ·Α",
             "ΑΣ’Α", "ΑΣ‘Α", "ΑΣ-Α", "ΑΣ Α", "ΑΣ_Α", "1Σ", "Α\u0301Σ", "ΑΣ\u0301", "ΑΣ\u0301Α", "ΑΣ\u00adΑ",
             "ʰΣ", "ΑΣʰ", "ᾈΣ", "ΑΣᾈ", "\u0345Σ", "ΑΣ\u0345", "ΑΣ\U0001D400", "\U0001E900Σ", "ΑΣ\U000E0001",
             "ΑΣ\U000E0001Α", "ΑΣ\U0001F3FB", "ⓐΣ", "ⅠΣ", "ꭰΣ", "aΣ", "aΣb", "aΣ1", "ΟΔΗΓΟΣ ΚΑΙ ΣΥΝΟΔΗΓΟΣ",
             "host_ΟΔΗΓΟΣ", "ΌΣΟΣ", "ὈΣ", "ΑΣ\u200dΑ", "ΑΣ\u200d", "Α\u200dΣ", "\u200dΣ", "ΑΣ😀", "😀Σ"]
    doc = {"unidata_version": unicodedata.unidata_version, "categories": categories,
           "isupper_toggles": upper, "islower_toggles": lower, "case_ignorable": ignorable,
           "sigma": [[t, t.lower(), t.title()] for t in sigma]}
    return (_dumps(doc).rstrip("\n").rstrip("}").rstrip()
            + ",\n\"cleanup\": " + _lines(cleanup).rstrip("\n")
            + ",\n\"case\": " + _lines(cases).rstrip("\n") + "\n}\n")


# --- Resources of the Kotlin package --------------------------------------------------------------

def _is_cased(ch: str) -> bool:
    return ch.islower() or ch.isupper() or ch.istitle()


@functools.cache
def _case_ignorable() -> list[int]:
    """Unicode's Case_Ignorable as Python has it, read off the final sigma rule of str.lower()."""
    out = []
    for cp in range(0x110000):
        if 0xD800 <= cp <= 0xDFFF:
            continue
        ch = chr(cp)
        # After a cased letter, Σ is final unless a cased letter follows, skipping case-ignorables.
        sigma = (ch + "Σ").lower()[-1] if _is_cased(ch) else ("AΣ" + ch + "B").lower()[1]
        if sigma == "σ":
            out.append(cp)
    return out


def resource_files() -> dict[str, bytes]:
    casefold, title = {}, {}
    for cp in range(0x110000):
        ch = chr(cp)
        if unicodedata.category(ch) in ("Cn", "Cs"):
            continue
        lower = ch.lower()
        if ch.casefold() != lower or len(lower) != 1:
            casefold[str(cp)] = ch.casefold()
        if len(ch.title()) != 1:
            title[str(cp)] = ch.title()
    ignorable_categories = ("Mn", "Me", "Cf", "Lm", "Sk")
    ignorable = [cp for cp in _case_ignorable() if unicodedata.category(chr(cp)) not in ignorable_categories]
    cases = {"_comment": "Written by tools/parity_speech.py from Python's Unicode "
                         f"{unicodedata.unidata_version} data: str.casefold() where it differs from the simple "
                         "lower-case mapping, str.title() where it is longer than one character, and the "
                         "Case_Ignorable code points outside the categories " + ", ".join(ignorable_categories)
                         + " (for the final sigma).",
             "casefold": casefold, "title": title, "case_ignorable": ignorable}
    entities = json.dumps(dict(sorted(html.entities.html5.items())), ensure_ascii=False, indent=0)
    return {
        "lexicon.json": (ROOT / "listener/data/lexicon.json").read_bytes(),
        "html5_entities.json": (entities + "\n").encode("utf-8"),
        "case_exceptions.json": (json.dumps(cases, ensure_ascii=False, indent=0) + "\n").encode("utf-8"),
    }


# --- Audio fixtures -------------------------------------------------------------------------------

def _f32(values) -> str:
    import numpy as np

    return base64.b64encode(np.asarray(values, dtype="<f4").tobytes()).decode("ascii")


def transcript_fixture() -> str:
    from listener.audio.transcript import build_chapters_json, build_vtt, vtt_timestamp
    from listener.audio.types import ChapterMark, SentenceTiming

    stamps = [0.0, 0.0004, 0.0005, 0.0015, 0.0025, 0.001, 1.2345, 1.2335, 59.9995, 59.9994, 3599.9995,
              3600.0, 86399.999, 360000.5, -1.0, -0.0004, 1e-9, 12.3456789, 0.1, 0.2, 0.3, 2.675, 1.0005,
              1.0015, 7.0625, 4.0004999, 100000.0005]
    sentences = [
        SentenceTiming("s1", "c1", "g1", "narrator", 0.3, 2.5, "Hello &  <world>\nnext"),
        SentenceTiming("s2", "c1", "g1", "narrator", 2.5, 2.5, "no audio"),
        SentenceTiming("s3", "c1", "g2", "host_a", 2.75, 4.0, "   "),
        SentenceTiming("s1", "c1", "g2", "host_a", 4.0, 5.0005, "duplicate id"),
        SentenceTiming("s1", "c2", "g3", "host_b", 5.25, 6.0, "and again"),
        SentenceTiming("a -->  b\tc", "c2", "g3", "guest_expert", 6.0, 7.0, "arrow id"),
        SentenceTiming("  ", "c2", "g3", "DJ_mc", 7.0, 8.0, "blank id"),
        SentenceTiming("cue", "c2", "g3", "narrator", 8.0, 9.0, "id named cue"),
        SentenceTiming("x", "c2", "g3", "a&b<c>", 9.0, 9.0004, "rounds to zero length"),
        SentenceTiming("y", "c2", "g3", "narrator", 9.0004, 9.0016, "short"),
        SentenceTiming("z", "c2", "g3", "über_straße", 10.0, 3700.25, "an hour"),
    ]
    single = [SentenceTiming("a", "c", "g", "narrator", 0.0, 1.0, "One"),
              SentenceTiming("b", "c", "g", "narrator", 1.25, 2.5, "Two & three")]
    marks = [ChapterMark("c1", "Intro & <welcome>", 0.0, 5.0005), ChapterMark("c2", "Ünïcödé \"quoted\"", 5.0005, 3700.8)]
    chapter_cases = [
        {"chapters": [asdict(m) for m in marks], "title": "Title ☕", "author": "Forum Listener",
         "podcast_name": "Forum Listener", "file_name": "episode.mp3"},
        {"chapters": [asdict(m) for m in marks], "title": None, "author": None, "podcast_name": None, "file_name": None},
        {"chapters": [], "title": "", "author": "A", "podcast_name": "", "file_name": "x.wav"},
        {"chapters": [asdict(ChapterMark("c", "t", 0.0005, 0.0015)), asdict(ChapterMark("d", "t\n\\", 1e-7, 1e16))],
         "title": "control \x01\x1f\x7f  chars", "author": None, "podcast_name": "P", "file_name": None},
    ]
    for case in chapter_cases:
        doc = build_chapters_json([ChapterMark(**c) for c in case["chapters"]], title=case["title"],
                                  author=case["author"], podcast_name=case["podcast_name"],
                                  file_name=case["file_name"])
        case["text"] = json.dumps(doc, ensure_ascii=False, indent=2) + "\n"
    doc = {
        "vtt_timestamp": [[s, vtt_timestamp(s)] for s in stamps],
        "vtt": [
            {"sentences": [asdict(s) for s in sentences], "voice_tags": None, "text": build_vtt(sentences)},
            {"sentences": [asdict(s) for s in sentences], "voice_tags": False,
             "text": build_vtt(sentences, voice_tags=False)},
            {"sentences": [asdict(s) for s in single], "voice_tags": None, "text": build_vtt(single)},
            {"sentences": [asdict(s) for s in single], "voice_tags": True, "text": build_vtt(single, voice_tags=True)},
            {"sentences": [], "voice_tags": None, "text": build_vtt([])},
        ],
        "chapters": chapter_cases,
    }
    return _dumps(doc)


def chime_fixture() -> str:
    import numpy as np

    from listener.audio.chime import chime

    cases = []
    for rate in (24000, 44100, 22050, 16000, 8000, 100):
        for kind in ("intro", "chapter", "outro"):
            audio = chime(rate, kind)
            cases.append({
                "sample_rate": rate, "kind": kind, "length": len(audio),
                "sha256": hashlib.sha256(audio.astype("<f4").tobytes()).hexdigest(),
                "peak": float(np.max(np.abs(audio))) if len(audio) else 0.0,
                "every_37th": _f32(audio[::37]),
            })
    return _dumps(cases)


def _wav(fmt: int, channels: int, rate: int, bits: int, payload: bytes, *, extensible_format: int | None = None,
         data_size: int | None = None, extra: bytes = b"", fmt_size: int | None = None) -> bytes:
    if extensible_format is not None:
        body = struct.pack("<HHIIHH", 0xFFFE, channels, rate, rate * channels * bits // 8, channels * bits // 8, bits)
        body += struct.pack("<HHI", 22, bits, 0) + struct.pack("<H", extensible_format) + b"\x00" * 14
    else:
        body = struct.pack("<HHIIHH", fmt, channels, rate, rate * channels * bits // 8, channels * bits // 8, bits)
    size = len(body) if fmt_size is None else fmt_size
    chunks = b"fmt " + struct.pack("<I", size) + body + extra
    chunks += b"data" + struct.pack("<I", len(payload) if data_size is None else data_size) + payload
    return b"RIFF" + struct.pack("<I", 4 + len(chunks)) + b"WAVE" + chunks


def wav_fixture() -> str:
    import numpy as np

    from listener.audio.wav import float_to_int16, parse_wav_bytes, quantize, resample_linear, wav_bytes

    rng = np.random.default_rng(7)
    # float_to_int16 on edge values: ties, clipping, signed zeros, tiny values.
    specials = [0.0, -0.0, 1.0, -1.0, 1.5, -1.5, 1e-9, -1e-9, 0.999999, -0.999999, 2.0 ** -16, 3 * 2.0 ** -16,
                float("inf"), float("-inf")]
    specials += [(k + 0.5) / 32767.0 for k in (0, 1, 2, 3, 100, 32766, -1, -2, -32767)]
    specials += list(rng.uniform(-1.2, 1.2, 200))
    values = np.asarray(specials, dtype=np.float32)
    ints = float_to_int16(values)
    samples = rng.uniform(-1, 1, 64).astype(np.float32)

    def parse_case(name: str, data: bytes) -> dict:
        try:
            audio, rate = parse_wav_bytes(data)
            return {"name": name, "data": base64.b64encode(data).decode("ascii"), "samples": _f32(audio),
                    "rate": rate}
        except ValueError as exc:
            return {"name": name, "data": base64.b64encode(data).decode("ascii"), "error": str(exc)}

    stereo = rng.uniform(-1, 1, 20).astype("<f4")
    pcm8 = bytes(rng.integers(0, 256, 30, dtype=np.uint8))
    pcm24 = bytes(rng.integers(0, 256, 3 * 11, dtype=np.uint8))
    pcm32 = rng.integers(-2 ** 31, 2 ** 31, 13, dtype=np.int64).astype("<i4").tobytes()
    many = rng.uniform(-1, 1, 9 * 6).astype("<f4")
    parse = [
        parse_case("16-bit mono", wav_bytes(samples, 24000)),
        parse_case("8-bit stereo", _wav(1, 2, 8000, 8, pcm8)),
        parse_case("24-bit mono", _wav(1, 1, 48000, 24, pcm24)),
        parse_case("32-bit mono", _wav(1, 1, 44100, 32, pcm32)),
        parse_case("float32 stereo", _wav(3, 2, 22050, 32, stereo.tobytes())),
        parse_case("float64 mono", _wav(3, 1, 16000, 64, rng.uniform(-2, 2, 9).astype("<f8").tobytes())),
        parse_case("float32 with NaN and inf", _wav(3, 1, 16000, 32, np.asarray(
            [np.nan, np.inf, -np.inf, 0.5, -3.0], dtype="<f4").tobytes())),
        parse_case("extensible float", _wav(0, 2, 24000, 32, stereo.tobytes(), extensible_format=3)),
        parse_case("extensible pcm", _wav(0, 1, 24000, 16, float_to_int16(samples).tobytes(), extensible_format=1)),
        parse_case("streamed max size", _wav(1, 1, 24000, 16, float_to_int16(samples).tobytes(),
                                             data_size=0xFFFFFFFF)),
        parse_case("streamed zero size", _wav(1, 1, 24000, 16, float_to_int16(samples).tobytes(), data_size=0)),
        parse_case("short data size", _wav(1, 1, 24000, 16, float_to_int16(samples).tobytes(), data_size=10)),
        parse_case("odd chunk before data", _wav(1, 1, 24000, 16, float_to_int16(samples[:5]).tobytes(),
                                                 extra=b"LIST" + struct.pack("<I", 3) + b"abc\x00")),
        parse_case("partial last frame", _wav(1, 2, 24000, 16, float_to_int16(samples[:7]).tobytes())),
        parse_case("six channels", _wav(3, 6, 24000, 32, many[:48].tobytes())),
        parse_case("nine channels", _wav(3, 9, 24000, 32, many.tobytes())),
        parse_case("no data chunk", _wav(1, 1, 24000, 16, b"")[:-8]),
        parse_case("fmt after data", b"RIFF\x00\x00\x00\x00WAVEdata\x02\x00\x00\x00\x01\x00"),
        parse_case("not riff", b"RIFX" + b"\x00" * 40),
        parse_case("too short", b"RIFF"),
        parse_case("no fmt chunk", b"RIFF\x00\x00\x00\x00WAVEjunk\x00\x00\x00\x00"),
        parse_case("truncated fmt", b"RIFF\x00\x00\x00\x00WAVEfmt \x10\x00\x00\x00\x01\x00"),
        parse_case("small fmt", _wav(1, 1, 24000, 16, b"\x00\x00", fmt_size=12)),
        parse_case("adpcm", _wav(2, 1, 24000, 16, b"\x00\x00")),
        parse_case("4 bits", _wav(1, 1, 24000, 4, b"\x00\x00")),
        parse_case("12 bits", _wav(1, 1, 24000, 12, b"\x00\x00")),
        parse_case("zero channels", _wav(1, 0, 24000, 16, float_to_int16(samples[:4]).tobytes())),
    ]
    resample = []
    for rate_in, rate_out, n in ((24000, 44100, 50), (44100, 24000, 50), (22050, 16000, 33), (3, 7, 5),
                                 (7, 3, 9), (24000, 24000, 5), (24000, 8000, 1), (8000, 24000, 1), (16000, 22050, 0)):
        x = rng.uniform(-1, 1, n).astype(np.float32)
        resample.append({"rate_in": rate_in, "rate_out": rate_out, "samples": _f32(x),
                         "out": _f32(resample_linear(x, rate_in, rate_out))})
    doc = {
        "float_to_int16": {"values": _f32(values), "ints": [int(i) for i in ints]},
        "quantize": {"values": _f32(samples), "out": _f32(quantize(samples))},
        "wav_bytes": {"samples": _f32(samples), "rate": 24000,
                      "bytes": base64.b64encode(wav_bytes(samples, 24000)).decode("ascii")},
        "parse": parse,
        "resample": resample,
    }
    return _dumps(doc)


def errors_fixture() -> str:
    from listener.audio.assemble import _validate_basename
    from listener.audio.chime import chime
    from listener.tts import ToneEngine
    from listener.tts.base import TTSError

    engine = ToneEngine()

    def outcome(fn, value) -> dict:
        try:
            return {"value": fn(value)}
        except (TTSError, ValueError) as exc:
            return {"error": type(exc).__name__, "message": str(exc)}

    def chime_error(kind: str) -> str:
        try:
            chime(24000, kind)
        except ValueError as exc:
            return str(exc)
        raise AssertionError(kind)

    reprs = ["", "a", "it's", 'say "hi"', "both ' and \"", "back\\slash", "tab\tnew\nret\r",
             "\x00\x01\x1f\x7f\x80\x9f\xa0\xad", "é ☕ 東京", "​  ﻿　 ", "\U0001F600",
             "\U000E0001", "", "͸", "\U0010FFFF", "\U0001D11E"]
    voices = [None, "", "tone-mid", "tone-low", "nope", "it's", "Tone-Mid", "tab\t", "☕"]
    speeds = [0.5, 2.0, 1.0, 0.49, 2.01, 1e-300, -0.0, 1.25, float("nan"), float("inf"), float("-inf")]
    basenames = ["episode", "", ".", "..", "a/b", "a\\b", "a\x00b", "...", "ep isode", "é"]
    doc = {
        "repr": [[s, repr(s)] for s in reprs],
        "check_voice": [{"voice": v, **outcome(engine.check_voice, v)} for v in voices],
        # Speeds as repr() strings: JSON has no NaN or infinity.
        "check_speed": [{"speed": repr(s), **{k: repr(v) if k == "value" else v
                                              for k, v in outcome(engine.check_speed, s).items()}}
                        for s in speeds],
        "basename": [{"basename": b, **outcome(_validate_basename, b)} for b in basenames],
        "chime": [[kind, chime_error(kind)] for kind in ("nope", "Intro", "it's", "")],
    }
    return _dumps(doc)


# --- The timeline ---------------------------------------------------------------------------------

LONG = (
    "The thread split into two camps, and the first camp argued at considerable length that a "
    "guaranteed four percent return is nothing to sneeze at, because paying off the loan removes a "
    "monthly bill, frees up cash flow and lets you sleep better at night; the second camp, which was "
    "larger and louder, pointed out that broad index funds have historically averaged more than that "
    "over long periods, although several careful commenters stressed that past returns are not a "
    "promise and that five years is a short horizon for the stock market."
)


def _spec_from(data: dict):
    from listener.audio.types import EpisodeSpec, SpokenChapter, SpokenSegment, SpokenSentence

    chapters = [SpokenChapter(c["id"], c["title"], [
        SpokenSegment(g["id"], g["speaker"], [SpokenSentence(s["id"], s["text"], s["speak"]) for s in g["sentences"]])
        for g in c["segments"]]) for c in data["chapters"]]
    fields = {k: v for k, v in data.items() if k != "chapters"}
    return EpisodeSpec(chapters=chapters, **fields)


def _s(sid: str, text: str, speak: str | None = None) -> dict:
    return {"id": sid, "text": text, "speak": text if speak is None else speak}


def _seg(gid: str, speaker: str, sentences: list[dict]) -> dict:
    return {"id": gid, "speaker": speaker, "sentences": sentences}


def _timeline_specs(golden) -> dict[str, dict]:
    test_audio = {
        "title": "Pay off the car loan or invest? ☕", "description": "What r/personalfinance said.",
        "comment": "https://www.reddit.com/r/personalfinance/comments/pf1/",
        "chapters": [
            {"id": "intro", "title": "Welcome", "segments": [
                _seg("g1", "narrator", [_s("s1", "Welcome to Forum Listener."),
                                        _s("s2", "Today: should you pay off a 4% car loan early, or invest?")]),
                _seg("g2", "host_a", [_s("s3", "u/index_ian says invest it.", "Index Ian says invest it.")])]},
            {"id": "empty", "title": "Nothing here", "segments": [_seg("g3", "narrator", [])]},
            {"id": "debate", "title": "The debate", "segments": [
                _seg("g4", "host_b", [_s("s4", "Others said: pay it off — a guaranteed <return> & peace of mind."),
                                      _s("s5", "😂👍", "😂👍"),
                                      _s("s6", "Ünïcödé wörks: café, naïve, Zoë, 東京.")]),
                _seg("g5", "narrator", []),
                _seg("g6", "narrator", [_s("s7", LONG)])]},
            {"id": "outro", "title": "Wrapping up", "segments": [
                _seg("g7", "narrator", [_s("s8", "Thanks for listening.")])]},
        ],
    }
    short = {
        "title": "Short", "description": "", "speed": 2.0, "chime": False, "voices": {"narrator": "tone-low"},
        "lexicon": {"NTA": "not the A-hole at all, my friend"},
        "chapters": [{"id": "c1", "title": "Only chapter", "segments": [
            _seg("g1", "narrator", [_s("a", "One two three four."), _s("b", "Five six seven.")]),
            _seg("g2", "host_b", [_s("c", "NTA, obviously.")])]}],
    }
    odd = {
        "title": "Odd shapes", "description": "Pieces, silence and empty chapters", "speed": 0.75,
        "artist": "Someone", "album": "Some show", "voices": {"host_a": "tone-low", "host_b": ""},
        "chapters": [
            {"id": "silent", "title": "Only emoji", "segments": [_seg("q1", "narrator", [_s("e1", "😂😂")])]},
            {"id": "c1", "title": "Long sentences", "segments": [
                _seg("q2", "host_a", [_s("l1", LONG + " " + LONG), _s("l2", "x" * 900),
                                      _s("l3", "", "Spoken only, with $5 and 3-5 people.")]),
                _seg("q3", "host_b", [_s("l4", "   ", "   "), _s("l5", "A question?")]),
                _seg("q4", "guest", [_s("l6", "A guest speaker falls back to the narrator voice.")])]},
            {"id": "c2", "title": "Also silent", "segments": [_seg("q5", "host_a", [_s("e2", "👍")])]},
            {"id": "c3", "title": "Last", "segments": [_seg("q6", "narrator", [_s("z1", "Bye.")])]},
        ],
    }
    specs = {"test_audio": test_audio, "test_audio_speed_1_1": dict(test_audio, speed=1.1), "short": short,
             "odd": odd}
    for name, options in (("pf_loan_vs_invest", {"style": "two_hosts", "length": "quick"}), ("small_smoke", {})):
        snapshot = next(snap for n, snap, _ in golden if n == name)
        specs[f"golden_{name}"] = asdict(_episode_spec(snapshot, options))
    return specs


def _render(spec_data: dict) -> dict:
    import numpy as np

    from listener.audio import assemble
    from listener.audio.wav import float_to_int16
    from listener.tts import ToneEngine

    captured: dict = {}
    real_write_wav, real_rms, real_render = assemble.write_wav, assemble._active_rms, assemble._Timeline.render
    patches = {
        "write_wav": lambda path, samples, sr: (captured.__setitem__("pcm", float_to_int16(samples)),
                                                real_write_wav(path, samples, sr))[-1],
        "_active_rms": lambda pieces, sr: captured.setdefault("rms", real_rms(pieces, sr)),
    }

    def render(self, speech_gain):
        captured["gain"] = speech_gain
        return real_render(self, speech_gain)

    stubs = {}
    if not USE_FFMPEG or shutil.which("ffmpeg") is None:  # nothing recorded depends on ffmpeg's steps
        def encode(wav, mp3, **_):
            Path(mp3).write_bytes(b"")
            return {"final": SimpleNamespace(integrated=None, true_peak=None)}
        stubs = {"normalize_and_encode": encode, "measure_loudness": lambda path: None,
                 "write_id3": lambda *a, **k: None}
    saved = {name: getattr(assemble, name) for name in list(patches) + list(stubs)}
    calls: list = []
    try:
        for name, value in {**patches, **stubs}.items():
            setattr(assemble, name, value)
        assemble._Timeline.render = render
        with tempfile.TemporaryDirectory() as tmp:
            result = assemble.render_episode(_spec_from(spec_data), Path(tmp) / "out", engine=ToneEngine(),
                                             cache_dir=Path(tmp) / "cache",
                                             progress=lambda done, total, msg: calls.append([done, total, msg]))
            vtt = result.vtt_path.read_text("utf-8")
            chapters_json = result.chapters_json_path.read_text("utf-8")
    finally:
        for name, value in saved.items():
            setattr(assemble, name, value)
        assemble._Timeline.render = real_render
    pcm = captured["pcm"].astype("<i2")
    blocks = [pcm[i:i + 2400].astype(np.int64) for i in range(0, len(pcm), 2400)]
    return {
        "sentences": [asdict(s) for s in result.sentences],
        "chapters": [asdict(c) for c in result.chapters],
        "duration_s": result.duration_s,
        "length": len(pcm),
        "engine": result.engine,
        "voices": result.voices,
        "synth_calls": result.cache_hits + result.cache_misses,
        "progress": calls[:-1],
        "vtt": vtt,
        "chapters_json": chapters_json,
        "rms": captured["rms"],
        "gain": captured["gain"],
        "pcm_sha256": hashlib.sha256(pcm.tobytes()).hexdigest(),
        "block_sums": [int(b.sum()) for b in blocks],
        "block_abs_sums": [int(np.abs(b).sum()) for b in blocks],
    }


def timeline_files(golden) -> dict[str, str]:
    files = {}
    for name, spec in _timeline_specs(golden).items():
        files[f"timeline_{name}.json"] = _dumps({"spec": spec, "result": _render(spec)})
    return files


# --- Main -----------------------------------------------------------------------------------------

def build() -> tuple[dict[str, str], dict[str, bytes]]:
    from listener.tts.speech import normalize_for_speech

    golden = _golden()
    texts, names, subreddits = build_corpus(golden)
    normalized = [normalize_for_speech(t) for t in texts]
    files = {
        "normalize.json": normalize_fixture(texts, normalized),
        "split.json": split_fixture(normalized),
        "names.json": names_fixture(names, subreddits),
        "html.json": html_fixture(),
        "tables.json": tables_fixture(),
        "unicode.json": unicode_fixture(),
        "transcript.json": transcript_fixture(),
        "chime.json": chime_fixture(),
        "wav.json": wav_fixture(),
        "errors.json": errors_fixture(),
    }
    files.update(timeline_files(golden))
    return files, resource_files()


def main(argv: list[str]) -> int:
    global USE_FFMPEG
    USE_FFMPEG = "--ffmpeg" in argv
    files, resources = build()
    if "--check" in argv:
        stale = [n for n, text in files.items() if not (OUT / n).is_file() or (OUT / n).read_text("utf-8") != text]
        stale += [f"resources/{n}" for n, data in resources.items()
                  if not (RESOURCES / n).is_file() or (RESOURCES / n).read_bytes() != data]
        extra = sorted(p.name for p in OUT.glob("*.json") if p.name not in files) if OUT.is_dir() else []
        if stale or extra:
            print("Out of date (run python tools/parity_speech.py):", ", ".join(stale + extra))
            return 1
        return 0
    OUT.mkdir(parents=True, exist_ok=True)
    RESOURCES.mkdir(parents=True, exist_ok=True)
    for path in OUT.glob("*.json"):
        if path.name not in files:
            path.unlink()
    for name, text in files.items():
        (OUT / name).write_text(text, "utf-8")
    for name, data in resources.items():
        (RESOURCES / name).write_bytes(data)
    size = sum((OUT / n).stat().st_size for n in files)
    print(f"Wrote {len(files)} files ({size / 1e6:.1f} MB) to {OUT.relative_to(ROOT)} "
          f"and {len(resources)} to {RESOURCES.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
