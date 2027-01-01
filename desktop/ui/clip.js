// '복사한 글을 폰으로' 카드(처음엔 꺼짐, Windows만). '말로 조작' 카드 뒤에 이 파일이 만든다.
(function () {
  "use strict";
  const after = document.getElementById("voice-card") || document.getElementById("cmd-card");
  if (!after) return;
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const mk = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text) e.textContent = text; return e; };

  const card = mk("div", "card"); card.id = "clip-card";
  const sw = mk("input"); sw.type = "checkbox"; sw.id = "clip-switch"; sw.disabled = true; sw.setAttribute("role", "switch");
  const state = mk("span", "note");
  const label = mk("label", "switch-row");
  const text = mk("span", "switch-label");
  text.append(mk("b", null, "복사한 글을 폰으로 보내기"), " ", state);
  label.append(sw, text);
  const tip = mk("p", "note", "켜면 노트북에서 복사(Ctrl+C)한 글이 같은 Wi-Fi의 폰 클립보드에도 들어가요. 비밀번호 관리자가 숨김 표시를 한 글, 그림·파일, 아주 긴 글은 보내지 않아요. 직접 친 비밀번호를 복사하면 함께 가니 조심하세요.");
  const note = mk("p", "note"); note.setAttribute("role", "status");
  card.append(mk("h3", null, "복사한 글"), label, note, tip);
  after.after(card);

  async function refresh() {
    let s;
    try { s = await invoke("clip_push_state"); } catch (_) { sw.disabled = true; state.textContent = "앱에서만 볼 수 있어요"; return; }
    sw.disabled = !s.supported;
    sw.checked = s.supported && s.enabled;
    const msg = (sw.checked && s.note) || "";
    if (note.textContent !== msg) note.textContent = msg;
    state.textContent = !s.supported ? "Windows에서만 쓸 수 있어요" : s.enabled ? "켜짐" : "꺼짐";
  }
  sw.addEventListener("change", async () => {
    try { await invoke("clip_push_set_enabled", { enabled: sw.checked }); } catch (err) { lbSwitchFail(sw, err); return; }
    refresh();
  });
  refresh();
  setInterval(() => { if (card.offsetParent) refresh(); }, 1500);
})();
