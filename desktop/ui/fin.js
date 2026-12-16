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
})();
