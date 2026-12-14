"""Write the fixtures that check the Kotlin port of the capture -> ThreadSnapshot path (the `thread` package).

    python tools/parity_thread.py          # (re)write android/digest/src/test/resources/parity/thread/
    python tools/parity_thread.py --check  # fail if the files are out of date (the tests run this)

What the Kotlin tests (app.forumlistener.digest.thread) compare with:

- cases/NAME.input.json (or .input.json.gz): the bytes of a capture, and cases/NAME.expected.json: what
  load_bundle_bytes + normalize_bundle make of them, as the server does it in import_capture: the snapshot
  (as the server stores it, model_dump_json), or the error the user sees. The cases are every golden thread
  (evals/golden), bundles made by the extension's capture code (tools/parity_thread_capture.cjs, run when
  node is installed; otherwise the bundles already written are used again) and hand-made edge cases.
- capture.json: parse_bytes + coerce_bundle on small inputs (the bundle, or the error message), and the
  module's constants (the size limits, the format names).
- markdown.json: clean_markdown on a corpus of markdown (text, spans, links), and strip_spans on the result.
- values.json: how JSON values are read (str(), repr(), truthiness, _score, _edited, pydantic floats).
- text.json: domain_of, html.unescape (and a hash of its entity table) and str.lower() vectors.
"""

from __future__ import annotations

import base64
import json
import math
import shutil
import struct
import subprocess
import sys
import zlib
from pathlib import Path
from typing import Any, Callable
from unittest import mock

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "android/digest/src/test/resources/parity/thread"
CAPTURE_SCRIPT = ROOT / "tools/parity_thread_capture.cjs"
# captured_at when the capture has none: normalize_bundle uses the current time, so the tests can't compare it.
NOW = "<now>"


# ----------------------------------------------------------------------------------------------- helpers
def dump(obj: Any, *, indent: int | None = 1, ascii_only: bool = False) -> bytes:
    if indent is None:
        text = json.dumps(obj, ensure_ascii=ascii_only, separators=(",", ":"))
    else:
        text = json.dumps(obj, ensure_ascii=ascii_only, indent=indent)
    return (text + "\n").encode("utf-8")


def outcome(fn: Callable[[], Any]) -> dict[str, Any]:
    """The result, the CaptureError message the user sees, or the class of any other exception.

    services.import_capture reports most other exceptions as "The capture could not be read (<class>: ...)"
    (the Kotlin port reports them all that way). Only the class is kept: the rest of the message differs
    between Python and pydantic versions.
    """
    from listener.reddit.capture import CaptureError

    try:
        return {"value": fn()}
    except CaptureError as exc:
        return {"error": str(exc), "error_type": "CaptureError"}
    except Exception as exc:  # noqa: BLE001
        return {"error_type": exc.__class__.__name__}


def gzip_stored(data: bytes, *, flags: int = 0, extra: bytes = b"", name: bytes = b"", comment: bytes = b"",
                method: int = 8, crc: int | None = None, size: int | None = None) -> bytes:
    """A gzip member with stored (uncompressed) deflate blocks: the same bytes on every zlib version."""
    header = bytearray(b"\x1f\x8b" + bytes([method, flags]) + b"\x00\x00\x00\x00\x00\xff")
    if flags & 4:
        header += struct.pack("<H", len(extra)) + extra
    if flags & 8:
        header += name + b"\x00"
    if flags & 16:
        header += comment + b"\x00"
    if flags & 2:
        header += struct.pack("<H", zlib.crc32(bytes(header)) & 0xFFFF)
    body = bytearray()
    chunks = [data[i:i + 65535] for i in range(0, len(data), 65535)] or [b""]
    for n, chunk in enumerate(chunks):
        body += bytes([1 if n == len(chunks) - 1 else 0]) + struct.pack("<HH", len(chunk), len(chunk) ^ 0xFFFF) + chunk
    trailer = struct.pack("<II", zlib.crc32(data) if crc is None else crc, len(data) & 0xFFFFFFFF if size is None else size)
    return bytes(header + body + trailer)


# A capture compressed by Python's gzip module (real deflate blocks), kept as bytes so that the fixture does
# not depend on the zlib version: gzip.compress(<the "tiny" edge case>, mtime=0).
REAL_GZIP = base64.b64decode(
    "H4sIAAAAAAAC/91VTW/bMAy971cEPjeO7Rbt6stOA3bYaRgwYEVgKBZTC5EtT6KSFEH++55kJ3U/BnTYsMMuhsSPR/KRlA/J2thWcFKG"
    "g2/nWjmmjmxai569pXSbJxeJM97WBKOVNTtHtqI9rJwyHZSjpawiTJEV1/O8mGfF1/y2vMzKLPsOI281lA1z78rFYrfbpfCQitPatAu7"
    "YHK8wLGljt2C5D3l8VvVwpFbAMDSDw8jhPljqN44rpQESNRCsja1d9XoFFWd1zrUbUNNtenWSlIHCi6SwJDq7l1S3t0dko3qAtDnQQi1"
    "FCyS8pCINZM94awI7NLpJmF8OrdGNsI1gAhMNkpLSx2gz8h8OQF9knQnWooG1Uni/GqgIohBA0SsWAerjzCZRQYgFJ4bg+QS01ce7Qyu"
    "pJHwPnh+awTPpJk9GD/jRnWbD9ArVwWTpGTr6S+0U5pWKBQaA6djsq6OLOVZliFEvzVMlRWsTFJm6e0lSvbtqUvgPy9AmSURh4JrCG6u"
    "r26yLLoTsiHQtRbaIWGzxdTm78931xulQ4PGuzb1ZmIuLHqxnQg0eKjWWihbDTQN7esJ2xN0qOQNdR+Py+Px4l9MTf58aurpyORVvPbC"
    "nuZ9Okax1ufC88yEgRncV0Y+QPCJtDaYFLI06eEvWnP9sjWSekYp2TBkftUq5kln5ECSV66hx8VkVW/UBCSGrRolZSBiFNZGa9G7idnv"
    "9avOh5en1wp7A7KnzXuF4uIpxcVzikfa38Jv8cjvF8R/+N+YLV4wi81YLsNoI9pkpCHyHe170ckQLdwdi7D+h9M/wUVSVh7wjET5nFMr"
    "9pPnohjehSHvqoXkKtytNTY85ssjykI6HQfosY1Pf4rz6W8PD0o8lUmW5mmWxK2MPuAR9bz7CVT34T1cBwAA"
)


# ------------------------------------------------------------------------------- Reddit-shaped builders
POST_ID = "edge1"
PERMALINK = f"/r/test/comments/{POST_ID}/edge_cases/"
T0 = 1764700000
DEFAULT: Any = object()  # "use the usual value" (None means JSON null)


def listing(children: list[Any]) -> dict[str, Any]:
    return {"kind": "Listing", "data": {"after": None, "before": None, "dist": None, "modhash": "", "children": children}}


def t3(**fields: Any) -> dict[str, Any]:
    data = {"id": POST_ID, "name": f"t3_{POST_ID}", "subreddit": "test", "title": "Edge cases", "author": "op_user",
            "selftext": "What do you think?", "is_self": True, "url": f"https://www.reddit.com{PERMALINK}",
            "domain": "self.test", "score": 1000, "upvote_ratio": 0.93, "num_comments": 12, "created_utc": T0,
            "edited": False, "over_18": False, "spoiler": False, "locked": False, "archived": False,
            "link_flair_text": None, "permalink": PERMALINK}
    data.update(fields)
    return {"kind": "t3", "data": data}


