"use strict";
(function () {
  const q = new URLSearchParams(location.search);
  document.getElementById("a").textContent = "📱 " + (q.get("app") || "폰");
  document.getElementById("h").textContent = q.get("title") || "";
  document.getElementById("b").textContent = q.get("text") || "";
})();
