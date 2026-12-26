// 시작 장면. 처음 한 번은 긴 영상(15.5초), 그 뒤로는 로고만 약 1.5초. 누르거나 Esc로 건너뛴다. 설정에서 다시 볼 수 있다.
(function () {
  "use strict";
  var KEY = "lb-intro-seen";
  function seen() { try { return localStorage.getItem(KEY) === "1"; } catch (_) { return true; } }
  function mark() { try { localStorage.setItem(KEY, "1"); } catch (_) { /* 저장이 막혀 있으면 다음에 다시 나온다 */ } }

  function overlay() {
    var box = document.createElement("div");
    box.id = "intro"; box.className = "intro";
    box.setAttribute("role", "dialog"); box.setAttribute("aria-label", "LinkBridge 시작 화면. 누르거나 Esc를 누르면 건너뜁니다.");
    box.tabIndex = -1;
    return box;
  }
  function show(build) {
    if (document.getElementById("intro")) return;
    var box = overlay(), done = false, url = null;
    function close() {
      if (done) return;
      done = true;
      document.removeEventListener("keydown", key, true);
      box.classList.add("out");
      setTimeout(function () { box.remove(); if (url) URL.revokeObjectURL(url); }, 260);
    }
    function key(e) { if (e.key === "Escape" || e.key === "Enter" || e.key === " ") { e.preventDefault(); e.stopPropagation(); close(); } }
    box.addEventListener("click", close);
    document.addEventListener("keydown", key, true);
    document.body.appendChild(box);
    box.focus();
    build(box, close, function (u) { url = u; if (done) URL.revokeObjectURL(u); });
  }

  function short() {
    show(function (box, close) {
      box.classList.add("brief");
      var img = document.createElement("img"); img.src = "logo.png"; img.alt = "";
      var name = document.createElement("strong"); name.textContent = "LinkBridge";
      var tag = document.createElement("span"); tag.textContent = "두 기기를 하나처럼";
      box.append(img, name, tag);
      setTimeout(close, 1250);
    });
  }
  function full() {
    mark(); // 재생에 문제가 생겨도 켤 때마다 되풀이하지 않는다
    show(function (box, close, keep) {
      var v = document.createElement("video");
      v.playsInline = true;
      v.addEventListener("ended", close);
      v.addEventListener("error", close);
      box.appendChild(v);
      // 앱에 담긴 파일을 통째로 읽어 재생한다(웹뷰마다 다른 구간 요청 처리에 기대지 않는다).
      fetch("intro.mp4").then(function (r) { if (!r.ok) throw new Error("intro " + r.status); return r.blob(); })
        .then(function (b) {
          var u = URL.createObjectURL(b); keep(u); v.src = u;
          return v.play().catch(function () { v.muted = true; return v.play(); }); // 소리 있는 자동 재생이 막히면 소리 없이
        }).catch(close);
    });
  }

  // 창이 실제로 앞에 보일 때 시작한다(로그인할 때 트레이에만 켜지면 보일 때까지 기다린다).
  var started = false;
  function start() {
    if (started) return;
    started = true;
    window.removeEventListener("focus", start);
    if (seen()) short(); else full();
  }
  if (document.hasFocus()) start(); else window.addEventListener("focus", start);

  var replay = document.getElementById("intro-replay");
  if (replay) replay.addEventListener("click", full);
})();
