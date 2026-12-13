/* The Browse page: say whether the capture extension will put a "Digest this thread" button on Reddit,
   and switch the Deep answers picks between top posts of the week, month, year or all time. */
"use strict";

(() => {
  const form = document.getElementById("period-form");
  if (!form) return;
  const KEY = "forum-listener.top-period";
  const periods = new Set(Array.from(form.querySelectorAll('input[name="t"]'), (input) => input.value));
  form.querySelectorAll("[data-no-js]").forEach((element) => { element.hidden = true; });

  function show(period) {
    if (!periods.has(period)) return;
    form.querySelector(`input[name="t"][value="${period}"]`).checked = true;
    document.querySelectorAll("#deep-answers a[data-top]").forEach((link) => {
      const url = new URL(link.href);
      url.searchParams.set("t", period);
      link.href = url.href;
    });
    // The stars come back to this period after they save.
    document.querySelectorAll('#deep-answers form input[type="hidden"][name="t"]').forEach((input) => {
      input.value = period;
    });
  }

  form.addEventListener("change", (event) => {
    if (event.target.name !== "t") return;
    show(event.target.value);
    try { localStorage.setItem(KEY, event.target.value); } catch { /* storage is off: keep it for this page */ }
    const here = new URL(window.location.href);
    here.searchParams.set("t", event.target.value);
    history.replaceState(history.state, "", here);
  });

  let remembered = null;
  try { remembered = localStorage.getItem(KEY); } catch { /* storage is off */ }
  const asked = new URLSearchParams(window.location.search).get("t");
  if (asked || remembered) show(asked || remembered);
})();

(() => {
  const panel = document.getElementById("browse-extension");
  const status = document.getElementById("browse-ext-status");
  if (!panel || !status) return;
  const requestId = crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + Math.random();
  let answered = false;

  window.addEventListener("message", (event) => {
    if (event.source !== window || event.origin !== window.location.origin) return;
    const msg = event.data;
    if (!msg || msg.source !== "forum-listener-extension" || msg.type !== "pong" || msg.requestId !== requestId) return;
    answered = true;
    if (!msg.configured) {
      status.textContent = "The extension is installed but not connected. Open its settings and paste the server " +
        "address and device token from Settings → Capture extension.";
    } else if (!msg.backendMatches) {
      status.textContent = `The extension is connected to a different Listener server. Set its server address to ${panel.dataset.server}.`;
    } else {
      status.textContent = "The extension is ready: open any thread on Reddit and press “Digest this thread”.";
    }
  });
  window.postMessage({ source: "forum-listener-app", type: "ping", requestId }, window.location.origin);
  setTimeout(() => {
    if (!answered) {
      status.textContent = "The capture extension isn't installed in this browser (Settings → Capture extension " +
        "explains how). Without it, copy a thread's link into the box on the home page.";
    }
  }, 1500);
})();
