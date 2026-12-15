"use strict";
(function () {
  const q = new URLSearchParams(location.search);
  let left = Math.max(1, Math.min(10, parseInt(q.get("secs") || "3", 10) || 3));
  document.getElementById("h").textContent = "📱 " + (q.get("label") || "붙여넣기");
  const b = document.getElementById("b");
  function show() { b.textContent = left + "초 뒤 붙여넣기(Ctrl+V)가 눌려요. 문서에서 붙일 위치를 먼저 클릭해 두세요."; }
  show();
  setInterval(function () { if (left > 1) { left -= 1; show(); } else { b.textContent = "붙여넣는 중…"; } }, 1000);
  document.getElementById("c").addEventListener("click", async function () {
    try { await window.__TAURI__.core.invoke("quick_paste_cancel"); } catch (_) {}
    b.textContent = "취소했어요.";
  });
})();
