// 페이지 안에서 실행되는 함수들(chrome.scripting.executeScript의 func로 보낸다).
// 주의: 각 함수는 직렬화되어 페이지로 가므로 바깥 변수·import를 쓰면 안 된다. 모든 도우미는 함수 안에 둔다.
// 요소 목록은 확장의 "격리된 세계"(페이지 스크립트가 못 보는 전역)에 저장돼 페이지가 이동하면 자동으로 사라진다(= stale).
// 입력창의 값(적힌 글)은 어디에서도 읽지 않는다(비밀번호 보호).

/** 클릭 가능한 요소 목록을 만들고 번호(1부터)를 매긴다. */
export function pageSnapshot(snapId) {
  const MAX = 80;
  const LABEL = 60;
  const g = globalThis;
  const SEL =
    'a[href],button,input,textarea,select,summary,[role="button"],[role="link"],[role="tab"],[role="checkbox"],[role="radio"],[role="switch"],[role="menuitem"],[role="textbox"],[role="searchbox"],[role="combobox"],[onclick],[contenteditable=""],[contenteditable="true"],[tabindex]:not([tabindex="-1"])';
  const clean = (s) =>
    Array.from(String(s == null ? "" : s).slice(0, 400).replace(/\s+/g, " ").trim())
      .slice(0, LABEL)
      .join("");
  const attr = (el, n) => {
    const v = el.getAttribute ? el.getAttribute(n) : null;
    return v == null ? "" : v;
  };
  const visible = (el) => {
    if (el.hidden) return null;
    if (attr(el, "aria-hidden") === "true") return null;
    if (String(el.tagName).toLowerCase() === "input" && attr(el, "type").toLowerCase() === "hidden") return null;
    let st = null;
    try {
      st = g.getComputedStyle(el);
    } catch (e) {
      st = null;
    }
    if (st && (st.display === "none" || st.visibility === "hidden" || st.visibility === "collapse" || st.opacity === "0")) return null;
    const r = el.getBoundingClientRect();
    if (!(r.width > 0 && r.height > 0)) return null;
    return r;
  };
  const BUTTON_INPUTS = ["button", "submit", "reset", "image"];
  const ROLE_MAP = {
    button: "button", link: "link", tab: "tab", menuitem: "button",
    checkbox: "checkbox", switch: "checkbox", radio: "radio",
    textbox: "input", searchbox: "input", combobox: "input",
  };
  const classify = (el) => {
    const tag = String(el.tagName).toLowerCase();
    if (tag === "a") return { role: "link", kind: "" };
    if (tag === "button" || tag === "summary") return { role: "button", kind: "" };
    if (tag === "textarea") return { role: "textarea", kind: "textarea" };
    if (tag === "select") return { role: "select", kind: "select" };
    if (tag === "input") {
      const t = (attr(el, "type") || "text").toLowerCase();
      if (t === "checkbox") return { role: "checkbox", kind: t };
      if (t === "radio") return { role: "radio", kind: t };
      if (BUTTON_INPUTS.indexOf(t) >= 0) return { role: "button", kind: t };
      if (t === "file" || t === "range" || t === "color") return { role: "other", kind: t };
      return { role: "input", kind: t };
    }
    const ce = el.getAttribute ? el.getAttribute("contenteditable") : null;
    if (ce === "" || ce === "true") return { role: "input", kind: "editable" };
    const r = attr(el, "role").toLowerCase();
    if (ROLE_MAP[r]) return { role: ROLE_MAP[r], kind: "" };
    return { role: "other", kind: "" };
  };
  const labelOf = (el, c) => {
    let s = clean(attr(el, "aria-label"));
    if (s) return s;
    if (c.role === "input" || c.role === "textarea" || c.role === "select") {
      // 입력창의 이름: 연결된 <label> → placeholder → title → name. 값(value)은 절대 읽지 않는다.
      try {
        if (el.labels && el.labels.length) {
          s = clean(el.labels[0].textContent);
          if (s) return s;
        }
      } catch (e) { /* 무시 */ }
      s = clean(attr(el, "placeholder")) || clean(attr(el, "title")) || clean(attr(el, "name"));
      if (s) return s;
      return c.kind === "password" ? "비밀번호 입력칸" : "";
    }
    if (c.role === "button" && String(el.tagName).toLowerCase() === "input") {
      // 버튼 모양 input의 value는 버튼 글자다(글자 입력칸이 아니다).
      s = clean(attr(el, "value")) || clean(attr(el, "title"));
      if (s) return s;
    }
    s = clean(el.innerText != null ? el.innerText : el.textContent);
    if (s) return s;
    s = clean(attr(el, "title"));
    if (s) return s;
    try {
      const img = el.querySelector && el.querySelector("img[alt]");
      if (img) {
        s = clean(attr(img, "alt"));
        if (s) return s;
      }
    } catch (e) { /* 무시 */ }
    return clean(attr(el, "name"));
  };
  const vh = g.innerHeight || 0;
  const vw = g.innerWidth || 0;
  const seen = [];
  const inView = [];
  const rest = [];
  const nodes = g.document.querySelectorAll(SEL);
  for (let i = 0; i < nodes.length; i++) {
    const el = nodes[i];
    if (seen.indexOf(el) >= 0) continue;
    seen.push(el);
    const r = visible(el);
    if (!r) continue;
    const c = classify(el);
    const item = { el, role: c.role, kind: c.kind.slice(0, 20), label: labelOf(el, c) };
    if (r.bottom > 0 && r.top < vh && r.right > 0 && r.left < vw) inView.push(item);
    else rest.push(item);
  }
  const all = inView.concat(rest);
  const chosen = all.slice(0, MAX);
  g.__lbSnap = { id: snapId, els: chosen.map((x) => x.el) };
  return {
    status: "ok",
    data: {
      snap: snapId,
      title: clean(g.document.title),
      host: clean(g.location && g.location.hostname),
      truncated: all.length > MAX,
      elements: chosen.map((x, i) => ({ n: i + 1, role: x.role, label: x.label, kind: x.kind })),
    },
  };
}

