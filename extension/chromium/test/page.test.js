import test from "node:test";
import assert from "node:assert/strict";
import { pageDirty, pageSnapshot, pageClick, pageType, pageScroll, pageClickPoint, pageFocusField } from "../page.js";

// ── 아주 작은 가짜 DOM ──
class El {
  constructor(tag, o = {}) {
    this.tagName = tag.toUpperCase();
    this.attrs = o.attrs || {};
    this.innerText = o.text ?? "";
    this.textContent = o.text ?? "";
    this.rect = o.rect || { width: 100, height: 20, top: 10, bottom: 30, left: 0, right: 100 };
    this.style = o.style || {};
    this.hidden = !!o.hidden;
    this.disabled = !!o.disabled;
    this.value = o.value ?? "";
    this.isConnected = true;
    this.parentElement = null;
    this.events = [];
    this.clicks = 0;
    this.labels = o.labels || [];
    this.form = o.form || null;
    this._st = 0;
    this.scrollHeight = o.scrollHeight ?? 0;
    this.clientHeight = o.clientHeight ?? 0;
    this.clientWidth = o.clientWidth ?? 0;
  }
  get scrollTop() { return this._st; }
  set scrollTop(v) { this._st = Math.max(0, Math.min(v, Math.max(0, this.scrollHeight - this.clientHeight))); }
  getAttribute(n) { return n in this.attrs ? this.attrs[n] : null; }
  getBoundingClientRect() { return this.rect; }
  scrollIntoView() {}
  focus() {}
  click() { this.clicks++; }
  dispatchEvent(e) { this.events.push(e.type); return true; }
  querySelector() { return null; }
}
class Ev { constructor(type, o = {}) { this.type = type; Object.assign(this, o); this.defaultPrevented = false; } }

function setup(els, extra = {}) {
  const doc = {
    title: "제목",
    querySelectorAll: (sel) => (sel.includes("a[href]") ? els : (extra.divs || [])),
    execCommand: () => false,
    elementFromPoint: () => extra.at || null,
    scrollingElement: extra.root || new El("html", { scrollHeight: 5000, clientHeight: 800 }),
    documentElement: null,
    body: {},
  };
  doc.documentElement = doc.scrollingElement;
  const g = globalThis;
  g.document = doc;
  g.innerHeight = 800;
  g.innerWidth = 1000;
  g.location = { hostname: "example.com" };
  g.getComputedStyle = (e) => ({ display: "block", visibility: "visible", opacity: "1", overflowY: "visible", ...e.style });
  g.MouseEvent = Ev; g.PointerEvent = Ev; g.KeyboardEvent = Ev; g.Event = Ev; g.InputEvent = Ev;
  g.HTMLInputElement = function () {};
  g.HTMLInputElement.prototype = P_INPUT;
  g.HTMLTextAreaElement = function () {};
  g.HTMLTextAreaElement.prototype = P_TA;
  delete g.__lbSnap;
  return doc;
}
const P_INPUT = {}; const P_TA = {};
for (const p of [P_INPUT, P_TA]) Object.defineProperty(p, "value", { get() { return this._v ?? ""; }, set(v) { this._v = v; this.value_set_by_native = true; }, configurable: true });
// 가짜 요소의 value는 own property라서 native setter를 쓰면 own을 덮지 못한다: 시험에서는 setter 호출 여부로 확인한다.

const btn = (t, o = {}) => new El("button", { text: t, ...o });

test("snapshot: 번호는 1부터, 숨김 제외, 최대 80개, 화면 안 먼저", () => {
  const els = [
    btn("아래쪽", { rect: { width: 50, height: 20, top: 2000, bottom: 2020, left: 0, right: 50 } }),
    btn("보임"),
    btn("숨김1", { hidden: true }),
    btn("숨김2", { style: { display: "none" } }),
    btn("숨김3", { style: { visibility: "hidden" } }),
    btn("크기0", { rect: { width: 0, height: 0, top: 0, bottom: 0, left: 0, right: 0 } }),
    btn("접근성숨김", { attrs: { "aria-hidden": "true" } }),
    new El("input", { attrs: { type: "hidden" }, value: "x" }),
  ];
  setup(els);
  const r = pageSnapshot(7);
  assert.equal(r.status, "ok");
  assert.equal(r.data.snap, 7);
  assert.deepEqual(r.data.elements.map((e) => [e.n, e.label]), [[1, "보임"], [2, "아래쪽"]]);
  assert.equal(globalThis.__lbSnap.id, 7);
  assert.equal(globalThis.__lbSnap.els.length, 2);

  const many = Array.from({ length: 100 }, (_, i) => btn("b" + i));
  setup(many);
  const r2 = pageSnapshot(8);
  assert.equal(r2.data.elements.length, 80);
  assert.equal(r2.data.truncated, true);
  assert.equal(r2.data.elements[79].n, 80);
});

