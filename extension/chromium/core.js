// 순수 함수 모음(브라우저 API 없이 Node로 시험한다). 서비스 워커(background.js)가 가져다 쓴다.

export const MAX_TEXT = 500;
export const MAX_URL = 2000;
export const MAX_ELEMENTS = 80;

/** 명령이 돌려줄 수 있는 상태 이름. 앱(Rust)과 같은 목록이다. */
export const STATUS = Object.freeze({
  OK: "ok",
  TAB_NOT_FOUND: "tab_not_found",
  STALE: "stale",
  LOADING: "loading",
  BLOCKED: "blocked",
  NO_PERMISSION: "no_extension_permission",
  UNSUPPORTED: "unsupported",
  INVALID: "invalid",
  ERROR: "error",
});

export function res(status, message, data) {
  const r = { status };
  if (message) r.message = String(message).slice(0, 100);
  if (data !== undefined) r.data = data;
  return r;
}

/** 글자 수(코드 포인트 기준)로 자르고 제어 문자는 공백으로. */
export function clip(s, max) {
  return Array.from(String(s ?? ""))
    .map((c) => (c < " " || c === "\u007f" ? " " : c))
    .slice(0, max)
    .join("");
}

/** http/https 주소만, 길이 2000 이하, 공백·제어 문자 없음. */
export function isHttpUrl(u) {
  if (typeof u !== "string" || u.length === 0 || u.length > MAX_URL) return false;
  if (/[\s\u0000-\u001f\u007f\\"]/.test(u)) return false;
  let p;
  try {
    p = new URL(u);
  } catch {
    return false;
  }
  return (p.protocol === "http:" || p.protocol === "https:") && p.hostname.length > 0 && !p.username && !p.password;
}


/** 확장이 조작할 수 없는(또는 조작하면 안 되는) 주소인가: chrome://·확장 페이지·웹 스토어·file: 등. */
export function isProtectedUrl(u) {
  if (typeof u !== "string" || u === "") return true;
  let p;
  try {
    p = new URL(u);
  } catch {
    return true;
  }
  if (p.protocol !== "http:" && p.protocol !== "https:") return true;
  if (p.hostname === "chrome.google.com" && p.pathname.startsWith("/webstore")) return true;
  if (p.hostname === "chromewebstore.google.com") return true;
  if (p.hostname === "microsoftedge.microsoft.com" && p.pathname.startsWith("/addons")) return true;
  return false;
}

/** 폰에 보여 줄 짧은 설명: 도메인 + 경로 일부(검색어·토큰이 든 `?`·`#` 뒤는 버린다). */
export function describeUrl(u) {
  try {
    const p = new URL(u);
    if (p.protocol === "http:" || p.protocol === "https:") {
      return { host: clip(p.host, 100), path: clip(p.pathname === "/" ? "" : p.pathname, 60) };
    }
    return { host: clip(`${p.protocol}//${p.host}`.replace(/\/\/$/, ""), 100), path: "" };
  } catch {
    return { host: "", path: "" };
  }
}

/** chrome.tabs.query 결과 + chrome.windows.getAll 결과 -> 폰으로 보낼 탭 목록(최대 50개). */
export function buildTabList(tabs, windows) {
  const minimized = new Map((windows || []).map((w) => [w.id, w.state === "minimized"]));
  return (tabs || [])
    .filter((t) => Number.isInteger(t.id) && t.id >= 0)
    .slice(0, 50)
    .map((t) => {
      const d = describeUrl(t.url || t.pendingUrl || "");
      return {
        id: t.id,
        window_id: t.windowId ?? 0,
        title: clip(t.title || "", 120),
        host: d.host,
        path: d.path,
        active: !!t.active,
        minimized: !!minimized.get(t.windowId),
      };
    });
}

/** executeScript 등이 던진 오류 글자 -> 상태. */
export function mapScriptError(message) {
  const m = String(message || "");
  if (/No tab with id|tab was closed|Tabs cannot be edited right now/i.test(m)) {
    return /edited right now/i.test(m) ? res(STATUS.LOADING, "탭이 지금 바뀌는 중이에요. 잠시 뒤에 다시 해 보세요.") : res(STATUS.TAB_NOT_FOUND, "탭을 찾지 못했어요.");
  }
  if (/Cannot access|cannot be scripted|extensions gallery|chrome:\/\/|devtools/i.test(m)) {
    return res(STATUS.BLOCKED, "이 페이지는 보호돼 조작할 수 없어요.");
  }
  if (/Missing host permission|permission/i.test(m)) {
    return res(STATUS.NO_PERMISSION, "확장에 이 사이트를 조작할 권한이 없어요. 확장 설정에서 '모든 사이트'를 허용해 주세요.");
  }
  if (/frame with id .* was removed|Frame .* was removed|navigat/i.test(m)) {
    return res(STATUS.STALE, "페이지가 바뀌었어요. 요소를 다시 불러와 주세요.");
  }
  return res(STATUS.ERROR, clip(m, 80) || "알 수 없는 오류");
}

function int(v, min, max) {
  return Number.isInteger(v) && v >= min && v <= max;
}

/**
 * 앱이 보낸 명령을 다시 검사한다(앱이 이미 검사하지만 확장도 믿지 않는다).
 * 반환: null(문제 없음) 또는 거절 res.
 */
export function validateCommand(c) {
  const bad = (m) => res(STATUS.INVALID, m);
  if (!c || typeof c !== "object" || typeof c.cmd !== "string") return bad("명령 모양이 올바르지 않아요.");
  const a = c.args && typeof c.args === "object" ? c.args : {};
  const needsTab = !["tabs", "new_tab"].includes(c.cmd);
  if (needsTab && !int(c.tab_id, 0, 2147483647)) return bad("대상 탭이 올바르지 않아요.");
  switch (c.cmd) {
    case "tabs":
    case "snapshot":
    case "reload":
    case "back":
    case "forward":
    case "close_tab":
    case "screenshot":
    case "activate_tab":
      return null;
    case "handoff_close":
      return isHttpUrl(a.url) ? null : bad("http나 https로 시작하는 올바른 주소가 필요해요.");
    case "click":
      return int(a.snap, 0, 4294967295) && int(a.el, 1, MAX_ELEMENTS) ? null : bad("요소 번호가 올바르지 않아요.");
    case "type":
      if (!(int(a.snap, 0, 4294967295) && int(a.el, 1, MAX_ELEMENTS))) return bad("요소 번호가 올바르지 않아요.");
      if (typeof a.text !== "string" || Array.from(a.text).length > MAX_TEXT) return bad("글자는 500자까지 보낼 수 있어요.");
      return null;
    case "scroll":
      if (!["up", "down", "top", "bottom"].includes(a.dir)) return bad("스크롤 방향이 올바르지 않아요.");
      if (a.px !== undefined && !int(a.px, 1, 10000)) return bad("스크롤 크기가 올바르지 않아요.");
      return null;
    case "navigate":
      return isHttpUrl(a.url) ? null : bad("http나 https로 시작하는 올바른 주소만 열 수 있어요.");
    case "new_tab":
      if (a.url !== undefined && !isHttpUrl(a.url)) return bad("http나 https로 시작하는 올바른 주소만 열 수 있어요.");
      if (a.window_id !== undefined && !int(a.window_id, 0, 2147483647)) return bad("창 번호가 올바르지 않아요.");
      return null;
    default:
      return bad("알 수 없는 명령이에요.");
  }
}

/**
 * 어느 브라우저인지 알아낸다(앱이 크롬·엣지를 구분해 탭을 묶어 보여 주려고 알린다). 값: edge · opera · vivaldi · brave · chrome.
 * @param {string} ua navigator.userAgent  @param {Array<{brand:string}>} [brands] navigator.userAgentData.brands  @param {boolean} [braveApi] navigator.brave 가 있는가
 */
export function detectBrowser(ua, brands, braveApi) {
  const u = String(ua || "");
  const b = (brands || []).map((x) => String((x && x.brand) || "").toLowerCase());
  if (/\bEdg(e|A|iOS)?\//.test(u) || b.some((x) => x.includes("microsoft edge"))) return "edge";
  if (/\bOPR\//.test(u) || b.some((x) => x.includes("opera"))) return "opera";
  if (/\bVivaldi\//.test(u) || b.some((x) => x.includes("vivaldi"))) return "vivaldi";
  if (braveApi || b.some((x) => x.includes("brave"))) return "brave";
  return "chrome";
}

/** 재접속 대기(ms): 1초에서 시작해 두 배씩 늘려 15초까지. `fails`는 연달아 실패한 횟수(1부터). */
export function backoffMs(fails) {
  const n = Math.max(1, Math.floor(fails) || 1);
  return Math.min(15000, 1000 * 2 ** Math.min(n - 1, 4));
}

/** 앱이 넣어 준 파일(app_token.json)에서 연결 암호를 읽는다. 모양이 이상하면 빈 문자열. */
export function tokenFromFile(obj) {
  const t = obj && typeof obj.token === "string" ? obj.token.trim() : "";
  return t.length >= 16 && !/\s/.test(t) ? t : "";
}

/** 사진 줄이기 계획: 폭·품질 후보(앞에서부터 시도해 base64가 한도 이하가 되는 첫 번째를 쓴다). */
export const SHOT_STEPS = Object.freeze([
  { w: 480, q: 0.55 },
  { w: 400, q: 0.45 },
  { w: 320, q: 0.4 },
  { w: 240, q: 0.35 },
]);
/** base64 글자 수 한도(앱의 제한 52000보다 작게). */
export const SHOT_B64_MAX = 48000;

/** 주소 비교용: `#조각`은 떼고 본다(같은 페이지 안 이동은 다른 곳으로 간 것이 아니다). */
function stripHash(u) {
  return String(u || "").split("#")[0];
}

/**
 * 폰으로 넘긴 뒤 원래 탭을 닫아도 되는지(쓰다 만 입력 검사 전의 단계). 닫으면 안 되는 이유 이름을 돌려주고, 괜찮으면 null.
 * `tab`: chrome.tabs.get 결과, `siblings`: 같은 창의 탭 목록, `wantedUrl`: 넘길 때의 주소.
 * 이유: changed(주소가 바뀜) · last_tab(창의 마지막 탭: 닫으면 창이 사라진다) · pinned(고정 탭).
 */
export function handoffCloseVerdict(tab, siblings, wantedUrl) {
  if (!tab || stripHash(tab.url || tab.pendingUrl) !== stripHash(wantedUrl)) return "changed";
  if (!Array.isArray(siblings) || siblings.length <= 1) return "last_tab";
  if (tab.pinned) return "pinned";
  return null;
}