/** 요소 번호로 누른다. 마우스 좌표는 쓰지 않는다. */
export function pageClick(snap, n) {
  const g = globalThis;
  const reg = g.__lbSnap;
  const STALE = { status: "stale", message: "페이지가 바뀌었어요. 요소를 다시 불러와 주세요." };
  if (!reg || reg.id !== snap) return STALE;
  const el = reg.els[n - 1];
  if (!el || !el.isConnected) return STALE;
  if (el.disabled || (el.getAttribute && el.getAttribute("aria-disabled") === "true")) {
    return { status: "error", message: "지금은 눌러도 반응하지 않는 버튼이에요." };
  }
  try { el.scrollIntoView({ block: "center", inline: "center" }); } catch (e) { /* 무시 */ }
  const opts = { bubbles: true, cancelable: true, view: g, button: 0 };
  const fire = (Ctor, name) => {
    try { if (Ctor) el.dispatchEvent(new Ctor(name, opts)); } catch (e) { /* 무시 */ }
  };
  fire(g.PointerEvent, "pointerdown");
  fire(g.MouseEvent, "mousedown");
  try { if (el.focus) el.focus({ preventScroll: true }); } catch (e) { /* 무시 */ }
  fire(g.PointerEvent, "pointerup");
  fire(g.MouseEvent, "mouseup");
  el.click();
  return { status: "ok" };
}

/** 요소 번호의 입력칸에 글자를 넣는다(값을 돌려주지 않는다). */
export function pageType(snap, n, text, enter, append) {
  const g = globalThis;
  const reg = g.__lbSnap;
  const STALE = { status: "stale", message: "페이지가 바뀌었어요. 요소를 다시 불러와 주세요." };
  if (!reg || reg.id !== snap) return STALE;
  const el = reg.els[n - 1];
  if (!el || !el.isConnected) return STALE;
  const tag = String(el.tagName).toLowerCase();
  const type = ((el.getAttribute && el.getAttribute("type")) || "text").toLowerCase();
  const NOT_TEXT = ["checkbox", "radio", "button", "submit", "reset", "image", "file", "range", "color", "hidden"];
  const ce = el.getAttribute ? el.getAttribute("contenteditable") : null;
  const editable = ce === "" || ce === "true";
  const isField = tag === "textarea" || (tag === "input" && NOT_TEXT.indexOf(type) < 0);
  if (!isField && !editable) return { status: "error", message: "글자를 넣을 수 있는 칸이 아니에요." };
  if (el.disabled || el.readOnly) return { status: "error", message: "이 칸은 글자를 넣을 수 없어요(잠겨 있어요)." };
  try { el.scrollIntoView({ block: "center" }); } catch (e) { /* 무시 */ }
  try { el.focus({ preventScroll: true }); } catch (e) { /* 무시 */ }
  if (isField) {
    const proto = tag === "textarea" ? g.HTMLTextAreaElement : g.HTMLInputElement;
    const desc = proto && Object.getOwnPropertyDescriptor(proto.prototype, "value");
    const next = (append ? String(el.value || "") : "") + text;
    // 리액트 등이 값 변경을 알아채도록 원래 setter를 쓴다.
    if (desc && desc.set) desc.set.call(el, next);
    else el.value = next;
    try { el.dispatchEvent(new g.InputEvent("input", { bubbles: true, data: text, inputType: "insertText" })); }
    catch (e) { el.dispatchEvent(new g.Event("input", { bubbles: true })); }
    el.dispatchEvent(new g.Event("change", { bubbles: true }));
  } else {
    let done = false;
    try {
      if (!append) g.document.execCommand("selectAll", false, null);
      done = g.document.execCommand("insertText", false, text);
    } catch (e) { done = false; }
    if (!done) el.textContent = (append ? el.textContent || "" : "") + text;
  }
  if (enter) {
    const k = { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true, cancelable: true };
    const down = new g.KeyboardEvent("keydown", k);
    el.dispatchEvent(down);
    try { el.dispatchEvent(new g.KeyboardEvent("keypress", k)); } catch (e) { /* 무시 */ }
    el.dispatchEvent(new g.KeyboardEvent("keyup", k));
    // 프로그램이 보낸 키 이벤트는 브라우저가 폼을 보내 주지 않으므로, 막히지 않았으면 직접 보낸다(여러 줄 칸 제외).
    if (!down.defaultPrevented && tag === "input" && el.form) {
      try {
        if (el.form.requestSubmit) el.form.requestSubmit();
        else el.form.submit();
      } catch (e) { /* 무시 */ }
    }
  }
  return { status: "ok" };
}