def t1(cid: str, body: Any = DEFAULT, *, parent: str | None = None, author: Any = DEFAULT, score: Any = 1,
       replies: list[Any] | None = None, **fields: Any) -> dict[str, Any]:
    data = {"id": cid, "name": f"t1_{cid}", "parent_id": parent or f"t3_{POST_ID}", "link_id": f"t3_{POST_ID}",
            "author": f"user_{cid}" if author is DEFAULT else author,
            "body": f"Comment {cid}" if body is DEFAULT else body, "score": score,
            "created_utc": T0 + 60, "edited": False, "depth": 0, "is_submitter": False, "distinguished": None,
            "stickied": False, "score_hidden": False, "collapsed": False, "permalink": f"{PERMALINK}{cid}/",
            "replies": listing(replies) if replies else ""}
    data.update(fields)
    return {"kind": "t1", "data": data}


def more(parent: str, children: list[str], *, count: Any = DEFAULT, depth: int = 0, mid: str | None = None
         ) -> dict[str, Any]:
    first = mid or (children[0] if children else "_")
    return {"kind": "more", "data": {"count": len(children) if count is DEFAULT else count, "name": f"t1_{first}",
                                     "id": first, "parent_id": parent, "depth": depth, "children": children}}


def with_data(thing: dict[str, Any], **fields: Any) -> dict[str, Any]:
    """A copy of a thing with some of its data fields replaced."""
    return {**thing, "data": {**thing["data"], **fields}}


def thread(comments: list[Any], **post_fields: Any) -> list[Any]:
    return [listing([t3(**post_fields)]), listing(comments)]


def bundle(comments: list[Any], *, post: dict[str, Any] | None = None, listings: list[Any] | None = None,
           **fields: Any) -> dict[str, Any]:
    b = {"format": "forum-listener.capture.v1", "source": "browser_extension", "captured_at": "2026-12-02T19:30:00Z",
         "url": f"https://www.reddit.com{PERMALINK}", "requested_url": f"https://www.reddit.com{PERMALINK}",
         "post_id": POST_ID, "focus_comment_id": None, "sort": "confidence",
         "listings": listings if listings is not None else [[listing([post or t3()]), listing(comments)]],
         "more_children": [], "unexpanded": [],
         "stats": {"requests": 1, "budget_hit": False, "max_comments": 2000, "elapsed_ms": 40, "errors": []},
         "client": {"name": "forum-listener-extension", "version": "0.1.0", "mode": "full"}}
    b.update(fields)
    return b


def more_response(things: list[Any], errors: list[Any] | None = None) -> dict[str, Any]:
    return {"json": {"errors": errors or [], "data": {"things": things}}}


def encode(obj: Any, *, ascii_only: bool = False) -> bytes:
    return dump(obj, indent=None, ascii_only=ascii_only)


