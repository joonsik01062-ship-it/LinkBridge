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
  function search(index, query, max) {
    return index.filter((e) => matches(query, e.title + " " + (e.lead || "") + " " + e.tabName)).slice(0, max || 8);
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
  function buildIndex() {
    const out = [];
    doc.querySelectorAll("section.view").forEach((v) => {
      if (!tabName[v.id]) return;
      v.querySelectorAll("h3").forEach((h) => {
        if (h.closest("[data-dev]") || h.closest("[hidden][data-dev]")) return;
        const t = (h.firstChild && h.firstChild.nodeType === 3 ? h.firstChild.textContent : h.textContent).trim();
        if (!t) return;
        const target = h.closest(".card") || h;
        out.push({ title: t, lead: "", view: v.id, tabName: tabName[v.id], el: target });
      });
      v.querySelectorAll("label.switch-row").forEach((row) => {
        if (row.closest("[data-dev]")) return;
        const b = row.querySelector(".switch-label b");
        if (!b) return;
        const card = row.closest(".card");
        out.push({ title: b.textContent.trim(), lead: "스위치", view: v.id, tabName: tabName[v.id], el: row, card });
      });
    });
    return out;
  }

  const wrap = doc.createElement("div");
  wrap.className = "findbox";
  const input = doc.createElement("input");
  input.type = "search"; input.id = "findbox-input"; input.placeholder = "기능 찾기 (예: 지킴이, 화면, ㅈㅋㅇ)";
  input.setAttribute("aria-label", "기능 찾기");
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
      // 접힌 [자세히] 안에 있으면 펼친다.
      for (let p = el.parentElement; p; p = p.parentElement) if (p.tagName === "DETAILS") p.open = true;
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
