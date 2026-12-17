// 배치 C 카드(노트북 화면 [도구 허용] 맨 끝): 내 자료 찾기·질문, 화면 조준 허용, 임시 웹 공유(친구 파일 우편함·즉석 모둠판). 스위치는 모두 기본 꺼짐.
// 사용자가 쓴 글·파일 이름은 모두 textContent로만 넣는다(innerHTML 금지). QR은 앱이 만든 SVG를 이미지 주소로만 쓴다.
(function () {
  "use strict";
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const host = document.getElementById("transfers");
  if (!host) return;

  function h(tag, text, attrs) {
    const e = document.createElement(tag);
    if (text !== undefined && text !== null) e.textContent = text;
    if (attrs) for (const k of Object.keys(attrs)) e.setAttribute(k, attrs[k]);
    return e;
  }
  function card(id, title) {
    const c = h("div", null, { class: "card", id });
    c.appendChild(h("h3", title));
    host.appendChild(c);
    return c;
  }
  function note(c, text, cls) { const p = h("p", text, { class: "note" + (cls ? " " + cls : "") }); c.appendChild(p); return p; }
  function switchRow(c, id, label) {
    const l = h("label", null, { class: "switch-row" });
    const i = h("input", null, { type: "checkbox", id, role: "switch" });
    const s = h("span", null, { class: "switch-label" });
    s.appendChild(h("b", label));
    const st = h("span", "", { class: "note", id: id + "-st" });
    s.appendChild(document.createTextNode(" ")); s.appendChild(st);
    l.appendChild(i); l.appendChild(s); c.appendChild(l);
    return { box: i, st };
  }
  function btn(text, fn, cls) { const b = h("button", text, { class: cls || "secondary", type: "button" }); b.addEventListener("click", fn); return b; }
  function fmtSecs(n) { return Math.floor(n / 60) + "분 " + (n % 60) + "초"; }
  function qrImg(svg) {
    // 앱이 만든 SVG(사용자 글 없음)를 DOM 노드로 해석해 넣는다(CSP가 data: 그림을 막으므로 img 주소는 쓰지 않는다).
    if (!svg) return null;
    const doc = new DOMParser().parseFromString(svg, "image/svg+xml");
    const root = doc.documentElement;
    if (!root || root.nodeName !== "svg") return null;
    const n = document.importNode(root, true);
    n.setAttribute("width", "200"); n.setAttribute("height", "200"); n.setAttribute("role", "img"); n.setAttribute("aria-label", "방 입장 QR 코드");
    return n;
  }

  // ── 내 자료 찾기·질문 ──
  const fc = card("find-card", "내 자료 찾기·질문 (폰에서 검색)");
  note(fc, "내가 고른 폴더만 이 노트북이 훑어 파일 이름·수정 날짜·종류와, 글 파일(txt·md·csv·코드)의 내용을 색인해요. 폰에서 '어제 고친 과학 자료'처럼 찾거나, 고른 자료에서 질문과 같은 낱말이 든 문단을 원문 그대로 찾아 출처와 함께 보여 줘요(AI·뜻 풀이 없음, 근거가 없으면 '모른다'고 답해요). 폰에서 요청하면 파일을 이 노트북에서 열거나 폰으로 보낼 수 있어요(실행 파일·코드는 열지 않고, 16 MiB 이하만 보내요). 같은 Wi-Fi로 직접 연결됐을 때만 돼요(인터넷 중계 안 됨).");
  note(fc, "알아 둘 것: 색인은 이 노트북 메모리에만 있고 끄면 지워져요. 워드·한글·PDF·그림은 이름과 날짜만 찾아요(내용 안 읽음). 날짜는 파일을 마지막으로 고친 날 기준이에요. 바로 가기(링크)·숨김 폴더·개발 폴더(node_modules 등)는 건너뛰고, 15분마다 다시 훑어요.", "warn");
  const fpath = h("input", null, { type: "text", size: "40", placeholder: "예: C:\\과제  또는  /Users/나/과제", "aria-label": "찾을 폴더 경로", autocomplete: "off" });
  const frow = h("p", "찾을 폴더 전체 경로: ", { class: "note" }); frow.appendChild(fpath);
  frow.appendChild(btn("폴더 추가", async () => { try { await invoke("find_add_root", { path: fpath.value }); fpath.value = ""; fmsg.textContent = "폴더를 추가했어요."; } catch (e) { fmsg.textContent = String(e); } refreshFind(); }));
  fc.appendChild(frow);
  const xpath = h("input", null, { type: "text", size: "40", placeholder: "제외할 폴더 전체 경로(고른 폴더 안의 하위 폴더)", "aria-label": "제외할 폴더 경로", autocomplete: "off" });
  const xrow = h("p", "제외할 폴더: ", { class: "note" }); xrow.appendChild(xpath);
  xrow.appendChild(btn("제외 추가", async () => { try { await invoke("find_add_exclude", { path: xpath.value }); xpath.value = ""; fmsg.textContent = "제외했어요."; } catch (e) { fmsg.textContent = String(e); } refreshFind(); }));
  fc.appendChild(xrow);
  const flist = h("div"); fc.appendChild(flist);
  const fsw = switchRow(fc, "find-switch", "폰이 이 폴더들을 검색·질문하도록 허용");
  const frb = btn("지금 다시 훑기", async () => { try { await invoke("find_rebuild"); } catch (_) {} refreshFind(); });
  fc.appendChild(frb);
  const finfo = note(fc, ""); const fmsg = note(fc, "");
  fmsg.setAttribute("role", "status");
  async function refreshFind() {
    try {
      const st = await invoke("find_state");
      fsw.box.checked = st.enabled; fsw.st.textContent = st.enabled ? "켜짐" : "꺼짐";
      flist.textContent = "";
      for (const [arr, cmd, label] of [[st.roots, "find_remove_root", "폴더"], [st.excludes, "find_remove_exclude", "제외"]]) {
        for (const p of arr) {
          const r = h("p", label + ": " + p + " ", { class: "note" });
          r.appendChild(btn("지우기", async () => { try { await invoke(cmd, { path: p }); } catch (_) {} refreshFind(); }));
          flist.appendChild(r);
        }
      }
      finfo.textContent = !st.enabled ? "꺼져 있어요." : st.building ? "색인을 만드는 중이에요…" :
        "색인한 파일 " + st.indexed_files + "개 (내용까지 읽은 글 파일 " + st.content_files + "개)" + (st.truncated ? " · 너무 많아 일부만 색인했어요" : "") + " · 폰 요청 " + st.handled + "번";
    } catch (_) { fsw.st.textContent = "앱에서만 볼 수 있어요"; }
  }
  fsw.box.addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두는 동안 내 폰 앱이 위에서 고른 폴더의 파일 이름·날짜와 글 내용 일부를 검색해 볼 수 있고, 파일을 이 노트북에서 열거나 폰으로 받아 갈 수 있어요(실행 파일 제외, 16 MiB 이하).\n쓰지 않을 때는 꺼 두세요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("find_set_enabled", { enabled: e.target.checked }); fmsg.textContent = ""; } catch (err) { fmsg.textContent = String(err); e.target.checked = false; }
    refreshFind();
  });

  // ── 화면 조준 ──
  const sc = card("snap-card", "화면 조준해서 가져오기 (폰이 창·영역 원본 사진 받기)");
  note(sc, "폰에서 창 목록을 보고 창 하나(또는 전체 화면)와 그 안의 영역을 고르면, 이 노트북이 그 부분의 원본 픽셀을 PNG로 폰에 보내요. 창을 고르면 그 창만 담겨요(겹친 다른 창은 안 들어가요). 전체 화면·영역은 보이는 그대로라 겹친 창이 함께 찍혀요. 최소화된 창·관리자 권한 창은 목록에 안 나와요. Windows 노트북만 지원하고(맥·리눅스는 아직 안 돼요), 같은 Wi-Fi 직접 연결에서만 돼요. 일부 프로그램(보호된 영상·일부 게임)은 검게 찍힐 수 있어요.");
  const ssw = switchRow(sc, "snap-switch", "폰이 창·화면 사진을 가져가도록 허용");
  const sinfo = note(sc, ""); const smsg = note(sc, ""); smsg.setAttribute("role", "status");
  async function refreshSnap() {
    try {
      const st = await invoke("snap_state");
      ssw.box.disabled = !st.supported; ssw.box.checked = st.enabled && st.supported;
      ssw.st.textContent = !st.supported ? "이 컴퓨터에서는 쓸 수 없어요(Windows만)" : st.enabled ? "켜짐" : "꺼짐";
      sinfo.textContent = st.supported ? "폰이 가져간 사진 " + st.taken + "장" + (st.last ? " · 마지막: " + st.last : "") : "";
    } catch (_) { ssw.st.textContent = "앱에서만 볼 수 있어요"; }
  }
  ssw.box.addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜 두는 동안 내 폰 앱이 이 노트북의 열린 창 제목을 보고, 창이나 화면 일부의 사진을 가져갈 수 있어요(가져갈 때마다 이 카드에 기록돼요).\n쓰지 않을 때는 꺼 두세요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("snap_set_enabled", { enabled: e.target.checked }); } catch (err) { smsg.textContent = String(err); }
    refreshSnap();
  });

  // ── 임시 웹 공유 ──
  const wc = card("share-card", "임시 웹 공유 (친구 파일 우편함 · 즉석 모둠판)");
  note(wc, "방을 열면 이 노트북에 임시 웹 서버가 열리고, QR이나 주소로 친구가 폰 브라우저로 들어와요(앱 설치 필요 없음). 방은 10분 뒤 닫혀요(모둠판은 최대 2번 +10분). 우편함은 친구가 올린 파일을 내가 [저장]을 눌러야만 저장되고(안 누르면 사라져요), 모둠판은 의견을 모아 투표하며 비슷한 의견을 묶어 보여 줘요.");
  note(wc, "정직한 한계: 이 연결은 HTTP라 암호화되지 않아요. 같은 Wi-Fi의 다른 사람이 오가는 내용을 볼 수 있으니 비밀 자료는 올리지 마세요. 주소를 아는 같은 Wi-Fi 사람은 누구나 들어올 수 있어요(방 코드는 8글자 무작위). '한 사람 한 표'는 접속 기기 기준이라 같은 기기가 시크릿 창으로 다시 들어오는 것은 IP당 참가 3개로만 막아요. 학교 Wi-Fi가 기기끼리 통신을 막으면 접속이 안 되니 폰 핫스팟을 쓰세요. 실행 파일은 올릴 수 없고, 파일은 25 MiB 이하만 받아요. 압축 파일 안은 검사하지 않아요.", "warn");
  const wsw = switchRow(wc, "share-switch", "임시 웹 공유 사용 허용");
  const wbox = h("div"); wc.appendChild(wbox);
  const wmsg = note(wc, ""); wmsg.setAttribute("role", "status");
  const expIn = h("input", null, { type: "text", size: "40", placeholder: "제출해야 할 사람 이름(쉼표로 구분, 선택)", "aria-label": "제출자 이름" });
  const anon = h("input", null, { type: "checkbox", id: "share-anon" });
  const mod = h("input", null, { type: "checkbox", id: "share-mod" }); mod.checked = true;
  let lastKey = "";
  function roomHead(parent, info, left) {
    parent.appendChild(h("p", "주소: " + (info.url || "(서버가 닫혔어요)") + " · 코드: " + info.code + " · 남은 시간 " + fmtSecs(left), { class: "note" }));
    const q = qrImg(info.qr_svg); if (q) parent.appendChild(q);
  }
  async function refreshShare() {
    try {
      const st = await invoke("share_state");
      wsw.box.checked = st.enabled; wsw.st.textContent = st.enabled ? (st.serving ? "켜짐 · 서버 열림" : "켜짐") : "꺼짐";
      const key = JSON.stringify([st.enabled, st.mailbox && [st.mailbox.pending.map(p => p.id), st.mailbox.saved.length, st.mailbox.ended], st.board && [st.board.groups.map(g => [g.votes, g.cards.map(c => [c.id, c.approved, c.votes])]), st.board.closed, st.board.people]]);
      // 남은 시간은 매번 바뀌므로 구조가 같으면 시간 글자만 갱신한다.
      if (key === lastKey) { const t = document.getElementById("share-time"); if (t) { t.textContent = "남은 시간: 우편함 " + (st.mailbox && !st.mailbox.ended ? fmtSecs(st.mailbox.expires_in) : "-") + " · 모둠판 " + (st.board && !st.board.closed ? fmtSecs(st.board.expires_in) : "-"); } return; }
      lastKey = key;
      wbox.textContent = "";
      if (!st.enabled) return;
      wbox.appendChild(h("p", "", { id: "share-time", class: "note" }));
      // 우편함
      wbox.appendChild(h("h4", "친구 파일 우편함"));
      const m = st.mailbox;
      if (!m || m.ended) {
        const r = h("p", "제출자 이름: ", { class: "note" }); r.appendChild(expIn);
        r.appendChild(btn("우편함 열기", async () => { try { await invoke("share_start_mailbox", { expected: expIn.value.split(",").map(s => s.trim()).filter(Boolean) }); wmsg.textContent = ""; } catch (e) { wmsg.textContent = String(e); } lastKey = ""; refreshShare(); }));
        wbox.appendChild(r);
        if (m && m.saved.length) { wbox.appendChild(h("p", "저장한 파일 " + m.saved.length + "개 (다운로드\\LinkBridge\\우편함)", { class: "note" })); }
      } else {
        roomHead(wbox, m.info, m.expires_in);
        if (m.missing.length) wbox.appendChild(h("p", "아직 안 낸 사람: " + m.missing.join(", "), { class: "note" }));
        if (!m.pending.length) wbox.appendChild(h("p", "승인 기다리는 파일이 없어요.", { class: "note" }));
        for (const p of m.pending) {
          const r = h("p", p.sender + " · " + p.name + (p.subject ? " (" + p.subject + ")" : "") + " · " + Math.max(1, Math.round(p.size / 1024)) + " KB ", { class: "note" });
          r.appendChild(btn("저장", async () => { try { const where = await invoke("share_approve_upload", { id: p.id }); wmsg.textContent = "저장했어요: " + where; } catch (e) { wmsg.textContent = String(e); } lastKey = ""; refreshShare(); }));
          r.appendChild(btn("거절", async () => { try { await invoke("share_reject_upload", { id: p.id }); } catch (_) {} lastKey = ""; refreshShare(); }));
          wbox.appendChild(r);
        }
        if (m.saved.length) wbox.appendChild(h("p", "저장함: " + m.saved.map(s => s[0] + "-" + s[1]).join(", "), { class: "note" }));
        wbox.appendChild(btn("우편함 닫기(대기 중인 파일은 저장 없이 사라져요)", async () => { try { await invoke("share_close_mailbox"); } catch (_) {} lastKey = ""; refreshShare(); }));
      }
      // 모둠판
      wbox.appendChild(h("h4", "즉석 모둠판"));
      const b = st.board;
      if (!b || b.closed) {
        const r = h("p", "", { class: "note" });
        const l1 = h("label", null); l1.appendChild(anon); l1.appendChild(document.createTextNode(" 익명 모드(이름 숨김) "));
        const l2 = h("label", null); l2.appendChild(mod); l2.appendChild(document.createTextNode(" 내가 승인한 의견만 보이기 "));
        r.appendChild(l1); r.appendChild(l2);
        r.appendChild(btn("모둠판 열기", async () => { try { await invoke("share_start_board", { anonymous: anon.checked, moderate: mod.checked }); wmsg.textContent = ""; } catch (e) { wmsg.textContent = String(e); } lastKey = ""; refreshShare(); }));
        wbox.appendChild(r);
        if (b) { wbox.appendChild(btn("결과 저장(다운로드\\LinkBridge\\모둠판)", async () => { try { wmsg.textContent = "저장했어요: " + await invoke("share_save_result"); } catch (e) { wmsg.textContent = String(e); } })); }
      } else {
        roomHead(wbox, b.info, b.expires_in);
        wbox.appendChild(h("p", "참가 " + b.people + "명 · 투표 " + b.voted + "명" + (b.anonymous ? " · 익명 모드" : "") + (b.moderate ? " · 승인 필요" : ""), { class: "note" }));
        for (const g of b.groups) {
          const gp = h("div", null, { class: "note" });
          gp.appendChild(h("b", g.label + " — " + g.votes + "표" + (g.cards.length > 1 ? " (비슷한 의견 " + g.cards.length + "개)" : "")));
          for (const c of g.cards) {
            const r = h("p", (c.approved ? "" : "[승인 대기] ") + c.text + (c.nick ? " - " + c.nick : "") + " (" + c.votes + "표) ", { class: "note" });
            if (!c.approved) r.appendChild(btn("승인", async () => { try { await invoke("share_approve_card", { id: c.id, ok: true }); } catch (_) {} lastKey = ""; refreshShare(); }));
            r.appendChild(btn("삭제", async () => { try { await invoke("share_approve_card", { id: c.id, ok: false }); } catch (_) {} lastKey = ""; refreshShare(); }));
            gp.appendChild(r);
          }
          wbox.appendChild(gp);
        }
        if (b.can_extend) wbox.appendChild(btn("+10분 연장", async () => { try { await invoke("share_extend_board"); } catch (_) {} lastKey = ""; refreshShare(); }));
        wbox.appendChild(btn("결과 저장", async () => { try { wmsg.textContent = "저장했어요: " + await invoke("share_save_result"); } catch (e) { wmsg.textContent = String(e); } }));
        wbox.appendChild(btn("마감하기", async () => { try { await invoke("share_close_board"); } catch (_) {} lastKey = ""; refreshShare(); }));
      }
      const t = document.getElementById("share-time");
      if (t) t.textContent = "남은 시간: 우편함 " + (m && !m.ended ? fmtSecs(m.expires_in) : "-") + " · 모둠판 " + (b && !b.closed ? fmtSecs(b.expires_in) : "-");
    } catch (_) { wsw.st.textContent = "앱에서만 볼 수 있어요"; }
  }
  wsw.box.addEventListener("change", async (e) => {
    if (e.target.checked && !confirm("켜면 방을 열 수 있어요. 방을 열어 두는 동안 같은 Wi-Fi의 누구나(주소와 코드를 알면) 이 노트북의 임시 웹 화면에 접속해 파일을 올리거나 의견을 낼 수 있어요. 연결은 암호화되지 않아요. 파일은 내가 저장을 누르기 전에는 저장되지 않아요.\n\n켤까요?")) { e.target.checked = false; return; }
    try { await invoke("share_set_enabled", { enabled: e.target.checked }); } catch (err) { lbSwitchFail(e.target, err); }
    lastKey = ""; refreshShare();
  });

  refreshFind(); refreshSnap(); refreshShare();
  setInterval(() => { if (!document.hidden) { refreshFind(); refreshSnap(); refreshShare(); } }, 1500);
})();
