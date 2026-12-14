// 폰의 "도구" 허용 카드(제작팀 B: 지킴이·끝나면 알림·진단·배터리·집중 모드·지문 열쇠). 모든 스위치는 기본 꺼짐.
// 카드는 [전송·조작] 화면 맨 끝에 이 파일이 만든다(다른 화면 파일과 충돌하지 않게).
(function () {
  "use strict";
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const host = document.getElementById("transfers");
  if (!host) return;

  const ROWS = [
    { k: "guard", win: true, t: "노트북 지킴이", d: "폰에서 켜면 마우스가 움직이거나 충전선이 빠질 때 폰에 경보를 보내고, 3초 안에 폰에서 취소하지 않으면 노트북을 잠가요. 끄는 것은 폰에서 해요(이 스위치를 끄면 지킴이도 꺼져요)." },
    { k: "watch", t: "끝나면 알림", d: "폰에서 고른 프로그램이 끝나거나 다운로드 폴더에 새 파일이 완성되면 폰에 알려요. (프로그램 감시는 Windows만, 다운로드 감시는 어디서나 돼요.)" },
    { k: "perf", win: true, t: "느린 노트북 진단", d: "CPU·메모리를 많이 쓰는 프로그램의 이름과 사용량을 폰에 보여 줘요(이름만 보내고 열린 내용은 보지 않아요)." },
    { k: "kill", win: true, t: "진단 목록에서 폰이 프로그램 닫기·종료 허용", d: "폰에서 확인한 뒤에만 실행돼요. 시스템 핵심 프로그램은 종료할 수 없어요. 저장하지 않은 작업이 사라질 수 있어요. 먼저 위의 진단도 켜야 해요.", confirm: "폰에서 내 노트북의 프로그램을 닫거나 강제로 끌 수 있게 돼요. 저장하지 않은 작업이 사라질 수 있어요.\n\n켤까요?" },
    { k: "power", win: true, t: "배터리 상태 알려 주기 (조건 예약)", d: "배터리 %와 충전 여부를 폰에 알려 줘요. 폰에서 '충전 80%면 알려 줘' 같은 조건을 정하면 폰이 알림을 띄워요." },
    { k: "rescue", win: true, t: "배터리 구조대", d: "배터리가 5% 아래로 떨어지면 복사해 둔 글(클립보드)과 열린 브라우저 주소를 폰으로 보내 폰에만 저장해요. 인터넷 중계로는 보내지 않아요.", confirm: "배터리가 5% 아래이고 충전선이 없으면, 지금 복사해 둔 글(복사한 비밀번호도 포함될 수 있어요)과 열린 브라우저 주소를 폰에 보내 저장해요. 폰이 연결돼 있어야 해요.\n\n켤까요?" },
    { k: "focus", t: "집중 모드", d: "폰을 엎어 두면 집중 모드가 켜지고 이 앱 안의 '폰 알림 보여 주기'가 멈춰요. 연결이 끊기거나 아래 [집중 모드 끝내기]를 누르면 바로 풀려요. (운영체제 자체의 알림은 끄지 않아요.)" },
    { k: "approve", t: "지문 열쇠", d: "이 앱이 폰에 승인 요청을 보내면 폰에서 지문으로 승인하거나 거절해요. 30초가 지나면 만료되고, 거절·취소하면 아무 일도 일어나지 않아요." },
  ];

  const card = document.createElement("div");
  card.className = "card";
  card.id = "toolsb-card";
  const h = document.createElement("h3");
  h.textContent = "폰의 도구 허용 (지킴이·상태)";
  card.appendChild(h);
  const intro = document.createElement("p");
  intro.className = "note";
  intro.textContent = "폰 앱의 [도구] 탭이 이 노트북에 시키는 일을 항목마다 허용해요. 모두 처음에는 꺼져 있고, 같은 Wi-Fi로 직접 연결된 내 폰만 쓸 수 있어요(인터넷 중계로는 안 돼요). 쓰지 않을 때는 꺼 두세요.";
  card.appendChild(intro);
  const osNote = document.createElement("p");
  osNote.className = "note warn";
  osNote.hidden = true;
  osNote.textContent = "이 컴퓨터에서는 Windows 전용 항목(지킴이·프로그램 감시·진단·배터리)을 쓸 수 없어요. 맥은 아직 지원하지 않아요.";
  card.appendChild(osNote);

  const sw = {};
  for (const r of ROWS) {
    const label = document.createElement("label");
    label.className = "switch-row";
    const input = document.createElement("input");
    input.type = "checkbox"; input.setAttribute("role", "switch"); input.disabled = true;
    input.id = "toolsb-" + r.k;
    const span = document.createElement("span");
    span.className = "switch-label";
    const b = document.createElement("b"); b.textContent = r.t;
    const st = document.createElement("span"); st.className = "note"; st.id = "toolsb-st-" + r.k;
    span.append(b, " ", st);
    label.append(input, span);
    const d = document.createElement("p");
    d.className = "note"; d.textContent = r.d; d.style.margin = "0 0 8px 56px";
    card.append(label, d);
    sw[r.k] = { input, st, r };
    input.addEventListener("change", async () => {
      if (input.checked && r.confirm && !confirm(r.confirm)) { input.checked = false; return; }
      try { await invoke("tools_b_set", { name: r.k, on: input.checked }); } catch (_) {}
      refresh();
    });
  }

  const status = document.createElement("div");
  status.id = "toolsb-status";
  const mk = (tag, cls, id) => { const e = document.createElement(tag); if (cls) e.className = cls; if (id) e.id = id; return e; };
  const guardLine = mk("p", "note", "toolsb-guard"); guardLine.setAttribute("role", "status");
  const watchLine = mk("p", "note", "toolsb-watch");
  const focusRow = mk("div", "row", "toolsb-focus"); focusRow.hidden = true;
  const focusText = mk("span", "note"); const focusBtn = mk("button", "secondary"); focusBtn.textContent = "집중 모드 끝내기";
  focusRow.append(focusText, focusBtn);
  const apprRow = mk("div", "row");
  const apprBtn = mk("button", "secondary", "toolsb-appr-test"); apprBtn.textContent = "승인 요청 시험 보내기";
  const apprMsg = mk("span", "note", "toolsb-appr-msg"); apprMsg.setAttribute("role", "status");
  apprRow.append(apprBtn, apprMsg);
  const apprList = mk("ul", "dev-list", "toolsb-appr-list");
  const logHead = mk("p", "note"); logHead.textContent = "최근 동작";
  logHead.style.marginBottom = "2px";
  const logList = mk("ul", "dev-list", "toolsb-log");
  status.append(guardLine, watchLine, focusRow, apprRow, apprList, logHead, logList);
  card.appendChild(status);
  const tail = host.querySelector(":scope > p.note:last-child");
  if (tail) host.insertBefore(card, tail); else host.appendChild(card);

  focusBtn.addEventListener("click", async () => { try { await invoke("tools_b_focus_end"); } catch (_) {} refresh(); });
  apprBtn.addEventListener("click", async () => {
    apprMsg.textContent = "";
    try { await invoke("tools_b_approval_test"); apprMsg.textContent = "폰에 보냈어요. 30초 안에 폰에서 지문으로 승인하거나 거절하세요."; }
    catch (e) { apprMsg.textContent = typeof e === "string" ? e : "보내지 못했어요."; }
    refresh();
  });

  const STATE_TEXT = { pending: "폰의 답을 기다리는 중", approved: "승인됐어요", denied: "거절됐어요", expired: "30초가 지나 만료됐어요", cancelled: "취소됐어요" };

  function fill(ul, items, render) {
    ul.textContent = "";
    for (const it of items) { const li = document.createElement("li"); render(li, it); ul.appendChild(li); }
  }

  async function refresh() {
    let s;
    try { s = await invoke("tools_b_state"); } catch (_) {
      for (const k in sw) { sw[k].input.disabled = true; sw[k].st.textContent = "앱에서만 볼 수 있어요"; }
      return;
    }
    osNote.hidden = s.supported;
    for (const k in sw) {
      const { input, st, r } = sw[k];
      const off = r.win && !s.supported;
      input.disabled = off; input.checked = !!s.allow[k] && !off;
      st.textContent = off ? "이 컴퓨터에서는 쓸 수 없어요" : s.allow[k] ? "켜짐" : "꺼짐";
    }
    guardLine.textContent = !s.allow.guard ? "" : s.guard_alarm ? "⚠ 지킴이 경보: " + s.guard_alarm + " (이번에 켠 뒤 " + s.guard_alarms + "번)" : s.guard_armed ? "🛡 지킴이가 켜져 있어요. 폰에서 해제해요." : "지킴이가 꺼져 있어요. 폰 [도구] 탭에서 켜요.";
    guardLine.className = "note" + (s.guard_alarm ? " warn" : "");
    watchLine.textContent = s.watches.length ? "감시 중: " + s.watches.join(", ") : "";
    focusRow.hidden = !s.focus_active;
    focusText.textContent = "폰이 집중 모드예요 (" + Math.floor(s.focus_secs / 60) + "분). 폰 알림 보여 주기를 멈추고 있어요.";
    apprBtn.disabled = !(s.allow.approve && s.phone_connected);
    apprBtn.title = !s.allow.approve ? "지문 열쇠 허용을 먼저 켜세요" : !s.phone_connected ? "연결된 폰이 없어요" : "";
    fill(apprList, s.approvals, (li, a) => {
      const d = document.createElement("div");
      const n = document.createElement("div"); n.className = "dn"; n.textContent = a.title;
      const m = document.createElement("div"); m.className = "dm";
      m.textContent = STATE_TEXT[a.state] + (a.state === "pending" ? " · 남은 시간 " + a.secs_left + "초" : "");
      d.append(n, m); li.appendChild(d);
      if (a.state === "pending") {
        const b = document.createElement("button"); b.className = "secondary"; b.textContent = "취소";
        b.addEventListener("click", async () => { try { await invoke("tools_b_approval_cancel", { id: a.id }); } catch (_) {} refresh(); });
        li.appendChild(b);
      }
    });
    fill(logList, s.log.slice(0, 8), (li, t) => { const d = document.createElement("div"); d.className = "dm"; d.textContent = t; li.appendChild(d); });
  }
  refresh();
  setInterval(refresh, 1500);
})();