/** 스크롤. 창 전체가 안 움직이면 화면 가운데의 스크롤 가능한 영역(채팅창·메인 영역 등)을 움직인다. */
export function pageScroll(dir, px) {
  const g = globalThis;
  const doc = g.document;
  const root = doc.scrollingElement || doc.documentElement;
  const step = px || Math.max(100, Math.round((g.innerHeight || 600) * 0.8));
  const apply = (target) => {
    const before = target.scrollTop;
    if (dir === "top") target.scrollTop = 0;
    else if (dir === "bottom") target.scrollTop = target.scrollHeight;
    else target.scrollTop = before + (dir === "up" ? -step : step);
    return target.scrollTop !== before;
  };
  if (apply(root)) return { status: "ok", data: { moved: "page" } };
  // 안쪽 영역 찾기
  let el = null;
  try { el = doc.elementFromPoint((g.innerWidth || 0) / 2, (g.innerHeight || 0) / 2); } catch (e) { el = null; }
  const scrollable = (e) => {
    try {
      const st = g.getComputedStyle(e);
      return /(auto|scroll)/.test(st.overflowY) && e.scrollHeight > e.clientHeight + 1;
    } catch (x) { return false; }
  };
  for (let e = el; e && e !== doc.body && e !== doc.documentElement; e = e.parentElement) {
    if (scrollable(e) && apply(e)) return { status: "ok", data: { moved: "inner" } };
  }
  // 그래도 없으면 가장 큰 스크롤 영역(최대 300개 검사)
  let best = null;
  const all = doc.querySelectorAll("div,main,section,article,ul,ol");
  for (let i = 0; i < all.length && i < 300; i++) {
    const e = all[i];
    if (scrollable(e) && (!best || e.clientHeight * e.clientWidth > best.clientHeight * best.clientWidth)) best = e;
  }
  if (best && apply(best)) return { status: "ok", data: { moved: "inner" } };
  // 움직일 곳이 없다(이미 끝이거나 스크롤할 내용이 없다). 실패가 아니라 끝이라는 뜻으로 알린다.
  return { status: "ok", data: { moved: "none" }, message: dir === "up" || dir === "top" ? "맨 위예요." : "맨 아래예요." };
}

/**
 * "진짜 클릭"(브라우저가 만든 마우스 이벤트)용: 요소를 화면 가운데로 스크롤하고 가운데 좌표를 돌려준다. 누르는 일은 호출한 쪽이 한다
 * (확장의 chrome.debugger 또는 전용 창의 CDP Input.dispatchMouseEvent).
 */
