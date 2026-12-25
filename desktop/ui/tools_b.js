// 폰의 "도구" 허용 카드(제작팀 B: 지킴이·끝나면 알림·진단·배터리·집중 모드·지문으로 승인). 모든 스위치는 기본 꺼짐.
// 카드는 [도구 허용] 화면 맨 끝에 이 파일이 만든다(다른 화면 파일과 충돌하지 않게).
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
    { k: "kill", win: true, risk: "danger", t: "진단 목록에서 폰이 프로그램 닫기·종료 허용", d: "폰에서 확인한 뒤에만 실행돼요. 시스템 핵심 프로그램은 종료할 수 없어요. 저장하지 않은 작업이 사라질 수 있어요. 먼저 위의 진단도 켜야 해요.", confirm: "폰에서 내 노트북의 프로그램을 닫거나 강제로 끌 수 있게 돼요. 저장하지 않은 작업이 사라질 수 있어요.\n\n켤까요?" },
    { k: "power", win: true, t: "배터리 상태 알려 주기 (조건 예약)", d: "배터리 %와 충전 여부를 폰에 알려 줘요. 폰에서 '충전 80%면 알려 줘' 같은 조건을 정하면 폰이 알림을 띄워요." },
    { k: "rescue", win: true, risk: "caution", t: "배터리 구조대", d: "배터리가 5% 아래로 떨어지면 복사해 둔 글(클립보드)과 열린 브라우저 주소를 폰으로 보내 폰에만 저장해요. 인터넷 중계로는 보내지 않아요.", confirm: "배터리가 5% 아래이고 충전선이 없으면, 지금 복사해 둔 글(복사한 비밀번호도 포함될 수 있어요)과 열린 브라우저 주소를 폰에 보내 저장해요. 폰이 연결돼 있어야 해요.\n\n켤까요?" },
    { k: "sched", t: "조건 예약", d: "폰에서 정한 조건(배터리 %·충전선·CPU 사용률이 몇 분 이어짐·오늘 몇 시)이 맞으면 폰에 알려요. 노트북이 직접 재므로 폰 연결이 끊겨 있는 동안 맞은 것도 연결되면 한 번 알려요(최대 20개). 끄면 예약이 모두 지워져요." },
    { k: "focus", t: "집중 모드", d: "폰을 엎어 두면 집중 모드가 켜지고 이 앱 안의 '폰 알림 보여 주기'가 멈춰요. 연결이 끊기거나 아래 [집중 모드 끝내기]를 누르면 바로 풀려요." },
    { k: "focus_os", toast: true, t: "집중 중 노트북 알림 끄기", d: "집중 모드 동안 Windows의 알림(토스트) 설정을 끄고, 집중이 끝나거나 폰 신호가 30초 끊기거나 앱을 끄면 원래 값으로 되돌려요. 설정 앱의 알림 스위치와 같은 값(사용자 설정만)이라 바로 반영되지 않을 수 있어요. 위의 '집중 모드'도 켜져 있어야 해요. (맥은 지원하지 않아요.)", confirm: "집중 중에는 이 노트북(Windows)의 알림 설정을 끄고, 끝나면 원래대로 돌려놓아요.\n\n- 바로 반영되지 않을 수 있어요(Windows가 다시 읽을 때 적용돼요).\n- 앱이 갑자기 꺼져도 다음에 켤 때 원래대로 돌려놓아요.\n- 집중 중에 다른 알림(메신저·일정 등)도 모두 안 와요.\n\n켤까요?" },
    { k: "approve", t: "지문으로 승인", d: "이 앱이 폰에 승인 요청을 보내면 폰에서 지문으로 승인하거나 거절해요. 30초가 지나면 만료되고, 거절·취소하면 아무 일도 일어나지 않아요. 아래 '이 동작은 폰 지문 승인이 필요해요'를 쓰려면 이것도 켜야 해요." },
  ];

  // 한 줄 설명(스위치 바로 아래). 긴 설명은 각 항목의 [자세히]에 접어 둔다.
  const SHORT = {
    guard: "마우스가 움직이거나 충전선이 빠지면 폰에 경보를 보내요. 폰에서는 [노트북 도난 경보]예요.",
    watch: "프로그램이 끝나거나 다운로드가 완성되면 폰에 알려요.",
    perf: "무엇이 노트북을 느리게 하는지 폰에 보여 줘요.",
    kill: "진단 목록에서 폰이 프로그램을 닫게 허용해요(위험).",
    power: "배터리 %와 충전 여부를 폰에 알려 줘요.",
    rescue: "배터리 5% 미만이면 복사한 글·주소를 폰에 지켜 둬요. 폰에서는 [배터리 구조]예요.",
    sched: "폰이 정한 조건이 맞으면 폰에 알려요.",
    focus: "폰을 엎으면 이 앱의 폰 알림 표시를 멈춰요. 폰에서는 [엎으면 집중]이에요.",
    focus_os: "집중 중에는 Windows 알림 설정도 잠시 꺼요.",
    approve: "위험한 동작을 폰 지문으로 승인받아요.",
  };

  // 폰 지문 승인을 걸 수 있는 위험한 동작(각각 기본 꺼짐). 지문으로 승인이 꺼져 있으면 고른 동작은 실행되지 않는다(안전한 쪽).
  const NEEDS = [
    { k: "need_kill", t: "폰의 프로그램 종료 요청 실행 전", win: true },
    { k: "need_vault", t: "과제 금고 복원 실행 전" },
    { k: "need_uni", t: "통합 입력 시작 전" },
    { k: "need_quick", t: "폰이 보낸 서명·글 받기(붙여넣기 포함) 전" },
    { k: "need_guard_off", t: "노트북 지킴이 해제 전", win: true },
  ];
  const NEED_CONFIRM = "이 동작은 실행하기 전에 폰에 승인 요청이 가고, 30초 안에 폰에서 지문으로 승인해야만 실행돼요.\n\n- 폰이 연결돼 있지 않거나, 거절하거나, 30초가 지나면 실행되지 않아요.\n- '지문으로 승인' 허용이 꺼져 있어도 실행되지 않아요.\n- 한 번에 하나씩만 승인할 수 있어요.\n\n켤까요?";

  const card = document.createElement("div");
  card.className = "card";
  card.id = "toolsb-card";
  const h = document.createElement("h3");
  h.textContent = "폰 도구 허용 한눈에 보기";
  card.appendChild(h);
  const summaryLine = document.createElement("p");
  summaryLine.className = "note"; summaryLine.id = "toolsb-summary"; summaryLine.setAttribute("role", "status");
  summaryLine.textContent = "상태를 확인하는 중…";
  card.appendChild(summaryLine);
  const introBox = document.createElement("details");
  introBox.className = "more";
  const introSum = document.createElement("summary"); introSum.textContent = "이 카드 설명";
  const intro = document.createElement("p");
  intro.className = "note";
  intro.textContent = "폰 앱의 [도구] 탭이 이 노트북에 시키는 일을 항목마다 허용해요. 모두 처음에는 꺼져 있고, 같은 Wi-Fi로 직접 연결된 내 폰만 쓸 수 있어요(인터넷 중계로는 안 돼요). 쓰지 않는 항목은 꺼 두세요.";
  introBox.append(introSum, intro);
  card.appendChild(introBox);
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
    if (r.risk) input.dataset.risk = r.risk; // layout.js가 위험·개인정보 표시와 요약에 쓴다
    const span = document.createElement("span");
    span.className = "switch-label";
    const b = document.createElement("b"); b.textContent = r.t;
    const st = document.createElement("span"); st.className = "note"; st.id = "toolsb-st-" + r.k;
    span.append(b, " ", st);
    label.append(input, span);
    const sd = document.createElement("p");
    sd.className = "note row-desc"; sd.textContent = SHORT[r.k] || "";
    const more = document.createElement("details");
    more.className = "more row-more";
    const msum = document.createElement("summary"); msum.textContent = "자세히";
    const d = document.createElement("p");
    d.className = "note"; d.textContent = r.d;
    more.append(msum, d);
    card.append(label, sd, more);
    sw[r.k] = { input, st, r };
    input.addEventListener("change", async () => {
      if (input.checked && r.confirm && !confirm(r.confirm)) { input.checked = false; return; }
      try { await invoke("tools_b_set", { name: r.k, on: input.checked }); } catch (err) { lbSwitchFail(input, err); }
      refresh();
    });
  }

  const needsCard = document.createElement("div");
  needsCard.className = "card"; needsCard.id = "toolsb-needs-card";
  const needsH = document.createElement("h3"); needsH.textContent = "폰 지문 승인이 필요한 동작";
  needsCard.appendChild(needsH);
  const needHead = document.createElement("p");
  needHead.className = "note"; needHead.style.marginBottom = "2px";
  const needHeadB = document.createElement("b"); needHeadB.textContent = "이 동작은 폰 지문 승인이 필요해요";
  needHead.appendChild(needHeadB);
  needsCard.appendChild(needHead);
  const needWarn = document.createElement("p");
  needWarn.className = "note warn"; needWarn.hidden = true;
  needWarn.textContent = "'지문으로 승인'이 꺼져 있어서, 아래에서 고른 동작은 지금 실행되지 않아요.";
  needsCard.appendChild(needWarn);
  const nsw = {};
  for (const r of NEEDS) {
    const label = document.createElement("label");
    label.className = "switch-row";
    const input = document.createElement("input");
    input.type = "checkbox"; input.disabled = true; input.id = "toolsb-" + r.k;
    const span = document.createElement("span");
    span.className = "switch-label";
    span.textContent = r.t;
    label.append(input, span);
    needsCard.appendChild(label);
    nsw[r.k] = { input, r };
    input.addEventListener("change", async () => {
      if (input.checked && !confirm(NEED_CONFIRM)) { input.checked = false; return; }
      try { await invoke("tools_b_set", { name: r.k, on: input.checked }); } catch (err) { lbSwitchFail(input, err); }
      refresh();
    });
  }
  const needNote = document.createElement("p");
  needNote.className = "note";
  needNote.textContent = "노트북 로그인(운영체제 잠금 해제)은 지문으로 풀지 않아요. 로그인 화면은 운영체제가 지키는 영역이라 만들지 않았어요.";
  needsCard.appendChild(needNote);

  const status = document.createElement("div");
  status.id = "toolsb-status";
  const mk = (tag, cls, id) => { const e = document.createElement(tag); if (cls) e.className = cls; if (id) e.id = id; return e; };
  const guardLine = mk("p", "note", "toolsb-guard"); guardLine.setAttribute("role", "status");
  const watchLine = mk("p", "note", "toolsb-watch");
  const schedLine = mk("p", "note", "toolsb-sched");
  const osLine = mk("p", "note", "toolsb-osnotify");
  const focusRow = mk("div", "row", "toolsb-focus"); focusRow.hidden = true;
  const focusText = mk("span", "note"); const focusBtn = mk("button", "secondary"); focusBtn.textContent = "집중 모드 끝내기";
  focusRow.append(focusText, focusBtn);
  const apprRow = mk("div", "row");
  const apprBtn = mk("button", "secondary", "toolsb-appr-test"); apprBtn.textContent = "승인 요청 시험 보내기";
  const apprMsg = mk("span", "note", "toolsb-appr-msg"); apprMsg.setAttribute("role", "status");
  apprRow.append(apprBtn, apprMsg);
  const apprList = mk("ul", "dev-list", "toolsb-appr-list");
  const apprLogHead = mk("p", "note"); apprLogHead.textContent = "승인 기록(최근 10개, 내용은 남기지 않아요)";
  apprLogHead.style.marginBottom = "2px";
  const apprLog = mk("ul", "dev-list", "toolsb-appr-log");
  const logHead = mk("p", "note"); logHead.textContent = "최근 동작";
  logHead.style.marginBottom = "2px";
  const logList = mk("ul", "dev-list", "toolsb-log");
  status.append(guardLine, watchLine, schedLine, osLine, focusRow, apprRow, apprList, apprLogHead, apprLog, logHead, logList);
  const statusCard = document.createElement("div");
  statusCard.className = "card"; statusCard.id = "toolsb-status-card";
  const statusH = document.createElement("h3"); statusH.textContent = "지킴이·승인·최근 동작";
  statusCard.append(statusH, status);
  // 이 파일은 카드를 임시 구역(#transfers)에 만들고, layout.js가 [도구 허용]·[보안·기록] 탭으로 옮긴다.
  for (const c of [card, needsCard, statusCard]) host.appendChild(c);

  focusBtn.addEventListener("click", async () => { try { await invoke("tools_b_focus_end"); } catch (_) {} refresh(); });
  apprBtn.addEventListener("click", async () => {
    apprMsg.textContent = "";
    try { await invoke("tools_b_approval_test"); apprMsg.textContent = "폰에 보냈어요. 30초 안에 폰에서 지문으로 승인하거나 거절하세요."; }
    catch (e) { apprMsg.textContent = typeof e === "string" ? e : "보내지 못했어요."; }
    refresh();
  });

  const RESULT_TEXT = { approved: "승인", denied: "폰에서 거절", expired: "30초 만료", cancelled: "취소", not_connected: "폰 연결 없음", disabled: "지문으로 승인 꺼짐", busy: "다른 승인 대기 중" };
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
      const off = (r.win && !s.supported) || (r.toast && !s.os_notify_supported);
      input.disabled = off; input.checked = !!s.allow[k] && !off;
      st.textContent = off ? "이 컴퓨터에서는 쓸 수 없어요" : s.allow[k] ? "켜짐" : "꺼짐";
    }
    {
      const usable = Object.values(sw).filter(({ r }) => !((r.win && !s.supported) || (r.toast && !s.os_notify_supported)));
      const on = usable.filter(({ r }) => s.allow[r.k]).length;
      summaryLine.textContent = "켜짐 " + on + "개 / 쓸 수 있는 " + usable.length + "개" + (s.allow.kill ? " · 주의: 프로그램 종료 허용이 켜져 있어요" : "");
      summaryLine.className = "note" + (s.allow.kill ? " warn" : "");
    }
    let anyNeed = false;
    for (const k in nsw) {
      const { input, r } = nsw[k];
      const off = r.win && !s.supported;
      input.disabled = off || !s.allow.approve;
      input.checked = !!s.allow[k] && !off;
      anyNeed = anyNeed || (input.checked && !s.allow.approve);
      input.title = off ? "이 컴퓨터에서는 쓸 수 없어요" : !s.allow.approve ? "지문으로 승인을 먼저 켜세요" : "";
    }
    needWarn.hidden = !anyNeed;
    schedLine.textContent = s.allow.sched ? (s.sched_rules.length ? "조건 예약 " + s.sched_rules.length + "개: " + s.sched_rules.join(" / ") : "조건 예약이 없어요. 폰 [도구] 탭 > 자동화에서 추가해요.") : "";
    osLine.textContent = s.os_notify_off ? "집중 중이라 Windows 알림 설정을 꺼 두었어요(집중이 끝나면 원래대로 돌아가요)." : "";
    guardLine.textContent = !s.allow.guard ? "" : s.guard_alarm ? "⚠ 지킴이 경보: " + s.guard_alarm + " (이번에 켠 뒤 " + s.guard_alarms + "번)" : s.guard_armed ? "🛡 노트북 지킴이가 켜져 있어요. 폰에서 해제해요." : "지킴이가 꺼져 있어요. 폰 [도구] 탭 > 지키기에서 켜요.";
    guardLine.className = "note" + (s.guard_alarm ? " warn" : "");
    watchLine.textContent = s.watches.length ? "감시 중: " + s.watches.join(", ") : "";
    focusRow.hidden = !s.focus_active;
    focusText.textContent = "폰이 집중 모드예요 (" + Math.floor(s.focus_secs / 60) + "분). 폰 알림 보여 주기를 멈추고 있어요.";
    apprBtn.disabled = !(s.allow.approve && s.phone_connected);
    apprBtn.title = !s.allow.approve ? "지문으로 승인 허용을 먼저 켜세요" : !s.phone_connected ? "연결된 폰이 없어요" : "";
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
    fill(apprLog, s.approval_log.slice(0, 10), (li, e) => {
      const d = document.createElement("div"); d.className = "dm";
      d.textContent = new Date(e.at_ms).toLocaleTimeString("ko-KR") + " · " + e.title + " · " + (RESULT_TEXT[e.result] || e.result);
      li.appendChild(d);
    });
    fill(logList, s.log.slice(0, 8), (li, t) => { const d = document.createElement("div"); d.className = "dm"; d.textContent = t; li.appendChild(d); });
  }
  refresh();
  setInterval(refresh, 1500);
})();
