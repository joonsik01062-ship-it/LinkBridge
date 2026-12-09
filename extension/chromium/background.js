// 앞 탭의 주소 한 개만 내 PC의 LinkBridge 앱(127.0.0.1)에 알린다. 기록·외부 전송 없음.
const PORTS = [47615, 47616, 47617];
let port = PORTS[0];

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

chrome.tabs.onActivated.addListener(report);
chrome.tabs.onUpdated.addListener((id, info) => { if (info.url || info.status === "complete") report(); });
chrome.windows.onFocusChanged.addListener(report);
chrome.runtime.onStartup.addListener(report);
chrome.runtime.onInstalled.addListener(report);
chrome.alarms.create("lb-heartbeat", { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener((a) => { if (a.name === "lb-heartbeat") report(); });
