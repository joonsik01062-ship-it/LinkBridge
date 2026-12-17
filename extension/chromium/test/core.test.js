import test from "node:test";
import assert from "node:assert/strict";
import { handoffCloseVerdict, isHttpUrl, isProtectedUrl, describeUrl, buildTabList, mapScriptError, validateCommand, clip, STATUS } from "../core.js";

test("isHttpUrl: http/https만, 2000자 이하", () => {
  assert.ok(isHttpUrl("https://example.com/a?b=1"));
  assert.ok(isHttpUrl("http://localhost:3000/"));
  for (const u of ["javascript:alert(1)", "file:///c:/x", "chrome://settings", "data:text/html,x", "ftp://a.com", "https://a.com/ b", "https://a.com/\n", "", "not a url", "https://u:p@a.com/", 'https://a.com/"x', "https://a.com/\\x", 5, null]) {
    assert.equal(isHttpUrl(u), false, String(u));
  }
  assert.equal(isHttpUrl("https://a.com/" + "a".repeat(1986)), true); // 정확히 2000자
  assert.equal(isHttpUrl("https://a.com/" + "a".repeat(1987)), false);
});

test("isProtectedUrl: 설정·확장·웹스토어·file 거절", () => {
  for (const u of ["chrome://settings", "edge://extensions", "chrome-extension://abc/x.html", "about:blank", "file:///x", "view-source:https://a.com", "devtools://x", "https://chromewebstore.google.com/detail/x", "https://chrome.google.com/webstore/x", "https://microsoftedge.microsoft.com/addons/x", "", undefined, "garbage"]) {
    assert.equal(isProtectedUrl(u), true, String(u));
  }
  for (const u of ["https://example.com/", "http://127.0.0.1:8080/", "https://chrome.google.com/other", "https://microsoftedge.microsoft.com/other"]) {
    assert.equal(isProtectedUrl(u), false, u);
  }
});

test("describeUrl: 검색어·토큰이 든 ?와 #는 버린다", () => {
  assert.deepEqual(describeUrl("https://www.example.com/a/b?token=SECRET#frag"), { host: "www.example.com", path: "/a/b" });
  assert.deepEqual(describeUrl("https://example.com/"), { host: "example.com", path: "" });
  assert.equal(describeUrl("https://example.com/" + "x".repeat(200)).path.length, 60);
  assert.equal(describeUrl("chrome://extensions/").host, "chrome://extensions");
  assert.deepEqual(describeUrl("???"), { host: "", path: "" });
});

test("buildTabList: 최소화 창 표시·50개 제한·전체 주소 없음", () => {
  const tabs = Array.from({ length: 70 }, (_, i) => ({ id: i, windowId: i % 2 ? 2 : 1, title: "가".repeat(300), url: "https://a.com/p?q=SECRET", active: i < 2 }));
  const l = buildTabList(tabs, [{ id: 1, state: "normal" }, { id: 2, state: "minimized" }]);
  assert.equal(l.length, 50);
  assert.equal(l[0].minimized, false);
  assert.equal(l[1].minimized, true);
  assert.equal(l[0].title.length, 120);
  assert.ok(!JSON.stringify(l).includes("SECRET"));
  assert.deepEqual(buildTabList([{ id: -1 }, { windowId: 1 }], []), []);
});

test("mapScriptError", () => {
  assert.equal(mapScriptError("No tab with id: 5.").status, STATUS.TAB_NOT_FOUND);
  assert.equal(mapScriptError("Cannot access contents of url \"chrome://x\".").status, STATUS.BLOCKED);
  assert.equal(mapScriptError("The extensions gallery cannot be scripted.").status, STATUS.BLOCKED);
  assert.equal(mapScriptError("Cannot access a chrome:// URL").status, STATUS.BLOCKED);
  assert.equal(mapScriptError("Missing host permission for the tab").status, STATUS.NO_PERMISSION);
  assert.equal(mapScriptError("Tabs cannot be edited right now (user may be dragging a tab).").status, STATUS.LOADING);
  assert.equal(mapScriptError("Frame with ID 0 was removed.").status, STATUS.STALE);
  const e = mapScriptError("뭔가 이상한 오류 ".repeat(30));
  assert.equal(e.status, STATUS.ERROR);
  assert.ok(e.message.length <= 100);
});

