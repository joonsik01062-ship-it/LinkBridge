// '폰 사진' 카드. 불러오기를 눌러야 폰에 묻는다. '복사한 글' 카드 뒤에 이 파일이 만든다.
(function () {
  "use strict";
  const after = document.getElementById("clip-card") || document.getElementById("voice-card") || document.getElementById("cmd-card");
  if (!after) return;
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("앱에서만 볼 수 있어요");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const ask = (op, page, ids) => invoke("media_ask", { op, page: page || 0, ids: ids || [] });
  const mk = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text) e.textContent = text; return e; };

  const card = mk("div", "card"); card.id = "media-card";
  const tip = mk("p", "note", "폰의 최근 사진·영상을 보고 골라 가져와요. 폰에서 '노트북에서 내 사진 보기'를, 노트북에서 '빠른 전달 받기'를 켜야 해요. 가져온 것은 다운로드\\LinkBridge에 저장돼요.");
  const load = mk("button", null, "불러오기"); load.type = "button";
  const more = mk("button", null, "더 보기"); more.type = "button"; more.hidden = true;
  const get = mk("button", null, "고른 것 가져오기"); get.type = "button"; get.hidden = true;
  const state = mk("p", "note"); state.setAttribute("role", "status");
  const grid = mk("div");
  grid.style.cssText = "display:grid;grid-template-columns:repeat(auto-fill,minmax(110px,1fr));gap:8px;margin:8px 0";
  const row = mk("div"); row.style.cssText = "display:flex;gap:8px;flex-wrap:wrap";
  row.append(load, more, get);
  card.append(mk("h3", null, "폰 사진"), tip, grid, row, state);
  after.after(card);

  const picked = new Set();
  let page = 0, round = 0, busy = false;

  function count() {
    get.hidden = !grid.children.length;
    get.disabled = busy || !picked.size;
    get.textContent = picked.size ? "고른 " + picked.size + "개 가져오기" : "고른 것 가져오기";
  }

  function tile(item) {
    const b = mk("button"); b.type = "button"; b.setAttribute("aria-pressed", "false");
    b.style.cssText = "padding:4px;border:3px solid transparent;min-height:118px;overflow:hidden;display:flex;flex-direction:column;align-items:center;gap:2px";
    const img = mk("img"); img.alt = ""; img.style.cssText = "width:100%;height:90px;object-fit:cover";
    const video = item.id.startsWith("v");
    b.append(img, mk("span", "note", (video ? "▶ 영상 · " : "") + new Date(item.date * 1000).toLocaleDateString("ko-KR")));
    b.title = item.name;
    b.setAttribute("aria-label", (video ? "영상 " : "사진 ") + item.name);
    b.addEventListener("click", () => {
      if (picked.has(item.id)) picked.delete(item.id);
      else if (picked.size >= 20) { state.textContent = "한 번에 20개까지 고를 수 있어요."; return; }
      else picked.add(item.id);
      const on = picked.has(item.id);
      b.style.borderColor = on ? "#2f81f7" : "transparent";
      b.setAttribute("aria-pressed", String(on));
      count();
    });
    grid.append(b);
    return { id: item.id, img };
  }

  async function show(p) {
    const mine = p === 0 ? ++round : round;
    load.disabled = more.disabled = true;
    state.textContent = "폰에 묻는 중…";
    try {
      const r = await ask("list", p);
      if (mine !== round) return;
      if (p === 0) { grid.replaceChildren(); picked.clear(); }
      page = p;
      const made = r.items.map(tile);
      more.hidden = !r.more;
      state.textContent = !grid.children.length ? "보여 줄 사진이 없어요." : r.partial ? "폰에서 고른 사진만 보여요." : "";
      count();
      load.disabled = more.disabled = false;
      for (const t of made) {
        if (mine !== round) return;
        try { t.img.src = "data:image/jpeg;base64," + (await ask("thumb", 0, [t.id])).jpeg; } catch (_) { t.img.alt = "미리보기 없음"; }
      }
    } catch (e) {
      if (mine === round) { state.textContent = String(e); load.disabled = more.disabled = false; }
    }
  }

  load.addEventListener("click", () => show(0));
  more.addEventListener("click", () => show(page + 1));
  get.addEventListener("click", async () => {
    const ids = Array.from(picked);
    busy = true; count();
    state.textContent = "가져오는 중… 큰 영상은 오래 걸려요.";
    try {
      const r = await ask("send", 0, ids);
      state.textContent = r.sent + "개를 다운로드\\LinkBridge에 저장했어요.";
    } catch (e) { state.textContent = String(e); }
    busy = false; count();
  });
})();
