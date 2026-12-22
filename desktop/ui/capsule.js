// 작업 바통·작업 타임캡슐·동작 녹화의 노트북 쪽 허용 카드(제작팀 D). 창 제목·사이트 주소를 읽는 기능이라 기본 꺼짐.
// 카드는 [도구 허용] 화면 끝에 이 파일이 만든다(index.html을 건드리지 않는다).
(function () {
  "use strict";
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const host = document.getElementById("transfers");
  if (!host) return;
  const mk = (tag, cls, id) => { const e = document.createElement(tag); if (cls) e.className = cls; if (id) e.id = id; return e; };

  const card = mk("div", "card", "capsule-card");
  const h = mk("h3"); h.textContent = "작업 바통·타임캡슐·동작 녹화 (창·사이트 읽기)";
  const intro = mk("p", "note");
  intro.textContent = "폰 [도구] 탭 > 자동화에서 지금 열린 창 제목과 사이트 주소를 모아 보여 주고(작업 바통), 이름을 붙여 저장했다가 다음에 다시 열어 주는(타임캡슐·동작 녹화) 기능이에요. 노트북에서 창 제목과 브라우저 확장이 알려 준 주소를 읽어요. 같은 Wi-Fi로 직접 연결된 내 폰에만 보내고 인터넷으로는 나가지 않아요. 처음에는 꺼져 있어요.";
  const osNote = mk("p", "note warn"); osNote.hidden = true;
  osNote.textContent = "이 컴퓨터에서는 쓸 수 없어요. 창 목록 읽기와 창 위치 맞추기는 Windows만 지원해요(맥·리눅스는 아직 없어요).";
  const label = mk("label", "switch-row");
  const input = mk("input", null, "capsule-enable"); input.type = "checkbox"; input.setAttribute("role", "switch"); input.disabled = true;
  const span = mk("span", "switch-label"); const b = mk("b"); b.textContent = "폰이 창 제목·사이트 주소를 읽고 저장하도록 허용";
  const st = mk("span", "note"); span.append(b, " ", st); label.append(input, span);
  const how = mk("p", "note");
  how.textContent = "저장한 묶음을 복원할 때: 사이트는 새 탭으로 다시 열고, 창은 이미 열려 있으면 위치만 맞춰요. 프로그램을 새로 실행하지는 않아요. 화면(모니터)이 다르거나 창을 못 찾으면 멈추고 폰에 물어봐요.";
  const exLabel = mk("p", "note"); exLabel.style.marginBottom = "2px";
  const exB = mk("b"); exB.textContent = "제외할 앱(실행 파일 이름, 쉼표로 구분)";
  exLabel.appendChild(exB);
  const exRow = mk("div", "row");
  const ex = mk("input", null, "capsule-exclude"); ex.size = 40; ex.placeholder = "예: keepass.exe, kakaotalk.exe";
  const exBtn = mk("button", "secondary", "capsule-exclude-save"); exBtn.textContent = "저장";
  exRow.append(ex, exBtn);
  const exNote = mk("p", "note");
  exNote.textContent = "여기 적은 앱의 창과 (브라우저를 적으면) 그 브라우저의 사이트 주소는 폰에 보이지도, 저장되지도 않아요. 비밀번호 관리자는 처음부터 들어 있어요.";
  const stat = mk("p", "note", "capsule-status"); stat.setAttribute("role", "status");
  const stopBtn = mk("button", "secondary", "capsule-stop"); stopBtn.textContent = "복원 정지"; stopBtn.hidden = true;
  const cBox = mk("div", "handoff-card", "capsule-confirm"); cBox.hidden = true; cBox.setAttribute("role", "alertdialog");
  const cTitle = mk("div", "hd"); const cList = mk("ul"); cList.style.cssText = "max-height:30vh;overflow:auto;word-break:break-all;margin:6px 0";
  const cYes = mk("button", null, "capsule-confirm-yes"); cYes.textContent = "열기";
  const cNo = mk("button", "secondary", "capsule-confirm-no"); cNo.textContent = "열지 않기";
  cBox.append(cTitle, cList, cYes, " ", cNo);
  card.append(h, intro, osNote, label, how, exLabel, exRow, exNote, stat, cBox, stopBtn);
  const tail = host.querySelector(":scope > p.note:last-child");
  if (tail) host.insertBefore(card, tail); else host.appendChild(card);

  let editing = false;
  ex.addEventListener("focus", () => { editing = true; });
  ex.addEventListener("blur", () => { editing = false; });
  input.addEventListener("change", async () => {
    if (input.checked && !confirm("이 기능을 켜면 폰이 요청할 때 이 노트북에서 열려 있는 창의 제목과 브라우저 사이트 주소(확장 프로그램이 연결된 경우)를 읽어요.\n\n- 창 제목에 문서 이름 같은 개인 정보가 들어 있을 수 있어요.\n- 같은 Wi-Fi로 직접 연결된 내 폰에만 가고, 인터넷으로는 나가지 않아요.\n- 제외한 앱은 읽은 결과에서 빼요.\n- 저장한 묶음은 이 노트북의 앱 데이터 폴더에 남아요(끄면 폰 요청은 막히지만 저장된 묶음은 남아요).\n\n켤까요?")) { input.checked = false; return; }
    try { await invoke("capsule_set_enabled", { enabled: input.checked }); } catch (err) { lbSwitchFail(input, err); }
    refresh();
  });
  exBtn.addEventListener("click", async () => {
    try { const l = await invoke("capsule_set_exclude", { text: ex.value }); ex.value = l.join(", "); } catch (_) {}
    editing = false; refresh();
  });
  const answer = async (allow) => { try { await invoke("capsule_confirm", { allow }); } catch (_) {} refresh(); };
  cYes.addEventListener("click", () => answer(true));
  cNo.addEventListener("click", () => answer(false));
  stopBtn.addEventListener("click", async () => { try { await invoke("capsule_stop"); } catch (_) {} refresh(); });

  async function refresh() {
    let s;
    try { s = await invoke("capsule_state"); } catch (_) { input.disabled = true; st.textContent = "앱에서만 볼 수 있어요"; return; }
    osNote.hidden = s.supported;
    input.disabled = !s.supported; input.checked = !!s.enabled && s.supported;
    st.textContent = !s.supported ? "이 컴퓨터에서는 쓸 수 없어요" : s.enabled ? "켜짐" : "꺼짐";
    if (!editing) ex.value = s.exclude.join(", ");
    stat.textContent = s.running ? "복원 중: " + s.running : s.supported && s.enabled ? "저장된 묶음 " + s.count + "개" : "";
    stopBtn.hidden = !s.running;
    if (s.confirm) {
      if (cBox.dataset.name !== s.confirm.name + s.confirm.urls.length) {
        cBox.dataset.name = s.confirm.name + s.confirm.urls.length;
        cTitle.textContent = `폰이 '${s.confirm.name}' 묶음을 복원하려고 해요. 이 노트북에서 사이트 ${s.confirm.urls.length}개를 새 탭으로 열까요?`;
        cList.replaceChildren(...s.confirm.urls.map((u) => { const li = document.createElement("li"); li.textContent = u; return li; }));
      }
      cBox.hidden = false;
    } else { cBox.hidden = true; cBox.dataset.name = ""; }
  }
  refresh();
  setInterval(refresh, 1500);
})();
