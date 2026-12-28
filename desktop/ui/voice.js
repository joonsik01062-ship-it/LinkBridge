// '말로 조작 허용' 카드(처음엔 꺼짐, Windows만). [조종 허용] 탭의 명령 카드 바로 뒤에 이 파일이 만든다.
(function () {
  "use strict";
  const after = document.getElementById("cmd-card");
  if (!after) return;
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const mk = (tag, cls, text) => { const e = document.createElement(tag); if (cls) e.className = cls; if (text) e.textContent = text; return e; };

  const card = mk("div", "card"); card.id = "voice-card";
  const sw = mk("input"); sw.type = "checkbox"; sw.id = "voice-switch"; sw.disabled = true; sw.setAttribute("role", "switch");
  const state = mk("span", "note");
  const label = mk("label", "switch-row");
  const text = mk("span", "switch-label");
  text.append(mk("b", null, "말로 조작 허용"), " ", state);
  label.append(sw, text);
  const tip = mk("p", "note", "묻지 않고 바로 해요. 잠금 화면·관리자 창·비밀번호 칸·명령 창(터미널)은 건드리지 않고, 말한 글은 남기지 않아요.");
  card.append(mk("h3", null, "말로 조작"), label, tip);
  after.after(card);

  async function refresh() {
    let s;
    try { s = await invoke("voice_state"); } catch (_) { sw.disabled = true; state.textContent = "앱에서만 볼 수 있어요"; return; }
    sw.disabled = !s.supported;
    sw.checked = s.supported && s.enabled;
    state.textContent = !s.supported ? "Windows에서만 쓸 수 있어요" : s.enabled ? "켜짐" : "꺼짐";
  }
  sw.addEventListener("change", async () => {
    try { await invoke("voice_set_enabled", { enabled: sw.checked }); } catch (err) { lbSwitchFail(sw, err); return; }
    refresh();
  });
  refresh();
})();
