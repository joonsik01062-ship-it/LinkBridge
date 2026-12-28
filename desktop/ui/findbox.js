// 기능 찾기(노트북 앱): 카드 제목과 스위치 이름을 한 번 모아 두고, 이름·초성으로 찾아 해당 탭으로 가서 그 자리로 이동한다.
// 기능(스위치·명령)은 건드리지 않는다. 탭 이동은 왼쪽 메뉴 버튼을 사람이 누른 것과 같은 경로로 한다.
(function (root) {
  "use strict";
  const CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ";
  const initials = (s) => Array.from(s).map((c) => (c >= "\uAC00" && c <= "\uD7A3" ? CHO[Math.floor((c.charCodeAt(0) - 0xAC00) / 588)] : c)).join("");
  const isJamo = (w) => w.length > 0 && Array.from(w).every((c) => CHO.indexOf(c) >= 0);
  // 낱말이 모두 이름·설명 어디에든 들어 있으면 맞다(대소문자 무시, 초성 허용). 빈 입력은 아무것도 찾지 않는다.
  function matches(query, text) {
    const words = String(query).trim().toLowerCase().split(/\s+/).filter(Boolean);
    if (!words.length) return false;
    const raw = String(text).toLowerCase();
    const ini = initials(raw);
    return words.every((w) => raw.indexOf(w) >= 0 || (isJamo(w) && ini.indexOf(w) >= 0));
  }
  // 화면 글자와 다르게 부를 만한 말(폰에서 쓰는 이름·예전 이름·쉬운 말). 스위치·카드 id -> 낱말.
  const KEYWORDS = {
    "link-switch": "항상 계속 연결 끊김", "standby-switch": "절전 배터리 깨우기", "pair-card": "등록 추가 QR 코드 새 폰", "dev-card": "내 폰 등록된 기기 삭제",
    "theme": "테마 색 어두운 밝은 다크 라이트", "autostart": "시작 프로그램 켤 때", "keep-on-close": "트레이 메뉴 막대 닫기 끝내기", "relay-switch": "다른 와이파이 밖에서 중계",
    "screen-switch": "노트북 화면 핸드폰 마우스 터치패드 창 나누기", "web-switch": "웹 조작 인터넷 브라우저", "cmd-switch": "글과 명령 프로그램 실행", "voice-switch": "음성 목소리 말로 하기 시키기",
    "audio-switch": "소리 받기 스피커 이어폰", "uni-switch": "폰 이동 통합 입력", "quick-switch": "받아쓰기 손 서명 작업 주머니 큰 파일 보내기",
    "edge-switch": "주소 검색 보내기 페이지 넘기기", "vault-switch": "과제 안전 금고 백업 복원 되돌리기", "find-switch": "내 파일 찾기 자료",
    "snap-switch": "화면 가져오기 캡처 사진", "capsule-enable": "타임캡슐 작업 바통 창 저장", "fin-macro-on": "동작 묶음 매크로", "fin-summon-on": "파일 소환 밖에서",
    "toolsb-guard": "도난 경보 지킴이", "toolsb-rescue": "배터리 구조 비상", "toolsb-focus": "엎으면 집중", "toolsb-perf": "느린 진단", "toolsb-approve": "지문 승인",
    "mouse-diag-card": "마우스 안 됨 문제 해결 진단",
  };
  function search(index, query, max) {
    return index.filter((e) => matches(query, e.title + " " + (e.lead || "") + " " + e.tabName + " " + (e.words || ""))).slice(0, max || 8);
  }
  if (typeof module !== "undefined" && module.exports) { module.exports = { matches, search, initials }; }
  if (!root || !root.document) return;

  const doc = root.document;
  const $ = (id) => doc.getElementById(id);
  const bar = $("topbar");
  if (!bar) return;
  const tabName = {};
  doc.querySelectorAll(".nav").forEach((b) => { tabName[b.dataset.view] = b.textContent.trim(); });

  // 색인: [연결·기기/조종/도구/보안] 탭의 카드 제목(h3)과 스위치 이름. 설정·고급의 시험 도구(data-dev)는 뺀다.
  // 운영체제마다 다른 글(data-only)은 지금 컴퓨터 것만 남긴다.
  function shownText(el) {
    const c = el.cloneNode(true);
    c.querySelectorAll("[data-only]").forEach((x) => { if (x.dataset.only !== doc.body.dataset.os) x.remove(); });
    return c.textContent.trim();
  }
  function buildIndex() {
    const out = [];
    doc.querySelectorAll("section.view").forEach((v) => {
      if (!tabName[v.id]) return;
      v.querySelectorAll("h3").forEach((h) => {
        if (h.closest("[data-dev], .sum, [hidden]:not(section)")) return;
        const t = (h.firstChild && h.firstChild.nodeType === 3 ? h.firstChild.textContent : h.textContent).trim();
        if (!t) return;
        const target = h.closest(".card") || h;
        out.push({ title: t, lead: "", view: v.id, tabName: tabName[v.id], el: target, words: KEYWORDS[target.id] });
      });
      v.querySelectorAll("label.switch-row").forEach((row) => {
        if (row.closest("[data-dev]")) return;
        const b = row.querySelector(".switch-label b");
        if (!b) return;
        const card = row.closest(".card");
        const id = (row.querySelector("input") || {}).id;
        out.push({ title: shownText(b), lead: "스위치", view: v.id, tabName: tabName[v.id], el: row, card, words: KEYWORDS[id] });
      });
    });
    const theme = $("theme");
    if (theme && tabName.settings) out.push({ title: "테마 (밝게·어둡게)", lead: "", view: "settings", tabName: tabName.settings, el: theme.closest("label"), words: KEYWORDS.theme });
    return out;
  }

  const wrap = doc.createElement("div");
  wrap.className = "findbox";
  const input = doc.createElement("input");
  input.type = "search"; input.id = "findbox-input"; input.placeholder = "설정·기능 검색 (예: 알림, 자동 시작, ㅈㅋㅇ)";
  input.setAttribute("aria-label", "설정·기능 검색");
  input.autocomplete = "off";
  const list = doc.createElement("ul");
  list.className = "find-list"; list.hidden = true; list.setAttribute("role", "listbox");
  wrap.appendChild(input); wrap.appendChild(list);
  bar.appendChild(wrap);

  function go(e) {
    const nav = doc.querySelector('.nav[data-view="' + e.view + '"]');
    if (nav && nav.getAttribute("aria-disabled") !== "true") nav.click();
    list.hidden = true; input.value = "";
    const el = e.el;
    root.setTimeout(() => {
      // 접힌 등록 카드 안이면 먼저 편다.
      const more = $("pair-more");
      if (more && el.closest("#pair-card.folded")) more.click();
      // 접힌 [자세히] 안에 있으면 펼친다.
      for (let p = el; p; p = p.parentElement) if (p.tagName === "DETAILS") p.open = true;
      el.scrollIntoView({ block: "center" });
      el.classList.add("find-flash");
      root.setTimeout(() => el.classList.remove("find-flash"), 1800);
    }, 30);
  }

  function render() {
    const q = input.value;
    list.textContent = "";
    if (!q.trim()) { list.hidden = true; return; }
    const hits = search(buildIndex(), q, 8);
    if (!hits.length) {
      const li = doc.createElement("li"); li.className = "find-none"; li.textContent = "'" + q.trim() + "'에 맞는 기능이 없어요.";
      list.appendChild(li);
    }
    hits.forEach((e) => {
      const li = doc.createElement("li");
      const b = doc.createElement("button");
      b.type = "button"; b.setAttribute("role", "option");
      const t = doc.createElement("span"); t.className = "find-t"; t.textContent = e.title;
      const w = doc.createElement("span"); w.className = "find-w"; w.textContent = e.tabName + (e.lead ? " · " + e.lead : "");
      b.appendChild(t); b.appendChild(w);
      b.addEventListener("click", () => go(e));
      li.appendChild(b); list.appendChild(li);
    });
    list.hidden = false;
  }
  input.addEventListener("input", render);
  input.addEventListener("keydown", (ev) => {
    if (ev.key === "Escape") { input.value = ""; render(); }
    if (ev.key === "Enter") { const b = list.querySelector("button"); if (b) b.click(); }
  });
  doc.addEventListener("click", (ev) => { if (!wrap.contains(ev.target)) list.hidden = true; });
})(typeof window !== "undefined" ? window : null);
