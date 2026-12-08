(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖(브라우저)에서는 실험 명령을 쓸 수 없습니다");
    return window.__TAURI__.core.invoke(cmd, args);
  };

  // ───────── 기기 등록(페어링) ─────────
  const platformName = { android: "안드로이드 폰", macos: "맥", windows: "Windows 노트북" };
  const fmtTime = (s) => (s >= 60 ? Math.floor(s / 60) + "분 " + (s % 60) + "초" : s + "초");
  const p2 = (n) => String(n).padStart(2, "0");
  const fmtDate = (ms) => {
    const d = new Date(ms);
    return d.getFullYear() + "-" + p2(d.getMonth() + 1) + "-" + p2(d.getDate()) + " " + p2(d.getHours()) + ":" + p2(d.getMinutes());
  };
  const fmtSas = (s) => (s && s.length === 6 ? s.slice(0, 3) + " " + s.slice(3) : s || "--- ---");
  // 백엔드가 주는 문구는 이미 쉬운 말이다. 그 밖의 예외(원문)는 화면에 내지 않는다.
  const plainErr = (e, fallback) => (typeof e === "string" && !e.includes("Tauri 밖") ? e : fallback);
  const GENERIC = "문제가 생겼어요. 잠시 뒤 다시 해 보세요.";
  const MSG_LEFT = "다른 화면으로 가서 등록을 멈췄어요. 다시 시작해 주세요.";

  let pairTimer = null;
  let pairRunning = false;   // 모드가 켜져 있음(서버가 코드를 열어 둔 상태)
  let pairStarting = false;  // pair_start 응답을 기다리는 중
  let pairSeq = 0;           // 시작 시도 번호: 응답이 늦게 와도 취소된 시도는 바로 끈다
  let pairInterrupted = false;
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
  // 시작 버튼/진행 문구 표시: busy면 버튼을 숨기고 '등록하는 중이에요…'
  const showBusy = (busy) => {
    $("pair-startbox").hidden = busy;
    $("pair-running").hidden = !busy;
  };

  // 모드를 끈다. silent=false면 화면도 처음 상태로 되돌린다.
  function pairStop(silent) {
    clearInterval(pairTimer); pairTimer = null;
    pairSeq++; // 아직 응답 못 받은 시작 시도가 있으면 무효화
    if (pairRunning || pairStarting) {
      invoke("pair_cancel").catch(() => {});
    }
    pairRunning = false; pairStarting = false;
    $("pair-run").hidden = true;
    showBusy(false);
    $("pair-start").disabled = false;
    $("pair-start").textContent = "폰 등록 시작";
    if (!silent) { setMsg(""); }
  }

  const showStartMsg = (text) => {
    $("pair-startmsg").textContent = text || "";
    $("pair-startmsg").hidden = !text;
  };

  document.querySelectorAll(".nav").forEach((b) =>
    b.addEventListener("click", () => {
      // 기기 화면을 벗어나면 등록 모드를 끈다(코드 폐기). 등록 중이었다면 돌아왔을 때 알려 준다.
      if (b.dataset.view !== "devices") {
        if (pairRunning || pairStarting) {
          pairInterrupted = true;
          pairStop(true);
        }
      } else if (pairInterrupted) {
        pairInterrupted = false;
        showStartMsg(MSG_LEFT);
        $("pair-start").textContent = "다시 등록하기";
      }
      document.querySelectorAll(".nav").forEach((x) => x.classList.toggle("active", x === b));
      document.querySelectorAll(".view").forEach((v) => (v.hidden = v.id !== b.dataset.view));
    })
  );

  const renderStatus = (st) => {
    if (!st) return;
    setSteps(st.state);
    const waiting = st.state === "listening" || st.state === "connected" || st.state === "checking";
    $("pair-wait").hidden = !waiting;
    $("pair-time").textContent = fmtTime(st.mode_remaining_secs);
    $("pair-other").hidden = !(st.other_attempts > 0) || st.state === "done" || st.state === "failed";
    const sasShown = st.state === "sas" || (st.state === "finishing" && st.sas);
    $("pair-sas-box").hidden = !sasShown;
    if (sasShown) {
      $("pair-sas").textContent = fmtSas(st.sas);
      $("pair-same").disabled = !st.can_decide;
      $("pair-diff").disabled = !st.can_decide;
      $("pair-sas-wait").hidden = st.decided !== true && st.state !== "finishing";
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
    } else if (st.state === "finishing") msg = "폰의 마지막 확인을 기다리는 중이에요… (확인이 끝나기 전에는 저장하지 않아요)";
    else if (st.state === "done" && st.result) {
      msg = st.result.message + "\n지금은 등록만 돼요. 연결과 파일 보내기는 아직 만들지 않았어요.";
      kind = "ok";
    } else if (st.state === "failed" && st.result) { msg = st.result.message; kind = "err"; }
    setMsg(msg, kind);
    $("pair-msg").style.whiteSpace = "pre-wrap";
    if (st.state === "done" || st.state === "failed") {
      clearInterval(pairTimer); pairTimer = null;
      pairRunning = false;
      showBusy(false);
      $("pair-start").disabled = false;
      $("pair-start").textContent = "다시 등록하기";
      $("pair-cancel").textContent = "닫기";
      $("pair-same").disabled = true; $("pair-diff").disabled = true;
      if (st.state === "done") loadDevices();
    }
  };

  async function pollPair() {
    try { renderStatus(await invoke("pair_status")); } catch (e) { setMsg("상태를 읽지 못했어요.", "err"); }
  }

  // 코드 4-4-4-4를 4글자 묶음으로 나눠, 줄이 바뀔 때 묶음 단위로 바뀌게 한다.
  const showCode = (display) => {
    const box = $("pair-code");
    box.replaceChildren();
    String(display).split("-").forEach((g) => {
      const sp = document.createElement("span");
      sp.className = "cg"; sp.textContent = g;
      box.appendChild(sp);
    });
    box.setAttribute("aria-label", "등록 코드 " + String(display).split("-").join(" "));
  };

  const hideIdBroken = () => { $("id-broken").hidden = true; $("id-reset-confirm").hidden = true; $("id-reset").hidden = false; };
  async function checkIdentity() {
    try {
      const r = await invoke("identity_status");
      $("id-broken").hidden = r !== "broken";
      $("pair-startbox").hidden = r === "broken" || pairRunning || pairStarting;
      return r;
    } catch (_) { return null; }
  }

  $("pair-start").addEventListener("click", async () => {
    showStartMsg("");
    $("pair-limit").hidden = true;
    pairInterrupted = false;
    const mySeq = ++pairSeq;
    pairStarting = true;
    showBusy(true);
    try {
      const info = await invoke("pair_start");
      if (mySeq !== pairSeq) { // 기다리는 사이 다른 탭으로 갔거나 그만뒀다
        invoke("pair_cancel").catch(() => {});
        return;
      }
      pairStarting = false;
      pairRunning = true;
      $("pair-run").hidden = false;
      $("pair-cancel").textContent = "그만하기";
      showCode(info.code_display);
      $("pair-addr").textContent = info.addr;
      $("pair-limit").hidden = !info.at_limit;
      $("pair-mdns").textContent = info.mdns
        ? "같은 Wi-Fi의 폰이 이 노트북을 목록에서 찾을 수도 있어요."
        : "자동 찾기를 켜지 못했어요. QR이나 위 주소·코드로 등록해 주세요.";
      const qr = $("pair-qr");
      qr.replaceChildren();
      const doc = new DOMParser().parseFromString(info.qr_svg, "image/svg+xml");
      if (doc.documentElement && doc.documentElement.nodeName === "svg") qr.appendChild(document.importNode(doc.documentElement, true));
      $("pair-same").disabled = true; $("pair-diff").disabled = true;
      $("pair-other").hidden = true;
      setMsg("폰을 기다리고 있어요.");
      clearInterval(pairTimer);
      pollPair();
      pairTimer = setInterval(pollPair, 500);
    } catch (e) {
      if (mySeq !== pairSeq) return;
      pairStarting = false;
      showBusy(false);
      $("pair-start").disabled = false;
      showStartMsg(plainErr(e, GENERIC));
      checkIdentity();
    }
  });
  $("pair-same").addEventListener("click", async () => {
    $("pair-same").disabled = true; $("pair-diff").disabled = true;
    try { await invoke("pair_decide", { same: true }); } catch (e) { setMsg(plainErr(e, GENERIC), "err"); }
    pollPair();
  });
  $("pair-diff").addEventListener("click", async () => {
    $("pair-same").disabled = true; $("pair-diff").disabled = true;
    try { await invoke("pair_decide", { same: false }); } catch (e) { setMsg(plainErr(e, GENERIC), "err"); }
    pollPair();
  });
  $("pair-cancel").addEventListener("click", () => { pairStop(false); });
  // 창을 닫거나 새로고침해도 모드를 끈다(앱 종료 때는 Rust 쪽도 끈다).
  window.addEventListener("pagehide", () => pairStop(true));

  // 신원 초기화(2단계 확인)
  $("id-reset").addEventListener("click", () => { $("id-reset").hidden = true; $("id-reset-confirm").hidden = false; });
  $("id-reset-no").addEventListener("click", () => { $("id-reset-confirm").hidden = true; $("id-reset").hidden = false; });
  $("id-reset-yes").addEventListener("click", async () => {
    $("id-reset-yes").disabled = true;
    try {
      await invoke("identity_reset");
      hideIdBroken();
      $("pair-startbox").hidden = false;
      $("id-reset-msg").textContent = "";
      showStartMsg("초기화했어요. [폰 등록 시작]을 눌러 다시 등록하세요.");
      loadDevices();
    } catch (e) {
      $("id-reset-msg").textContent = plainErr(e, "초기화하지 못했어요. 앱을 다시 켠 뒤 해 보세요.");
    }
    $("id-reset-yes").disabled = false;
  });
  checkIdentity();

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
        m.textContent = (platformName[d.platform] || d.platform) + " · 등록 " + fmtDate(d.paired_at) + " · 기기 확인 번호 " + d.fp.slice(0, 8);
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
          try { await invoke("device_remove", { deviceId: d.device_id }); } catch (e) { m.textContent = "삭제하지 못했어요. " + plainErr(e, ""); }
          loadDevices();
        });
        li.append(left, del);
        ul.appendChild(li);
      });
    } catch (e) {
      ul.replaceChildren();
      $("dev-empty").hidden = false;
      $("dev-empty").textContent = String(e).includes("Tauri 밖") ? "앱에서만 볼 수 있어요." : "목록을 읽지 못했어요. " + plainErr(e, "");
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