test("validateCommand: 경계값", () => {
  const ok = (c) => assert.equal(validateCommand(c), null, JSON.stringify(c));
  const no = (c) => assert.equal(validateCommand(c)?.status, "invalid", JSON.stringify(c));
  ok({ cmd: "tabs" });
  ok({ cmd: "new_tab" });
  ok({ cmd: "new_tab", args: { url: "https://a.com", window_id: 3 } });
  ok({ cmd: "click", tab_id: 1, args: { snap: 3, el: 80 } });
  ok({ cmd: "type", tab_id: 1, args: { snap: 3, el: 1, text: "가".repeat(500) } });
  ok({ cmd: "scroll", tab_id: 1, args: { dir: "down", px: 10000 } });
  ok({ cmd: "navigate", tab_id: 0, args: { url: "https://a.com/" } });
  ok({ cmd: "handoff_close", tab_id: 4, args: { url: "https://a.com/x" } });
  no({ cmd: "handoff_close", tab_id: 4, args: { url: "javascript:1" } });
  no({ cmd: "handoff_close", args: { url: "https://a.com/x" } });
  no({ cmd: "handoff_close", tab_id: 4 });
  no(null);
  no({ cmd: "click", args: { snap: 3, el: 1 } }); // 탭 없음
  no({ cmd: "click", tab_id: 1, args: { snap: 3, el: 81 } });
  no({ cmd: "click", tab_id: 1, args: { snap: 3, el: 0 } });
  no({ cmd: "type", tab_id: 1, args: { snap: 3, el: 1, text: "가".repeat(501) } });
  no({ cmd: "type", tab_id: 1, args: { snap: 3, el: 1 } });
  no({ cmd: "scroll", tab_id: 1, args: { dir: "left" } });
  no({ cmd: "scroll", tab_id: 1, args: { dir: "up", px: 0 } });
  no({ cmd: "navigate", tab_id: 1, args: { url: "javascript:1" } });
  no({ cmd: "new_tab", args: { url: "file:///x" } });
  no({ cmd: "hack", tab_id: 1 });
  no({ cmd: "reload", tab_id: -3 });
  no({ cmd: "reload", tab_id: 1.5 });
});

test("clip: 코드 포인트·제어문자", () => {
  assert.equal(clip("a\nb\u0000c", 10), "a b c");
  assert.equal(Array.from(clip("😀".repeat(10), 3)).length, 3);
});

import { detectBrowser, backoffMs, tokenFromFile } from "../core.js";

test("detectBrowser: 엣지·크롬·오페라·비발디·브레이브를 가른다", () => {
  const chromeUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";
  assert.equal(detectBrowser(chromeUa, [], false), "chrome");
  assert.equal(detectBrowser(chromeUa + " Edg/130.0.0.0", [], false), "edge");
  assert.equal(detectBrowser(chromeUa, [{ brand: "Microsoft Edge" }], false), "edge");
  assert.equal(detectBrowser(chromeUa + " OPR/115.0", [], false), "opera");
  assert.equal(detectBrowser(chromeUa + " Vivaldi/6.9", [], false), "vivaldi");
  assert.equal(detectBrowser(chromeUa, [], true), "brave");
  assert.equal(detectBrowser("", undefined, undefined), "chrome");
});

test("backoffMs: 1초에서 두 배씩 늘어 15초에서 멈춘다", () => {
  assert.deepEqual([1, 2, 3, 4, 5, 6, 50].map(backoffMs), [1000, 2000, 4000, 8000, 15000, 15000, 15000]);
  assert.equal(backoffMs(0), 1000);
  assert.equal(backoffMs(NaN), 1000);
});

test("tokenFromFile: 짧거나 공백이 든 암호는 버린다", () => {
  assert.equal(tokenFromFile({ token: "abcdefghjkmnpqrstuvwxyz234567899" }), "abcdefghjkmnpqrstuvwxyz234567899");
  assert.equal(tokenFromFile({ token: "short" }), "");
  assert.equal(tokenFromFile({ token: "abcdefghjkmn pqrstuvwxyz2345" }), "");
  assert.equal(tokenFromFile(null), "");
  assert.equal(tokenFromFile({ token: 5 }), "");
});

test("handoffCloseVerdict: 주소가 같고 다른 탭이 남을 때만 닫아도 된다", () => {
  const tab = { id: 4, url: "https://a.com/x?y=1", pinned: false };
  const two = [tab, { id: 5 }];
  assert.equal(handoffCloseVerdict(tab, two, "https://a.com/x?y=1"), null);
  assert.equal(handoffCloseVerdict(tab, two, "https://a.com/x?y=1#frag"), null); // 같은 페이지 안 이동
  assert.equal(handoffCloseVerdict(tab, two, "https://a.com/other"), "changed");
  assert.equal(handoffCloseVerdict({ ...tab, url: "", pendingUrl: "https://a.com/x?y=1" }, two, "https://a.com/x?y=1"), null);
  assert.equal(handoffCloseVerdict(tab, [tab], "https://a.com/x?y=1"), "last_tab");
  assert.equal(handoffCloseVerdict(tab, [], "https://a.com/x?y=1"), "last_tab");
  assert.equal(handoffCloseVerdict({ ...tab, pinned: true }, two, "https://a.com/x?y=1"), "pinned");
  assert.equal(handoffCloseVerdict(null, two, "https://a.com/"), "changed");
});