export function pageClickPoint(snap, n) {
  const g = globalThis;
  const reg = g.__lbSnap;
  const STALE = { status: "stale", message: "페이지가 바뀌었어요. 요소를 다시 불러와 주세요." };
  if (!reg || reg.id !== snap) return STALE;
  const el = reg.els[n - 1];
  if (!el || !el.isConnected) return STALE;
  if (el.disabled || (el.getAttribute && el.getAttribute("aria-disabled") === "true")) {
    return { status: "error", message: "지금은 눌러도 반응하지 않는 버튼이에요." };
  }
  try { el.scrollIntoView({ block: "center", inline: "center" }); } catch (e) { /* 무시 */ }
  const r = el.getBoundingClientRect();
  if (!(r.width > 0 && r.height > 0)) return { status: "stale", message: "요소가 화면에 없어요. 다시 불러와 주세요." };
  const x = Math.min(Math.max(r.left + r.width / 2, 1), Math.max(1, (g.innerWidth || 1) - 1));
  const y = Math.min(Math.max(r.top + r.height / 2, 1), Math.max(1, (g.innerHeight || 1) - 1));
  return { status: "ok", data: { x: Math.round(x), y: Math.round(y) } };
}

/**
 * 진짜 키 입력(Input.insertText)으로 글자를 넣기 전 준비: 입력칸에 초점을 주고, 덧붙이지 않는 경우 기존 글을 선택해 둔다(곧 덮어쓰인다).
 * 입력칸의 값은 읽지 않는다.
 */
export function pageFocusField(snap, n, append) {
  const g = globalThis;
  const reg = g.__lbSnap;
  const STALE = { status: "stale", message: "페이지가 바뀌었어요. 요소를 다시 불러와 주세요." };
  if (!reg || reg.id !== snap) return STALE;
  const el = reg.els[n - 1];
  if (!el || !el.isConnected) return STALE;
  const tag = String(el.tagName).toLowerCase();
  const type = ((el.getAttribute && el.getAttribute("type")) || "text").toLowerCase();
  const NOT_TEXT = ["checkbox", "radio", "button", "submit", "reset", "image", "file", "range", "color", "hidden"];
  const ce = el.getAttribute ? el.getAttribute("contenteditable") : null;
  const editable = ce === "" || ce === "true";
  const isField = tag === "textarea" || (tag === "input" && NOT_TEXT.indexOf(type) < 0);
  if (!isField && !editable) return { status: "error", message: "글자를 넣을 수 있는 칸이 아니에요." };
  if (el.disabled || el.readOnly) return { status: "error", message: "이 칸은 글자를 넣을 수 없어요(잠겨 있어요)." };
  try { el.scrollIntoView({ block: "center" }); } catch (e) { /* 무시 */ }
  try { el.focus({ preventScroll: true }); } catch (e) { /* 무시 */ }
  try {
    if (append) {
      if (isField && el.setSelectionRange && el.value !== undefined) { const l = String(el.value).length; el.setSelectionRange(l, l); }
      else if (editable) { g.document.execCommand("selectAll", false, null); g.getSelection().collapseToEnd(); }
    } else if (isField && el.select) el.select();
    else if (editable) g.document.execCommand("selectAll", false, null);
  } catch (e) { /* 무시: 선택이 안 돼도 글자는 들어간다 */ }
  return { status: "ok", data: { form: !!(tag === "input" && el.form) } };
}

/**
 * 쓰다 만 입력이 있는가(넘긴 뒤 원래 탭을 닫아도 글이 사라지지 않는지 보는 용도). 값을 읽어 보내지 않고 "처음 값과 다른가"만 본다.
 * 글자 칸·여러 줄 칸·체크 칸·편집 가능한 영역(포커스가 있고 글이 있는 것)을 최대 400개까지 검사한다.
 */
export function pageDirty() {
  const g = globalThis;
  const doc = g.document;
  const MAX = 400;
  const els = doc.querySelectorAll("input,textarea,[contenteditable]");
  for (let i = 0; i < els.length && i < MAX; i++) {
    const el = els[i];
    const tag = String(el.tagName).toLowerCase();
    if (tag === "textarea") {
      if (el.value !== el.defaultValue) return { status: "ok", data: { dirty: true } };
    } else if (tag === "input") {
      const t = String((el.getAttribute && el.getAttribute("type")) || "text").toLowerCase();
      if (t === "checkbox" || t === "radio") {
        if (el.checked !== el.defaultChecked) return { status: "ok", data: { dirty: true } };
      } else if (t !== "hidden" && t !== "button" && t !== "submit" && t !== "reset" && t !== "image" && t !== "file") {
        if (el.value !== el.defaultValue) return { status: "ok", data: { dirty: true } };
      }
    } else {
      const ce = el.getAttribute ? el.getAttribute("contenteditable") : null;
      const editable = ce === "" || ce === "true";
      if (editable && doc.activeElement === el && String(el.textContent || "").trim() !== "") {
        return { status: "ok", data: { dirty: true } };
      }
    }
  }
  return { status: "ok", data: { dirty: false } };
}
