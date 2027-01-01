(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖(브라우저)에서는 실험 명령을 쓸 수 없습니다");
    return window.__TAURI__.core.invoke(cmd, args);
  };

  // ───────── 기기 등록(페어링) ─────────
  const platformName = { android: "안드로이드 폰", macos: "맥(MacBook)", windows: "Windows 노트북" };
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

  let os = "other";          // mac | windows | other (Rust가 알려 준다)
  let lastLink = null;       // 마지막으로 읽은 상시 연결 상태
  let linkEnabled = true;    // 상시 연결 스위치(최근에 읽은 값)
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
    arrangeDevices();
  }

  const showStartMsg = (text) => {
    $("pair-startmsg").textContent = text || "";
    $("pair-startmsg").hidden = !text;
    arrangeDevices();
  };

  document.querySelectorAll(".nav").forEach((b) =>
    b.addEventListener("click", () => {
      // 기기 화면을 벗어나면 등록 모드를 끈다(코드 폐기). 등록 중이었다면 돌아왔을 때 알려 준다.
      if (b.dataset.view !== "devices") {
        if (pairRunning || pairStarting) {
          if (!confirm("폰 등록을 하는 중이에요. 다른 탭으로 가면 등록이 취소되고 코드가 폐기돼요.\n\n그래도 이동할까요?")) return;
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
      msg = st.result.message + "\n" + (linkEnabled
        ? "같은 Wi-Fi에서 폰이 켜져 있으면 곧 자동으로 연결돼요."
        : "위쪽 [상시 연결] 스위치를 켜면 폰과 자동으로 연결돼요.");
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
    try {
      const st = await invoke("pair_status");
      // 모드가 켜져 있어야 하는데 서버에 없다 = 창을 닫거나 상시 연결을 꺼서 멈췄다.
      if (st === null && pairRunning) {
        pairStop(true);
        showStartMsg("등록이 멈췄어요(창을 닫았거나 연결 설정이 바뀌었어요). 다시 시작해 주세요.");
        $("pair-start").textContent = "다시 등록하기";
        return;
      }
      renderStatus(st);
    } catch (e) { setMsg("상태를 읽지 못했어요.", "err"); }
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
      arrangeDevices();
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

  // 등록한 폰이 있으면 [내 폰]을 맨 위에 두고 등록 카드는 아래에 접는다. 0대면 원래 순서(등록이 먼저).
  // 등록을 진행하는 중(#pair-run이 보임)에는 카드를 움직이거나 접지 않는다.
  let devCount = 0;
  let pairOpen = false;
  function arrangeDevices() {
    const pair = $("pair-card"), link = $("link-card"), dev = $("dev-card");
    if ($("pair-run").hidden) {
      const order = devCount > 0 ? [dev, link, pair] : [link, pair, dev];
      let after = $("web-line");
      order.forEach((c) => { if (after.nextElementSibling !== c) after.after(c); after = c; });
    }
    const mustOpen = !$("pair-run").hidden || !$("id-broken").hidden || !$("pair-startmsg").hidden || pairStarting;
    const fold = devCount > 0 && !pairOpen && !mustOpen;
    pair.classList.toggle("folded", fold);
    const more = $("pair-more");
    more.hidden = devCount === 0 || mustOpen;
    more.textContent = fold ? "＋ 폰 더 등록하기" : "접기";
    more.setAttribute("aria-expanded", String(!fold));
  }
  $("pair-more").addEventListener("click", () => { pairOpen = $("pair-card").classList.contains("folded"); arrangeDevices(); });

  async function loadDevices() {
    const ul = $("dev-list");
    try {
      const list = await invoke("devices_list");
      ul.replaceChildren();
      $("dev-empty").hidden = list.length > 0;
      $("dev-count").textContent = list.length ? "(" + list.length + "/8대)" : "";
      devCount = list.length;
      arrangeDevices();
      list.forEach((d) => {
        const li = document.createElement("li");
        const left = document.createElement("div");
        const n = document.createElement("div"); n.className = "dn"; n.textContent = d.name;
        const m = document.createElement("div"); m.className = "dm";
        m.textContent = (platformName[d.platform] || d.platform) + " · 등록 " + fmtDate(d.paired_at) + " · 기기 확인 번호 " + d.fp.slice(0, 8);
        const ds = document.createElement("div"); ds.className = "dev-state"; ds.dataset.state = d.device_id;
        const di = document.createElement("div"); di.className = "dev-info"; di.dataset.info = d.device_id;
        left.append(n, m, ds, di);
        const del = document.createElement("button");
        del.className = "secondary"; del.textContent = "삭제";
        let armed = null;
        del.addEventListener("click", async () => {
          if (!armed) {
            del.textContent = "한 번 더 눌러 삭제";
            armed = setTimeout(() => { armed = null; del.textContent = "삭제"; }, 5000);
            return;
          }
          clearTimeout(armed); armed = null; del.textContent = "삭제";
          try {
            const r = await invoke("device_remove", { deviceId: d.device_id });
            showDevMsg(!r.removed ? "이미 지워진 기기예요."
              : r.sent_now ? "'" + d.name + "'을(를) 지웠고, 폰에도 해제를 알렸어요."
              : "'" + d.name + "'을(를) 지웠어요. 폰이 지금 연결돼 있지 않아서, 폰이 다시 연결될 때 해제를 알려요(최대 30일).");
          } catch (e) { m.textContent = "삭제하지 못했어요. " + plainErr(e, ""); }
          loadDevices();
          refreshLink();
        });
        const act = document.createElement("div"); act.className = "dev-actions";
        const hint = document.createElement("span"); hint.className = "note";
        hint.textContent = "이 노트북 목록에서 지우고 폰에도 해제를 알려요(폰이 꺼져 있으면 다시 연결될 때, 최대 30일).";
        act.append(del, hint);
        li.append(left, act);
        ul.appendChild(li);
      });
      renderDeviceStates();
    } catch (e) {
      ul.replaceChildren();
      $("dev-empty").hidden = false;
      $("dev-empty").textContent = String(e).includes("Tauri 밖") ? "앱에서만 볼 수 있어요." : "목록을 읽지 못했어요. " + plainErr(e, "");
    }
  }
  loadDevices();

  // ───────── 상시 연결 ─────────
  const showDevMsg = (t) => { $("dev-msg").textContent = t || ""; $("dev-msg").hidden = !t; };
  const stateLabel = { connected: "🟢 연결됨", searching: "🟡 연결 중", connecting: "🟡 연결 중", disconnected: "⚪ 연결 안 됨", auth_failed: "⚪ 연결 안 됨" };

  function renderDeviceStates() {
    const info = lastLink;
    let notUp = 0, total = 0;
    document.querySelectorAll("[data-state]").forEach((el) => {
      const id = el.dataset.state;
      const infoEl = document.querySelector('[data-info="' + id + '"]');
      total++;
      let p = null;
      if (info && info.running && info.status) p = info.status.peers.find((x) => x.device_id === id) || null;
      const rp = lastRelay && lastRelay.peers ? lastRelay.peers.find((x) => x.device_id === id) : null;
      if ((!p || p.state !== "connected") && rp && rp.phase === "connected") {
        el.textContent = "🟢 " + rp.text;
        infoEl.textContent = "같은 Wi-Fi에서 직접 연결되면 자동으로 바뀌어요." + (rp.hint && document.body.dataset.os === "mac" ? " " + rp.hint : "");
        return;
      }
      if (!p) {
        notUp++;
        const relayTry = rp && ["starting", "exchanging"].includes(rp.phase);
        el.textContent = relayTry ? "🟡 인터넷으로 연결하는 중" : stateLabel.disconnected;
        if (rp && rp.phase === "network") { infoEl.textContent = "이유: " + rp.text; return; }
        if (rp && rp.hint && document.body.dataset.os === "mac") { infoEl.textContent = rp.hint; return; }
        infoEl.textContent = !info ? "" : !info.enabled ? "이유: 상시 연결이 꺼져 있어요. 위쪽 스위치를 켜 주세요."
          : info.starting ? "이유: 연결 기능을 시작하는 중이에요."
          : info.error ? "이유: 연결 기능을 켜지 못했어요. 위쪽의 [다시 시도]를 눌러 보세요." : "이유: 아직 찾지 못했어요.";
        return;
      }
      el.textContent = stateLabel[p.state] || stateLabel.disconnected;
      if (p.state !== "connected") notUp++;
      const parts = [];
      if (p.state === "connected") parts.push(p.text);
      else parts.push("이유: " + (p.state === "auth_failed" ? (p.detail || p.text) : p.text));
      if (p.state === "disconnected" && p.detail) parts.push(p.detail);
      if (p.state === "disconnected" && p.retry_in_secs != null) parts.push(p.retry_in_secs + "초 뒤에 다시 시도해요");
      parts.push(p.last_connected_ms ? "마지막 연결 " + fmtDate(p.last_connected_ms) : "아직 연결한 적 없어요");
      if (p.peer_app_version) parts.push("폰 앱 버전 " + p.peer_app_version);
      if (p.state !== "connected" && rp && !["off", "direct", "waiting"].includes(rp.phase)) parts.push("인터넷: " + rp.text);
      infoEl.textContent = parts.join(" · ");
    });
    $("check-box").hidden = !(total > 0 && notUp > 0 && info && info.enabled);
    renderSummary(total, notUp);
  }

  // 화면 맨 위의 큰 한 줄 요약.
  function renderSummary(total, notUp) {
    const el = $("summary");
    const info = lastLink;
    let t = "상태를 확인하는 중…", k = "";
    if (info) {
      if (!info.enabled) { t = "⚪ 상시 연결이 꺼져 있어요"; k = "warn"; }
      else if (info.starting) { t = "🟡 연결 기능을 시작하는 중이에요" + (document.body.dataset.os === "mac" ? " (키체인 팝업이 뜨면 '항상 허용')" : ""); }
      else if (!info.running) { t = "⚪ 연결 기능을 켜지 못했어요"; k = "warn"; }
      else if (total === 0) { t = "등록된 기기가 없어요. 아래에서 폰을 등록하세요"; }
      else if (notUp === 0) { t = "🟢 폰 " + total + "대 모두 연결됨"; k = "ok"; }
      else if (notUp === total) { t = "⚪ 연결 안 됨 · 이유와 확인할 것은 아래에 있어요"; k = "warn"; }
      else { t = "🟢 " + (total - notUp) + "대 연결됨 · ⚪ " + notUp + "대 연결 안 됨"; }
    }
    el.textContent = t;
    el.className = "summary" + (k ? " " + k : "");
  }

  function renderLink(info) {
    lastLink = info;
    linkEnabled = info.enabled;
    const sw = $("link-switch");
    sw.disabled = false;
    sw.checked = info.enabled;
    const peers = info.status ? info.status.peers : [];
    const n = peers.filter((p) => p.state === "connected").length;
    $("link-state").textContent = !info.enabled ? "꺼짐" : info.starting ? "시작하는 중…" : !info.running ? "켜지 못했어요" : n > 0 ? "켜짐 · 폰 " + n + "대 연결됨" : "켜짐";
    const where = os === "mac" ? "화면 위쪽 메뉴 막대" : os === "windows" ? "트레이(작업 표시줄 오른쪽 ^ 안에 숨어 있을 수 있어요)" : "알림 영역";
    $("link-text").textContent = info.enabled
      ? "등록한 폰을 같은 Wi-Fi에서 자동으로 찾아 연결해요. 연결이 끊기면 알아서 다시 연결해요. " + (info.quit_on_close !== false ? "창을 닫으면 앱도 끝나요(연결도 끊겨요). 창을 닫아도 켜 두려면 [설정·고급]에서 바꾸세요." : "창을 닫아도 앱은 " + where + "에서 계속 켜져 있어요. 완전히 끄려면 아이콘의 [끝내기]를 고르세요.")
      : "꺼져 있어요. 폰을 찾지도, 이 노트북을 알리지도 않아요. 다시 켜면 자동으로 연결돼요.";
    $("link-error").hidden = !info.error || info.starting;
    $("link-error").textContent = info.error || "";
    $("link-retry").hidden = !(info.enabled && !info.running && !info.starting);
    $("localnet-hint").hidden = !(info.status && info.status.local_network_hint);
    // 등록은 상시 연결이 켜져 있을 때만(등록 직후 자동 연결되려면 필요).
    const canPair = info.enabled;
    $("pair-needlink").hidden = canPair;
    $("pair-pre").hidden = !canPair;
    if (!pairRunning && !pairStarting) $("pair-start").disabled = !canPair;
    $("link-notray").hidden = info.tray !== false;
    const box = $("link-notices");
    box.replaceChildren();
    ((info.status && info.status.notices) || []).forEach((nt) => {
      const d = document.createElement("div"); d.className = "notice"; d.setAttribute("role", "status");
      const t = document.createElement("span"); t.textContent = nt.text;
      const b = document.createElement("button"); b.className = "secondary"; b.textContent = "확인";
      b.addEventListener("click", async () => { try { await invoke("link_dismiss_notice", { id: nt.id }); } catch (_) {} refreshLink(); loadDevices(); });
      d.append(t, b); box.appendChild(d);
    });
    const pend = (info.status && info.status.pending_unpair) || [];
    $("pending-box").hidden = pend.length === 0;
    const pl = $("pending-list"); pl.replaceChildren();
    pend.forEach((x) => {
      const li = document.createElement("li");
      const l = document.createElement("div");
      const nm = document.createElement("div"); nm.className = "dn"; nm.textContent = x.name;
      const mm = document.createElement("div"); mm.className = "dm";
      mm.textContent = "지웠어요. 폰이 다시 연결되면 해제를 알려요(최대 30일).";
      l.append(nm, mm); li.appendChild(l); pl.appendChild(li);
    });
    const kp = $("keep-on-close");
    kp.disabled = false; kp.checked = info.quit_on_close === false;
    $("keep-on-close-state").textContent = kp.checked ? "켜짐" : "꺼짐";
    $("keep-on-close-note").hidden = !kp.checked;
    const au = $("autostart");
    if (info.autostart === null || info.autostart === undefined) {
      au.disabled = true; au.checked = false;
      $("autostart-state").textContent = "이 컴퓨터에서는 확인할 수 없어요";
    } else {
      au.disabled = info.autostart_ok === false && !info.autostart; au.checked = info.autostart;
      $("autostart-state").textContent = info.autostart ? "켜짐" : "꺼짐";
    }
    if (info.autostart_ok === false && !info.autostart) {
      $("autostart-msg").textContent = info.autostart_hint || "";
      $("autostart-msg").hidden = !info.autostart_hint;
    }
    renderDeviceStates();
  }

  // ───────── 인터넷으로 연결 ─────────
  let lastRelay = null;
  // 사용자가 직접 고친 칸만 상태로 덮어쓰지 않는다(저장·지우기 뒤에는 풀린다).
  const relayDirty = { email: false, pw: false, key: false };
  let relaySaving = false;
  function relayMsg(t, ok) {
    const el = $("relay-msg");
    el.textContent = t || ""; el.hidden = !t;
    el.className = "note" + (t && !ok ? " warn" : "");
  }
  // 웹 API 키 정리·검사(규격 6.9.2와 같은 기준): 앞뒤 공백·따옴표·쉼표·줄바꿈 제거 후 AIza + 35자.
  function cleanKey(v) { return String(v || "").replace(/^[\s"'“”‘’,]+|[\s"'“”‘’,]+$/g, ""); }
  function keyProgress(v) {
    const k = cleanKey(v), n = Array.from(k).length;
    const okStart = k.startsWith("AIza"), valid = /^AIza[0-9A-Za-z_-]{35}$/.test(k);
    return { n, okStart, valid, text: n === 0 ? "" : n + "/39 · " + (okStart ? "AIza로 시작" : "AIza로 시작해야 해요") + (valid ? " · 모양이 맞아요" : "") };
  }
  function renderKeyCount() {
    const p = keyProgress($("relay-key").value), el = $("relay-key-count");
    el.textContent = p.text;
    el.className = "note" + (p.n > 0 && !p.valid && (p.n > 39 || !p.okStart) ? " warn" : "");
  }
  function mb(b) { return (b / 1000000).toFixed(b >= 10000000 ? 0 : 1); }
  function renderRelay(st) {
    lastRelay = st;
    const sw = $("relay-switch");
    const needLogin = st.login === "need_login";
    sw.disabled = !st.configured;
    sw.checked = st.enabled;
    $("relay-state").textContent = st.login === "secrets_error" ? "보안 저장소를 읽지 못했어요"
      : needLogin ? "로그인이 필요해요"
      : !st.configured ? "먼저 아래에서 로그인해 주세요" : st.enabled ? "켜짐" : "꺼짐(같은 Wi-Fi 직접 연결만 써요)";
    $("relay-login-text").textContent = st.login_text || "";
    $("relay-login-text").className = "note" + (["need_login", "not_allowed", "network_down", "secrets_error"].includes(st.login) ? " warn" : "");
    $("relay-secrets").hidden = !st.secrets_error;
    $("relay-secrets-text").textContent = st.secrets_error || "";
    $("relay-starterr").hidden = !st.start_error;
    $("relay-starterr-text").textContent = st.start_error || "";
    if (!relayDirty.email && document.activeElement !== $("relay-email")) $("relay-email").value = st.email || "";
    $("relay-key").placeholder = st.has_api_key ? "저장돼 있어요(바꾸려면 새로 입력)" : "AIza로 시작하는 39자(Firebase 콘솔 > 프로젝트 설정 > 일반)";
    $("relay-pw").placeholder = needLogin ? "바뀐 비밀번호를 넣고 [확인하고 저장]을 눌러 주세요" : "한 번만 입력해요(저장 뒤에는 보이지 않아요)";
    // 로그인이 필요한 상태에서 "저장돼 있어요"라고 하면 거짓이다.
    $("relay-pw-saved").hidden = !st.has_password || needLogin;
    $("relay-forget").hidden = !(st.has_password || st.has_api_key || st.email);
    const u = st.usage;
    let t = "";
    if (u) t = "이번 달 사용량: 메시지 " + u.count.toLocaleString() + " / " + u.count_limit.toLocaleString() + "건 · " + mb(u.bytes) + " / " + mb(u.bytes_limit) + " MB (다음 초기화까지 " + u.days_until_reset + "일)";
    if (st.quota_text) t = (t ? t + "\n" : "") + st.quota_text;
    $("relay-usage").textContent = t;
    $("relay-usage").style.whiteSpace = "pre-line";
    $("relay-usage").className = "note" + (st.quota_stopped ? " warn" : "");
    renderDeviceStates();
  }
  async function refreshRelay() {
    try { renderRelay(await invoke("relay_status")); } catch (_) { /* 앱 밖 */ }
  }
  $("relay-email").addEventListener("input", () => { relayDirty.email = true; });
  $("relay-pw").addEventListener("input", () => { relayDirty.pw = true; });
  $("relay-key").addEventListener("input", () => { relayDirty.key = true; renderKeyCount(); });
  // 붙여넣기: 따옴표·쉼표·줄바꿈이 따라온 키를 바로 정리한다.
  $("relay-key").addEventListener("paste", () => { setTimeout(() => { $("relay-key").value = cleanKey($("relay-key").value); renderKeyCount(); }, 0); });
  $("relay-key").addEventListener("blur", () => { $("relay-key").value = cleanKey($("relay-key").value); renderKeyCount(); });
  $("relay-email").addEventListener("blur", () => { $("relay-email").value = $("relay-email").value.trim(); });
  $("relay-check").addEventListener("click", async () => {
    if (relaySaving) return;
    const b = $("relay-check");
    const key = cleanKey($("relay-key").value);
    const pw = $("relay-pw").value;
    if (!key && !(lastRelay && lastRelay.has_api_key)) { relayMsg("웹 API 키를 넣어 주세요.", false); return; }
    if (key && !keyProgress(key).valid) { relayMsg("웹 API 키 모양이 맞지 않아요(" + keyProgress(key).text + "). 콘솔의 웹 API 키를 다시 복사해 주세요.", false); return; }
    relaySaving = true; b.disabled = true; relayMsg("확인하는 중…", true);
    // 맥은 키체인 암호 창이 뜨면 오래 걸린다.
    const slow = setTimeout(() => relayMsg("확인하는 중… 맥에서는 키체인 암호 창이 뜰 수 있어요. 뜨면 맥 암호를 넣고 [항상 허용]을 눌러 주세요.", true), 3000);
    try {
      await invoke("relay_save_login", { email: $("relay-email").value.trim(), password: pw, apiKey: key });
      $("relay-pw").value = ""; $("relay-key").value = ""; renderKeyCount();
      relayDirty.email = relayDirty.pw = relayDirty.key = false;
      relayMsg("저장했어요. 이제 폰에서도 같은 이메일·비밀번호·키로 한 번 해 주세요.", true);
    } catch (e) {
      relayMsg(plainErr(e, "확인하지 못했어요.") + " 값을 고친 뒤 [확인하고 저장]을 다시 눌러 주세요.", false);
    }
    clearTimeout(slow);
    relaySaving = false; b.disabled = false;
    refreshRelay();
  });
  $("relay-switch").addEventListener("change", async (e) => {
    e.target.disabled = true;
    try { await invoke("relay_set_enabled", { enabled: e.target.checked }); } catch (err) { relayMsg(plainErr(err, GENERIC), false); }
    refreshRelay();
  });
  $("relay-forget").addEventListener("click", async () => {
    if (!confirm("이 노트북에 저장된 중계 접속 비밀번호를 지울까요?\n(서버 주소 등은 그대로 두고, 다시 쓰려면 비밀번호를 다시 입력해야 해요.)")) return;
    try {
      await invoke("relay_forget_password");
      $("relay-pw").value = ""; relayDirty.pw = false;
      relayMsg("저장된 접속 비밀번호를 지웠어요(서버 주소 등은 그대로예요). 다시 쓰려면 비밀번호를 입력하고 [확인하고 저장]을 눌러 주세요.", true);
    } catch (err) { relayMsg(plainErr(err, GENERIC), false); }
    refreshRelay();
  });
  const relayRetry = async () => { try { await invoke("relay_retry"); relayMsg("다시 읽는 중이에요. 키체인 팝업이 뜨면 [항상 허용]을 눌러 주세요.", true); } catch (err) { relayMsg(plainErr(err, GENERIC), false); } setTimeout(refreshRelay, 800); };
  $("relay-reread").addEventListener("click", relayRetry);
  $("relay-retry").addEventListener("click", relayRetry);
  refreshRelay();
  setInterval(() => { if (!document.hidden) refreshRelay(); }, 2000);

  let linkBusy = false;
  async function refreshLink() {
    if (linkBusy) return;
    linkBusy = true;
    try { renderLink(await invoke("link_status")); }
    catch (_) { $("link-state").textContent = "앱에서만 볼 수 있어요"; }
    linkBusy = false;
  }
  $("link-switch").addEventListener("change", async (e) => {
    const on = e.target.checked;
    e.target.disabled = true;
    if (!on && (pairRunning || pairStarting)) pairStop(true);
    try { await invoke("link_set_enabled", { enabled: on }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    await refreshLink();
  });
  $("link-retry").addEventListener("click", async () => {
    $("link-retry").disabled = true;
    try { await invoke("link_retry"); } catch (e) { $("link-error").textContent = plainErr(e, GENERIC); $("link-error").hidden = false; }
    await refreshLink();
    setTimeout(() => { $("link-retry").disabled = false; }, 1500);
  });
  $("keep-on-close").addEventListener("change", async (e) => {
    const keep = e.target.checked;
    e.target.disabled = true;
    $("keep-on-close-msg").hidden = true;
    try { await invoke("quit_on_close_set", { enabled: !keep }); }
    catch (err) { $("keep-on-close-msg").textContent = plainErr(err, GENERIC); $("keep-on-close-msg").hidden = false; }
    await refreshLink();
  });
  $("autostart").addEventListener("change", async (e) => {
    const on = e.target.checked;
    e.target.disabled = true;
    $("autostart-msg").hidden = true;
    try { await invoke("autostart_set", { enabled: on }); }
    catch (err) { $("autostart-msg").textContent = plainErr(err, GENERIC); $("autostart-msg").hidden = false; }
    await refreshLink();
  });
  refreshLink();
  setInterval(() => { if (!document.hidden) refreshLink(); }, 2000);

  // ───────── 페이지 넘기기(폰 -> 노트북) ─────────
  // 폰이 보낸 값(주소·제목·앱 이름)은 반드시 textContent로만 넣는다(HTML로 해석하지 않는다).
  const HSTATUS = { opened: "열었어요", waiting: "확인을 기다려요", declined: "열지 않았어요", failed: "열지 못했어요" };
  let handoffLast = "";
  let handoffBusy = false;
  const handoffOpen = new Set();   // 전체 주소를 펼쳐 둔 항목
  const el = (tag, cls, text) => {
    const e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  };
  const handoffBtn = (label, cls, fn) => {
    const b = el("button", cls, label);
    b.type = "button";
    b.addEventListener("click", async () => {
      b.disabled = true;
      try { await fn(); } catch (e) { alert(plainErr(e, GENERIC)); }
      refreshHandoff(true);
    });
    return b;
  };
  const decide = (id, decision) => invoke("handoff_decide", { id, decision });
  function toggleUrl(key, urlEl, btn) {
    const on = handoffOpen.has(key);
    urlEl.hidden = !on;
    btn.textContent = on ? "주소 숨기기" : "전체 주소 보기";
  }
  function renderHandoff(st) {
    const sw = $("handoff-switch");
    sw.disabled = false;
    sw.checked = st.enabled;
    $("handoff-state").textContent = st.enabled ? "켜짐" : "꺼짐";
    const oa = $("handoff-openall-switch");
    oa.disabled = false;
    oa.checked = !!st.open_all;
    $("handoff-openall-state").textContent = st.open_all ? "켜짐(주의)" : "꺼짐";
    $("handoff-saveerr").hidden = !st.save_error;
    // 확인 카드(모든 화면 위쪽에 보인다)
    const box = $("handoff-pending");
    box.replaceChildren();
    box.hidden = st.pending.length === 0;
    st.pending.forEach((p) => {
      const c = el("div", "handoff-card");
      c.appendChild(el("div", "hd", (p.from_name ? p.from_name + "에서" : "폰에서") + " 웹 페이지를 보냈어요: " + p.host));
      if (p.non_ascii) c.appendChild(el("p", "note warn", "일반 영문이 아닌 글자가 들어 있어요. 비슷하게 생긴 가짜 사이트일 수 있어요."));
      const meta = [];
      if (p.title) meta.push(p.title);
      if (p.app) meta.push("앱: " + p.app);
      if (meta.length) c.appendChild(el("div", "note", meta.join(" · ")));
      const key = "p" + p.id;
      const u = el("div", "hurl", p.url);
      const t = el("button", "link");
      t.type = "button";
      t.addEventListener("click", () => { if (handoffOpen.has(key)) handoffOpen.delete(key); else handoffOpen.add(key); toggleUrl(key, u, t); });
      toggleUrl(key, u, t);
      c.appendChild(t); c.appendChild(u);
      c.appendChild(el("p", "note", "처음 보는 사이트예요. 열면 기본 브라우저에서 이 주소가 열려요."));
      const row = el("div", "row");
      row.appendChild(handoffBtn("이번만 열기", "", () => decide(p.id, "open_once")));
      const always = handoffBtn("이 사이트는 항상 열기", "secondary", () => decide(p.id, "open_always"));
      if (p.non_ascii) { always.disabled = true; always.title = "영문이 아닌 글자가 든 주소는 항상 열기를 쓸 수 없어요."; }
      row.appendChild(always);
      row.appendChild(handoffBtn("열지 않기", "secondary", () => decide(p.id, "dismiss")));
      c.appendChild(row);
      c.appendChild(el("p", "note small", "항상 열기는 이 주소 이름(예: m.youtube.com) 그대로, https일 때만 적용돼요."));
      box.appendChild(c);
    });
    // 신뢰 목록
    const tl = $("handoff-trusted");
    tl.replaceChildren();
    $("handoff-trusted-empty").hidden = st.trusted.length > 0;
    st.trusted.forEach((h) => {
      const li = el("li");
      li.appendChild(el("span", "dn", h));
      li.appendChild(handoffBtn("삭제", "secondary", () => invoke("handoff_untrust", { host: h })));
      tl.appendChild(li);
    });
    // 최근 받은 주소(도메인만, 전체 주소는 눌러서 펼침)
    const rl = $("handoff-recent");
    rl.replaceChildren();
    $("handoff-recent-empty").hidden = st.recent.length > 0;
    st.recent.forEach((r, i) => {
      const key = "r" + r.at + ":" + r.url;
      const li = el("li");
      const left = el("div");
      left.appendChild(el("div", "dn", r.host));
      left.appendChild(el("div", "dm", (HSTATUS[r.status] || "") + " · " + fmtDate(r.at)));
      li.appendChild(left);
      const u = el("div", "hurl", r.url);
      const t = el("button", "link");
      t.type = "button";
      t.addEventListener("click", () => { if (handoffOpen.has(key)) handoffOpen.delete(key); else handoffOpen.add(key); toggleUrl(key, u, t); });
      toggleUrl(key, u, t);
      li.appendChild(t); li.appendChild(u);
      rl.appendChild(li);
    });
  }
  async function refreshHandoff(force) {
    if (handoffBusy) return;
    handoffBusy = true;
    try {
      const st = await invoke("handoff_state");
      const sig = JSON.stringify(st);
      if (force || sig !== handoffLast) { handoffLast = sig; renderHandoff(st); }
    } catch (_) { $("handoff-state").textContent = "앱에서만 볼 수 있어요"; }
    handoffBusy = false;
  }


  // ── 폰이 노트북 화면 보기·조작 ──
  async function refreshScreen() {
    try {
      const st = await invoke("screen_state");
      const sw = $("screen-switch");
      sw.disabled = false;
      sw.checked = st.enabled;
      $("screen-state").textContent = st.enabled ? "켜짐" : "꺼짐";
      const a = $("screen-active");
      a.hidden = !st.active;
      a.textContent = st.active ? `🔴 폰이 화면을 ${st.control ? "보고 조작하는" : "보는"} 중이에요 (보낸 화면 ${st.frames}장)` : "";
      $("screen-stop").hidden = !st.active;
    } catch (_) { $("screen-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("screen-switch").addEventListener("change", async (e) => {
    try { await invoke("screen_set_enabled", { enabled: e.target.checked }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    refreshScreen();
  });
  async function refreshConfine() {
    try {
      const on = await invoke("screen_confine_state");
      $("screen-confine-switch").checked = on;
      $("screen-confine-state").textContent = on ? "켜짐" : "꺼짐";
    } catch (_) { $("screen-confine-state").textContent = ""; }
  }
  $("screen-confine-switch").addEventListener("change", async (e) => {
    try { await invoke("screen_set_confine", { on: e.target.checked }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    refreshConfine();
  });
  refreshConfine();
  $("screen-diag-copy").addEventListener("click", async (e) => {
    try { await navigator.clipboard.writeText($("screen-diag").textContent); e.target.textContent = "복사했어요"; }
    catch (_) { e.target.textContent = "글을 끌어서 Ctrl+C를 눌러 주세요"; }
    setTimeout(() => { e.target.textContent = "진단 복사"; }, 3000);
  });
  async function refreshInputDiag() {
    // 글을 끌어 고르는 중에는 바꾸지 않는다(선택이 풀리지 않게).
    const sel = window.getSelection();
    if (sel && !sel.isCollapsed && $("screen-diag").parentElement.contains(sel.anchorNode)) return;
    try { $("screen-diag").textContent = await invoke("screen_input_diag"); }
    catch (_) { $("screen-diag").textContent = ""; }
  }
  setInterval(refreshInputDiag, 2000);
  refreshInputDiag();
  // ── 마우스 자가 진단·관리자 권한으로 다시 시작 ──
  $("mouse-diag-run").addEventListener("click", async () => {
    const run = $("mouse-diag-run"), state = $("mouse-diag-state");
    run.disabled = true;
    state.textContent = "3초 뒤 창이 내려가요. 마우스를 만지지 말고 기다려 주세요…";
    try {
      const r = await invoke("mouse_selfdiag");
      $("mouse-diag-out").value = r.text;
      $("mouse-diag-out").hidden = false;
      $("mouse-diag-copy").hidden = false;
      $("mouse-admin-run").classList.toggle("secondary", !r.need_admin);
      state.textContent = "끝났어요. [복사]를 누르고 그대로 붙여 넣어 보내 주세요.";
    } catch (_) { state.textContent = "진단을 하지 못했어요."; }
    run.disabled = false;
  });
  $("mouse-diag-copy").addEventListener("click", async () => {
    const out = $("mouse-diag-out");
    let ok = false;
    try { await navigator.clipboard.writeText(out.value); ok = true; }
    catch (_) { out.select(); ok = document.execCommand("copy"); }
    $("mouse-diag-state").textContent = ok ? "복사했어요." : "복사하지 못했어요. 글상자를 눌러 Ctrl+A, Ctrl+C를 눌러 주세요.";
  });
  async function refreshAdmin() {
    try {
      const elevated = await invoke("app_is_elevated");
      const win = (await invoke("app_os")) === "windows";
      $("mouse-admin").hidden = elevated || !win;
      if (elevated) $("mouse-diag-state").textContent = "지금 관리자 권한으로 켜져 있어요.";
    } catch (_) { $("mouse-admin").hidden = true; }
  }
  refreshAdmin();
  async function refreshBlocker() {
    try {
      const t = await invoke("screen_blocker");
      $("mouse-blocker").textContent = t || "";
      $("mouse-blocker-box").hidden = !t;
    } catch (_) { $("mouse-blocker-box").hidden = true; }
  }
  setInterval(refreshBlocker, 2000);
  $("mouse-help-go").addEventListener("click", () => {
    const d = $("mouse-diag-card");
    d.open = true;
    d.scrollIntoView({ block: "start" });
  });
  $("mouse-admin-run").addEventListener("click", async () => {
    $("mouse-admin-state").textContent = "윈도 확인 창에서 [예]를 눌러 주세요…";
    try { await invoke("restart_as_admin"); }
    catch (e) { $("mouse-admin-state").textContent = String(e); }
  });
  $("screen-stop").addEventListener("click", async () => { try { await invoke("screen_stop"); } catch (_) {} refreshScreen(); });
  refreshScreen();
  setInterval(refreshScreen, 1000);
  // ── 폰이 브라우저 페이지 조작(웹 조작) ──
  async function refreshWeb() {
    try {
      const st = await invoke("web_state");
      const sw = $("web-switch");
      sw.disabled = !st.bridge_ok; sw.checked = st.enabled;
      $("web-state").textContent = !st.bridge_ok ? "이 컴퓨터에서는 쓸 수 없어요" : st.enabled ? "켜짐" : "꺼짐";
      $("web-live").textContent = !st.bridge_ok ? "브라우저 확장과 이야기할 통로를 열지 못했어요(다른 프로그램이 쓰는 중이거나 지원하지 않는 컴퓨터예요)." : (st.extension_connected ? "✅ " : "⚪ ") + st.status_line;
      const WHY = {
        switch_off: "위의 [폰이 웹 페이지 조작 허용] 스위치를 켜 주세요.",
        browser_closed: "브라우저(크롬·엣지)가 꺼져 있어요. 브라우저를 켜 주세요(창은 최소화해도 돼요).",
        ext_never: "확장이 연결돼 있지 않아요. 폰에서 웹 조작을 열면 앱이 전용 창을 자동으로 열어요(지금 열려면 [전용 창 열기]). 평소 로그인을 쓰고 싶으면 [엣지/크롬에 확장 설치 도우미]로 확장을 설치하세요.",
        cdp_no_browser: "전용 창으로 쓸 크롬·엣지를 찾지 못했어요. 크롬이나 엣지를 설치해 주세요.",
        cdp_failed: "전용 창을 열지 못했어요. [전용 창 열기]를 눌러 다시 해 보세요.",
        ext_lost: "확장 연결이 끊겼어요. 브라우저를 켜 두고 잠시 기다려 보세요(확장은 몇 초마다 다시 붙어요).",
        ext_no_token: "확장에 연결 암호가 없어요. [연결 암호 복사]를 눌러 확장 옵션에 붙여 넣거나, 설치 도우미로 다시 설치하세요.",
        ext_bad_token: "확장의 연결 암호가 이 앱과 달라요. 설치 도우미를 다시 눌러 폴더를 갱신하거나 [연결 암호 복사] 후 확장 옵션에 붙여 넣으세요.",
      };
      const why = !st.bridge_ok || st.extension_connected || st.dedicated === "running" || st.dedicated === "starting" ? "" : (WHY[st.why] || "");
      // 전용 창을 못 연 구체적 이유(다음에 같은 문제가 나면 이 문장만 알려 주면 돼요)
      $("web-why").textContent = why + (why && st.dedicated === "failed" && st.dedicated_detail ? "\n이유: " + st.dedicated_detail : "");
      $("web-last").textContent = st.last || "";
      $("web-ext-folder").textContent = st.ext_folder || "";
      const fb = $("web-fb");
      // 전용 창을 쓰는 동안(확장이 없어 자동으로 열었거나 직접 연 경우) 작은 안내를 보인다.
      fb.hidden = !(st.bridge_ok && st.enabled && (st.dedicated === "running" || st.dedicated === "starting" || st.dedicated === "no_browser" || st.dedicated === "failed"));
      fb.textContent = st.dedicated === "running" ? "🪟 전용 창으로 연결 중이에요" + (st.dedicated_browser ? " (" + st.dedicated_browser + ")" : "") + (st.extension_connected ? "" : " — 확장이 없어서 자동으로 열었어요") + (st.dedicated_mode === "headless" ? ". 창 없는 모드로 열렸어요(일반 창이 안 떠서 자동으로 바꿨어요). 화면 사진은 폰에서 볼 수 있지만 창을 보일 수는 없어요." : ". 이 창은 평소 화면 밖에 있어요. 로그인이 필요한 사이트는 [전용 창 보이기]로 창을 가져와 한 번 로그인하세요.") + (st.dedicated_profile_changed ? "\n⚠ 새 프로필로 바뀌어 사이트에 다시 로그인해야 해요." : "") : st.dedicated === "starting" ? "전용 창을 여는 중이에요" + (st.dedicated_step ? " (" + st.dedicated_step + "단계)" : "") + "…" + (st.dedicated_detail ? " " + st.dedicated_detail : "") + " 너무 오래 걸리면 [전용 창 닫기]로 멈출 수 있어요." : st.dedicated === "no_browser" ? "전용 창을 열 크롬·엣지를 찾지 못했어요. 크롬이나 엣지를 설치해 주세요." : "전용 창을 열지 못했어요. 앱이 새 프로필·다른 브라우저·창 없는 모드까지 자동으로 시도했어요. 크롬·엣지를 모두 닫고 [전용 창 열기]를 다시 눌러 보세요." + (st.dedicated_detail ? "\n이유: " + st.dedicated_detail : "");
      $("web-cdp-start").disabled = !st.enabled || st.dedicated === "running" || st.dedicated === "starting";
      // 스위치가 꺼져서 눌러지지 않는 단추의 이유를 보인다(오류 메시지가 있으면 그것을 우선).
      if (!st.enabled) { $("web-cdp-start").title = "위의 '폰이 웹 페이지 조작 허용' 스위치를 먼저 켜야 열 수 있어요."; if (!$("web-cdp-msg").dataset.err) $("web-cdp-msg").textContent = "전용 창은 위의 ‘폰이 웹 페이지 조작 허용’ 스위치를 켠 뒤에 열 수 있어요."; }
      else { $("web-cdp-start").title = ""; if (!$("web-cdp-msg").dataset.err) $("web-cdp-msg").textContent = ""; }
      $("web-cdp-stop").disabled = st.dedicated !== "running" && st.dedicated !== "starting";
      $("web-line").textContent = !st.bridge_ok ? "" : (st.enabled ? "웹 조작: " : "웹 조작(허용 꺼짐): ") + st.status_line;
    } catch (_) { $("web-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("web-switch").addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두는 동안 내 폰은 브라우저에 로그인된 사이트(메일·은행 포함)도 조작하고 화면 사진을 볼 수 있어요.\n쓰지 않을 때는 꺼 두세요.\n\n켤까요?")) { e.target.checked = false; return; }
    clearCdpErr();
    try { await invoke("web_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshWeb();
  });
  // 전용 창 오류 문구: 스위치를 바꾸거나 일정 시간(12초)이 지나면 지운다(오류 표시가 영영 남아 안내를 가리지 않게).
  let cdpErrTimer = 0;
  function clearCdpErr() { clearTimeout(cdpErrTimer); const m = $("web-cdp-msg"); if (m.dataset.err) { m.dataset.err = ""; m.textContent = ""; } }
  function setCdpErr(err) {
    const m = $("web-cdp-msg");
    clearTimeout(cdpErrTimer);
    m.dataset.err = "1"; m.textContent = String(err);
    cdpErrTimer = setTimeout(() => { clearCdpErr(); refreshWeb(); }, 12000);
  }
  $("web-cdp-start").addEventListener("click", async () => { try { await invoke("web_cdp_start"); clearCdpErr(); } catch (err) { setCdpErr(err); } setTimeout(refreshWeb, 1500); });
  let cdpShown = false;
  $("web-cdp-show").addEventListener("click", async () => {
    try {
      await invoke("web_cdp_show", { visible: !cdpShown });
      cdpShown = await invoke("web_cdp_window_visible");
      $("web-cdp-show").textContent = cdpShown ? "전용 창 숨기기" : "전용 창 보이기";
    } catch (err) { setCdpErr(err); }
  });
  $("web-cdp-stop").addEventListener("click", async () => { clearCdpErr(); try { await invoke("web_cdp_stop"); } catch (_) {} refreshWeb(); });
  async function installHelper(b) {
    const m = $("web-install-msg");
    m.textContent = "확장 파일을 준비하는 중…";
    try { const dir = await invoke("web_install_helper", { browser: b }); m.textContent = "폴더를 열었어요: " + dir + " — 브라우저의 확장 관리 페이지에서 개발자 모드를 켜고 [압축해제된 확장 프로그램을 로드합니다]로 이 폴더를 골라 주세요."; }
    catch (err) { m.textContent = String(err); }
    refreshWeb();
  }
  $("web-install-edge").addEventListener("click", () => installHelper("edge"));
  $("web-install-chrome").addEventListener("click", () => installHelper("chrome"));
  $("web-token-copy2").addEventListener("click", async () => {
    const m = $("web-install-msg");
    try { await navigator.clipboard.writeText(await invoke("web_token")); m.textContent = "연결 암호를 복사했어요. 확장 옵션 화면에 붙여 넣어 [저장]을 눌러 주세요."; }
    catch (_) { m.textContent = "자동 복사가 안 돼요. 아래 '설치하는 방법'을 펼쳐 암호를 직접 복사해 주세요."; }
  });
  async function loadWebToken() { try { $("web-token").value = await invoke("web_token"); } catch (_) {} }
  $("web-token-copy").addEventListener("click", async () => {
    const m = $("web-token-msg");
    try { await navigator.clipboard.writeText($("web-token").value); m.textContent = "복사했어요."; }
    catch (_) { $("web-token").type = "text"; $("web-token-show").textContent = "숨기기"; $("web-token").select(); m.textContent = "자동 복사가 안 돼요. 선택된 글자를 직접 복사(Ctrl+C)해 주세요."; }
  });
  $("web-token-show").addEventListener("click", () => {
    const t = $("web-token"), show = t.type === "password";
    t.type = show ? "text" : "password";
    $("web-token-show").textContent = show ? "숨기기" : "보기";
    $("web-token-show").setAttribute("aria-pressed", String(show));
  });
  $("web-token-new").addEventListener("click", async () => {
    const m = $("web-token-msg");
    try { $("web-token").value = await invoke("web_new_token"); m.textContent = "새 암호를 만들었어요. 확장 옵션에 다시 붙여 넣어 주세요."; }
    catch (e) { m.textContent = String(e); }
  });
  loadWebToken();
  refreshWeb();
  setInterval(refreshWeb, 2000);
  // ── 폰이 보낸 글·서명 그림 받기(빠른 전달) ──
  async function refreshQuick() {
    try {
      const st = await invoke("quick_state");
      const sw = $("quick-switch");
      sw.disabled = false; sw.checked = st.enabled;
      $("quick-state").textContent = st.enabled ? "켜짐" : "꺼짐";
      $("quick-os").textContent = st.clip_supported ? "" : "이 컴퓨터에서는 그림 파일 저장만 돼요(클립보드·커서 입력은 Windows 노트북만).";
      $("quick-last").textContent = st.last || "";
      const ps = $("quick-paste-switch");
      ps.disabled = !st.paste_supported; ps.checked = st.paste_enabled;
      $("quick-paste-state").textContent = !st.paste_supported ? "이 컴퓨터는 지원하지 않아요" : (st.paste_enabled ? "켜짐" : "꺼짐");
    } catch (_) { $("quick-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("quick-switch").addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두는 동안 내 폰은 노트북에서 지금 선택된 창에 글자를 입력할 수 있고, 클립보드를 바꿀 수 있어요.\n쓰지 않을 때는 꺼 두세요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("quick_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshQuick();
  });
  $("quick-paste-switch").addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두는 동안 내 폰은 3초 카운트다운(취소 가능) 뒤에 노트북에서 선택된 창에 붙여넣기(Ctrl+V)를 누를 수 있어요.\n쓰지 않을 때는 꺼 두세요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("quick_set_paste_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshQuick();
  });
  refreshQuick();
  setInterval(refreshQuick, 2000);
  // ── 대기 모드(배터리 아끼기) ──
  async function refreshStandby() {
    try {
      const st = await invoke("standby_state");
      const sw = $("standby-switch");
      if (document.activeElement !== sw) sw.checked = st.enabled;
      $("standby-state").textContent = st.label;
      $("standby-wol").textContent = st.mac
        ? "깨우기용 MAC 주소: " + st.mac + " (폰이 연결되면 폰에 저장돼요)"
        : "이 노트북의 MAC 주소를 읽지 못했어요. 폰이 깨우기를 시도할 수 없어요.";
    } catch (_) { $("standby-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("standby-switch").addEventListener("change", async (e) => {
    try { await invoke("standby_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshStandby();
  });
  refreshStandby();
  setInterval(() => { if (!document.hidden) refreshStandby(); }, 5000);
  // ── 소리 넘겨받기(노트북 소리를 폰으로) ──
  async function refreshAudio() {
    try {
      const st = await invoke("audio_state");
      const sw = $("audio-switch");
      sw.disabled = !st.supported; sw.checked = st.enabled;
      $("audio-state").textContent = !st.supported ? "이 컴퓨터에서는 쓸 수 없어요(Windows만 돼요)" : st.enabled ? "켜짐" : "꺼짐";
      const a = $("audio-active");
      a.hidden = !st.active;
      a.textContent = st.active ? (st.playing ? "폰으로 소리를 보내는 중이에요." : "폰에서 잠시 멈춰 있어요(전화·이어폰 빠짐 등).") + ` (보낸 조각 ${st.sent}개, 건너뛴 조각 ${st.dropped}개)` : "";
      $("audio-stop").hidden = !st.active;
      $("audio-last").textContent = st.last || "";
    } catch (_) { $("audio-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("audio-switch").addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두면, 폰에서 시작할 때 이 노트북에서 나는 소리(열려 있는 영상·음악·알림음)가 폰으로 전송돼요.\n쓰지 않을 때는 꺼 두세요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("audio_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshAudio();
  });
  $("audio-stop").addEventListener("click", async () => { try { await invoke("audio_stop"); } catch (_) {} refreshAudio(); });
  refreshAudio();
  setInterval(() => { if (!document.hidden) refreshAudio(); }, 1500);
  // ── 과제 안전 금고 ──
  async function refreshVault() {
    try {
      const st = await invoke("vault_state");
      const sw = $("vault-switch");
      sw.disabled = !st.folder; sw.checked = st.enabled && !!st.folder;
      $("vault-state").textContent = st.enabled && st.folder ? "켜짐" : "꺼짐";
      const p = $("vault-path");
      if (document.activeElement !== p && p.value !== st.folder && st.folder) p.value = st.folder;
      $("vault-info").textContent = !st.folder ? "지킬 폴더를 아직 고르지 않았어요."
        : !st.enabled ? "폴더: " + st.folder + " (꺼져 있어요)"
        : "폴더: " + st.folder + " · 지켜보는 파일 " + st.tracked + "개 · " + (st.phone_connected ? "폰과 연결됨" : "폰 연결 기다리는 중") + " · 폰에 알린 버전 " + st.offered + "개 · 복원 " + st.restored + "번" + (st.last ? " · " + st.last : "");
    } catch (_) { $("vault-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("vault-set").addEventListener("click", async () => {
    const m = $("vault-msg");
    try { await invoke("vault_set_root", { path: $("vault-path").value }); m.textContent = "폴더를 정했어요. 아래 스위치를 켜면 시작해요."; }
    catch (e) { m.textContent = String(e); }
    refreshVault();
  });
  $("vault-clear").addEventListener("click", async () => {
    if (!confirm("지킬 폴더 선택을 해제하고 과제 금고를 끌까요?\n(폴더의 파일은 지워지지 않고, 폰에 쌓인 버전도 그대로예요. 다시 쓰려면 폴더를 다시 정해야 해요.)")) return;
    try { await invoke("vault_clear_root"); $("vault-path").value = ""; $("vault-msg").textContent = "폴더 선택을 해제하고 금고를 껐어요(폰에 쌓인 버전은 그대로예요)."; } catch (e) { $("vault-msg").textContent = "폴더 선택을 해제하지 못했어요: " + String(e); }
    refreshVault();
  });
  $("vault-switch").addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두는 동안 내 폰 앱이 이 폴더의 작은 파일 내용을 받아 보관하고, 폰에서 요청하면 이 폴더의 '복원본'에 새 파일을 만들 수 있어요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("vault_set_enabled", { enabled: e.target.checked }); $("vault-msg").textContent = ""; } catch (err) { $("vault-msg").textContent = String(err); e.target.checked = false; }
    refreshVault();
  });
  refreshVault();
  setInterval(refreshVault, 2000);
  // ── 노트북 키보드·마우스로 폰 조작(통합 입력) ──
  const UNI_PHASE = { idle: "", starting: "폰의 허용을 기다리는 중이에요…", armed: "● 준비됨 — 마우스를 화면 가장자리로 밀면 폰으로 넘어가요.", grabbing: "● 지금 폰을 조작 중이에요 — 키보드·마우스가 폰으로 가요." };
  async function refreshUni() {
    try {
      const st = await invoke("uni_state");
      const sw = $("uni-switch");
      const busy = st.phase !== "idle";
      sw.disabled = !st.supported; sw.checked = st.enabled;
      $("uni-state").textContent = !st.supported ? "이 컴퓨터에서는 쓸 수 없어요(Windows만)" : st.enabled ? "켜짐" : "꺼짐";
      $("uni-chord").textContent = st.emergency;
      const sel = $("uni-peer");
      const cur = sel.value;
      if (!busy) {
        sel.innerHTML = "";
        for (const p of st.peers) { const o = document.createElement("option"); o.value = p.device_id; o.textContent = p.name; sel.appendChild(o); }
        if (cur && st.peers.some((p) => p.device_id === cur)) sel.value = cur;
        if (document.activeElement !== $("uni-side")) $("uni-side").value = st.side;
      }
      sel.disabled = busy || st.peers.length === 0 || !st.supported;
      $("uni-side").disabled = busy || !st.supported;
      $("uni-start").disabled = busy || !st.enabled || st.peers.length === 0 || !st.supported;
      $("uni-start").title = !st.enabled ? "먼저 위 스위치를 켜 주세요" : st.peers.length === 0 ? "같은 Wi-Fi로 연결된 폰이 없어요" : "";
      $("uni-stop").hidden = !busy;
      $("uni-phase").textContent = UNI_PHASE[st.phase] || "";
      let m = st.message || "";
      if (st.phone_sensitive) m = (m ? m + " " : "") + "폰의 비밀번호 칸이에요. 키 입력은 폰으로 보내지 않아요(폰에서 직접 입력해 주세요).";
      $("uni-msg").textContent = m;
    } catch (_) { $("uni-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("uni-switch").addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜면, 폰에서 허용한 뒤 노트북 키보드·마우스로 폰을 조작할 수 있어요.\n넘어가 있는 동안 노트북 키보드·마우스는 폰으로만 가요. 긴급 복귀: Ctrl+Alt+Shift+F12.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("uni_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshUni();
  });
  $("uni-start").addEventListener("click", async () => {
    try { await invoke("uni_start", { deviceId: $("uni-peer").value, side: $("uni-side").value }); $("uni-msg").textContent = ""; }
    catch (err) { $("uni-msg").textContent = String(err); }
    refreshUni();
  });
  $("uni-stop").addEventListener("click", async () => { try { await invoke("uni_stop"); } catch (_) {} refreshUni(); });
  refreshUni();
  setInterval(refreshUni, 1000);
  // ── 폰 알림 받기 ──
  async function refreshNotify() {
    try {
      const st = await invoke("notify_state");
      const sw = $("notify-switch");
      sw.disabled = false; sw.checked = st.enabled;
      $("notify-state").textContent = st.enabled ? `켜짐 · 지금까지 ${st.shown}건 받음` : "꺼짐";
    } catch (_) { $("notify-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("notify-switch").addEventListener("change", async (e) => {
    try { await invoke("notify_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    refreshNotify();
  });
  refreshNotify();
  setInterval(refreshNotify, 3000);
  // ── 받은 알림 목록: 닫기·빠른 답장 ──
  async function refreshNotifyItems() {
    const box = $("notify-items");
    if (!box || box.contains(document.activeElement) && document.activeElement.tagName === "INPUT") return;
    try {
      const v = await invoke("notify_items");
      box.textContent = "";
      for (const it of v.items) {
        const row = document.createElement("div");
        row.className = "note";
        const t = document.createElement("span");
        t.textContent = it.app_name + (it.title ? " · " + it.title : "") + (it.text ? " — " + it.text : "") + " ";
        const x = document.createElement("button");
        x.className = "secondary"; x.textContent = "닫기";
        x.addEventListener("click", async () => { try { await invoke("notify_dismiss", { deviceId: it.device_id, notifId: it.notif_id }); } catch (_) {} refreshNotifyItems(); });
        row.append(t, x);
        if (it.can_reply) {
          const inp = document.createElement("input");
          inp.type = "text"; inp.placeholder = "답장 쓰기"; inp.maxLength = 1000;
          const b = document.createElement("button");
          b.textContent = "보내기";
          b.addEventListener("click", async () => {
            try { await invoke("notify_reply", { deviceId: it.device_id, notifId: it.notif_id, text: inp.value }); inp.value = ""; $("notify-reply-msg").textContent = "답장을 보냈어요."; }
            catch (e) { $("notify-reply-msg").textContent = String(e); }
          });
          row.append(document.createElement("br"), inp, b);
        }
        box.appendChild(row);
      }
      if (v.last_reply) $("notify-reply-msg").textContent = v.last_reply;
    } catch (_) {}
  }
  refreshNotifyItems();
  setInterval(() => { if (!document.hidden) refreshNotifyItems(); }, 2000);
  // ── 노트북 -> 폰 화면 보기·조작 ──
  const VIEW_ERR = { busy: "이미 폰 화면을 보고 있어요.", busy_other: "폰이 지금 이 노트북 화면을 보고 있어요. 먼저 그걸 끝내 주세요.", not_connected: "폰이 연결돼 있지 않아요.", send_failed: "폰에 요청을 보내지 못했어요.", error: "시작하지 못했어요." };
  async function refreshViewer() {
    try {
      const peers = await invoke("viewer_peers");
      const box = $("viewer-peers");
      box.replaceChildren();
      if (!peers.length) { box.textContent = "같은 Wi-Fi로 연결된 폰이 없어요."; return; }
      peers.forEach((p) => {
        const b = document.createElement("button"); b.className = "secondary"; b.textContent = p.name + " 화면 열기";
        b.addEventListener("click", async () => {
          $("viewer-msg").textContent = "";
          try { await invoke("viewer_start", { deviceId: p.device_id }); } catch (e) { $("viewer-msg").textContent = VIEW_ERR[e] || String(e); }
        });
        box.appendChild(b);
      });
    } catch (_) { $("viewer-peers").textContent = "앱에서만 볼 수 있어요"; }
  }
  refreshViewer();
  setInterval(refreshViewer, 3000);
  // ── 노트북 -> 폰 가장자리 밀기 ──
  async function refreshEdge() {
    try {
      const st = await invoke("edge_state");
      const sw = $("edge-switch");
      sw.disabled = !st.supported;
      sw.checked = st.enabled && st.supported;
      $("edge-state").textContent = !st.supported ? "이 기능은 Windows에서만 돼요" : st.enabled ? "켜짐" : "꺼짐";
      $("edge-tab").textContent = !st.supported ? "" : !st.bridge_ok ? "확장과 연결할 포트를 열지 못했어요(다른 프로그램이 쓰는 중일 수 있어요)."
        : st.tab_host ? `확장 연결됨 · 지금 탭: ${st.tab_host}` : "확장 신호 없음: 확장을 설치하고 Chrome·Edge를 켜 주세요.";
      $("edge-last").textContent = st.last || "";
      const cs = $("edge-close-switch");
      cs.disabled = !st.supported;
      cs.checked = !!st.close_src && st.supported;
      $("edge-close-state").textContent = !st.supported ? "" : st.close_src ? (st.tab_host ? "켜짐" : "켜짐(확장이 연결돼야 닫혀요)") : "꺼짐";
    } catch (_) { $("edge-state").textContent = "앱에서만 볼 수 있어요"; }
  }
  $("edge-switch").addEventListener("change", async (e) => {
    try { await invoke("edge_set_enabled", { enabled: e.target.checked }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    refreshEdge();
  });
  $("edge-close-switch").addEventListener("change", async (e) => {
    try { await invoke("edge_set_close_src", { enabled: e.target.checked }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    refreshEdge();
  });
  $("handoff-openall-switch").addEventListener("change", async (e) => {
    e.target.disabled = true;
    try { await invoke("handoff_set_open_all", { enabled: e.target.checked }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    await refreshHandoff(true);
  });
  refreshEdge();
  setInterval(refreshEdge, 2000);
  $("handoff-switch").addEventListener("change", async (e) => {
    e.target.disabled = true;
    try { await invoke("handoff_set_enabled", { enabled: e.target.checked }); } catch (_) { /* 아래에서 실제 상태를 다시 읽는다 */ }
    await refreshHandoff(true);
  });
  refreshHandoff(true);
  setInterval(() => { if (!document.hidden) refreshHandoff(false); }, 1500);

  invoke("app_os").then((v) => { os = v; document.body.dataset.os = v; refreshLink(); }).catch(() => {});
  // 개발자 실험 화면은 dev-tools 빌드에서만 보인다(릴리스에는 명령 자체가 없다).
  invoke("dev_tools_enabled").then((on) => { $("exp").hidden = !on; }).catch(() => {});

  const root = document.documentElement;
  const saved = localStorage.getItem("lb-theme") || "dark";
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

// 탐색기 "폰으로 보내기" 스위치(처음엔 꺼짐, Windows만).
(function () {
  "use strict";
  const sw = document.getElementById("send-menu");
  const state = document.getElementById("send-menu-state");
  if (!sw || !window.__TAURI__) return;
  const invoke = (cmd, args) => window.__TAURI__.core.invoke(cmd, args);
  async function refresh() {
    let s;
    try { s = await invoke("send_menu_state"); } catch (_) { sw.disabled = true; return; }
    sw.disabled = !s.supported;
    sw.checked = s.supported && s.enabled;
    state.textContent = sw.checked ? "켜짐" : "꺼짐";
  }
  sw.addEventListener("change", async () => {
    try { await invoke("send_menu_set_enabled", { enabled: sw.checked }); } catch (err) { lbSwitchFail(sw, err); return; }
    refresh();
  });
  refresh();
})();
