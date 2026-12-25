// 완성 라운드(제작팀 R): "폰으로 파일 보내기"(끌어다 놓기·경로 입력). 규격 2.30. 노트북 화면 안에서만 동작한다.
(function () {
  "use strict";
  const T = window.__TAURI__;
  if (!T) return;
  const invoke = (c, a) => T.core.invoke(c, a);
  const anchor = document.getElementById("quick-card");
  if (!anchor) return;
  const el = (tag, props, kids) => {
    const e = document.createElement(tag);
    Object.assign(e, props || {});
    (kids || []).forEach((k) => e.appendChild(typeof k === "string" ? document.createTextNode(k) : k));
    return e;
  };
  const msg = el("p", { className: "note", role: "status" });
  const drop = el("div", { className: "note", id: "fin-drop" }, ["여기에 파일을 끌어다 놓으면 폰에 '받을래요?' 하고 물어봐요."]);
  drop.style.cssText = "border:2px dashed var(--bd);border-radius:12px;padding:18px;text-align:center;margin:8px 0";
  const path = el("input", { type: "text", id: "fin-path", placeholder: "또는 파일 경로를 붙여 넣기" });
  path.style.cssText = "width:100%;box-sizing:border-box;margin:6px 0";
  const send = el("button", { className: "secondary", textContent: "폰으로 보내기" });
  const card = el("div", { className: "card", id: "fin-push-card" }, [
    el("h3", {}, ["폰으로 파일 보내기 (큰 파일 포함, 2 GB까지)"]),
    el("p", { className: "note" }, ["폰이 <받기>를 눌러야 전송이 시작돼요. 폰의 다운로드\\LinkBridge 폴더에 새 파일로 저장돼요. 위의 '폰이 보낸 글·그림 받기' 스위치가 켜져 있어야 해요. 실행 파일·스크립트는 보내지 않아요."]),
    drop, path, send, msg,
  ]);
  anchor.after(card);
  async function push(paths) {
    try { msg.textContent = await invoke("fin_push_files", { paths }); }
    catch (e) { msg.textContent = typeof e === "string" ? e : "보내지 못했어요."; }
  }
  send.addEventListener("click", () => { const p = path.value.trim().replace(/^"|"$/g, ""); if (p) push([p]); });
  async function refresh() {
    try {
      const st = await invoke("fin_big_state");
      if (st.receiving) msg.textContent = "받는 중: " + st.receiving[0] + " (" + Math.floor((st.receiving[1] * 100) / Math.max(1, st.receiving[2])) + "%)";
      else if (st.last && !msg.dataset.keep) msg.textContent = st.last;
      send.disabled = !st.phone_connected;
    } catch (_) {}
  }
  setInterval(refresh, 2000); refresh();
  try {
    T.webview.getCurrentWebview().onDragDropEvent((ev) => {
      const p = ev.payload;
      if (p.type === "over") drop.style.borderColor = "var(--acc)";
      else if (p.type === "drop") { drop.style.borderColor = ""; if (p.paths && p.paths.length) push(p.paths.slice(0, 4)); }
      else drop.style.borderColor = "";
    });
  } catch (_) { msg.textContent = "끌어다 놓기를 쓸 수 없어요. 경로를 붙여 넣어 주세요."; }

  // ── 폰의 동작 묶음 실행(규격 2.33): 스위치(기본 꺼짐)·등록 프로그램·비상 정지 ──
  const mMsg = el("p", { className: "note", role: "status" });
  const mOn = el("input", { type: "checkbox", id: "fin-macro-on" });
  const mProgs = el("textarea", { id: "fin-macro-progs", rows: 3, placeholder: "메모장 = C:\\Windows\\notepad.exe" });
  mProgs.style.cssText = "width:100%;box-sizing:border-box;margin:6px 0";
  const mSave = el("button", { className: "secondary", textContent: "등록 프로그램 저장" });
  const mStop = el("button", { className: "secondary", textContent: "비상 정지" });
  const mCard = el("div", { className: "card", id: "fin-macro-card" }, [
    el("h3", {}, ["폰의 동작 묶음 실행"]),
    el("p", { className: "note" }, ["폰이 정한 안전한 단계(사이트 열기·등록한 프로그램 실행·창 위치·허용된 단축키·기다리기)만 실행해요. 키 입력을 기록하지 않고, 아래에 등록한 프로그램만 실행돼요. 기본은 꺼짐이고, 앱을 다시 켜면 꺼져요."]),
    el("label", { className: "switch-row" }, [mOn, el("span", { className: "switch-label" }, [el("b", { textContent: "폰이 동작 묶음을 실행하도록 허용" })])]),
    el("p", { className: "note" }, ["등록 프로그램(한 줄에 '이름 = .exe 전체 경로'):"]),
    mProgs, mSave, mStop, mMsg,
  ]);
  card.after(mCard);
  mOn.addEventListener("change", async () => { try { await invoke("fin_macro_set_enabled", { enabled: mOn.checked }); } catch (err) { lbSwitchFail(mOn, err); } });
  mStop.addEventListener("click", async () => { try { await invoke("fin_macro_stop"); mMsg.textContent = "멈췄어요."; } catch (_) {} });
  mSave.addEventListener("click", async () => {
    try { await invoke("fin_macro_set_programs", { text: mProgs.value }); mMsg.textContent = "저장했어요."; }
    catch (e) { mMsg.textContent = typeof e === "string" ? e : "저장하지 못했어요."; }
  });
  let mInit = false;
  async function mRefresh() {
    try {
      const st = await invoke("fin_macro_state");
      if (document.activeElement !== mOn) mOn.checked = !!st.enabled;
      if (!mInit || document.activeElement !== mProgs) { if (!mInit) mProgs.value = st.programs_text || ""; mInit = true; }
      mOn.disabled = !st.supported;
      if (!st.supported) mMsg.textContent = "이 컴퓨터에서는 쓸 수 없어요(Windows만).";
      else if (st.running) mMsg.textContent = "실행 중: " + st.running;
      else if (st.last) mMsg.textContent = st.last;
    } catch (_) {}
  }
  setInterval(mRefresh, 2000); mRefresh();

  // ── 잊은 파일 소환(규격 2.35): 스위치(기본 꺼짐)·허용 폴더·폰 등록 창·감사 기록 ──
  const sMsg = el("p", { className: "note", role: "status" });
  const sOn = el("input", { type: "checkbox", id: "fin-summon-on" });
  const sRoots = el("textarea", { id: "fin-summon-roots", rows: 3, placeholder: "C:\\Users\\me\\Documents\\업무" });
  sRoots.style.cssText = "width:100%;box-sizing:border-box;margin:6px 0";
  const sSave = el("button", { className: "secondary", textContent: "허용 폴더 저장" });
  const sEnroll = el("button", { className: "secondary", textContent: "지문 폰 등록 시작(2분)" });
  const sKeys = el("div", { className: "note" });
  const sAudit = el("pre", { className: "note" });
  sAudit.style.cssText = "max-height:140px;overflow:auto;white-space:pre-wrap;font-size:12px";
  const sCard = el("div", { className: "card", id: "fin-summon-card" }, [
    el("h3", {}, ["밖에서 파일 찾아 받기 (잊은 파일 소환)"]),
    el("p", { className: "note" }, ["밖에서 폰으로 아래 허용 폴더 안의 파일 이름을 찾고, 2 MB 이하 파일 하나를 받을 수 있어요. 요청마다 폰에서 지문 확인이 필요하고, 허용 폴더 밖·실행 파일·숨김 파일은 절대 보내지 않아요. 기본은 꺼짐이에요."]),
    el("label", { className: "switch-row" }, [sOn, el("span", { className: "switch-label" }, [el("b", { textContent: "잊은 파일 소환 허용" })])]),
    el("p", { className: "note" }, ["허용 폴더(한 줄에 하나, 구체적인 폴더만):"]),
    sRoots, sSave,
    el("p", { className: "note" }, ["지문 폰 등록: 버튼을 누른 뒤 2분 안에 폰 앱에서 [이 폰 등록]을 눌러요(지문 키를 폰이 만들어 공개 키만 보내요)."]),
    sEnroll, sKeys, el("p", { className: "note" }, ["감사 기록(최근, 파일 내용은 기록하지 않아요):"]), sAudit, sMsg,
  ]);
  mCard.after(sCard);
  sOn.addEventListener("change", async () => { try { await invoke("fin_summon_set_enabled", { enabled: sOn.checked }); } catch (err) { lbSwitchFail(sOn, err); } });
  sSave.addEventListener("click", async () => {
    try { const r = await invoke("fin_summon_set_roots", { text: sRoots.value }); sMsg.textContent = "허용 폴더 " + r.length + "개를 저장했어요."; }
    catch (e) { sMsg.textContent = typeof e === "string" ? e : "저장하지 못했어요."; }
  });
  sEnroll.addEventListener("click", async () => {
    try { await invoke("fin_summon_open_enroll"); sMsg.textContent = "2분 동안 폰의 등록을 받아요."; }
    catch (e) { sMsg.textContent = typeof e === "string" ? e : "열지 못했어요."; }
  });
  let sInit = false;
  async function sRefresh() {
    try {
      const st = await invoke("fin_summon_state");
      if (document.activeElement !== sOn) sOn.checked = !!st.enabled;
      if (!sInit) { sRoots.value = st.roots_text || ""; sInit = true; }
      sEnroll.textContent = st.enroll_secs_left > 0 ? "지문 폰 등록 받는 중 (" + st.enroll_secs_left + "초)" : "지문 폰 등록 시작(2분)";
      sKeys.textContent = "";
      (st.keys || []).forEach((k) => {
        const b = el("button", { className: "secondary", textContent: "삭제" });
        b.addEventListener("click", async () => { try { await invoke("fin_summon_revoke", { device: k[0] }); } catch (_) {} sRefresh(); });
        sKeys.appendChild(el("div", {}, ["등록된 폰: " + (k[1] || k[0].slice(0, 8)) + " ", b]));
      });
      if (!st.keys || !st.keys.length) sKeys.textContent = "등록된 폰이 없어요.";
      sAudit.textContent = (st.audit || []).map((l) => { const p = l.split("\t"); return new Date(Number(p[0])).toLocaleString() + "  " + p.slice(2).join(" "); }).join("\n");
    } catch (_) {}
  }
  setInterval(sRefresh, 2000); sRefresh();
})();