test("snapshot: 비밀번호·입력칸의 값은 읽지 않는다", () => {
  const pw = new El("input", { attrs: { type: "password", placeholder: "암호" }, value: "SECRET-PW-1234" });
  const txt = new El("input", { attrs: { type: "text", name: "q" }, value: "내가 쓴 검색어" });
  const ta = new El("textarea", { text: "써 놓은 긴 글 SECRET-TA", value: "SECRET-TA" });
  const submit = new El("input", { attrs: { type: "submit", value: "로그인" }, value: "로그인" });
  const pw2 = new El("input", { attrs: { type: "password" }, value: "SECRET-PW-5678" });
  setup([pw, txt, ta, submit, pw2]);
  const r = pageSnapshot(1);
  const dump = JSON.stringify(r);
  assert.ok(!dump.includes("SECRET"), dump);
  assert.ok(!dump.includes("내가 쓴 검색어"), dump);
  const e = r.data.elements;
  assert.deepEqual([e[0].role, e[0].kind, e[0].label], ["input", "password", "암호"]);
  assert.deepEqual([e[1].role, e[1].label], ["input", "q"]);
  assert.equal(e[2].role, "textarea");
  assert.equal(e[2].label, "", "textarea는 안의 글(textContent)을 이름으로 쓰지 않는다");
  assert.deepEqual([e[3].role, e[3].label], ["button", "로그인"]);
  assert.equal(e[4].label, "비밀번호 입력칸");
});

test("snapshot: 글자는 60자까지, 공백 정리", () => {
  setup([btn("가".repeat(100)), btn("  여러   줄\n글자  ")]);
  const e = pageSnapshot(1).data.elements;
  assert.equal(Array.from(e[0].label).length, 60);
  assert.equal(e[1].label, "여러 줄 글자");
});

test("click: 번호로 누른다 / 다른 snap이면 stale / 사라진 요소 stale / 비활성", () => {
  const a = btn("a"), b = btn("b", { disabled: true });
  setup([a, b]);
  pageSnapshot(5);
  assert.equal(pageClick(4, 1).status, "stale");
  assert.equal(pageClick(5, 1).status, "ok");
  assert.equal(a.clicks, 1);
  assert.deepEqual(a.events, ["pointerdown", "mousedown", "pointerup", "mouseup"]);
  assert.equal(pageClick(5, 2).status, "error");
  assert.equal(pageClick(5, 9).status, "stale");
  a.isConnected = false;
  assert.equal(pageClick(5, 1).status, "stale");
  delete globalThis.__lbSnap; // 페이지 이동
  assert.equal(pageClick(5, 1).status, "stale");
});

test("type: 입력칸에 글자를 넣고 값은 돌려주지 않는다 / 입력칸이 아니면 거절 / 엔터는 폼 제출", () => {
  const form = { submitted: 0, requestSubmit() { this.submitted++; } };
  const inp = new El("input", { attrs: { type: "text" }, form, value: "" });
  const pw = new El("input", { attrs: { type: "password" }, value: "" });
  const cb = new El("input", { attrs: { type: "checkbox" } });
  const ro = new El("input", { attrs: { type: "text" } }); ro.readOnly = true;
  setup([inp, pw, cb, ro, btn("x")]);
  pageSnapshot(2);
  const r = pageType(2, 1, "안녕", true, false);
  assert.equal(r.status, "ok");
  assert.deepEqual(Object.keys(r), ["status"], "결과에 값이 없다");
  assert.equal(inp._v ?? inp.value, "안녕");
  assert.ok(inp.events.includes("input") && inp.events.includes("change") && inp.events.includes("keydown"));
  assert.equal(form.submitted, 1);
  assert.equal(pageType(2, 2, "pw", false, false).status, "ok"); // 비밀번호 칸에 넣는 것은 허용(읽지는 않는다)
  assert.equal(pageType(2, 3, "x", false, false).status, "error");
  assert.equal(pageType(2, 4, "x", false, false).status, "error");
  assert.equal(pageType(2, 5, "x", false, false).status, "error");
  assert.equal(pageType(1, 1, "x", false, false).status, "stale");
});

