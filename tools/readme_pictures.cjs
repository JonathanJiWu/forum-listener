#!/usr/bin/env node
/*
 * Makes the README's pictures, in docs/images, from the apps' own screens:
 *
 *   hero.png, hero-dark.png   three phone screens: home, a digest and the player
 *   web.png, web-dark.png     the web app's player, from the demo, in a browser window
 *   choose.png                the Android app's first screen, where you choose how to use it
 *
 * The phone screens come from ScreenTourTest. Render them first (in android/):
 *
 *   LISTENER_SCREENS=/tmp/screens ./gradlew testDebugUnitTest --tests '*ScreenTourTest*'
 *
 * Usage: node tools/readme_pictures.cjs SCREENS_DIR [--demo URL] [--out DIR]
 *
 * Needs Playwright and its Chromium (npm install playwright && npx playwright install chromium).
 */
"use strict";

const fs = require("node:fs");
const path = require("node:path");

const ROOT = path.resolve(__dirname, "..");
const DEMO = "https://jonathanjiwu.github.io/forum-listener/";
const DEMO_PAGE = "digests/dg_kt2mayxtdi/listen/index.html"; // the car loan thread, as on the phones
const SCALE = 2; // pixels per CSS pixel, so the pictures stay sharp on high-density screens

const THEMES = {
  light: {
    panel: "#e2eeec", bezel: "#1b2120", shadow: "rgba(14, 52, 48, 0.28)",
    bar: "#e8ebea", url: "#ffffff", urlText: "#5b6463",
  },
  dark: {
    panel: "#13211f", bezel: "#030505", shadow: "rgba(0, 0, 0, 0.6)",
    bar: "#2b302f", url: "#1b1f1e", urlText: "#a3adab",
  },
};

const STATUS_ICONS = `<svg viewBox="0 0 47 12" width="35" height="9" fill="currentColor" aria-hidden="true">
  <path d="M0 11h2.4V8H0zm3.9 0h2.4V6H3.9zm3.9 0h2.4V3.6H7.8zm3.9 0h2.4V1h-2.4z"/>
  <path d="M24 11.3l-2.3-2.5a3.3 3.3 0 0 1 4.6 0zm-4.1-4.4l-1.7-1.8a8 8 0 0 1 11.6 0l-1.7 1.8a5.6 5.6 0 0 0-8.2 0z"/>
  <rect x="33" y="2" width="11.5" height="8" rx="2"/><rect x="45.2" y="4.6" width="1.6" height="2.8" rx=".7"/>
</svg>`;

function page(theme, body) {
  const t = THEMES[theme];
  return `<!doctype html><html><head><meta charset="utf-8"><style>
  * { box-sizing: border-box; margin: 0; }
  html, body { background: transparent; }
  body { font-family: Inter, Roboto, system-ui, sans-serif; -webkit-font-smoothing: antialiased; }
  #art { display: inline-block; }
  .panel {
    width: 880px; padding: 46px 36px; border-radius: 28px; background: ${t.panel};
    display: flex; gap: 30px; align-items: center; justify-content: center;
  }
  .phone {
    position: relative; width: 248px; padding: 8px; border-radius: 40px; background: ${t.bezel};
    box-shadow: 0 26px 46px -18px ${t.shadow}, 0 6px 14px -6px ${t.shadow};
  }
  .phone::before {
    content: ""; position: absolute; z-index: 1; top: 14px; left: 50%; width: 8px; height: 8px; margin-left: -4px;
    border-radius: 50%; background: ${t.bezel};
  }
  .screen { overflow: hidden; border-radius: 32px; }
  .screen img { display: block; width: 100%; }
  .status {
    height: 22px; padding: 2px 20px 0; display: flex; align-items: center; justify-content: space-between;
    font-size: 9px; font-weight: 600; letter-spacing: 0.02em;
  }
  .single { padding: 26px 30px 46px; }
  .window {
    width: 808px; overflow: hidden; border-radius: 12px; background: ${t.url};
    box-shadow: 0 34px 60px -24px ${t.shadow}, 0 8px 18px -8px ${t.shadow};
  }
  .bar { position: relative; height: 34px; padding: 0 14px; display: flex; align-items: center; gap: 7px; background: ${t.bar}; }
  .dot { width: 11px; height: 11px; border-radius: 50%; }
  .url {
    position: absolute; left: 50%; width: 300px; height: 22px; margin-left: -150px; border-radius: 7px;
    display: flex; align-items: center; justify-content: center;
    background: ${t.url}; color: ${t.urlText}; font-size: 11.5px;
  }
  .window img { display: block; width: 100%; }
  </style></head><body><div id="art">${body}</div>
  <script>
  // Each status bar takes the color of the top of its screen, and dark or light text to suit it.
  window.ready = Promise.all([...document.images].map((img) => img.decode())).then(() => {
    for (const img of document.querySelectorAll(".screen img")) {
      const canvas = document.createElement("canvas");
      canvas.width = canvas.height = 1;
      const ctx = canvas.getContext("2d");
      ctx.drawImage(img, 4, 4, 1, 1, 0, 0, 1, 1);
      const [r, g, b] = ctx.getImageData(0, 0, 1, 1).data;
      const status = img.parentElement.querySelector(".status");
      status.style.background = "rgb(" + r + "," + g + "," + b + ")";
      status.style.color = 0.299 * r + 0.587 * g + 0.114 * b > 140 ? "#1a1c1c" : "#e3e6e5";
    }
  });
  </script></body></html>`;
}

