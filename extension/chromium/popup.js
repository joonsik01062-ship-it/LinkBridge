import { describeState } from "./state.js";
async function show() {
  const o = await chrome.storage.local.get("lb_state");
  const [a, b] = describeState(o.lb_state);
  document.getElementById("s").textContent = a;
  document.getElementById("d").textContent = b;
}
document.getElementById("o").addEventListener("click", () => chrome.runtime.openOptionsPage());
show();
chrome.storage.onChanged.addListener(show);
