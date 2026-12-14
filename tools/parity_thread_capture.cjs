"use strict";
/*
 * Capture bundles made by the extension's own capture code (extension/lib/capture-core.js, which the
 * Android app's browser runs too), driven by the extension tests' fake Reddit and test pages. Prints
 * {name: bundle} as JSON. tools/parity_thread.py runs this and writes the bundles, and the snapshots the
 * Python normalizer makes of them, as parity fixtures for the Kotlin port:
 *
 *   node tools/parity_thread_capture.cjs
 *
 * The scenarios follow extension/tests/capture-core.test.cjs and visible.test.cjs, with fewer comments.
 */

const path = require("node:path");

const ROOT = path.join(__dirname, "..");
const Core = require(path.join(ROOT, "extension/lib/capture-core.js"));
const F = require(path.join(ROOT, "extension/tests/helpers/fake-reddit.cjs"));
const { parseHTML } = require(path.join(ROOT, "extension/tests/helpers/mini-dom.cjs"));
const { NEW_REDDIT, OLD_REDDIT } = require(path.join(ROOT, "extension/tests/helpers/pages.cjs"));

const THREAD_JSON = "/comments/" + F.POST_ID + ".json";
const MORE_JSON = "/api/morechildren.json";
const PAGE_URL = "https://www.reddit.com/r/test/comments/abc123/a_test_thread/";

function capture(fake, extra) {
  return Core.captureThread(
    Object.assign({ fetch: fake.fetch, sleep: fake.sleep, now: fake.now, requestedUrl: F.THREAD_URL, version: "0.1.0" }, extra)
  );
}

/** Serve `initial` for the thread and `onMore` for morechildren. */
function server(initial, onMore, extra) {
  return F.createFakeReddit((url, call) => {
    if (url.pathname === THREAD_JSON) return F.respond(initial);
    if (url.pathname === MORE_JSON && onMore) return onMore(url, call);
    return undefined;
  }, extra);
}

function visible(html, pageUrl, extra) {
  const url = pageUrl || PAGE_URL;
  return Core.captureVisible(
    Object.assign({ document: parseHTML(html, url), pageUrl: url, version: "0.1.0", now: () => Date.parse("2026-12-02T19:30:00.250Z") }, extra)
  );
}

