"use strict";
(function () {
  const $ = (id) => document.getElementById(id);
  const call = (name) => window.__TAURI__.core.invoke(name);
  async function show() {
    try {
      const t = (await call("voice_note")) || "";
      if ($("n").textContent !== t) { $("n").textContent = t; $("n").scrollTop = $("n").scrollHeight; }
    } catch (_) {}
  }
  show();
  setInterval(show, 300);
  $("x").addEventListener("click", function () { call("voice_note_close").catch(function () {}); });
})();