# --------------------------------------------------------------------------------------- edge cases
def edge_cases() -> dict[str, tuple[bytes, str]]:
    """name -> (input bytes, source passed to load_bundle_bytes)."""
    cases: dict[str, Any] = {}

    cases["tiny"] = bundle([t1("c1", "Hello there"), t1("c2", "Reply", parent="t1_c1")])

    cases["deleted_removed"] = bundle([
        t1("d1", "[deleted]", author="[deleted]", score=4, replies=[
            t1("d1a", "Reply to a deleted comment survives", parent="t1_d1")]),
        t1("d2", "[removed]", author="[deleted]", score=2),
        t1("d3", "[removed]", author="still_here"),
        t1("d4", "  [Deleted]  ", author="cased_body"),
        t1("d5", "[ removed by reddit ]", author="[removed]"),
        t1("d6", "[removed by moderator]", author=""),
        t1("d7", "[unavailable]", author=None),
        t1("d8", "[ deleted by user ]", author="someone"),
        t1("d9", "This comment [deleted] mid-sentence stays", author="fine_user"),
        t1("d10", "", author="empty_body"),
        t1("d11", "[deleted]", author="[deleted]", score=None),
    ])
    cases["deleted_op"] = bundle([
        t1("o1", "OP deleted the account", author="[deleted]"),
        t1("o2", "Regular", author="regular_rex"),
    ], post=t3(author="[deleted]", selftext="[deleted]"))

    # The same comment in several responses: a later real copy beats a [deleted] one; otherwise the first
    # copy stays and only takes the later score.
    first = [t1("m1", "[deleted]", author="[deleted]", score=1), t1("m2", "Original text", score=5),
             t1("m3", "Keeps old score", score=7), more(f"t3_{POST_ID}", ["m1", "m2", "m3", "m4"])]
    cases["merge_duplicates"] = bundle(first, more_children=[more_response([
        t1("m1", "Now visible again", author="back_again", score=9),
        t1("m2", "[deleted]", author="[deleted]", score=6),
        t1("m3", "Different body", score=None),
        t1("m4", "New one"),
    ])])

    cases["bots"] = bundle([
        t1("b1", "Please be civil.", author="AutoModerator", distinguished="moderator", stickied=True),
        t1("b2", "I will remind you", author="RemindMeBot"),
        t1("b3", "hi", author="weather_bot"),
        t1("b4", "beep", author="robot"),
        t1("b5", "short name", author="abot"),
        t1("b6", "I am a bot, and this action was performed automatically.", author="helper_person"),
        t1("b7", "beep, boop", author="human1"),
        t1("b8", "Beep boop!", author="human2"),
        t1("b9", "i'm a bottle of water", author="human3"),
        t1("b10", "I'M A BOT", author="human4"),
        t1("b11", "\u0130 am a bot", author="human5"),
        t1("b12", "\u0131'm a bot", author="human6"),
        t1("b13", "I am a bot", author="[deleted]"),
        t1("b14", "THIS ACTION WAS PERFORMED AUTOMATICALLY", author="[removed]"),
        t1("b15", "xi am a bot", author="human7"),
        t1("b16", "I am a bot_x", author="human8"),
        t1("b17", "Sneaky", author="SneakPeekBot"),
    ])

    cases["more_and_continue"] = bundle(
        [
            t1("c1", "Top one", score=50, replies=[
                t1("c1a", "Child", parent="t1_c1"),
                more("t1_c1", ["x1", "x2", "x3"], count=3, depth=1),
                more("t1_c1", ["x1", "x2", "x3"], count=3, depth=1),
            ]),
            t1("c2", "Has a continue stub", replies=[
                t1("c2a", "Child", parent="t1_c2", replies=[more("t1_c2a", [], count=0, depth=2)])]),
            t1("c3", "Continue resolved by its children", replies=[
                t1("c3a", "Child", parent="t1_c3"), more("t1_c3", [], count=0, depth=1)]),
            t1("c4", "Continue resolved by a permalink listing", replies=[more("t1_c4", [], count=0, depth=1)]),
            t1("c5", "More stub with a negative count", replies=[more("t1_c5", [], count=-3, depth=1)]),
            t1("c6", "More stub with a string count", replies=[more("t1_c6", ["q1"], count="12", depth=1)]),
            more(f"t3_{POST_ID}", ["y1", "y2"], count=40),
            more(f"t3_{POST_ID}", [], count=0),
            more("t1_nothere", ["n1"], count=1, depth=3),
        ],
        listings=None,
        more_children=[more_response([t1("x1", "Loaded", parent="t1_c1"), t1("x2", "Loaded", parent="t1_x1")])],
        unexpanded=[
            {"parent_id": "t1_c1", "count": 3, "children": ["x1", "x2", "x3"], "depth": 1},
            {"parent_id": "t1_c1", "count": 1, "children": ["x3"], "depth": 1},
            {"parent_id": "t1_c9", "count": 0, "children": [], "depth": 2},
            {"parent_id": "t1_c2a", "count": 0, "children": [], "depth": 2},
            {"parent_id": f"t3_{POST_ID}", "count": "5", "children": ["z1"], "depth": "0"},
            {"parent_id": "t1_c1", "count": None, "children": ["x1"], "depth": None},
            "not a dict",
            {"parent_id": "t1_c6", "count": "0", "children": [], "depth": 2},
        ],
    )
    # c4's permalink listing resolves its continue stub.
    cases["more_and_continue"]["listings"].append(
        [listing([t3()]), listing([t1("c4", "Continue resolved by a permalink listing", replies=[
            t1("c4a", "Deeper", parent="t1_c4")])])])

    cases["orphans_and_cycles"] = bundle([
        t1("p1", "Parent is missing", parent="t1_gone"),
        t1("p2", "Its own parent", parent="t1_p2"),
        t1("p3", "Cycle a", parent="t1_p4"),
        t1("p4", "Cycle b", parent="t1_p3"),
        t1("p5", "Child of the cycle", parent="t1_p4"),
        t1("p6", "Parent is a t2", parent="t2_someone"),
        t1("p7", "Parent is null", parent=None, parent_id=None),
        t1("p8", "Parent is garbage", parent="garbage"),
        t1("p9", "Parent is t1_ with no id", parent="t1_"),
        t1("p10", "Upper-case prefix", parent="T1_p1"),
        t1("p11", "Underscore in the id", parent="t1_p1_x"),
        t1("p12", "Child of the orphan", parent="t1_p1"),
    ])

    # A comment permalink with a later "continue" listing, and a listing that belongs to another post.
    focus = t1("f1", "The focused comment", parent="t1_fparent", replies=[t1("f2", "Reply", parent="t1_f1")])
    cases["focus_permalink"] = bundle(
        [focus], focus_comment_id="f1",
        requested_url=f"https://www.reddit.com{PERMALINK}f1/?context=3",
        more_children=[more_response([t1("f3", "From morechildren", parent="t1_f2")])],
    )
    cases["focus_permalink"]["listings"].append(
        [listing([t3(id="other")]), listing([t1("zz", "Belongs elsewhere")])])
    cases["focus_permalink"]["listings"].append(
        [listing([t3()]), listing([t1("f2", "Reply", parent="t1_f1", replies=[t1("f4", "Deep", parent="t1_f2")])])])

    cases["visible_mode"] = bundle(
        [t1("v1", "Seen on the page", score=None, score_hidden=True, created_utc=None),
         t1("v2", "Reply", parent="t1_v1", score=3, depth=1)],
        client={"name": "forum-listener-extension", "version": "0.1.0", "mode": "visible"},
        stats={"requests": 0, "budget_hit": False, "max_comments": 2000, "elapsed_ms": 0, "errors": []},
    )
    cases["no_stats_or_client"] = bundle([t1("s1", "x")])
    for key in ("stats", "client", "unexpanded", "more_children", "source", "sort", "url", "requested_url",
                "focus_comment_id", "captured_at"):
        del cases["no_stats_or_client"][key]
    cases["budget_hit"] = bundle(
        [t1("g1", "x")],
        stats={"requests": "150", "budget_hit": 1, "errors": ["morechildren failed for 3 ids: HTTP 500", 42, None,
                                                              {"code": 7}, ["nested", 1.5]]},
        client={"mode": ""}, sort="top", source=None)

    cases["link_post"] = bundle([t1("l1", "Nice link")], post=t3(
        is_self=False, selftext="", url="https://www.example.com/article?id=5", domain="example.com",
        link_flair_text="News", over_18=True, spoiler=1, locked="yes", archived=[], edited=1764700500.5))
    cases["link_post_overridden"] = bundle([], post=t3(
        is_self=False, selftext="", url="https://redd.it/x", url_overridden_by_dest="https://www.Example.ORG/a",
        domain=None, fixture_link_summary="Summary of the linked page"))
    del cases["link_post_overridden"]["listings"][0][0]["data"]["children"][0]["data"]["is_self"]
    cases["link_post_no_domain"] = bundle([], post=t3(is_self=False, url="http://user@sub.example.net:8080/x",
                                                      domain="", selftext=""))
    cases["gallery"] = bundle([], post=t3(is_gallery=True, is_video=True, url="https://www.reddit.com/gallery/edge1"))
    cases["video"] = bundle([], post=t3(is_video=True, post_hint="hosted:video", is_self=False,
                                        url="https://v.redd.it/abc", domain="v.redd.it"))
    cases["image"] = bundle([], post=t3(post_hint="image", is_self=False, url="https://i.redd.it/abc.jpg",
                                        domain="i.redd.it", selftext=""))
    cases["poll"] = bundle([], post=t3(poll_data={"options": [{"text": "A"}, {"text": "B"}]}, selftext="Vote!"))
    cases["crosspost"] = bundle([], post=t3(selftext="", crosspost_parent_list=[
        {"selftext": "The original post's **text** with a [link](https://example.com)"}]))
    cases["crosspost_empty"] = bundle([], post=t3(selftext="", crosspost_parent_list=[]))
    cases["crosspost_string"] = bundle([], post=t3(selftext="", crosspost_parent_list="abc"))
    cases["post_odd_fields"] = bundle([t1("q1", "x")], post=t3(
        title="   Spaces around the title \u3000", subreddit=None, permalink=None, score="2,000",
        upvote_ratio="0.95", num_comments=7.9, created_utc="1764700000", link_flair_text="", edited="nan"))
    cases["post_untitled"] = bundle([], post=t3(title="  ", author="", score=None, num_comments=None,
                                                upvote_ratio=None, created_utc=None, edited=True))

    cases["values"] = bundle([
        t1("s1", "string score", score="12"),
        t1("s2", "padded string score", score=" 7 "),
        t1("s3", "underscored score", score="1_000"),
        t1("s4", "Arabic-Indic digits", score="\u0661\u0662"),
        t1("s5", "fraction string", score="12.5"),
        t1("s6", "word", score="abc"),
        t1("s7", "float score", score=12.7),
        t1("s8", "negative float", score=-3.9),
        t1("s9", "exponent", score=1e3),
        t1("s10", "true", score=True),
        t1("s11", "list", score=[1]),
        t1("s12", "nan score", score=math.nan),
        t1("s13", "edited true", edited=True),
        t1("s14", "edited string", edited="1764700123.25"),
        t1("s15", "edited zero", edited=0),
        t1("s16", "edited string zero", edited="0"),
        t1("s17", "edited inf", edited=math.inf),
        t1("s18", "created string", created_utc=" 1764700000.5 "),
        t1("s19", "created true", created_utc=True),
        t1("s20", "created int", created_utc=1764700001),
        t1("s21", "flags", score_hidden="yes", stickied=0, collapsed=[1], distinguished="admin"),
        t1("s22", "created infinity", created_utc=math.inf, edited=-1.5),
        t1("s23", "big score", score=2147483647),
    ], post=t3(upvote_ratio=math.nan, created_utc=math.inf, edited=-math.inf))

    md = [
        "> quoted line\n>\n> > nested quote\n\nMy reply with >!a spoiler!< and **bold** text.",
        "Text with emoji \U0001f600 before a quote:\n\n> quoted \U0001f3a7 words\n\nAnd >!secret \U0001f92b!< after.",
        "```python\nprint('hi')\nx = 1\n```\n\nAfter the code.\n\n    indented code\n    more code",
        "| Name | Score |\n|---|:-:|\n| a | 1 |\n| b | 2 |\n\nAfter the table.",
        "First paragraph.\n\nEDIT: thanks everyone!\n\n**UPDATE 2:** it worked.",
        "Ceci est un texte fran\u00e7ais avec des accents : \u00e9t\u00e9, \u00e0 bient\u00f4t.\n\n\u65e5\u672c\u8a9e\u306e**\u5f37\u8abf**\u30c6\u30ad\u30b9\u30c8",
        "\u041f\u0440\u0438\u0432\u0435\u0442, _\u043c\u0438\u0440_! \u0645\u0631\u062d\u0628\u0627 >!\u0633\u0631!<",
        "Link [docs](https://docs.example.com/x) and https://bare.example.org/path. Image ![x](https://i.redd.it/a.png)",
        "Family: \U0001f468\u200d\U0001f469\u200d\U0001f467 zero\u200bwidth\ufeff &amp; entities &lt;3",
    ]
    cases["markdown_bodies"] = bundle([t1(f"k{n}", text) for n, text in enumerate(md, 1)],
                                      post=t3(selftext="Post body\n\n> with a quote\n\nEDIT: and an edit"))
    cases["unicode_ascii_escaped"] = bundle(
        [t1("u1", "Non-BMP \U0001d11e and \U0001f600 >!\U0001f600 hidden!<\n\n> \U0001f600 quote"),
         t1("u2", "\u00e9 combining e\u0301 and \u2028 line separator **a\u2028b**", author="\u00fcser_\u00e9")],
        post=t3(title="Unicode \U0001f600 title"))

    cases["author_keys"] = bundle([
        t1("a1", "x", author="Alice"),
        t1("a2", "x", author="alice"),
        t1("a3", "x", author="OP_User"),
        t1("a4", "x", author="op_user"),
        t1("a5", "x", author="Alice"),
        t1("a6", "x", author="zed"),
        t1("a7", "x", author="Zed_99", distinguished="moderator"),
        t1("a8", "x", author="zed", score=-5),
    ])

    cases["morechildren_errors"] = bundle(
        [t1("e1", "x")],
        more_children=[
            {"json": {"errors": [["RATELIMIT", "you are doing that too much", "ratelimit"]]}},
            None,
            {"json": {"errors": [], "data": {}}},
            {"json": {"errors": [], "data": {"things": []}}},
            {"json": {"data": {"things": [more("t1_e1", ["e9"], depth=1), t1("e2", "Loaded", parent="t1_e1")]}}},
            {},
            {"json": None},
        ],
    )
    cases["listing_shapes"] = bundle(
        [], listings=[[
            listing([{"kind": "t3", "data": t3()["data"]}]),
            {"kind": "Listing", "data": {"children": [
                "not a thing", 5, None,
                with_data(t1("h1", "Replies is a listing without children"), replies={"kind": "Listing", "data": {}}),
                with_data(t1("h2", "Replies children is null"), replies={"kind": "Listing", "data": {"children": None}}),
                with_data(t1("h6", "Replies is a list"), replies=[t1("h6a", "Lost")]),
                with_data(t1("h7", "Replies is a string"), replies="abc"),
                {"kind": "t1", "data": {}},
                {"kind": "t1", "data": None},
                {"kind": "t1", "data": t1("", "No id")["data"]},
                with_data(t1("h3", "Numeric id"), id=12345),
                {"kind": "t2", "data": {"id": "h4"}},
                {"data": {"id": "h5"}},
                {"kind": "more", "data": {"parent_id": f"t3_{POST_ID}", "count": 2, "children": "ab"}},
            ]}},
        ]])

    cases["legacy_format"] = bundle([t1("c1", "Saved before the rename")], format="reddit-listener.capture.v1")

    raw = thread([t1("r1", "From a saved .json file"), t1("r2", "Reply", parent="t1_r1")])
    cases["raw_thread"] = raw
    raw_no_link = thread([t1("r1", "x")], permalink=None, id="nolink")
    cases["raw_thread_no_permalink"] = raw_no_link

    out: dict[str, tuple[bytes, str]] = {}
    for name, obj in cases.items():
        ascii_only = name in ("unicode_ascii_escaped",)
        out[name] = (encode(obj, ascii_only=ascii_only), "file_import")
    out["raw_thread"] = (encode(raw), "browser_extension")

    tiny = encode(cases["tiny"])
    out["bom"] = (b"\xef\xbb\xbf" + tiny, "file_import")
    out["gzip_stored"] = (gzip_stored(tiny), "file_import")
    out["gzip_real"] = (REAL_GZIP, "file_import")
    out["gzip_header_fields"] = (gzip_stored(tiny, flags=2 | 4 | 8 | 16, extra=b"xy", name=b"capture.json",
                                             comment=b"hello"), "file_import")
    out["gzip_two_members"] = (gzip_stored(tiny) + gzip_stored(b"garbage"), "file_import")
    out["gzip_trailing_garbage"] = (gzip_stored(tiny) + b"\x00\x01trailing", "file_import")
    out["gzip_no_trailer"] = (gzip_stored(tiny)[:-8], "file_import")

    out["comment_children_null"] = (encode(bundle([], listings=[[listing([t3()]), {
        "kind": "Listing", "data": {"children": None}}]])), "file_import")
    out["post_data_null"] = (encode(bundle([], listings=[[listing([{"kind": "t3", "data": None}]), listing([])]])),
                             "file_import")

    # Python raises something other than CaptureError for these (see outcome()).
    other_post = [listing([{"kind": "t3", "data": None}]), listing([])]
    crash: dict[str, Any] = {
        "crash_later_post_data_null": bundle([t1("x1", "x")], listings=[thread([t1("x1", "x")]), other_post]),
        "crash_child_not_dict": bundle([], listings=[[listing(["junk", t3()]), listing([])]]),
        "crash_post_data_missing": bundle([], post_id="None", listings=[[listing([{"kind": "t3"}]), listing([])]]),
        "crash_replies_data_null": bundle([with_data(t1("x1", "x"), replies={"kind": "Listing", "data": None})]),
        "crash_comment_data_list": bundle([{"kind": "t1", "data": [1]}]),
        "crash_parent_id_number": bundle([t1("x1", "x", parent_id=5)]),
        "crash_huge_charref": bundle([t1("x1", "&#" + "1" * 4301 + ";")]),
        "crash_mixed_authors": bundle([t1("x1", "x", author="alice"), t1("x2", "x", author=7)]),
        "crash_selftext_number": bundle([], post=t3(selftext=5)),
        "crash_selftext_list_amp": bundle([], post=t3(selftext=["&", "b"])),
        "crash_selftext_dict": bundle([], post=t3(selftext={"a": 1})),
        "crash_link_url_number": bundle([], post=t3(is_self=False, url=5, domain=None)),
        "crash_crosspost_number": bundle([], post=t3(crosspost_parent_list=5)),
        "crash_crosspost_dict": bundle([], post=t3(selftext="", crosspost_parent_list={"a": 1})),
        "crash_stub_data_list": bundle([{"kind": "more", "data": [1]}]),
        "crash_errors_number": bundle([], stats={"errors": 5}),
        "crash_sort_number": bundle([], sort=5),
        "crash_source_number": bundle([], source=5),
        "crash_url_number": bundle([], url=5),
        "crash_distinguished_number": bundle([t1("x1", "x", distinguished=5)]),
        "crash_upvote_ratio_list": bundle([], post=t3(upvote_ratio=[1])),
        "crash_flair_number": bundle([], post=t3(link_flair_text=5)),
        "crash_thing_string": bundle([], more_children=[more_response(["abc"])]),
        "crash_response_string": bundle([], more_children=["abc"]),
        "crash_count_infinite": bundle([more(f"t3_{POST_ID}", ["q1"], count=math.inf)]),
        "crash_body_number": bundle([t1("x1", 5)]),
        "crash_author_list": bundle([t1("x1", "x", author=["a"])]),
        "crash_author_number": bundle([t1("x1", "x", author=7)]),
        "crash_subreddit_number": bundle([], post=t3(subreddit=5)),
        "crash_title_number": bundle([], post=t3(title=5)),
        "crash_focus_number": bundle([], focus_comment_id=5),
        "crash_stats_list": bundle([], stats=["x"]),
        "crash_client_string": bundle([], client="full"),
        "crash_score_infinite": bundle([t1("x1", "x", score=math.inf)]),
        "crash_edited_huge": bundle([t1("x1", "x", edited=10 ** 400)]),
        "crash_permalink_number": bundle([t1("x1", "x", permalink=5)]),
        "crash_created_text": bundle([t1("x1", "x", created_utc="yesterday")]),
        "crash_things_string": bundle([], more_children=[{"json": {"data": {"things": "abc"}}}]),
        "crash_unexpanded_number": bundle([], unexpanded=5),
        "crash_surrogate_body": bundle([t1("x1", "broken \ud83d emoji")]),
        "crash_surrogate_author": bundle([t1("x1", "x", author="bad\udc00name")]),
        "crash_mode_number": bundle([], client={"mode": 3}),
        "crash_captured_at_number": bundle([], captured_at=5),
    }
    for name, obj in crash.items():
        out[name] = (encode(obj, ascii_only=True), "file_import")
    return out


