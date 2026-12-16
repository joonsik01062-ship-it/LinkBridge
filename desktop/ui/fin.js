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
    el("label", {}, [mOn, " 폰이 동작 묶음을 실행하도록 허용"]),
    el("p", { className: "note" }, ["등록 프로그램(한 줄에 '이름 = .exe 전체 경로'):"]),
    mProgs, mSave, mStop, mMsg,
  ]);
  card.after(mCard);
  mOn.addEventListener("change", async () => { try { await invoke("fin_macro_set_enabled", { enabled: mOn.checked }); } catch (_) {} });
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
})();
