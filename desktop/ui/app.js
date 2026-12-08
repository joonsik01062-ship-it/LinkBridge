(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖(브라우저)에서는 실험 명령을 쓸 수 없습니다");
    return window.__TAURI__.core.invoke(cmd, args);
  };

  document.querySelectorAll(".nav").forEach((b) =>
    b.addEventListener("click", () => {
      document.querySelectorAll(".nav").forEach((x) => x.classList.toggle("active", x === b));
      document.querySelectorAll(".view").forEach((v) => (v.hidden = v.id !== b.dataset.view));
    })
  );

  $("pair-btn").addEventListener("click", () => { $("pair-panel").hidden = !$("pair-panel").hidden; });

  const root = document.documentElement;
  const saved = localStorage.getItem("lb-theme") || "auto";
  const apply = (t) => root.setAttribute("data-theme", t);
  $("theme").value = saved;
  apply(saved);
  $("theme").addEventListener("change", (e) => { localStorage.setItem("lb-theme", e.target.value); apply(e.target.value); });

  const run = (btn, out, fn) =>
    $(btn).addEventListener("click", async () => {
      $(btn).disabled = true;
      try { out(await fn()); } catch (e) { out("오류: " + e); }
      $(btn).disabled = false;
    });

  run("x-cert", (r) => {
    if (typeof r === "string") { $("x-ks").textContent = r; return; }
    $("x-fp").textContent = r.fingerprint; $("x-ks").textContent = r.keystore;
  }, () => invoke("exp_generate_cert"));
  const mdns = (r) => { $("x-mdns").textContent = Array.isArray(r) ? (r.join("\n") || "(찾은 기기 없음)") : r; };
  run("x-adv", mdns, () => invoke("exp_mdns_start"));
  run("x-advstop", mdns, () => invoke("exp_mdns_stop"));
  run("x-browse", mdns, () => invoke("exp_mdns_browse"));
  run("x-mtls", (r) => { $("x-tls").textContent = Array.isArray(r) ? r.join("\n") : r; }, () => invoke("exp_mtls_demo"));
})();
