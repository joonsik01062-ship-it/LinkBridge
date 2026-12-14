// LinkBridge 확장(서비스 워커).
// 1) 앞 탭의 주소 한 개를 내 PC의 LinkBridge 앱(127.0.0.1)에 알린다(가장자리 밀기용). 기록·외부 전송 없음.
// 2) 폰에서 온 "웹 조작" 명령을 앱에서 가져와(긴 폴링) 브라우저 안쪽(DOM)에서 실행하고 결과를 앱에 돌려준다.
//    화면 좌표를 쓰지 않으므로 창이 최소화돼 있어도 된다. chrome.debugger는 쓰지 않는다(경고 띠가 뜨기 때문).
import {
  STATUS, res, clip, buildTabList, isProtectedUrl, mapScriptError, validateCommand, SHOT_STEPS, SHOT_B64_MAX,
} from "./core.js";
import { pageSnapshot, pageClick, pageType, pageScroll } from "./page.js";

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
  const body = JSON.stringify({ url: t.url, title: t.title || "" });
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
    return typeof o.lb_token === "string" ? o.lb_token.trim() : "";
  } catch { return ""; }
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

function b64(buf) {
  const a = new Uint8Array(buf);
  let s = "";
  for (let i = 0; i < a.length; i += 0x8000) s += String.fromCharCode.apply(null, a.subarray(i, i + 0x8000));
  return btoa(s);
}

async function screenshot(tab) {
  const NO = res(STATUS.UNSUPPORTED, "이 상태에서는 사진을 못 찍어요. 브라우저 창이 최소화돼 있거나 이 탭이 앞에 없어요.");
  if (!tab.active) return NO;
  let win;
  try { win = await chrome.windows.get(tab.windowId); } catch { return NO; }
  if (win.state === "minimized") return NO;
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

async function loop() {
  if (looping) return;
  looping = true;
  try {
    for (;;) {
      const token = await getToken();
      if (!token) { await setState("no_token"); return; }
      let found = false;
      for (const p of [port, ...PORTS.filter((x) => x !== port)]) {
        let r;
        try {
          r = await fetch(`http://127.0.0.1:${p}/cmd?wait=25`, { headers: { "x-lb-token": token } });
        } catch { continue; }
        found = true;
        port = p;
        if (r.status === 401) { await setState("bad_token"); await sleep(10000); break; }
        if (r.status === 200) {
          await setState("connected");
          let cmd = null;
          try { cmd = await r.json(); } catch { /* 무시 */ }
          if (cmd && typeof cmd.id === "number") handle(token, cmd); // 기다리지 않고 바로 다음 폴링(여러 명령 병행)
        } else if (r.status === 204) {
          await setState("connected");
        } else {
          await setState("disconnected"); // 다른 프로그램이 이 포트를 쓰는 듯: 다음 포트를 본다
          found = false;
          continue;
        }
        break;
      }
      if (!found) { await setState("disconnected"); await sleep(3000); }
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
