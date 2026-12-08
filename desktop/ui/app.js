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
      // 인증서가 아직 없으면(앞 단계 미완료) needcert 버튼은 계속 잠근다.
      $(btn).disabled = $(btn).classList.contains("needcert") && $("st1s").textContent !== "완료";
    });

  // 앞 단계(인증서)가 끝나야 (b) 광고·(d) 접속 받기/접속 버튼을 켠다.
  const setCert = (ok) => {
    document.querySelectorAll(".needcert").forEach((b) => { b.disabled = !ok; });
    document.querySelectorAll(".needcert-msg").forEach((m) => { m.hidden = ok; });
    $("st1s").textContent = ok ? "완료" : "아직 안 함";
    $("st1").classList.toggle("done", ok);
  };
  setCert(false);
  const applyName = async () => {
    try { $("x-name").value = await invoke("exp_set_device_name", { name: $("x-name").value }); } catch (_) { /* Tauri 밖 */ }
  };
  $("x-name").addEventListener("change", applyName);
  run("x-cert", (r) => {
    if (typeof r === "string") { $("x-ks").textContent = r; return; }
    $("x-fp").textContent = r.fingerprint; $("x-ks").textContent = r.keystore;
    setCert(true);
  }, async () => { await applyName(); return invoke("exp_generate_cert"); });
  const mdns = (r) => { $("x-mdns").textContent = Array.isArray(r) ? (r.join("\n") || "(찾은 기기 없음)") : r; };
  run("x-adv", mdns, () => invoke("exp_mdns_start"));
  run("x-advstop", mdns, () => invoke("exp_mdns_stop"));
  run("x-browse", mdns, () => invoke("exp_mdns_browse"));
  run("x-mtls", (r) => { $("x-tls").textContent = Array.isArray(r) ? r.join("\n") : r; }, () => invoke("exp_mtls_demo"));
  let poll = null;
  const showServe = (head) => async () => {
    try {
      const l = await invoke("exp_peer_serve_log");
      $("p-slog").textContent = head + (l.length ? "\n" + l.slice().reverse().join("\n") : "\n(아직 받은 접속 없음)");
    } catch (e) { $("p-slog").textContent = "오류: " + e; }
  };
  $("p-sstart").addEventListener("click", async () => {
    try {
      const head = await invoke("exp_peer_serve_start", { port: $("p-sport").value, allowPin: $("p-spin").value });
      const f = showServe(head); await f();
      const addr = await invoke("exp_my_address");
      if (addr) { $("p-myaddr").textContent = addr; $("p-copy").disabled = false; }
      clearInterval(poll); poll = setInterval(f, 2000);
    } catch (e) { $("p-slog").textContent = "오류: " + e; }
  });
  $("p-copy").addEventListener("click", async () => {
    const t = $("p-myaddr").textContent;
    try { await navigator.clipboard.writeText(t); $("p-copy").textContent = "복사됨"; }
    catch (_) { $("p-copy").textContent = "복사 실패: 직접 선택하세요"; }
    setTimeout(() => { $("p-copy").textContent = "복사"; }, 1500);
  });
  $("p-sstop").addEventListener("click", async () => {
    clearInterval(poll);
    $("p-myaddr").textContent = "접속 받기를 시작하면 여기에 나옵니다"; $("p-copy").disabled = true;
    try { $("p-slog").textContent = await invoke("exp_peer_serve_stop"); } catch (e) { $("p-slog").textContent = "오류: " + e; }
  });
  run("p-connect", (r) => { $("p-clog").textContent = r; },
    () => invoke("exp_peer_connect", { host: $("p-host").value, port: $("p-port").value, pin: $("p-pin").value }));
})();
