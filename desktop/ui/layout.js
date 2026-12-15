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
    "audio-card": { lead: "이 노트북에서 나는 소리를 폰 이어폰·스피커로 보내 줘요." },
    "vault-card": { lead: "고른 폴더 파일의 이전 버전을 폰에 보관해 실수를 되돌려요.", caution: true },
    "uni-card": { lead: "이 노트북 키보드·마우스로 폰을 조작해요(Windows)." },
    "notify-card": { lead: "폰에 뜬 알림을 이 노트북 오른쪽 아래에 보여 줘요." },
    "viewer-card": { lead: "이 노트북에서 폰 화면을 보며 마우스로 조작해요." },
    "capsule-card": { lead: "폰이 열린 창 제목·사이트 주소를 읽고 저장·복원하게 허락해요.", caution: true },
    "find-card": { lead: "폰에서 내가 고른 폴더의 파일을 찾고 질문하게 허락해요.", caution: true },
    "snap-card": { lead: "폰이 창·화면 영역의 원본 사진을 가져가게 허락해요.", caution: true },
    "share-card": { lead: "같은 Wi-Fi 사람이 쓰는 임시 웹 공유(우편함·모둠판)를 열어요.", danger: true },
    "toolsb-needs-card": { lead: "고른 동작은 실행 전에 폰에서 지문으로 승인해야 해요." },
    "toolsb-status-card": { lead: "지킴이 경보·감시·승인 기록을 보여 줘요." },
  };

  // 위험(빨강)·개인정보(노랑)·전체 허용 스위치. 켜진 개수를 위쪽 상태 줄과 요약 카드에 보여 준다.
  const DANGER = ["screen-switch", "web-switch", "cmd-switch", "quick-switch", "quick-paste-switch", "share-switch", "toolsb-kill"];
  const CAUTION = ["vault-switch", "capsule-enable", "find-switch", "snap-switch", "toolsb-rescue"];
  const GROUPS = {
    control: ["screen-switch", "web-switch", "cmd-switch", "uni-switch", "audio-switch"],
    tools: ["edge-switch", "handoff-switch", "quick-switch", "quick-paste-switch", "notify-switch", "vault-switch", "find-switch", "snap-switch", "share-switch", "capsule-enable",
      "toolsb-guard", "toolsb-watch", "toolsb-perf", "toolsb-kill", "toolsb-power", "toolsb-rescue", "toolsb-sched", "toolsb-focus", "toolsb-focus_os", "toolsb-approve"],
  };
  const LABEL = {
    "screen-switch": "화면 보기·조작", "web-switch": "웹 페이지 조작", "cmd-switch": "글과 명령 실행", "uni-switch": "통합 입력", "audio-switch": "소리 넘겨받기",
    "edge-switch": "밀어서 폰으로 넘기기", "handoff-switch": "폰에서 온 페이지 받기", "quick-switch": "폰이 보낸 글·그림 받기", "quick-paste-switch": "붙여넣기까지 허용",
    "notify-switch": "폰 알림 보여 주기", "vault-switch": "안전 금고", "find-switch": "자료 찾기·질문", "snap-switch": "화면 조준", "share-switch": "임시 웹 공유",
    "capsule-enable": "창·사이트 읽기", "toolsb-guard": "지킴이", "toolsb-watch": "끝나면 알림", "toolsb-perf": "느린 노트북 진단", "toolsb-kill": "프로그램 종료 허용",
    "toolsb-power": "배터리 상태", "toolsb-rescue": "배터리 구조대", "toolsb-sched": "조건 예약", "toolsb-focus": "집중 모드", "toolsb-focus_os": "집중 중 알림 끄기", "toolsb-approve": "지문 열쇠",
  };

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
  for (const id of Object.keys(META)) tidy($(id), META[id]);

  // 스위치 줄에도 표시(카드 안에 위험·개인정보 스위치가 섞여 있는 toolsb 카드용).
  for (const id of DANGER) { const el = $(id), row = el && el.closest("label.switch-row"); if (row) row.classList.add("danger-row"); }
  for (const id of CAUTION) { const el = $(id), row = el && el.closest("label.switch-row"); if (row) row.classList.add("caution-row"); }

  const on = (id) => { const el = $(id); return !!(el && el.checked && !el.disabled); };
  const chip = (text, cls) => { const s = document.createElement("span"); s.className = "chip " + (cls || ""); s.textContent = text; return s; };

  function summaryInto(box, ids, title) {
    if (!box) return;
    const n = ids.filter(on).length;
    box.textContent = "";
    const h = document.createElement("h3");
    h.textContent = title + " " + n + "개 켜짐";
    box.appendChild(h);
    const row = document.createElement("div");
    row.className = "chips";
    for (const id of ids) {
      if (!$(id)) continue;
      const k = on(id);
      row.appendChild(chip((k ? "● " : "○ ") + (LABEL[id] || id), k ? (DANGER.includes(id) ? "danger" : "ok") : ""));
    }
    box.appendChild(row);
    const p = document.createElement("p");
    p.className = "note";
    p.textContent = "● 켜짐 · ○ 꺼짐. 빨간 칸은 주의 항목이에요. 쓰지 않을 때는 꺼 두세요.";
    box.appendChild(p);
  }

  // [도구 허용] 맨 위 카드: 폰 도구 허용 10개를 한눈에 보는 칩 줄(스위치 자체는 바로 아래에 그대로 있다).
  const TB = GROUPS.tools.filter((i) => i.indexOf("toolsb-") === 0 && i !== "toolsb-approve").concat(["toolsb-approve"]);
  const tbSum = $("toolsb-summary");
  let tbChips = null;
  if (tbSum) { tbChips = document.createElement("div"); tbChips.className = "chips"; tbChips.id = "toolsb-chips"; tbSum.after(tbChips); }

  function update() {
    if (tbChips) {
      tbChips.textContent = "";
      for (const id of TB) {
        if (!$(id)) continue;
        const k = on(id);
        tbChips.appendChild(chip((k ? "● " : "○ ") + (LABEL[id] || id), k ? (DANGER.includes(id) ? "danger" : "ok") : ""));
      }
    }
    // 위쪽 상태 줄
    const sm = $("summary");
    const conn = $("tb-conn");
    if (conn && sm) {
      conn.textContent = sm.textContent || "연결 상태 확인 중…";
      conn.className = "chip" + (sm.classList.contains("ok") ? " ok" : sm.classList.contains("warn") ? " warn" : "");
    }
    const all = Array.from(new Set([].concat(GROUPS.control, GROUPS.tools)));
    const nAllow = all.filter(on).length;
    const nDanger = DANGER.filter(on).length;
    const a = $("tb-allow"); if (a) a.textContent = "허용 " + nAllow + "개 켜짐";
    const d = $("tb-danger"); if (d) { d.textContent = "주의 항목 " + nDanger + "개 켜짐"; d.className = "chip" + (nDanger ? " danger" : " ok"); }
    const off = $("tb-alloff"); if (off) off.hidden = nDanger === 0;
    summaryInto($("control-summary"), GROUPS.control, "조종 허용");
    // 보안 탭: 지금 켜진 주의·개인정보 항목만
    const ds = $("danger-summary");
    if (ds) {
      ds.textContent = "";
      const h = document.createElement("h3");
      h.textContent = nDanger ? "주의 항목 " + nDanger + "개가 켜져 있어요" : "켜져 있는 주의 항목이 없어요";
      ds.appendChild(h);
      const row = document.createElement("div"); row.className = "chips";
      for (const id of DANGER.concat(CAUTION)) if (on(id)) row.appendChild(chip("● " + (LABEL[id] || id), DANGER.includes(id) ? "danger" : "warn"));
      if (row.children.length) ds.appendChild(row);
      const p = document.createElement("p"); p.className = "note";
      p.textContent = "주의(빨강)는 폰이 이 노트북을 움직이거나 프로그램을 실행·입력할 수 있는 허용이고, 개인정보(노랑)는 파일·창·화면을 읽는 허용이에요. 모두 직접 켠 것만 켜져 있어요.";
      ds.appendChild(p);
    }
  }

  // 주의 항목 모두 끄기: 각 스위치를 사람이 끈 것과 똑같이 누른다(기존 처리 그대로 실행). 켤 때만 묻는 확인창은 끌 때는 뜨지 않는다.
  const alloff = $("tb-alloff");
  if (alloff) alloff.addEventListener("click", () => {
    const targets = DANGER.filter(on);
    if (!targets.length) return;
    if (!confirm("주의 항목 " + targets.length + "개를 모두 끌까요?\n\n" + targets.map((i) => "- " + (LABEL[i] || i)).join("\n"))) return;
    targets.forEach((i) => $(i).click());
    setTimeout(update, 300);
  });

  document.addEventListener("change", () => setTimeout(update, 50));
  setInterval(update, 1000);
  update();
})();