function phone(src) {
  return `<div class="phone"><div class="screen">
    <div class="status"><span>9:41</span>${STATUS_ICONS}</div><img src="${src}" alt="">
  </div></div>`;
}

function browserWindow(src) {
  return `<div class="window"><div class="bar">
    <span class="dot" style="background:#ff5f57"></span><span class="dot" style="background:#febc2e"></span>
    <span class="dot" style="background:#28c840"></span><span class="url">localhost:8000</span>
  </div><img src="${src}" alt=""></div>`;
}

const dataUrl = (bytes) => "data:image/png;base64," + Buffer.from(bytes).toString("base64");

/** The demo's player page, without the note that says it's a demo. */
async function demoShot(browser, demo, theme) {
  const context = await browser.newContext({
    viewport: { width: 1120, height: 700 }, deviceScaleFactor: SCALE, colorScheme: theme,
  });
  const tab = await context.newPage();
  await tab.goto(new URL(DEMO_PAGE, demo).href, { waitUntil: "networkidle" });
  await tab.addStyleTag({ content: ".demo-note { display: none !important; }" });
  await tab.evaluate(() => document.fonts.ready);
  const png = await tab.screenshot();
  await context.close();
  return png;
}

async function render(browser, theme, body, file) {
  const context = await browser.newContext({ viewport: { width: 1000, height: 800 }, deviceScaleFactor: SCALE });
  const tab = await context.newPage();
  await tab.setContent(page(theme, body));
  await tab.evaluate(() => window.ready.then(() => document.fonts.ready));
  await tab.locator("#art").screenshot({ path: file, omitBackground: true });
  await context.close();
  console.log(`${path.relative(ROOT, file)}  ${fs.statSync(file).size.toLocaleString("en")} bytes`);
}

async function main() {
  const args = process.argv.slice(2);
  const option = (name, fallback) => {
    const i = args.indexOf(name);
    return i < 0 ? fallback : args.splice(i, 2)[1];
  };
  const demo = option("--demo", DEMO);
  const out = path.resolve(option("--out", path.join(ROOT, "docs", "images")));
  const screens = args[0];
  if (!screens || args.length !== 1) {
    console.error("Usage: node tools/readme_pictures.cjs SCREENS_DIR [--demo URL] [--out DIR]");
    process.exit(2);
  }
  const screen = (name) => dataUrl(fs.readFileSync(path.join(screens, `${name}.png`)));
  fs.mkdirSync(out, { recursive: true });

  const { chromium } = require("playwright");
  const browser = await chromium.launch();
  try {
    const heroes = {
      light: ["phone-2-home", "phone-8-digest", "phone-10-player"],
      dark: ["dark-1-home", "dark-2-digest", "dark-3-player"],
    };
    for (const [theme, names] of Object.entries(heroes)) {
      const suffix = theme === "dark" ? "-dark" : "";
      const phones = names.map((n) => phone(screen(n))).join("");
      await render(browser, theme, `<div class="panel">${phones}</div>`, path.join(out, `hero${suffix}.png`));
      const web = dataUrl(await demoShot(browser, demo, theme));
      await render(browser, theme, `<div class="panel">${browserWindow(web)}</div>`, path.join(out, `web${suffix}.png`));
    }
    await render(browser, "light", `<div class="single">${phone(screen("phone-1-pair"))}</div>`, path.join(out, "choose.png"));
  } finally {
    await browser.close();
  }
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
