"use strict";
(function () {
  const invoke = window.__TAURI__.core.invoke;
  const cv = document.getElementById("c"), ctx = cv.getContext("2d");
  const msg = document.getElementById("msg"), hint = document.getElementById("hint");
  let diag = "", decodeErr = "", img = null, last = 0, control = false, ended = false, drawn = { x: 0, y: 0, w: 1, h: 1 };
  const REASONS = {
    busy: "폰이 이미 다른 화면 공유 중이에요.", disabled: "폰 앱에서 화면 공유가 꺼져 있어요.", unsupported: "이 폰은 화면 공유를 지원하지 않아요.",
    declined: "폰에서 허용하지 않았어요.", permission_lost: "폰에서 화면 공유 권한이 사라졌어요.", peer_gone: "폰과 연결이 끊겼어요.",
    timeout: "폰이 응답하지 않아요. 폰 앱이 켜져 있고 같은 Wi-Fi인지 확인하세요.", user: "", error: "화면 공유 중 오류가 났어요.",
  };

  function fit() {
    const dpr = window.devicePixelRatio || 1;
    cv.width = Math.round(window.innerWidth * dpr); cv.height = Math.round(window.innerHeight * dpr);
    draw();
  }
  function draw() {
    ctx.fillStyle = "#000"; ctx.fillRect(0, 0, cv.width, cv.height);
    if (!img) return;
    const s = Math.min(cv.width / img.width, cv.height / img.height);
    const w = img.width * s, h = img.height * s, x = (cv.width - w) / 2, y = (cv.height - h) / 2;
    drawn = { x, y, w, h };
    ctx.drawImage(img, x, y, w, h);
  }
  window.addEventListener("resize", fit);

  // 화면 좌표(CSS px) -> 폰 화면 0..10000. 그림 밖이면 null.
  function norm(e) {
    const dpr = window.devicePixelRatio || 1;
    const px = e.clientX * dpr, py = e.clientY * dpr;
    const fx = (px - drawn.x) / drawn.w, fy = (py - drawn.y) / drawn.h;
    if (fx < -0.002 || fx > 1.002 || fy < -0.002 || fy > 1.002) return null;
    return { x: Math.round(Math.min(1, Math.max(0, fx)) * 10000), y: Math.round(Math.min(1, Math.max(0, fy)) * 10000) };
  }
  const send = (events) => { if (control && !ended) invoke("viewer_input", { events }).catch(() => {}); };

  let down = false, lastMove = 0;
  cv.addEventListener("mousedown", (e) => {
    const p = norm(e); if (!p) return;
    if (e.button === 2) { send([{ k: "click", x: p.x, y: p.y, b: "r" }]); return; } // 오른쪽 클릭 = 뒤로
    if (e.button !== 0) return;
    down = true; send([{ k: "ptr", a: "down", x: p.x, y: p.y }]);
  });
  cv.addEventListener("mousemove", (e) => {
    if (!down) return;
    const now = performance.now(); if (now - lastMove < 16) return; lastMove = now;
    const p = norm(e); if (p) send([{ k: "ptr", a: "move", x: p.x, y: p.y }]);
  });
  window.addEventListener("mouseup", (e) => {
    if (!down || e.button !== 0) return; down = false;
    const p = norm(e) || { x: 5000, y: 5000 }; send([{ k: "ptr", a: "up", x: p.x, y: p.y }]);
  });
  cv.addEventListener("contextmenu", (e) => e.preventDefault());
  cv.addEventListener("wheel", (e) => {
    e.preventDefault();
    const p = norm(e); if (!p) return;
    const dy = Math.max(-5, Math.min(5, Math.round(-e.deltaY / 100) || (e.deltaY < 0 ? 1 : -1)));
    send([{ k: "scroll", x: p.x, y: p.y, dx: 0, dy }]);
  }, { passive: false });
  window.addEventListener("keydown", (e) => {
    if (!control) return;
    if (e.ctrlKey || e.altKey || e.metaKey || e.key.length > 1) {
      const names = { Escape: "Back", Enter: "Enter", Backspace: "Backspace", Tab: "Tab", Delete: "Delete", ArrowUp: "ArrowUp", ArrowDown: "ArrowDown", ArrowLeft: "ArrowLeft", ArrowRight: "ArrowRight", Home: "Home" };
      const k = names[e.key] || (e.key.length === 1 ? e.key : null);
      if (!k) return;
      e.preventDefault();
      send([{ k: "key", key: k, mods: [e.ctrlKey && "ctrl", e.altKey && "alt", e.shiftKey && "shift"].filter(Boolean), a: "press" }]);
    } else { e.preventDefault(); send([{ k: "text", text: e.key }]); }
  });
  document.querySelectorAll("#nav button").forEach((b) => b.addEventListener("click", () => send([{ k: "key", key: b.dataset.k, mods: [], a: "press" }])));
  document.getElementById("close").addEventListener("click", () => invoke("viewer_stop").catch(() => {}));

  async function pump() {
    for (;;) {
      if (ended) return;
      try {
        const r = await invoke("viewer_frame", { last });
        if (typeof r === "string" && r.length > 10) {
          const i = r.indexOf(":");
          last = Number(r.slice(0, i));
          const bin = atob(r.slice(i + 1));
          const u8 = new Uint8Array(bin.length);
          for (let k = 0; k < bin.length; k++) u8[k] = bin.charCodeAt(k);
          const blob = new Blob([u8], { type: "image/jpeg" });
          try { img = await createImageBitmap(blob); }
          catch (_) { // 대비: 그림 해독이 안 되면 img 요소로 한 번 더 시도
            img = await new Promise((ok, no) => { const im = new Image(); im.onload = () => ok(im); im.onerror = () => no(new Error("JPEG 해독 실패")); im.src = URL.createObjectURL(blob); });
          }
          msg.hidden = true; decodeErr = ""; draw(); continue;
        }
      } catch (e) { decodeErr = String((e && e.message) || e).slice(0, 60); }
      await new Promise((r) => setTimeout(r, 25));
    }
  }
  async function poll() {
    for (;;) {
      try {
        const st = await invoke("viewer_state");
        control = !!st.control && st.accepted;
        diag = ` · 받은 영상 ${st.frames}장${st.last_bytes ? " (" + Math.round(st.last_bytes / 1024) + "KB)" : ""}${decodeErr ? " · 그리기 오류: " + decodeErr : ""}`;
        if (st.accepted && !img && !ended) {
          msg.hidden = false;
          msg.textContent = st.frames > 0 ? `영상을 받았는데 그리지 못했어요 (받은 영상 ${st.frames}장${decodeErr ? ", 오류: " + decodeErr : ""})`
            : "폰이 허용했어요. 영상을 기다리는 중… (받은 영상 0장 — 폰 앱 카드의 '보낸 영상' 숫자를 확인해 주세요)";
        }
        if (st.accepted) hint.textContent = control ? "클릭=터치 · 오른쪽 클릭=뒤로 · 휠=스크롤 · 키보드=입력" + diag : "보기 전용(폰이 조작을 허용하지 않았어요)" + diag;
        if (st.ended !== null && st.ended !== undefined && !ended) {
          ended = true; msg.hidden = false;
          msg.textContent = (REASONS[st.ended] !== undefined ? REASONS[st.ended] : "화면 공유가 끝났어요.") || "종료했어요.";
          setTimeout(() => invoke("viewer_stop").catch(() => {}), st.ended === "user" ? 200 : 2500);
          return;
        }
      } catch (_) {}
      await new Promise((r) => setTimeout(r, 400));
    }
  }
  fit(); pump(); poll();
})();