const scenarios = {
  // The first fetch only: a reply nested under c2.
  async ext_initial() {
    const body = F.thread([F.comment("c1", { score: 10 }), F.comment("c2", { score: 5, replies: [F.comment("c3", { parent: "t1_c2", depth: 1 })] })]);
    return capture(server(body));
  },

  // "more" stubs at several levels, expanded with morechildren; one response brings a new stub of its own.
  async ext_more_expanded() {
    const initial = F.thread(
      [
        F.comment("c1", {
          score: 50,
          replies: [F.comment("c1a", { parent: "t1_c1", depth: 1, score: 5 }), F.more("t1_c1", ["x1", "x2", "x3"], { depth: 1 })],
        }),
        F.comment("c2", { score: 300, replies: [F.more("t1_c2", F.ids("y", 4, 1), { depth: 1 })] }),
        F.more("t3_abc123", F.ids("z", 5, 1), { count: 9, depth: 0 }),
      ],
      { score: 900 }
    );
    const fake = server(initial, (url) => {
      const requested = url.searchParams.get("children").split(",");
      const things = [];
      for (const id of requested) {
        const parent = { z: "t3_abc123", y: "t1_c2", x: "t1_c1" }[id[0]];
        things.push(F.comment(id, { parent, depth: parent === "t3_abc123" ? 0 : 1, score: id === "z1" ? 700 : 2 }));
        if (id === "z1") things.push(F.more("t1_z1", ["d1", "d2"], { depth: 1 }));
        if (id === "d1" || id === "d2") things[things.length - 1] = F.comment(id, { parent: "t1_z1", depth: 1 });
      }
      return F.respond(F.moreChildrenBody(things));
    });
    return capture(fake);
  },

  // "Continue this thread" fetched from the comment's permalink; the request budget then runs out.
  async ext_continue_budget() {
    const initial = F.thread([
      F.comment("c1", {
        score: 5,
        replies: [
          F.comment("c2", {
            parent: "t1_c1",
            depth: 1,
            replies: [F.comment("c3", { parent: "t1_c2", depth: 2, replies: [F.continueThread("t1_c3", 3)] })],
          }),
        ],
      }),
    ]);
    const deeper = F.thread([
      F.comment("c3", {
        parent: "t1_c2",
        depth: 0,
        replies: [F.comment("c4", { parent: "t1_c3", depth: 1, replies: [F.more("t1_c4", ["c5"], { depth: 2 })] })],
      }),
    ]);
    const fake = F.createFakeReddit((url) => {
      if (url.pathname === THREAD_JSON) return F.respond(initial);
      if (url.pathname === "/comments/abc123/_/c3.json") return F.respond(deeper);
      return undefined;
    });
    return capture(fake, { maxRequests: 2 });
  },

  // A continue-thread subtree that keeps expanding: a permalink listing, then morechildren.
  async ext_continue_expanded() {
    const initial = F.thread([F.comment("c1", { replies: [F.continueThread("t1_c1", 1)] })]);
    const deeper = F.thread([
      F.comment("c1", { replies: [F.comment("c2", { parent: "t1_c1", depth: 1, replies: [F.more("t1_c2", ["c3"], { depth: 2 })] })] }),
    ]);
    const fake = F.createFakeReddit((url) => {
      if (url.pathname === THREAD_JSON) return F.respond(initial);
      if (url.pathname === "/comments/abc123/_/c1.json") return F.respond(deeper);
      if (url.pathname === MORE_JSON) return F.flatComments(() => "t1_c2", null, () => 2)(url);
      return undefined;
    });
    return capture(fake);
  },

  // Rate-limited while expanding: errors in stats, the stub left in `unexpanded`.
  async ext_rate_limited() {
    const initial = F.thread([F.comment("c1"), F.more("t3_abc123", ["m1", "m2"])]);
    return capture(server(initial, () => F.respond({}, { status: 429 })));
  },

  // A server error for one morechildren call; the next call works.
  async ext_server_error() {
    const initial = F.thread(
      [F.comment("c1", { score: 10, replies: [F.more("t1_c1", ["k1", "k2"], { depth: 1 })] }), F.more("t3_abc123", F.ids("m", 6))],
      { score: 100 }
    );
    let calls = 0;
    const fake = server(initial, (url) => {
      calls += 1;
      if (calls === 1) return F.respond({ error: "oops" }, { status: 500 });
      return F.flatComments((id) => (id[0] === "k" ? "t1_c1" : "t3_abc123"))(url);
    });
    return capture(fake, { maxRequests: 3 });
  },

  // The comment budget: stops at maxComments, the rest goes to `unexpanded`, budget_hit is set.
  async ext_comment_budget() {
    const initial = F.thread([...F.ids("c", 3).map((id) => F.comment(id)), F.more("t3_abc123", F.ids("m", 12), { count: 40 })]);
    return capture(server(initial, F.flatComments()), { maxComments: 8 });
  },

  // A comment permalink: focus_comment_id, and the focused comment's parent is not in the capture.
  async ext_permalink_focus() {
    const focused = F.thread([F.comment("def456", { parent: "t1_parent1", replies: [F.comment("r1", { parent: "t1_def456", depth: 1 })] })]);
    const fake = F.createFakeReddit((url) => (url.pathname === "/comments/abc123/_/def456.json" ? F.respond(focused) : undefined));
    return capture(fake, { requestedUrl: "https://www.reddit.com/r/test/comments/abc123/a_test_thread/def456/?context=3" });
  },

  // A share link, resolved by the tab's final URL, captured with another sort.
  async ext_share_link() {
    const fake = F.createFakeReddit((url) => (url.pathname === THREAD_JSON ? F.respond(F.thread([F.comment("c1")])) : undefined));
    return capture(fake, {
      requestedUrl: "https://www.reddit.com/r/test/s/AbC123xYz",
      finalUrl: F.THREAD_URL + "?share_id=XYZ&utm_medium=android_app",
      sort: "top",
    });
  },

  // The Android app's browser labels its captures.
  async ext_android() {
    const body = F.thread([F.comment("c1", { author: "op_user", body: "OP here &amp; thanks" })]);
    return capture(server(body), { clientName: "forum-listener-android", version: "1.0.0" });
  },

  // Visible mode, new Reddit and old Reddit pages.
  async ext_visible_new() {
    return visible(NEW_REDDIT, PAGE_URL, { maxComments: 500 });
  },
  async ext_visible_old() {
    return visible(OLD_REDDIT, "https://old.reddit.com/r/test/comments/abc123/a_test_thread/");
  },
  // Visible mode on a comment permalink page with its own sort.
  async ext_visible_focus() {
    return visible(NEW_REDDIT, "https://www.reddit.com/r/test/comments/abc123/comment/c2/?sort=top");
  },
  // Visible mode from scraped data: a duplicate, a reply whose parent is not on the page, a bad parent.
  async ext_visible_scraped() {
    return Core.buildVisibleBundle({
      scraped: {
        post: { id: "abc123", title: "T", score: "1,234", subreddit: "test", author: "op_user" },
        comments: [
          { id: "a", parent_id: "t3_abc123", author: "x", body: "A", score: 3, depth: 0, created_utc: "2025-12-02T18:00:00Z" },
          { id: "b", parent_id: "t1_a", author: "y", body: "B", score: null, depth: 1, created_utc: 1764698400 },
          { id: "a", parent_id: "t3_abc123", author: "dupe", body: "again", depth: 0 },
          { id: "c", parent_id: "t1_zzz", body: "parent not on the page", depth: 4 },
          { id: "d", parent_id: "garbage", depth: 0 },
        ],
      },
      pageUrl: PAGE_URL,
      capturedAt: Date.parse("2026-12-02T19:30:00Z"),
      version: "0.1.0",
    });
  },
};

async function main() {
  const out = {};
  for (const [name, run] of Object.entries(scenarios)) out[name] = await run();
  process.stdout.write(JSON.stringify(out));
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
