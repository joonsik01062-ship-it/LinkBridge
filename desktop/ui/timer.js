"use strict";
(function () {
  const $ = (id) => document.getElementById(id);
  const call = (name) => window.__TAURI__.core.invoke(name);
  function left(s) {
    const h = Math.floor(s / 3600), m = Math.floor(s / 60) % 60;
    if (h > 0) return h + "시간 " + m + "분";
    return m > 0 ? m + "분 " + (s % 60) + "초" : s + "초";
  }
  async function show() {
    try {
      const t = await call("voice_timer");
      if (!t) { $("h").textContent = "예약이 없어요."; $("b").textContent = ""; return; }
      $("h").textContent = left(t.left_s) + " 뒤에 " + t.text;
      $("b").textContent = t.left_s > 60
        ? "숨겨도 1분 전에 다시 알려 줘요."
        : "하던 것을 저장해 두세요.";
      $("hide").hidden = t.left_s <= 60;
    } catch (_) {}
  }
  show();
  setInterval(show, 1000);
  $("c").addEventListener("click", async function () {
    try { await call("voice_timer_cancel"); } catch (_) {}
    show();
  });
  $("hide").addEventListener("click", function () { call("voice_timer_hide").catch(function () {}); });
})();