def snapshot_expectation(data: bytes, source: str) -> dict[str, Any]:
    from listener.reddit.capture import load_bundle_bytes
    from listener.reddit.normalize import normalize_bundle

    def run() -> dict[str, Any]:
        bundle_obj = load_bundle_bytes(data, source=source)
        snap = json.loads(normalize_bundle(bundle_obj).model_dump_json())
        if not bundle_obj.get("captured_at"):
            snap["captured_at"] = NOW
        return snap

    result = outcome(run)
    if "value" in result:
        return {"source": source, "snapshot": result["value"]}
    return {"source": source, **result}


def extension_bundles(check: bool) -> dict[str, bytes]:
    """Bundles from the extension's capture code (node), or the ones written before."""
    node = shutil.which("node")
    if not check and node:
        run = subprocess.run([node, str(CAPTURE_SCRIPT)], capture_output=True, check=True, cwd=ROOT)
        return {name: encode(obj) for name, obj in json.loads(run.stdout).items()}
    if not check:
        print("node is not installed: using the extension bundles already written")
    return {p.name[: -len(".input.json")]: p.read_bytes() for p in sorted((OUT / "cases").glob("ext_*.input.json"))}


def case_files(check: bool) -> dict[str, bytes]:
    from listener.reddit.fixtures import load_fixture_file

    inputs: dict[str, tuple[bytes, str]] = {}
    for path in sorted((ROOT / "evals/golden").glob("*.thread")):
        inputs[f"golden_{path.stem}"] = (encode(load_fixture_file(path)), "file_import")
    for name, data in extension_bundles(check).items():
        inputs[name] = (data, "browser_extension")
    inputs.update(edge_cases())

    files: dict[str, bytes] = {}
    for name, (data, source) in inputs.items():
        suffix = ".input.json.gz" if data[:2] == b"\x1f\x8b" else ".input.json"
        files[f"cases/{name}{suffix}"] = data
        files[f"cases/{name}.expected.json"] = dump(snapshot_expectation(data, source), ascii_only=True)
    return files