test("scroll: 창 전체 → 안쪽 영역 → 끝이면 안내", () => {
  const root = new El("html", { scrollHeight: 5000, clientHeight: 800 });
  setup([], { root });
  assert.equal(pageScroll("down", 0).status, "ok");
  assert.equal(root.scrollTop, 640); // 화면 높이의 80%
  pageScroll("down", 100);
  assert.equal(root.scrollTop, 740);
  pageScroll("up", 40);
  assert.equal(root.scrollTop, 700);
  pageScroll("top", 0);
  assert.equal(root.scrollTop, 0);
  const r = pageScroll("up", 0);
  assert.equal(r.status, "ok");
  assert.equal(r.data.moved, "none");

  // 창은 안 움직이고 안쪽 영역만 스크롤되는 사이트
  const root2 = new El("html", { scrollHeight: 800, clientHeight: 800 });
  const inner = new El("div", { scrollHeight: 3000, clientHeight: 700, style: { overflowY: "auto" } });
  setup([], { root: root2, at: inner });
  Object.defineProperty(root2, "scrollTop", { get() { return 0; }, set() {} }); // 창은 못 움직인다
  const r2 = pageScroll("down", 0);
  assert.equal(r2.data.moved, "inner");
  assert.equal(inner.scrollTop, 640);
});

test("clickPoint: 가운데 좌표를 돌려주고(누르지는 않는다) 오래된 번호·잠긴 버튼·크기 0은 거절", () => {
  const a = btn("a", { rect: { width: 100, height: 40, top: 100, bottom: 140, left: 200, right: 300 } });
  const off = btn("b", { disabled: true });
  setup([a, off]);
  pageSnapshot(8);
  const p = pageClickPoint(8, 1);
  assert.equal(p.status, "ok");
  assert.deepEqual(p.data, { x: 250, y: 120 });
  assert.equal(a.clicks, 0, "DOM click 을 부르지 않는다");
  assert.equal(pageClickPoint(7, 1).status, "stale");
  assert.equal(pageClickPoint(8, 2).status, "error");
  a.rect = { width: 0, height: 0, top: 0, bottom: 0, left: 0, right: 0 };
  assert.equal(pageClickPoint(8, 1).status, "stale");
});

test("focusField: 입력칸만 통과하고 값은 읽지 않는다", () => {
  const inp = new El("input", { attrs: { type: "text" }, value: "비밀" });
  inp.select = () => { inp.selected = true; };
  const pw = new El("input", { attrs: { type: "password" }, value: "x" });
  const cb = new El("input", { attrs: { type: "checkbox" } });
  setup([inp, pw, cb, btn("x")]);
  pageSnapshot(3);
  const r = pageFocusField(3, 1, false);
  assert.equal(r.status, "ok");
  assert.equal(inp.selected, true, "덧붙이지 않으면 기존 글을 선택해 둔다");
  assert.equal(JSON.stringify(r).includes("비밀"), false);
  assert.equal(pageFocusField(3, 3, false).status, "error");
  assert.equal(pageFocusField(3, 4, false).status, "error");
  assert.equal(pageFocusField(2, 1, false).status, "stale");
});

test("pageDirty: 처음 값과 다른 입력·체크가 있을 때만 true(값은 보내지 않는다)", () => {
  const withDefault = (tag, attrs, v, d, extra = {}) => Object.assign(new El(tag, { attrs, value: v }), { defaultValue: d }, extra);
  const run = (els, active) => {
    const doc = setup([]);
    doc.querySelectorAll = () => els;
    doc.activeElement = active || null;
    return pageDirty();
  };
  // 서버가 미리 채운 칸은 그대로면 깨끗하다
  assert.deepEqual(run([withDefault("input", { type: "text" }, "검색어", "검색어"), withDefault("textarea", {}, "", "")]).data, { dirty: false });
  // 입력창을 고치면 더럽다
  assert.deepEqual(run([withDefault("input", { type: "text" }, "고침", "")]).data, { dirty: true });
  assert.deepEqual(run([withDefault("input", { type: "password" }, "pw", "")]).data, { dirty: true });
  assert.deepEqual(run([withDefault("textarea", {}, "쓰는 중", "")]).data, { dirty: true });
  assert.deepEqual(run([withDefault("input", { type: "checkbox" }, "on", "on", { checked: true, defaultChecked: false })]).data, { dirty: true });
  // 숨은 칸·버튼·파일 칸은 보지 않는다
  assert.deepEqual(run([withDefault("input", { type: "hidden" }, "x", ""), withDefault("input", { type: "submit" }, "보내기", "")]).data, { dirty: false });
  // 편집 가능한 영역은 포커스가 있고 글이 있을 때만
  const ce = new El("div", { attrs: { contenteditable: "true" }, text: "쓰던 글" });
  assert.deepEqual(run([ce], ce).data, { dirty: true });
  assert.deepEqual(run([ce], null).data, { dirty: false });
  assert.deepEqual(run([]).data, { dirty: false });
});
