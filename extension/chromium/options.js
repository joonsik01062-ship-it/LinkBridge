import { describeState } from "./state.js";
const $ = (id) => document.getElementById(id);
async function show() {
  const o = await chrome.storage.local.get(["lb_state", "lb_token"]);
  const [a, b] = describeState(o.lb_state);
  $("s").textContent = a;
  $("s").className = "s " + (o.lb_state && o.lb_state.state === "connected" ? "ok" : "no");
  $("d").textContent = b;
  $("t").placeholder = o.lb_token ? "저장돼 있어요(보안상 다시 보여 주지 않아요)" : "연결 암호 붙여 넣기";
}
$("save").addEventListener("click", async () => {
  const v = $("t").value.trim();
  if (v.length < 16 || /\s/.test(v)) { $("m").textContent = "암호가 너무 짧거나 공백이 들어 있어요. 앱에서 다시 복사해 주세요."; return; }
  await chrome.storage.local.set({ lb_token: v });
  $("t").value = "";
  $("m").textContent = "저장했어요. 잠시 뒤 위의 '앱 연결'이 [연결됨]으로 바뀌어요.";
});
$("clear").addEventListener("click", async () => {
  await chrome.storage.local.remove(["lb_token", "lb_state"]);
  $("m").textContent = "지웠어요.";
  show();
});
show();
chrome.storage.onChanged.addListener(show);

async function showDbg() {
  let on = false;
  try { on = await chrome.permissions.contains({ permissions: ["debugger"] }); } catch { on = false; }
  $("dbg-s").textContent = on ? "진짜 클릭: 허용됨" : "진짜 클릭: 꺼져 있어요";
}
$("dbg").addEventListener("click", async () => {
  try { await chrome.permissions.request({ permissions: ["debugger"] }); } catch { /* 사용자가 거절 */ }
  showDbg();
});
$("dbg-off").addEventListener("click", async () => {
  try { await chrome.permissions.remove({ permissions: ["debugger"] }); } catch { /* 무시 */ }
  showDbg();
});
showDbg();