# ------------------------------------------------------------------------------------- capture loading
def capture_corpus() -> dict[str, Any]:
    import listener.reddit.capture as capture

    small = encode(bundle([t1("c1", "x")]))
    raw = thread([t1("c1", "x")])
    items: list[tuple[str, bytes, dict[str, Any]]] = [
        ("bundle", small, {}),
        ("raw_thread", encode(raw), {"source": "browser_extension"}),
        ("raw_thread_post_without_id", encode([listing([{"kind": "t3", "data": {"title": "x"}}]), listing([])]), {}),
        ("raw_thread_numeric_permalink", encode([listing([t3(permalink=5)]), listing([])]), {}),
        ("legacy_format", encode(bundle([], format="reddit-listener.capture.v1")), {}),
        ("missing_defaults", encode({"format": "forum-listener.capture.v1", "listings": [thread([])]}), {}),
        ("null_defaults", encode(bundle([], more_children=None, unexpanded=None, stats=None, client=None,
                                        source=None, post_id=None)), {}),
        ("post_id_number", encode(bundle([], post_id=12, post=t3(id=12))), {}),
        ("post_id_zero", encode(bundle([], post_id=0)), {}),
        ("post_id_mismatch", encode(bundle([], post_id="other")), {}),
        ("post_id_int_vs_string", encode(bundle([], post_id=123, post=t3(id="123"))), {}),
        ("post_data_null", encode(bundle([], listings=[[listing([{"kind": "t3", "data": None}]), listing([])]])), {}),
        ("post_data_list", encode(bundle([], listings=[[listing([{"kind": "t3", "data": [1]}]), listing([])]])), {}),
        ("empty_listings", encode(bundle([], listings=[])), {}),
        ("listings_not_list", encode(bundle([], listings={"a": 1})), {}),
        ("listing_not_thread", encode(bundle([], listings=[thread([]), [listing([])]])), {}),
        ("listing_without_post", encode(bundle([], listings=[[listing([t1("c1")]), listing([])]])), {}),
        ("listing_children_string", encode(bundle([], listings=[[{"kind": "Listing", "data": {"children": "t3"}},
                                                                   listing([])]])), {}),
        ("listing_children_null", encode(bundle([], listings=[[{"kind": "Listing", "data": {"children": None}},
                                                                 listing([])]])), {}),
        ("more_children_not_list", encode(bundle([], more_children={"a": 1})), {}),
        ("more_children_empty_string", encode(bundle([], more_children="")), {}),
        ("unsupported_format", encode(bundle([], format="someone-else.capture.v1")), {}),
        ("unsupported_format_number", encode(bundle([], format=2)), {}),
        ("unsupported_format_quote", encode(bundle([], format="it's \"quoted\"\n\u00e9\x00")), {}),
        ("format_empty", encode(bundle([], format="")), {}),
        ("single_listing", encode(listing([t3()])), {}),
        ("not_a_thread", encode({"hello": "world"}), {}),
        ("list_of_three", encode([listing([t3()]), listing([]), listing([])]), {}),
        ("json_null", b"null", {}),
        ("json_number", b"42", {}),
        ("invalid_json", b"not json", {}),
        ("empty", b"", {}),
        ("whitespace", b" \n\t", {}),
        ("trailing_comma", b'{"format": "forum-listener.capture.v1",}', {}),
        ("single_quotes", b"{'format': 1}", {}),
        ("nan_literal", b"NaN", {}),
        ("leading_zero", b"[01]", {}),
        ("control_character", b'{"a": "x\ty"}', {}),
        ("bad_escape", b'["\\x41"]', {}),
        ("double_bom", b"\xef\xbb\xbf\xef\xbb\xbf{}", {}),
        ("invalid_utf8", b'{"a": "\xff"}', {}),
        ("utf8_surrogate_bytes", b'["\xed\xa0\x80"]', {}),
        ("overlong_utf8", b'["\xc0\xaf"]', {}),
        ("latin1", '{"a": "caf\u00e9"}'.encode("latin-1"), {}),
        ("duplicate_keys", b'{"format": "x", "format": "forum-listener.capture.v1", "listings": []}', {}),
        ("escapes_and_surrogates", b'["\\ud83d\\ude00", "\\ud83d", "\\u00e9\\/\\b\\f\\n\\r\\t\\"\\\\"]', {}),
        ("deep_nesting", b"[" * 500 + b"]" * 500, {}),
        ("big_numbers", b'[123456789012345678901234567890, 1e400, -0, -0.0, 1E-7, 0.1]', {}),
        # Python's int() limit (4300 digits): json.loads raises ValueError, which parse_bytes lets through.
        ("int_4300_digits", b"[" + b"7" * 4300 + b"]", {}),
        ("int_4301_digits", b"[" + b"7" * 4301 + b"]", {}),
        ("gzip", gzip_stored(small), {}),
        ("gzip_bad_crc", gzip_stored(small, crc=1), {}),
        ("gzip_bad_size", gzip_stored(small, size=3), {}),
        ("gzip_bad_method", gzip_stored(small, method=7), {}),
        ("gzip_reserved_flag", gzip_stored(small, flags=0x20), {}),
        ("gzip_bad_header_crc", gzip_stored(small, flags=2)[:10] + b"\x00\x00" + gzip_stored(small, flags=2)[12:], {}),
        ("gzip_bad_block", b"\x1f\x8b\x08\x00\x00\x00\x00\x00\x00\xff\x07\x00\x00", {}),
        ("gzip_truncated_header", b"\x1f\x8b\x08", {}),
        ("gzip_truncated_body", gzip_stored(small)[:40], {}),
        ("gzip_magic_only", b"\x1f\x8b", {}),
        ("gzip_not_json", gzip_stored(b"plain text"), {}),
        ("gzip_real", REAL_GZIP, {}),
        ("limit_exact", small, {"max_bundle_bytes": len(small)}),
        ("limit_over", small, {"max_bundle_bytes": len(small) - 1}),
        ("limit_inflated_exact", gzip_stored(small), {"max_inflated_bytes": len(small)}),
        ("limit_inflated_over", gzip_stored(small), {"max_inflated_bytes": len(small) - 1}),
        ("limit_inflated_real", REAL_GZIP, {"max_inflated_bytes": 100}),
        ("limit_compressed_over", gzip_stored(small), {"max_bundle_bytes": 50}),
    ]
    corpus = []
    for name, data, opts in items:
        source = opts.get("source", "file_import")
        patches = [mock.patch.object(capture, "MAX_BUNDLE_BYTES", opts["max_bundle_bytes"])] \
            if "max_bundle_bytes" in opts else []
        if "max_inflated_bytes" in opts:
            patches.append(mock.patch.object(capture, "MAX_INFLATED_BYTES", opts["max_inflated_bytes"]))
        for patch in patches:
            patch.start()
        try:
            result = outcome(lambda data=data, source=source: capture.load_bundle_bytes(data, source=source))
        finally:
            for patch in patches:
                patch.stop()
        entry: dict[str, Any] = {"name": name}
        try:
            entry["text"] = data.decode("utf-8")
        except UnicodeDecodeError:
            entry["base64"] = base64.b64encode(data).decode("ascii")
        entry.update({k: v for k, v in opts.items() if k != "source"})
        entry["source"] = source
        if "value" in result:
            entry["bundle"] = result["value"]
        else:
            entry.update(result)
        corpus.append(entry)
    limits = {"max_bundle_bytes": capture.MAX_BUNDLE_BYTES, "max_inflated_bytes": capture.MAX_INFLATED_BYTES,
              "bundle_format": capture.BUNDLE_FORMAT, "legacy_bundle_formats": list(capture.LEGACY_BUNDLE_FORMATS)}
    return {"constants": limits, "cases": corpus}


