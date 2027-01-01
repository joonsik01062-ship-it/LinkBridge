// 화면 정리(UI 개편): 이 파일은 맨 마지막에 읽혀서 ① 다른 파일이 임시 구역(#transfers)에 만든 카드를 알맞은 탭 묶음으로 옮기고,
// ② 카드마다 한 줄 설명과 [자세히]·위험 표시를 붙이고, ③ 맨 위 상태 줄과 탭별 요약 카드를 채운다.
// 기능(스위치·버튼·명령 호출)은 건드리지 않는다. 모든 요소 id는 그대로이고, 여기서는 위치와 표시만 바꾼다.
(function () {
  "use strict";
  const $ = (id) => document.getElementById(id);

  // 카드 id -> 묶음 컨테이너 id (동적으로 생기는 카드). 순서는 배열 순서.
  const PLACE = {
    "grp-tool-state": ["toolsb-card"],
    "grp-tool-files": ["find-card", "snap-card", "share-card"], // 정적 vault-card 뒤에 붙는다
    "grp-tool-work": ["capsule-card"],
    "grp-sec-approve": ["toolsb-needs-card"],
    "grp-sec-log": ["toolsb-status-card"],
  };
  for (const gid of Object.keys(PLACE)) {
    const g = $(gid);
    if (!g) continue;
    for (const cid of PLACE[gid]) { const c = $(cid); if (c) g.appendChild(c); }
  }

  // 카드별 한 줄 설명. danger=컴퓨터를 움직이거나 입력·실행을 허용하는 것(빨간 표시), caution=개인 정보를 읽는 것(노란 표시).
  const META = {
    "edge-card": { lead: "브라우저 창을 화면 오른쪽 끝으로 끌면 보던 페이지 주소를 폰으로 보내요." },
    "handoff-card": { lead: "폰에서 넘긴 웹 페이지 주소를 이 노트북 브라우저로 열어요." },
    "screen-card": { lead: "폰이 이 노트북 화면을 보고 마우스·키보드로 조작할 수 있게 허락해요.", danger: true },
    "web-card": { lead: "폰이 브라우저 페이지 안쪽(링크·버튼·글자 입력)을 조작할 수 있게 허락해요.", danger: true },
    "quick-card": { lead: "폰이 보낸 글·서명·그림을 받고, 선택된 창에 입력하게 허락해요.", danger: true },
    "standby-card": { lead: "노트북이 먼저 폰을 찾지 않게 해서 배터리와 네트워크를 아껴요." },
    "cmd-card": { lead: "폰이 친 명령을 이 노트북이 대신 실행하게 허락해요.", danger: true },
    "voice-card": { lead: "폰에 말하면 이 노트북이 프로그램·사이트를 열고 누르고 적게 허락해요.", danger: true },
    "audio-card": { lead: "이 노트북에서 나는 소리를 폰 이어폰·스피커로 보내 줘요." },
    "vault-card": { lead: "고른 폴더 파일의 이전 버전을 폰에 보관해 실수를 되돌려요.", caution: true },
    "uni-card": { lead: "이 노트북 키보드·마우스로 폰을 조작해요(Windows)." },
    "notify-card": { lead: "폰에 뜬 알림을 이 노트북 오른쪽 아래에 보여 줘요." },
    "viewer-card": { lead: "이 노트북에서 폰 화면을 보며 마우스로 조작해요." },
    "capsule-card": { lead: "폰이 열린 창 제목·사이트 주소를 읽고 저장·복원하게 허락해요.", caution: true },
    "find-card": { lead: "폰에서 내가 고른 폴더의 파일을 찾고 질문하게 허락해요.", caution: true },
    "snap-card": { lead: "폰이 창·화면 영역의 원본 사진을 가져가게 허락해요.", caution: true },
    "share-card": { lead: "같은 Wi-Fi 사람이 쓰는 임시 웹 공유(우편함·모둠판)를 열어요.", danger: true },
    "fin-macro-card": { lead: "폰이 정한 단계(사이트·프로그램 열기 등)를 이 노트북에서 실행하게 허락해요.", danger: true },
    "fin-summon-card": { lead: "밖에서 폰이 허용 폴더의 파일을 찾아 가져가게 허락해요.", danger: true },
    "toolsb-needs-card": { lead: "고른 동작은 실행 전에 폰에서 지문으로 승인해야 해요." },
    "toolsb-status-card": { lead: "지킴이 경보·감시·승인 기록을 보여 줘요." },
  };

  // 허용 스위치 목록은 따로 적어 두지 않고 화면(DOM)에서 뽑는다: [조종 허용]·[도구 허용] 탭 안의 스위치 중 "지문 승인 필요"(toolsb-need_*)가 아닌 것.
  // 위험(빨강)·개인정보(노랑) 표시는 카드 META(danger/caution)나 스위치의 data-risk(tools_b.js)에서 온다. 새 기능은 스위치만 만들면 요약에 자동으로 들어온다.
  // "지문 승인 필요"(toolsb-need_*)와 "조종을 보는 모니터 안에 가두기"(screen-confine)는 허용이 아니라 제한이라 뺀다(한꺼번에 끄면 보안이 약해진다).
  const switches = (sectionId) => Array.from(document.querySelectorAll("#" + sectionId + " .switch-row input[type=checkbox]")).filter((i) => i.id.indexOf("toolsb-need_") !== 0 && i.id !== "screen-confine-switch");
  const labelOf = (input) => {
    const row = input.closest("label.switch-row");
    const b = row && row.querySelector(".switch-label b");
    return b ? b.textContent.trim() : input.id;
  };
  const isRisk = (input, kind) => input.dataset.risk === kind;
  const allSwitches = () => switches("control").concat(switches("tools"));

  const TAG = { danger: "주의", caution: "개인정보" };
  function tag(kind) {
    const t = document.createElement("span");
    t.className = "tag " + kind; t.textContent = TAG[kind];
    return t;
  }

  // 카드 정리: 제목 아래에 한 줄 설명을 넣고, 스위치 위의 긴 설명 문단은 [자세히]에 접는다(경고 문단·상태 줄·입력칸이 든 문단은 그대로).
  function tidy(card, m) {
    if (!card || card.dataset.tidy) return;
    card.dataset.tidy = "1";
    const h = card.querySelector(":scope > h3");
    const kids = Array.from(card.children);
    const first = kids.findIndex((k) => k.matches("label.switch-row") || k.matches("details") || k.matches("div.row"));
    const pre = kids.slice(h ? kids.indexOf(h) + 1 : 0, first < 0 ? kids.length : first).filter((k) =>
      k.tagName === "P" && k.classList.contains("note") && !k.classList.contains("warn") && !k.id && !k.hasAttribute("role") &&
      !k.querySelector("input,button,select,textarea") && k.textContent.trim() !== "" &&
      !/^(주의|정직한 한계|알아 ?둘 것|긴급)/.test(k.textContent.trim()));
    if (m.lead) {
      const lead = document.createElement("p");
      lead.className = "lead"; lead.textContent = m.lead;
      if (h) h.after(lead); else card.prepend(lead);
      if (pre.length) {
        const d = document.createElement("details");
        d.className = "more";
        const sum = document.createElement("summary"); sum.textContent = "자세히";
        d.appendChild(sum);
        lead.after(d);
        pre.forEach((p) => d.appendChild(p));
      }
    }
    if (h && (m.danger || m.caution)) h.appendChild(document.createTextNode(" ")), h.appendChild(tag(m.danger ? "danger" : "caution"));
    if (m.danger) card.classList.add("danger-card"); else if (m.caution) card.classList.add("caution-card");
  }
  for (const id of Object.keys(META)) {
    tidy($(id), META[id]);
    const risk = META[id].danger ? "danger" : META[id].caution ? "caution" : "";
    if (risk && $(id)) $(id).querySelectorAll(".switch-row input[type=checkbox]").forEach((i) => { i.dataset.risk = risk; });
  }

  // 스위치 줄에도 표시(카드 안에 위험·개인정보 스위치가 섞여 있는 toolsb 카드용).
  document.querySelectorAll("input[data-risk]").forEach((i) => {
    const row = i.closest("label.switch-row");
    if (row) row.classList.add(i.dataset.risk === "danger" ? "danger-row" : "caution-row");
  });

  const isOn = (el) => !!(el && el.checked && !el.disabled);
  const chip = (text, cls) => { const s = document.createElement("span"); s.className = "chip " + (cls || ""); s.textContent = text; return s; };
  // 요약 칩은 스위치 모양의 버튼이다: 누르면 아래 진짜 스위치를 사람이 누른 것과 똑같이 누른다(확인창·저장·명령 호출은 기존 처리 그대로).
  // 켤 수 없는 상태(연결 안 됨 등)면 그 카드로 이동만 한다.
  function chipFor(el) {
    const k = isOn(el);
    const b = document.createElement("button");
    b.type = "button";
    b.className = "chip sw " + (k ? (isRisk(el, "danger") ? "danger" : "ok") : "");
    b.setAttribute("role", "switch");
    b.setAttribute("aria-checked", k ? "true" : "false");
    b.textContent = (k ? "● " : "○ ") + labelOf(el);
    b.title = el.disabled ? "지금은 켤 수 없어요. 누르면 이 스위치가 있는 카드로 가요." : (k ? "누르면 꺼요" : "누르면 켜요");
    b.addEventListener("click", () => {
      if (el.disabled) { const c = el.closest(".card") || el; c.scrollIntoView({ block: "center" }); return; }
      el.click();
      setTimeout(update, 300);
    });
    return b;
  }
  // 칩 줄은 내용이 바뀔 때만 다시 만든다(1초마다 만들면 키보드 포커스가 사라진다).
  const sigOf = (inputs) => inputs.map((i) => (isOn(i) ? "1" : "0") + (i.disabled ? "d" : "") + labelOf(i)).join("|");
  function fillChips(row, inputs) {
    const sig = sigOf(inputs);
    if (row.dataset.sig === sig) return;
    const had = row.contains(document.activeElement) ? Array.prototype.indexOf.call(row.children, document.activeElement) : -1;
    row.dataset.sig = sig;
    row.textContent = "";
    inputs.forEach((el) => row.appendChild(chipFor(el)));
    if (had >= 0 && row.children[had]) row.children[had].focus();
  }

  function summaryInto(box, inputs, title) {
    if (!box) return;
    let row = box.querySelector(".chips");
    if (!row) {
      box.textContent = "";
      const h = document.createElement("h3"); h.className = "sum-t";
      box.appendChild(h);
      row = document.createElement("div"); row.className = "chips";
      box.appendChild(row);
      const p = document.createElement("p");
      p.className = "note";
      p.textContent = "칸을 누르면 켜고 꺼요. 빨간 칸은 주의 항목이에요. 쓰지 않을 때는 꺼 두세요.";
      box.appendChild(p);
    }
    box.querySelector(".sum-t").textContent = title + " " + inputs.filter(isOn).length + "개 켜짐";
    fillChips(row, inputs);
  }

  // [도구 허용] 맨 위 카드: 폰 도구 허용 스위치를 한눈에 보는 칩 줄(스위치 자체는 바로 아래에 그대로 있다).
  const tbSum = $("toolsb-summary");
  let tbChips = null;
  if (tbSum) { tbChips = document.createElement("div"); tbChips.className = "chips"; tbChips.id = "toolsb-chips"; tbSum.after(tbChips); }

  function update() {
    if (tbChips) {
      fillChips(tbChips, Array.from(document.querySelectorAll("#toolsb-card .switch-row input[type=checkbox]")));
    }
    const sm = $("summary");
    const conn = $("tb-conn");
    if (conn && sm) {
      conn.textContent = sm.textContent || "연결 상태 확인 중…";
      conn.className = "chip" + (sm.classList.contains("ok") ? " ok" : sm.classList.contains("warn") ? " warn" : "");
    }
    const all = allSwitches();
    const danger = all.filter((i) => isRisk(i, "danger") && isOn(i));
    const a = $("tb-allow"); if (a) a.textContent = "허용 " + all.filter(isOn).length + "개 켜짐";
    const d = $("tb-danger"); if (d) { d.textContent = "주의 항목 " + danger.length + "개 켜짐"; d.className = "chip" + (danger.length ? " danger" : " ok"); }
    const off = $("tb-alloff"); if (off) off.hidden = danger.length === 0;
    summaryInto($("control-summary"), switches("control"), "조종 허용");
    const ds = $("danger-summary");
    if (ds) {
      ds.textContent = "";
      const h = document.createElement("h3");
      h.textContent = danger.length ? "주의 항목 " + danger.length + "개가 켜져 있어요" : "켜져 있는 주의 항목이 없어요";
      ds.appendChild(h);
      const row = document.createElement("div"); row.className = "chips";
      all.filter((i) => i.dataset.risk && isOn(i)).forEach((i) => row.appendChild(chip("● " + labelOf(i), isRisk(i, "danger") ? "danger" : "warn")));
      if (row.children.length) ds.appendChild(row);
      const p = document.createElement("p"); p.className = "note";
      p.textContent = "주의(빨강)는 폰이 이 노트북을 움직이거나 프로그램을 실행·입력할 수 있는 허용이고, 개인정보(노랑)는 파일·창·화면을 읽는 허용이에요. 모두 직접 켠 것만 켜져 있어요.";
      ds.appendChild(p);
    }
  }

  // 주의 항목 모두 끄기: 각 스위치를 사람이 끈 것과 똑같이 누른다(기존 처리 그대로 실행). 켤 때만 묻는 확인창은 끌 때는 뜨지 않는다.
  const alloff = $("tb-alloff");
  if (alloff) alloff.addEventListener("click", () => {
    const targets = allSwitches().filter((i) => isRisk(i, "danger") && isOn(i));
    if (!targets.length) return;
    if (!confirm("주의 항목 " + targets.length + "개를 모두 끌까요?\n\n" + targets.map((i) => "- " + labelOf(i)).join("\n"))) return;
    targets.forEach((i) => i.click());
    setTimeout(update, 300);
  });

  // [모두 켜기]는 여기 적은 것만 켠다(적지 않은 것과 새 기능은 위험한 것으로 보고 하나씩 켜게 한다). 값은 확인 창에 보여 줄 설명.
  const BULK_SAFE = {
    "handoff-switch": "폰에서 넘긴 웹 페이지를 이 노트북 브라우저로 열어요(처음 보는 사이트는 물어봐요)",
    "edge-switch": "창을 화면 오른쪽 끝으로 끌면 그 페이지 주소를 폰으로 보내요",
    "notify-switch": "폰 알림을 이 노트북에 보여 줘요",
    "toolsb-guard": "폰에서 지킴이를 켜면 경보를 보내고 노트북을 잠글 수 있어요",
    "toolsb-watch": "프로그램 종료·다운로드 완료를 폰에 알려요",
    "toolsb-perf": "CPU·메모리를 많이 쓰는 프로그램 이름을 폰에 보여 줘요",
    "toolsb-power": "배터리 %와 충전 여부를 폰에 알려 줘요",
    "toolsb-sched": "폰이 정한 조건이 맞으면 폰에 알려요",
    "toolsb-focus": "폰을 엎으면 이 앱의 폰 알림 표시를 멈춰요",
    "toolsb-approve": "위험한 동작을 폰 지문으로 승인받을 수 있어요",
  };
  const lines = (list, f) => list.map((i) => "- " + f(i)).join("\n");
  // 결과는 단추 바로 아래에 크게 보인다: 무엇을 켰고 무엇을 왜 안 켰는지, 이름을 누르면 그 스위치로 간다.
  function goTo(el) {
    const view = el.closest("section.view");
    const nav = view && document.querySelector('.nav[data-view="' + view.id + '"]');
    if (nav) nav.click();
    for (let d = el.closest("details"); d; d = d.parentElement && d.parentElement.closest("details")) d.open = true;
    (el.closest("label") || el).scrollIntoView({ block: "center" });
    el.focus({ preventScroll: true });
  }
  function bulkShow(head, groups) {
    document.querySelectorAll(".bulk-msg").forEach((box) => {
      box.textContent = "";
      if (!head) return;
      const t = document.createElement("p"); t.className = "bulk-head"; t.textContent = head; box.appendChild(t);
      for (const [title, list] of groups) {
        if (!list.length) continue;
        const h = document.createElement("p"); h.textContent = title + " (" + list.length + "개, 누르면 그 스위치로 가요)"; box.appendChild(h);
        const row = document.createElement("div"); row.className = "chips";
        list.forEach((el) => {
          const btn = document.createElement("button"); btn.type = "button"; btn.className = "chip sw"; btn.textContent = labelOf(el);
          btn.addEventListener("click", () => goTo(el));
          row.appendChild(btn);
        });
        box.appendChild(row);
      }
    });
  }
  function bulkResult(on, targets) {
    const all = allSwitches();
    const failed = targets.filter((i) => i.checked !== on);
    const done = targets.length - failed.length;
    const head = done ? done + "개를 " + (on ? "켰어요." : "껐어요.") : on ? "새로 켠 것은 없어요." : targets.length ? "끄지 못했어요." : "켜져 있는 것이 없어요.";
    bulkShow(head, on ? [
      ["위험해서 안 켰어요", all.filter((i) => !i.disabled && !i.checked && !BULK_SAFE[i.id])],
      ["켜려 했는데 안 켜졌어요", failed],
      ["지금은 켤 수 없어요", all.filter((i) => i.disabled && !i.checked && BULK_SAFE[i.id])],
    ] : [["안 꺼졌어요", failed]]);
  }
  function bulk(on) {
    bulkShow("");
    // 켤 수 없는 상태(연결 전·이 컴퓨터에서 안 됨)의 스위치는 건드리지 않는다.
    const usable = allSwitches().filter((i) => !i.disabled);
    const targets = usable.filter((i) => i.checked !== on && (!on || BULK_SAFE[i.id]));
    if (!targets.length) { bulkResult(on, targets); return; }
    let ask = targets.length + "개를 " + (on ? "켤까요? 켜면 이렇게 돼요:" : "모두 끌까요?") + "\n\n" + lines(targets, (i) => labelOf(i) + (on ? ": " + BULK_SAFE[i.id] : ""));
    if (on) {
      const rest = usable.filter((i) => !i.checked && !BULK_SAFE[i.id]);
      if (rest.length) ask += "\n\n위험하거나 개인 정보를 읽을 수 있어 여기서는 켜지 않아요(필요하면 하나씩):\n" + lines(rest, labelOf);
    } else if (targets.some((i) => i.id === "toolsb-guard")) ask += "\n\n노트북 지킴이도 꺼져요.";
    if (!confirm(ask)) return;
    targets.forEach((i) => i.click()); // 사람이 누른 것과 같은 처리
    bulkShow("바꾸는 중…", []);
    // 저장에 실패한 스위치는 되돌아온다: 잠시 뒤의 실제 상태로 말한다.
    setTimeout(() => { bulkResult(on, targets); update(); }, 1500);
  }
  document.querySelectorAll(".bulk-on").forEach((b) => b.addEventListener("click", () => bulk(true)));
  document.querySelectorAll(".bulk-off").forEach((b) => b.addEventListener("click", () => bulk(false)));

  document.addEventListener("change", () => setTimeout(update, 50));
  setInterval(update, 1000);
  update();
})();
