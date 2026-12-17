// LinkBridge 확장(서비스 워커).
// 1) 앞 탭의 주소 한 개를 내 PC의 LinkBridge 앱(127.0.0.1)에 알린다(가장자리 밀기용). 기록·외부 전송 없음.
// 2) 폰에서 온 "웹 조작" 명령을 앱에서 가져와(긴 폴링) 브라우저 안쪽(DOM)에서 실행하고 결과를 앱에 돌려준다.
//    화면 좌표를 쓰지 않으므로 창이 최소화돼 있어도 된다. chrome.debugger는 쓰지 않는다(경고 띠가 뜨기 때문).
import {
  STATUS, res, clip, buildTabList, isProtectedUrl, mapScriptError, validateCommand, SHOT_STEPS, SHOT_B64_MAX,
  detectBrowser, backoffMs, tokenFromFile, handoffCloseVerdict,
} from "./core.js";
import { pageSnapshot, pageClick, pageType, pageScroll, pageClickPoint, pageDirty } from "./page.js";

const PORTS = [47615, 47616, 47617];
let port = PORTS[0];
let snapCounter = Math.floor(Date.now() / 1000) % 1000000; // 서비스 워커가 다시 떠도 번호가 겹치지 않게 시간에서 시작
let looping = false;

// ───────────── 탭 주소 알리기(기존 기능) ─────────────
async function report() {
  let tabs;
  try { tabs = await chrome.tabs.query({ active: true, lastFocusedWindow: true }); } catch { return; }
  const t = tabs && tabs[0];
  if (!t || !t.url || !/^https?:\/\//i.test(t.url)) return;
  // 탭 번호·창의 탭 수·이 확장의 번호표는 "넘기면 원래 탭 닫기"가 어느 탭인지 가리키는 데 쓴다(앱 안에서만 쓰고 저장·전송하지 않는다).
  const o = { url: t.url, title: t.title || "" };
  if (Number.isInteger(t.id) && t.id >= 0) o.tab_id = t.id;
  try { o.win_tabs = (await chrome.tabs.query({ windowId: t.windowId })).length; } catch { /* 없으면 생략 */ }
  try { o.iid = (await getIdentity()).iid; } catch { /* 없으면 생략 */ }
  const body = JSON.stringify(o);
  for (const p of [port, ...PORTS.filter((x) => x !== port)]) {
    try {
      const r = await fetch(`http://127.0.0.1:${p}/tab`, { method: "POST", headers: { "content-type": "application/json" }, body });
      if (r.status === 204) { port = p; return; }
    } catch { /* 앱이 꺼져 있다: 다음에 다시 */ }
  }
}

// ───────────── 상태(팝업·옵션 화면이 읽는다) ─────────────
// state: connected(앱과 연결됨) | disconnected(앱을 못 찾음) | no_token(암호 없음) | bad_token(암호가 틀림)
let lastState = "";
async function setState(state) {
  if (state === lastState) return;
  lastState = state;
  try { await chrome.storage.local.set({ lb_state: { state, at: Date.now() } }); } catch { /* 무시 */ }
}
async function getToken() {
  try {
    const o = await chrome.storage.local.get("lb_token");
    if (typeof o.lb_token === "string" && o.lb_token.trim()) return o.lb_token.trim();
  } catch { /* 아래 파일로 */ }
  // 앱의 [확장 설치 도우미]가 폴더에 넣어 둔 파일(붙여 넣기 없이 연결된다). 앱이 암호를 새로 만들면 이 파일도 새로 써진다.
  try {
    const r = await fetch(chrome.runtime.getURL("app_token.json"), { cache: "no-store" });
    if (r.ok) return tokenFromFile(await r.json());
  } catch { /* 파일 없음 */ }
  return "";
}

// ───────────── 나는 누구(앱이 크롬·엣지·프로필을 구분한다) ─────────────
let identity = null;
async function getIdentity() {
  if (identity) return identity;
  const brands = (navigator.userAgentData && navigator.userAgentData.brands) || [];
  let braveApi = false;
  try { braveApi = !!(navigator.brave && (await navigator.brave.isBrave())); } catch { braveApi = false; }
  const browser = detectBrowser(navigator.userAgent, brands, braveApi);
  let iid = "";
  try {
    const o = await chrome.storage.local.get("lb_iid");
    iid = typeof o.lb_iid === "string" ? o.lb_iid : "";
    if (!/^[a-z0-9]{8,32}$/.test(iid)) {
      const a = new Uint8Array(8);
      crypto.getRandomValues(a);
      iid = Array.from(a, (x) => x.toString(16).padStart(2, "0")).join("");
      await chrome.storage.local.set({ lb_iid: iid });
    }
  } catch { iid = "tmp" + Math.random().toString(36).slice(2, 10); }
  identity = { browser, iid };
  return identity;
}

// ───────────── 명령 실행 ─────────────
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 탭이 로딩을 끝낼 때까지 최대 ms 기다린다. 끝났으면 탭, 아니면 null. */
async function waitComplete(tabId, ms) {
  const end = Date.now() + ms;
  for (;;) {
    const t = await chrome.tabs.get(tabId);
    if (t.status === "complete") return t;
    if (Date.now() >= end) return null;
    await sleep(150);
  }
}

/** DOM 조작 전 준비: 탭 존재·보호 페이지·잠든 탭·로딩 중 확인. 문제가 있으면 res, 없으면 {tab}. */
async function prepare(tabId) {
  let tab;
  try { tab = await chrome.tabs.get(tabId); } catch { return { err: res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요. 탭이 닫혔을 수 있어요.") }; }
  const url = tab.url || tab.pendingUrl || "";
  if (url && isProtectedUrl(url)) return { err: res(STATUS.BLOCKED, "이 페이지는 보호돼 조작할 수 없어요.") };
  if (tab.discarded) {
    try { await chrome.tabs.reload(tabId); } catch { /* 아래 로딩 확인이 처리 */ }
  }
  let done;
  try { done = await waitComplete(tabId, 5000); } catch { return { err: res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요. 탭이 닫혔을 수 있어요.") }; }
  if (!done) return { err: res(STATUS.LOADING, "페이지가 아직 로딩 중이에요. 잠시 뒤에 다시 해 보세요.") };
  if (!done.url || isProtectedUrl(done.url)) return { err: res(STATUS.BLOCKED, "이 페이지는 보호돼 조작할 수 없어요.") };
  return { tab: done };
}

async function inPage(tabId, func, args) {
  try {
    const r = await chrome.scripting.executeScript({ target: { tabId }, func, args });
    const v = r && r[0] && r[0].result;
    if (!v || typeof v.status !== "string") return res(STATUS.STALE, "페이지가 바뀌었어요. 요소를 다시 불러와 주세요.");
    return v;
  } catch (e) {
    return mapScriptError(e && e.message);
  }
}

/** 선택 권한 "debugger"를 받았는가(옵션 화면에서 사용자가 [진짜 클릭 허용]을 눌렀을 때만 있다). */
async function hasDebugger() {
  try { return await chrome.permissions.contains({ permissions: ["debugger"] }); } catch { return false; }
}
const NEED_DEBUGGER = () => res(STATUS.NO_PERMISSION, "확장 설정에서 [진짜 클릭 허용]을 켜야 해요. 켜면 브라우저 위쪽에 '디버깅 중' 띠가 떠요.");
const dbgSend = (target, method, params) => new Promise((resolve, reject) => {
  chrome.debugger.sendCommand(target, method, params || {}, (r) => {
    const e = chrome.runtime.lastError;
    if (e) reject(new Error(e.message)); else resolve(r);
  });
});
const dbgAttach = (target) => new Promise((resolve, reject) => {
  chrome.debugger.attach(target, "1.3", () => {
    const e = chrome.runtime.lastError;
    if (e) reject(new Error(e.message)); else resolve();
  });
});
const dbgDetach = (target) => new Promise((resolve) => { chrome.debugger.detach(target, () => { void chrome.runtime.lastError; resolve(); }); });

/** 브라우저가 만든 진짜 마우스 이벤트로 누른다(사이트가 `isTrusted:false` 이벤트를 무시할 때). 창이 최소화돼 있어도 되는지는 실기기 미확인. */
async function trustedClick(tabId, snap, n) {
  if (!(await hasDebugger())) return NEED_DEBUGGER();
  const pt = await inPage(tabId, pageClickPoint, [snap, n]);
  if (pt.status !== STATUS.OK) return pt;
  const target = { tabId };
  try {
    await dbgAttach(target);
    try {
      const { x, y } = pt.data;
      await dbgSend(target, "Input.dispatchMouseEvent", { type: "mouseMoved", x, y });
      await dbgSend(target, "Input.dispatchMouseEvent", { type: "mousePressed", x, y, button: "left", buttons: 1, clickCount: 1 });
      await dbgSend(target, "Input.dispatchMouseEvent", { type: "mouseReleased", x, y, button: "left", buttons: 0, clickCount: 1 });
    } finally { await dbgDetach(target); }
  } catch (e) {
    return res(STATUS.ERROR, "진짜 클릭을 못 했어요: " + clip(e && e.message, 60));
  }
  return res(STATUS.OK);
}

/** 최소화된 창·뒤쪽 탭의 사진: 디버거 권한이 있을 때만 `Page.captureScreenshot`. */
async function debuggerShot(tabId) {
  const target = { tabId };
  await dbgAttach(target);
  try {
    const m = await dbgSend(target, "Page.getLayoutMetrics");
    const vp = m.cssVisualViewport || m.cssLayoutViewport || {};
    const vw = vp.clientWidth || 0, vh = vp.clientHeight || 0;
    if (vw < 1 || vh < 1) return res(STATUS.UNSUPPORTED, "이 탭은 사진을 찍을 수 없어요.");
    for (const st of SHOT_STEPS) {
      const w = Math.min(st.w, vw);
      const scale = w / vw;
      const r = await dbgSend(target, "Page.captureScreenshot", { format: "jpeg", quality: Math.round(st.q * 100), clip: { x: 0, y: 0, width: vw, height: vh, scale } });
      if (r && r.data && r.data.length <= SHOT_B64_MAX) return res(STATUS.OK, "", { mime: "image/jpeg", b64: r.data, w: Math.round(w), h: Math.round(vh * scale) });
    }
    return res(STATUS.ERROR, "사진이 너무 커서 보낼 수 없어요.");
  } finally { await dbgDetach(target); }
}

function b64(buf) {
  const a = new Uint8Array(buf);
  let s = "";
  for (let i = 0; i < a.length; i += 0x8000) s += String.fromCharCode.apply(null, a.subarray(i, i + 0x8000));
  return btoa(s);
}

async function screenshot(tab) {
  const NO = res(STATUS.UNSUPPORTED, "이 상태에서는 사진을 못 찍어요. 브라우저 창이 최소화돼 있거나 이 탭이 앞에 없어요(확장 설정의 [진짜 클릭 허용]을 켜면 찍을 수 있어요).");
  // 가려진 탭·최소화된 창은 captureVisibleTab 이 안 되므로, 디버거 권한이 있으면 그쪽으로 찍는다.
  const viaDebugger = async () => {
    if (!(await hasDebugger())) return NO;
    try { return await debuggerShot(tab.id); } catch { return NO; }
  };
  if (!tab.active) return viaDebugger();
  let win;
  try { win = await chrome.windows.get(tab.windowId); } catch { return NO; }
  if (win.state === "minimized") return viaDebugger();
  let dataUrl;
  try { dataUrl = await chrome.tabs.captureVisibleTab(tab.windowId, { format: "jpeg", quality: 60 }); } catch { return NO; }
  try {
    const bmp = await createImageBitmap(await (await fetch(dataUrl)).blob());
    for (const st of SHOT_STEPS) {
      const w = Math.min(st.w, bmp.width);
      const h = Math.max(1, Math.round((bmp.height * w) / bmp.width));
      const cv = new OffscreenCanvas(w, h);
      cv.getContext("2d").drawImage(bmp, 0, 0, w, h);
      const blob = await cv.convertToBlob({ type: "image/jpeg", quality: st.q });
      const s = b64(await blob.arrayBuffer());
      if (s.length <= SHOT_B64_MAX) return res(STATUS.OK, "", { mime: "image/jpeg", b64: s, w, h });
    }
    return res(STATUS.ERROR, "사진이 너무 커서 보낼 수 없어요.");
  } catch {
    return res(STATUS.ERROR, "사진을 줄이지 못했어요.");
  }
}

async function execute(c) {
  const bad = validateCommand(c);
  if (bad) return bad;
  const a = c.args || {};
  try {
    switch (c.cmd) {
      case "tabs": {
        const [tabs, wins] = await Promise.all([chrome.tabs.query({}), chrome.windows.getAll()]);
        return res(STATUS.OK, "", { tabs: buildTabList(tabs, wins) });
      }
      case "new_tab": {
        const o = { active: true };
        if (a.url) o.url = a.url;
        if (a.window_id !== undefined) o.windowId = a.window_id;
        const t = await chrome.tabs.create(o);
        return res(STATUS.OK, "", { tab_id: t.id });
      }
      case "close_tab": {
        try { await chrome.tabs.get(c.tab_id); } catch { return res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요."); }
        await chrome.tabs.remove(c.tab_id);
        return res(STATUS.OK);
      }
      case "handoff_close": {
        // 폰이 열었다고 알린 뒤 앱이 시킨다. 닫으면 안 되는 사정이 하나라도 있으면 닫지 않고 이유만 돌려준다.
        let t;
        try { t = await chrome.tabs.get(c.tab_id); } catch { return res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요."); }
        let sib = [];
        try { sib = await chrome.tabs.query({ windowId: t.windowId }); } catch { sib = []; }
        const why = handoffCloseVerdict(t, sib, a.url);
        if (why) return res(STATUS.OK, "", { closed: false, reason: why });
        const d = await inPage(c.tab_id, pageDirty, []);
        if (d.status !== STATUS.OK || !d.data) return res(STATUS.OK, "", { closed: false, reason: "unchecked" });
        if (d.data.dirty) return res(STATUS.OK, "", { closed: false, reason: "form" });
        await chrome.tabs.remove(c.tab_id);
        return res(STATUS.OK, "", { closed: true });
      }
      case "activate_tab": {
        let t;
        try { t = await chrome.tabs.get(c.tab_id); } catch { return res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요."); }
        await chrome.tabs.update(c.tab_id, { active: true });
        // 기본은 창을 건드리지 않는다(최소화된 창을 복원하거나 앞으로 끌어오지 않는다). restore가 참일 때만.
        if (a.restore) await chrome.windows.update(t.windowId, { focused: true, state: "normal" });
        return res(STATUS.OK);
      }
      case "navigate": {
        try { await chrome.tabs.get(c.tab_id); } catch { return res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요."); }
        await chrome.tabs.update(c.tab_id, { url: a.url });
        return res(STATUS.OK);
      }
      case "reload": {
        try { await chrome.tabs.get(c.tab_id); } catch { return res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요."); }
        await chrome.tabs.reload(c.tab_id);
        return res(STATUS.OK);
      }
      case "back":
      case "forward": {
        try { await chrome.tabs.get(c.tab_id); } catch { return res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요."); }
        try {
          await (c.cmd === "back" ? chrome.tabs.goBack(c.tab_id) : chrome.tabs.goForward(c.tab_id));
        } catch {
          return res(STATUS.ERROR, c.cmd === "back" ? "더 이상 뒤로 갈 곳이 없어요." : "더 이상 앞으로 갈 곳이 없어요.");
        }
        return res(STATUS.OK);
      }
      default:
        break;
    }
    // 여기부터는 페이지 안쪽(DOM)을 건드리는 명령
    const p = await prepare(c.tab_id);
    if (p.err) return p.err;
    switch (c.cmd) {
      case "snapshot": {
        const id = ++snapCounter;
        return await inPage(c.tab_id, pageSnapshot, [id]);
      }
      case "click":
        if (a.trusted) return await trustedClick(c.tab_id, a.snap, a.el);
        return await inPage(c.tab_id, pageClick, [a.snap, a.el]);
      case "type":
        return await inPage(c.tab_id, pageType, [a.snap, a.el, a.text, !!a.enter, !!a.append]);
      case "scroll":
        return await inPage(c.tab_id, pageScroll, [a.dir, a.px || 0]);
      case "screenshot":
        return await screenshot(p.tab);
      default:
        return res(STATUS.INVALID, "알 수 없는 명령이에요.");
    }
  } catch (e) {
    return mapScriptError(e && e.message);
  }
}

// ───────────── 앱과 긴 폴링 ─────────────
async function post(path, token, body) {
  return fetch(`http://127.0.0.1:${port}${path}`, {
    method: "POST",
    headers: { "content-type": "application/json", "x-lb-token": token },
    body: JSON.stringify(body),
  });
}

async function handle(token, cmd) {
  let r;
  try { r = await execute(cmd); } catch (e) { r = mapScriptError(e && e.message); }
  const out = { id: cmd.id, status: r.status };
  if (r.message) out.message = clip(r.message, 100);
  if (r.data !== undefined) out.data = r.data;
  try { await post("/result", token, out); } catch { /* 앱이 사라졌다: 폰은 시간 초과로 안내받는다 */ }
}

// 폴링 한 번은 최대 20초(서비스 워커는 30초 동안 아무 일이 없으면 잠든다). 실패하면 1→2→4→8→15초씩 늘려 가며 다시 붙는다.
const POLL_SECS = 20;
async function loop() {
  if (looping) return;
  looping = true;
  let fails = 0;
  try {
    for (;;) {
      const token = await getToken();
      if (!token) { await setState("no_token"); return; }
      const me = await getIdentity();
      let found = false;
      for (const p of [port, ...PORTS.filter((x) => x !== port)]) {
        let r;
        try {
          r = await fetch(`http://127.0.0.1:${p}/cmd?wait=${POLL_SECS}&b=${me.browser}&i=${me.iid}`, { headers: { "x-lb-token": token } });
        } catch { continue; }
        found = true;
        port = p;
        if (r.status === 401) { await setState("bad_token"); await sleep(10000); break; }
        if (r.status === 200) {
          fails = 0;
          await setState("connected");
          let cmd = null;
          try { cmd = await r.json(); } catch { /* 무시 */ }
          if (cmd && typeof cmd.id === "number") handle(token, cmd); // 기다리지 않고 바로 다음 폴링(여러 명령 병행)
        } else if (r.status === 204) {
          fails = 0;
          await setState("connected");
        } else {
          await setState("disconnected"); // 다른 프로그램이 이 포트를 쓰는 듯: 다음 포트를 본다
          found = false;
          continue;
        }
        break;
      }
      if (!found) { fails += 1; await setState("disconnected"); await sleep(backoffMs(fails)); }
    }
  } finally {
    looping = false;
  }
}

// ───────────── 시작·깨우기 ─────────────
chrome.tabs.onActivated.addListener(report);
chrome.tabs.onUpdated.addListener((id, info) => { if (info.url || info.status === "complete") report(); });
chrome.windows.onFocusChanged.addListener(report);
chrome.runtime.onStartup.addListener(() => { report(); loop(); });
chrome.runtime.onInstalled.addListener(() => { report(); loop(); });
chrome.storage.onChanged.addListener((ch, area) => { if (area === "local" && ch.lb_token) { lastState = ""; loop(); } });
// 서비스 워커가 잠들면 알람이 깨워 폴링을 다시 시작한다.
chrome.alarms.create("lb-heartbeat", { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener((a) => { if (a.name === "lb-heartbeat") { report(); loop(); } });
loop();