# ------------------------------------------------------------------------------------------- markdown
MARKDOWN = [
    "",
    "Plain text.",
    "  Leading and trailing spaces  \n\n\n",
    "Line one\nline two\n\nNew paragraph",
    "line1\r\nline2\rline3",
    "a\u00a0b\u00a0\u00a0c",
    # quotes
    "> a\n>\n> b\n\nreply",
    ">> inner\n> outer\n\nreply",
    "> one\n> two\nlazy continuation\n\n>three",
    "   > indented quote\n    > too indented",
    "text > not a quote",
    ">!spoiler at the start!< of a line",
    "a\n\n>\n\nb",
    "> quote at the end   \n>   ",
    "> > > deep\n\n> - quoted list\n> - two",
    # spoilers
    "Here is >!a secret!< and >!another\nline!< end.",
    ">! padded !< and >!!< empty",
    "> quote with >!spoiler!< inside",
    "unclosed >!spoiler",
    "two >!a!< >!b!<",
    # code
    "```python\nprint('x')\n```",
    "~~~\na\n\nb\n~~~\nafter",
    "```\nunclosed fence\nline",
    "    four spaces is code\n    second\n\n    third after blank\n\ntext",
    "\ttab code\n\ttab two",
    "Paragraph\n    indented continuation",
    "    \n    blank first",
    "```\n" + "x" * 100 + "\n```",
    "```\n" + "\u00e9" * 79 + "\U0001f600" * 3 + "\n```",
    "```\n\n\n```",
    "    ```\n    not a fence\n",
    "Text before\n```\ncode\n```\ntext after",
    # tables
    "| Name | Score |\n|---|:-:|\n| a | 1 |\n| b | 2 |",
    "Name | Score\n--- | ---\nx | y",
    "| **Bold** | [link](https://t.example.com) | ![i](https://i.redd.it/x.png) |\n|---|---|---|\n|1|2|3|",
    "| | |\n|--|--|\n| a | b |",
    "a | b\nnot a separator",
    "|--|--|\n|--|--|",
    "intro\n| h1 | h2 |\n| -- | -- |\n| c | d |\n\nafter",
    "| one |\n|---|",
    # headings and rules
    "# Title\nText under it",
    "###### Six\n####### Seven\n#NoSpace",
    "---\n***\n___\n - - - \n--\n- -",
    "Para\n---\nAfter rule",
    # lists
    "* a\n* b\n+ c\n- d",
    "- a\n  - nested\n    - deeper\n      - deepest\n        - beyond",
    "1. one\n2) two\n10. ten\n1000. too long",
    "\t- tab bullet\n-not a bullet\n1.not",
    "Intro:\n- item one\n- item two\nwrapped line",
    "- item\n\n  continued paragraph",
    "\u0661. Arabic digit list",
    # links
    "[label](https://example.com/x)",
    "[https://a.com](https://a.com)",
    "[a.com/](a.com)",
    "[](https://empty.example.com)",
    "[r/sub](/r/sub) and [](/u/name) and [](/r/x/)",
    "[x](<https://angle.example.com/a>)",
    '[titled](https://z.example.com "Title here")',
    "[www](www.example.com) [mail](mailto:a@b.com) [anchor](#top)",
    "[port](http://WWW.Example.COM:8080/path) [ipv6](https://[::1]/x) [userinfo](http://u:p@host.example.com/)",
    "[scheme-relative](//cdn.example.com/a) [bad6](https://[::1/x)",
    "[nested [brackets]](https://n.example.com)",
    "[multi\nline](https://m.example.com)",
    "![img](https://i.redd.it/x.png) ![gif](giphy|abc) ![](emote|t5_2th52|1234) ![GIF](https://x.example/y)",
    "![alt with spaces]( https://i.example.com/a.png )",
    # bare URLs
    "see https://example.com/a. and http://b.example.org/x?y=1&z=2, done",
    "(https://paren.example.com/x) [https://bracket.example.com]",
    "HTTPS://UPPER.EXAMPLE.COM/Path and http\u017f://long-s.example.com",
    "word:https://colon.example.com xhttps://no.example.com /https://slash.example.com",
    "https://trailing.example.com/a_(b)",
    "url at end https://end.example.com/",
    "\u00e9https://accent.example.com",
    "[see https://inner.example.com here](https://outer.example.com)",
    # emphasis
    "**bold** __also bold__ *it* _it_",
    "snake_case_name and 2*3*4 and a * b * c",
    "**unclosed bold and *unclosed it",
    "* not italic *",
    "~~strike~~ ~~ not ~~",
    "^(super script) 2^10 x^y ^ alone",
    "\\*escaped\\* \\_x\\_ \\> \\# \\[x\\] \\~ \\^ \\\\*double*",
    "`code span` and `` empty and ` `",
    "**bold with `code`** and *it **mixed** it*",
    "__init__.py and __main__",
    "**\U0001f600** _\U0001f600_ *\u00e9*",
    "\u65e5\u672c\u8a9e\u306e**\u5f37\u8abf**\u30c6\u30ad\u30b9\u30c8 \u041f\u0440\u0438\u0432\u0435\u0442, _\u043c\u0438\u0440_!",
    "**a\u2028b** and ~~c\u2029d~~ and *e\u0085f*",
    "\x01control\x02chars\x03here\x04",
    # updates
    "EDIT: x",
    "Edit 2: y\n\nedit #3: z\n\nEdit again: w\n\nUPDATE II: v",
    "**UPDATE:** z",
    "__Edit__: w",
    "edit (a day later): v",
    "ETA - more",
    "Final update \u2014 done",
    "Mini update: m\n\nsmall update \u2013 s",
    "Edited to add: e",
    "Editing: not an update",
    "Intro line\nEDIT: changed\nmore text\nEDIT 2: second in the same paragraph",
    "ED\u0130T: dotted capital I",
    "Edit:\n\n> quoted edit body",
    "editor: not an update\n\nupdated: not one either",
    "\U0001f600 emoji first\n\nEDIT: after emoji",
    "   EDIT   :   spaced",
    "edit(typo): parens without space",
    # entities and invisible characters
    "&amp; &lt; &gt; &quot; &#39; &#x27; &nbsp;x &copy &amp &ampx &notit; &notin; &unknown; &; & alone",
    "&#128512; &#x1F600; &#0; &#13; &#x80; &#x9F; &#xD800; &#1114112; &#xFFFE; &#99999999999999999999; &#x;",
    "&AMP; &Amp; &LT &GT; &eacute &Eacute; &frac12; &NewLine;x &Tab;y &bne; &nGt;",
    "zero\u200bwidth\u200cjoin\u200dnon\ufeffbom &#x200B; &amp;#x200B; &#8203;",
    "\U0001f468\u200d\U0001f469\u200d\U0001f467 family",
    "&lt;b&gt;not bold&lt;/b&gt; &gt; quote? &gt;!spoiler!&lt;",
    "&gt; entity quote\n\nafter",
    "e\u0301 combining \U0001d11e clef \u0645\u0631\u062d\u0628\u0627",
    "a" * 40 + "&" + "b" * 40 + ";",
]


