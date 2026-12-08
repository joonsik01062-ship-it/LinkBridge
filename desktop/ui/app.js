(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖(브라우저)에서는 실험 명령을 쓸 수 없습니다");
    return window.__TAURI__.core.invoke(cmd, args);
  };

  document.querySelectorAll(".nav").forEach((b) =>
    b.addEventListener("click", () => {
      // 기기 화면을 벗어나면 페어링 모드를 끈다(코드 폐기).
      if (b.dataset.view !== "devices") pairStop(true);
      document.querySelectorAll(".nav").forEach((x) => x.classList.toggle("active", x === b));
      document.querySelectorAll(".view").forEach((v) => (v.hidden = v.id !== b.dataset.view));
    })
  );


  // ───────── 기기 등록(페어링) ─────────
  const platformName = { android: "안드로이드 폰", macos: "맥", windows: "Windows 노트북" };
  const fmtTime = (s) => (s >= 60 ? Math.floor(s / 60) + "분 " + (s % 60) + "초" : s + "초");
  let pairTimer = null;
  let pairRunning = false;
  const STEP_ORDER = ["wait", "conn", "check", "sas", "save"];
  const stateStep = { listening: "wait", connected: "conn", checking: "check", sas: "sas", finishing: "save", done: "save" };

  const setSteps = (state) => {
    const cur = stateStep[state];
    const idx = STEP_ORDER.indexOf(cur);
    document.querySelectorAll("#pair-steps li").forEach((li) => {
      const i = STEP_ORDER.indexOf(li.dataset.s);
      li.classList.toggle("cur", state !== "done" && state !== "failed" && i === idx);
      li.classList.toggle("done", state === "done" ? true : state === "failed" ? false : i < idx);
    });
  };
  const setMsg = (text, kind) => {
    const m = $("pair-msg");
    m.textContent = text || "";
    m.className = "pair-msg" + (kind ? " " + kind : "");
  };

  function pairStop(silent) {
    clearInterval(pairTimer); pairTimer = null;
    if (pairRunning) {
      pairRunning = false;
      invoke("pair_cancel").catch(() => {});
    }
    $("pair-run").hidden = true;
    $("pair-start").disabled = false;
    if (!silent) { setMsg(""); }
  }

  const renderStatus = (st) => {
    if (!st) return;
    setSteps(st.state);
    const waiting = st.state === "listening" || st.state === "connected" || st.state === "checking";
    $("pair-wait").hidden = !waiting;
    $("pair-time").textContent = fmtTime(st.mode_remaining_secs);
    const sasShown = st.state === "sas" || (st.state === "finishing" && st.sas);
    $("pair-sas-box").hidden = !sasShown;
    if (sasShown) {
      $("pair-sas").textContent = st.sas || "------";
      $("pair-same").disabled = !st.can_decide;
      $("pair-diff").disabled = !st.can_decide;
      $("pair-sas-wait").hidden = st.decided !== true;
      $("pair-sas-time").textContent = st.state === "sas" ? "남은 시간 " + fmtTime(st.sas_remaining_secs) : "";
    }
    let msg = "", kind = "";
    if (st.state === "listening") {
      msg = st.notice || "폰을 기다리고 있어요.";
      if (st.notice) kind = "err";
    } else if (st.state === "connected") msg = "폰이 연결됐어요. 확인하는 중이에요…";
    else if (st.state === "checking") msg = "코드를 확인하는 중이에요…";
    else if (st.state === "sas") {
      msg = st.peer_name ? "'" + st.peer_name + "'과(와) 연결 중이에요. 숫자를 비교해 주세요." : "숫자를 비교해 주세요.";
    } else if (st.state === "finishing") msg = "등록 정보를 저장하는 중이에요…";
    else if (st.state === "done" && st.result) {
      msg = st.result.message + (st.result.warning ? "\n주의: " + st.result.warning : "");
      kind = "ok";
    } else if (st.state === "failed" && st.result) { msg = st.result.message; kind = "err"; }
    setMsg(msg, kind);
    $("pair-msg").style.whiteSpace = "pre-wrap";
    if (st.state === "done" || st.state === "failed") {
      clearInterval(pairTimer); pairTimer = null;
      pairRunning = false;
      $("pair-start").disabled = false;
      $("pair-start").textContent = "다시 페어링 시작";
      $("pair-cancel").textContent = "닫기";
      $("pair-same").disabled = true; $("pair-diff").disabled = true;
      if (st.state === "done") loadDevices();
    }
  };

  async function pollPair() {
    try { renderStatus(await invoke("pair_status")); } catch (e) { setMsg("상태를 읽지 못했어요: " + e, "err"); }
  }

  $("pair-start").addEventListener("click", async () => {
    $("pair-startmsg").hidden = true;
    $("pair-start").disabled = true;
    try {
      const info = await invoke("pair_start");
      pairRunning = true;
      $("pair-run").hidden = false;
      $("pair-cancel").textContent = "그만하기";
      $("pair-code").textContent = info.code_display;
      $("pair-addr").textContent = info.addr;
      $("pair-mdns").textContent = info.mdns
        ? "같은 Wi-Fi의 폰이 이 노트북을 목록에서 찾을 수도 있어요."
        : "자동 찾기(mDNS)를 켜지 못했어요. QR이나 위 주소·코드로 등록해 주세요.";
      const qr = $("pair-qr");
      qr.replaceChildren();
      const doc = new DOMParser().parseFromString(info.qr_svg, "image/svg+xml");
      if (doc.documentElement && doc.documentElement.nodeName === "svg") qr.appendChild(document.importNode(doc.documentElement, true));
      $("pair-same").disabled = true; $("pair-diff").disabled = true;
      setMsg("폰을 기다리고 있어요.");
      clearInterval(pairTimer);
      pollPair();
      pairTimer = setInterval(pollPair, 500);
    } catch (e) {
      $("pair-start").disabled = false;
      $("pair-startmsg").textContent = String(e);
      $("pair-startmsg").hidden = false;
    }
  });
  $("pair-same").addEventListener("click", async () => {
    $("pair-same").disabled = true; $("pair-diff").disabled = true;
    try { await invoke("pair_decide", { same: true }); } catch (e) { setMsg(String(e), "err"); }
    pollPair();
  });
  $("pair-diff").addEventListener("click", async () => {
    $("pair-same").disabled = true; $("pair-diff").disabled = true;
    try { await invoke("pair_decide", { same: false }); } catch (e) { setMsg(String(e), "err"); }
    pollPair();
  });
  $("pair-cancel").addEventListener("click", () => { pairStop(false); $("pair-start").textContent = "페어링 시작"; });
  // 창을 닫거나 새로고침해도 모드를 끈다(앱 종료 때는 Rust 쪽도 끈다).
  window.addEventListener("pagehide", () => pairStop(true));
  document.addEventListener("visibilitychange", () => { /* 최소화만으로는 끄지 않는다: 시간(2분)이 알아서 끝낸다 */ });

  async function loadDevices() {
    const ul = $("dev-list");
    try {
      const list = await invoke("devices_list");
      ul.replaceChildren();
      $("dev-empty").hidden = list.length > 0;
      $("dev-count").textContent = list.length ? "(" + list.length + "/8대)" : "";
      list.forEach((d) => {
        const li = document.createElement("li");
        const left = document.createElement("div");
        const n = document.createElement("div"); n.className = "dn"; n.textContent = d.name;
        const m = document.createElement("div"); m.className = "dm";
        const when = new Date(d.paired_at).toLocaleString("ko-KR");
        m.textContent = (platformName[d.platform] || d.platform) + " · 등록 " + when + " · 지문 " + d.fp.slice(0, 8) +
          (d.relay_key_acked ? "" : " · 중계 키 전달 확인 안 됨");
        left.append(n, m);
        const del = document.createElement("button");
        del.className = "secondary"; del.textContent = "이 노트북에서 삭제";
        let armed = null;
        del.addEventListener("click", async () => {
          if (!armed) {
            del.textContent = "정말 삭제 (한 번 더 누르세요)";
            armed = setTimeout(() => { armed = null; del.textContent = "이 노트북에서 삭제"; }, 5000);
            return;
          }
          clearTimeout(armed);
          try { await invoke("device_remove", { deviceId: d.device_id }); } catch (e) { m.textContent = "삭제 실패: " + e; }
          loadDevices();
        });
        li.append(left, del);
        ul.appendChild(li);
      });
    } catch (e) {
      ul.replaceChildren();
      $("dev-empty").hidden = false;
      $("dev-empty").textContent = String(e).includes("Tauri 밖") ? "앱에서만 볼 수 있어요." : "목록을 읽지 못했어요: " + e;
    }
  }
  loadDevices();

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
