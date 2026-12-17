// 모든 화면이 함께 쓰는 작은 도우미. 다른 스크립트보다 먼저 불러온다.
// 허용 스위치를 바꾸다 실패하면: 스위치를 원래대로 돌리고, 이유를 한 줄로 보여 준다(조용히 삼키지 않는다).
(function () {
  function reason(err) {
    if (!err) return "";
    if (typeof err === "string") return err;
    return err.message || (typeof err.toString === "function" ? String(err) : "");
  }
  window.lbSwitchFail = function (input, err) {
    try { if (input && "checked" in input) input.checked = !input.checked; } catch (_) { /* 화면이 이미 사라졌을 수 있다 */ }
    var box = document.getElementById("lb-err");
    if (!box) {
      box = document.createElement("div");
      box.id = "lb-err"; box.className = "lb-err"; box.setAttribute("role", "alert");
      document.body.appendChild(box);
    }
    var r = reason(err);
    box.textContent = "설정을 바꾸지 못했어요" + (r ? ": " + r : ". 앱에서 다시 시도해 주세요.");
    box.hidden = false;
    clearTimeout(window.__lbErrTimer);
    window.__lbErrTimer = setTimeout(function () { box.hidden = true; }, 7000);
  };
})();