def markdown_corpus() -> list[dict[str, Any]]:
    from listener.reddit.markdown import clean_markdown, strip_spans

    out = []
    for source in MARKDOWN:
        clean = clean_markdown(source)
        out.append({
            "source": source,
            "text": clean.text,
            "quote_spans": [list(s) for s in clean.quote_spans],
            "spoiler_spans": [list(s) for s in clean.spoiler_spans],
            "update_spans": [list(s) for s in clean.update_spans],
            "links": [{"url": link.url, "domain": link.domain, "text": link.text} for link in clean.links],
            "has_code": clean.has_code,
            "has_table": clean.has_table,
            # The text without its updates and quotes (as pipeline/triage.py uses strip_spans).
            "stripped": strip_spans(clean.text, clean.update_spans + clean.quote_spans),
        })
    return out


# --------------------------------------------------------------------------------------------- values
VALUES = [
    "null", "true", "false", "0", "1", "-1", "-0", "12", "1e3", "12.7", "-12.7", "0.0", "-0.0", "1e400", "-1e400",
    "NaN", "Infinity", "-Infinity", "123456789012345678901234567890", "1" + "0" * 400, "1.5e300", "2147483647",
    "2147483648",
    "-2147483648", "1E5", "1e-7", "1.0", "100.0", "1e16", "1e15", "0.1", "1e22", "123456789.123456789",
    '""', '" "', '"0"', '"12"', '" 7 "', '"\\u00a07\\u3000"', '"\\u001c7"', '"7\\u001f"', '"\\t7\\n"', '"+5"',
    '"-5"', '"1_000"', '"1__0"', '"_1"', '"1_"', '"12.5"', '"1e3"', '"abc"', '"\\u0661\\u0662"', '"\\uff11\\uff12"',
    '"inf"', '"-Infinity"', '"nan"', '"NaN"', '"1_0.5"', '"1_e5"', '"1._5"', '" 1_0 "', '".5"', '"5."', '"."',
    '"0x10"', '"007"', '"9999999999999999999999"', '"1e400"', '"+.5e-3"', '"- 5"', '"1 2"', '"\\u0661_\\u0662"',
    "[]", "[1]", "{}", '{"a":1}', '"[deleted]"', '"it\'s"', '"say \\"hi\\""', '"both \' and \\""',
    '"tab\\tnew\\nline\\r"', '"\\u0000\\u007f\\u0085\\u00a0\\u00ad"', '"\\u00e9\\ud83d\\ude00\\u2028"', '"\\ud800"',
    '"back\\\\slash"', '[1, "a", null, true, 1.5, {"k": [false]}]', '{"x": "y", "n": null, "q": "it\'s"}',
    '[[], {}, ""]', '"\\u0300 \\u200b \\ue000 \\u0378"', '"\\ud83d\\udc68\\u200d\\ud83d\\udc69"',
]


def values_corpus() -> list[dict[str, Any]]:
    from listener.reddit.normalize import _edited, _score
    from listener.snapshot import Post

    def number(x: Any) -> Any:
        if isinstance(x, float) and not math.isfinite(x):
            return str(x)  # "nan", "inf", "-inf"
        return x

    def pydantic_float(v: Any) -> Any:
        try:
            p = Post(id="x", subreddit="s", title="t", author="a", permalink="/p", created_utc=v)
        except Exception as exc:  # noqa: BLE001
            return {"error": exc.__class__.__name__}
        return number(p.created_utc)

    def guarded(fn: Callable[[Any], Any], v: Any) -> Any:
        try:
            return number(fn(v))
        except Exception as exc:  # noqa: BLE001
            return {"error": exc.__class__.__name__}

    out = []
    for text in VALUES:
        v = json.loads(text)
        out.append({
            "json": text,
            "type": type(v).__name__,
            "truthy": bool(v),
            "str": str(v),
            "repr": repr(v),
            "score": guarded(_score, v),
            "edited": guarded(_edited, v),
            "pydantic_float": pydantic_float(v),
        })
    return out


# ----------------------------------------------------------------------------------------------- text
DOMAINS = [
    "https://www.example.com/a", "example.com", "http://EXAMPLE.com", "https://www.", "www.x.com", "https://", "",
    "ftp://files.example.org/x", "https://user@host.example.com:80/", "https://[::1]:8080/", "https://[nothex]/",
    "https://[::1/", "https://a]b/", "https://ex\u2100ample.com/", "https://\u4f8b\u3048.jp/",
    "https://EXAMPLE.\uff23\uff2f\uff2d/", "http://host.example.com:notaport/", "https://www.\u0130stanbul.com",
    "\x00https://x.example.com", "https://x.exa\tmple.com\t/", "  https://y.example.com", "HTTPS://X.EXAMPLE.COM",
    "https://x.example.com?q#f", "https://x.example.com#frag/", "https:x.example.com", "javascript:alert(1)",
    "1http://x.example.com", "mailto:a@b.example.com", "#top", "//cdn.example.com/a", "https://@/",
    "https://a@b@c.example.com/", "https://WWW.EXAMPLE.COM.", "https://www.www.example.com", "http://192.168.0.1/",
    "https://xn--bcher-kva.example/", "https://exa%41mple.com/", "https://\u00c9X.com/", "https:// space.com/",
    "https://host.com:", "https://[::ffff:1.2.3.4]/", "https://[1.2.3.4]/", "https://x[y]/",
]

LOWER = [
    "ABC xyz", "\u0130stanbul", "\u0391\u03a3", "\u0391\u03a3\u0391", "\u03a3", "\u0391\u03a31", "\u0391\u03a3.\u0391",
    "\u0391\u03a3 \u0391", "\u212a\u2126\u1e9e\u01c5", "\u13a0\u13f5", "\U00010400\U00010427", "\u0531\u10a0\u1c90",
    "I\u0130\u0131i", "\u00c0\u00c9\u00ce\u00d5\u00dc", "\u0410\u0411\u0412", "\u2160\u24b6\uff21", "\U0001e900",
    "SNAKE_CASE_123", "\u0391\u0301\u03a3\u0301", "A\u03a3\u0345", "\u1f88\u1fbc",
    # Final sigma: Python skips case-ignorable characters; Java's lowercase() looks at word boundaries.
    "\u0391\u03a31\u0391", "\u0391\u03a3_\u0391", "\u0391\u03a3'\u0391", "\u0345\u03a3", "\u02b0\u03a3",
    "\u0391\u03a3\u200d\u0391", "\u0391\u03a3\u00ad", "\u0391\u00ad\u03a3", "\u0391\u03a3\U0001d400",
    "\u0391\u03a3\u0345\u0391", "\u01c5\u03a3", "\u2160\u03a3", "\u03a3\u03a3\u03a3", "x\u03a3:", "x\u03a3:y",
    "\U0001d400\u03a3", "\ud800\u03a3", "x\u03a3\udc00",
]


def text_vectors() -> dict[str, Any]:
    import html
    from html.entities import html5

    from listener.reddit.markdown import domain_of
    from listener.util import hash_obj

    unescape = [s for s in MARKDOWN if "&" in s] + [
        "no entities", "&", "&&", "&#", "&#x", "&#;", "&#65", "&#x41", "&#X41;", "&amp;amp;", "&ampamp;", "&lt&gt",
        "&notindot;", "&notinvc;x", "&nbsp\u00e9", "&" + "a" * 33 + ";", "&\U0001f600;", "&am\U0001f600p;",
        "&ccedil\U0001f600", "&#x10FFFF; &#x110000; &#xDFFF; &#x0D; &#127; &#128; &#xFDD0; &#x1FFFE;",
    ]
    return {
        "domains": [{"url": url, "domain": domain_of(url)} for url in DOMAINS],
        "unescape": [{"source": s, "result": html.unescape(s)} for s in unescape],
        "html5_entities": {"count": len(html5), "hash": hash_obj(html5)},
        "lower": [{"text": s, "lower": s.lower()} for s in LOWER],
    }


# ---------------------------------------------------------------------------------------------- main
def build(check: bool) -> dict[str, bytes]:
    files = case_files(check)
    files["capture.json"] = dump(capture_corpus(), ascii_only=True)
    files["markdown.json"] = dump(markdown_corpus(), ascii_only=True)
    files["values.json"] = dump(values_corpus(), ascii_only=True)
    files["text.json"] = dump(text_vectors(), ascii_only=True)
    return files


def main(argv: list[str]) -> int:
    check = "--check" in argv
    files = build(check)
    if check:
        stale = [n for n, data in files.items() if not (OUT / n).is_file() or (OUT / n).read_bytes() != data]
        written = {p.relative_to(OUT).as_posix() for p in OUT.rglob("*") if p.is_file()} if OUT.is_dir() else set()
        stale += sorted(written - set(files))
        if stale:
            print("Out of date (run python tools/parity_thread.py):", ", ".join(stale))
            return 1
        return 0
    if OUT.is_dir():
        for old in OUT.rglob("*"):
            if old.is_file() and old.relative_to(OUT).as_posix() not in files:
                old.unlink()
    for name, data in files.items():
        path = OUT / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    print(f"Wrote {len(files)} files to {OUT.relative_to(ROOT)}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
