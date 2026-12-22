// 글과 명령 실행(규격 2.21) 카드: 허용 스위치(기본 꺼짐, 켤 때 위험 설명 확인), 방식·승인 방법, 등록 명령 편집, 승인 창, 실행 중 표시, 감사 기록.
// 화면은 이 파일이 #cmd-card 안에 만든다(다른 화면 파일과 충돌하지 않게). 명령 글은 모두 textContent로만 넣는다(HTML로 해석하지 않음).
(function () {
  "use strict";
  const host = document.getElementById("cmd-card");
  if (!host) return;
  const invoke = (cmd, args) => {
    if (!window.__TAURI__) return Promise.reject("Tauri 밖");
    return window.__TAURI__.core.invoke(cmd, args);
  };
  const el = (tag, props, kids) => {
    const e = document.createElement(tag);
    Object.assign(e, props || {});
    (kids || []).forEach((k) => e.append(k));
    return e;
  };
  const note = (t, cls) => el("p", { className: "note" + (cls ? " " + cls : ""), textContent: t });

  host.append(el("h3", { textContent: "폰이 보낸 글과 명령 실행" }));
  host.append(note("폰 화면의 둥근 [기능] 버튼(링)의 [창·화면 웹·글] → [글·명령]에서 친 명령을 이 노트북이 대신 실행해요. 같은 Wi-Fi로 직접 연결된 내 폰만 보낼 수 있어요(인터넷 중계로는 안 돼요)."));
  host.append(note("주의: 이 기능은 폰이 이 노트북의 프로그램을 실행하게 해 줘요. 폰을 잃어버리거나 남이 쓰면 위험해질 수 있어요. 쓰지 않을 때는 꺼 두세요. 위험한 명령을 걸러 내는 목록은 실수를 줄이는 장치일 뿐 완전한 방어가 아니에요.", "warn"));

  const sw = el("input", { type: "checkbox", id: "cmd-switch", disabled: true });
  sw.setAttribute("role", "switch");
  const swState = el("span", { className: "note" });
  host.append(el("label", { className: "switch-row" }, [sw, el("span", { className: "switch-label" }, [el("b", { textContent: "폰이 보낸 명령 실행 허용 " }), swState])]));
  const elevNote = note("", "warn");
  host.append(elevNote);

  const sel = (id, opts) => {
    const s = el("select", { id });
    opts.forEach(([v, t]) => s.append(el("option", { value: v, textContent: t })));
    return s;
  };
  const mode = sel("cmd-mode", [["free", "자유 명령 + 승인 (아무 명령이나, 매번 승인)"], ["safe", "안전형 (등록한 동작만, 셸 없음)"]]);
  const via = sel("cmd-via", [["either", "노트북 확인 창 또는 폰 지문 중 먼저"], ["laptop", "노트북 확인 창만"], ["phone", "폰 지문만 (지문으로 승인을 켜야 해요)"]]);
  const shell = sel("cmd-shell", [["cmd", "cmd"], ["powershell", "PowerShell"]]);
  const timeout = el("input", { type: "number", id: "cmd-timeout", min: 3, max: 120, step: 1, style: "width:5em" });
  const row = (label, node, extra) => el("div", { className: "switch-row" }, [el("span", { className: "switch-label" }, [el("b", { textContent: label + " " }), node, extra || ""])]);
  host.append(row("방식", mode));
  const viaRow = row("승인 방법 (자유 명령)", via);
  host.append(viaRow);
  const shellRow = row("Windows 셸", shell);
  host.append(shellRow);
  host.append(row("시간 제한(초)", timeout, el("span", { className: "note", textContent: " 3~120, 넘으면 명령과 그 아래 프로그램을 끝내요" })));
  host.append(note("자유 명령은 매번 명령 전체를 보여 주고 승인을 받아요. 다만 화면 잠금·음량·음소거는 실행 허용이 켜져 있으면 묻지 않고 바로 실행돼요. 포맷·rm -r·shutdown·reg delete 등 위험해 보이는 명령은 확인 칸을 한 번 더 체크해야 하고, 폰 지문만으로는 통과하지 않아요. 한 번에 한 명령, 분당 횟수 제한, 한 줄 2000자까지, 출력은 앞 8 KiB만 폰에 보내요. 관리자 권한으로는 실행하지 않아요."));

  // ── 등록 명령(안전형) ──
  host.append(el("h4", { textContent: "등록한 명령 (안전형에서 폰이 고를 수 있는 것)" }));
  host.append(note("프로그램과 인자를 셸 없이 그대로 실행해요. 폰은 이름만 보고 고르며 인자를 바꿀 수 없어요. 최대 20개."));
  const regList = el("div", { id: "cmd-reg-list" });
  host.append(regList);
  const fId = el("input", { type: "text", placeholder: "번호(영문 소문자·숫자·_-)", maxLength: 32 });
  const fName = el("input", { type: "text", placeholder: "폰에 보일 이름", maxLength: 40 });
  const fProg = el("input", { type: "text", placeholder: "프로그램 경로 또는 이름", maxLength: 260, style: "width:100%" });
  const fArgs = el("textarea", { rows: 2, placeholder: "인자 (한 줄에 하나, 비워도 돼요)", style: "width:100%" });
  const addBtn = el("button", { className: "secondary", textContent: "등록 추가" });
  const regMsg = el("p", { className: "note", role: "status" });
  host.append(el("div", {}, [fId, " ", fName]), el("div", {}, [fProg]), el("div", {}, [fArgs]), el("div", {}, [addBtn]), regMsg);

  // ── 실행 중 표시 ──
  const runBox = el("div", { className: "handoff-card", hidden: true, role: "status" });
  const runText = el("div", { className: "hd" });
  const stopBtn = el("button", { className: "danger", textContent: "지금 멈추기" });
  runBox.append(runText, stopBtn);
  host.append(runBox);
  const lastP = note("");
  host.append(lastP);

  // ── 승인 창 ──
  const modal = el("div", { className: "modal", hidden: true, role: "dialog" });
  modal.setAttribute("aria-modal", "true");
  modal.style.padding = "16px";
  const mTitle = el("div", { className: "hd", textContent: "폰이 이 명령을 실행하려고 해요" });
  const mWho = el("p", { className: "note" });
  const mCmd = el("pre", { style: "white-space:pre-wrap;word-break:break-all;max-height:30vh;overflow:auto;background:var(--bg2);padding:8px;margin:8px 0" });
  const mNotice = el("p", { className: "note warn", textContent: "※ '위험 표시'는 흔한 위험 모양만 걸러 주는 과속방지턱일 뿐이에요. 표시가 없어도 안전하다는 뜻이 아니니, 위 내용을 끝까지 직접 읽고 실행하세요." });
  const mDanger = el("p", { className: "note warn" });
  const dangerChk = el("input", { type: "checkbox" });
  const dangerRow = el("label", { className: "switch-row" }, [dangerChk, el("span", { className: "switch-label", textContent: "위험할 수 있는 것을 알고 실행해요" })]);
  const mLeft = el("p", { className: "note" });
  const okBtn = el("button", { textContent: "실행" });
  const noBtn = el("button", { className: "secondary", textContent: "거절" });
  const mErr = el("p", { className: "note warn", role: "alert" });
  modal.append(mTitle, mWho, mCmd, mNotice, mDanger, dangerRow, mLeft, el("div", {}, [okBtn, " ", noBtn]), mErr);
  document.body.append(modal);
  let modalReq = "";

  // ── 감사 기록 ──
  host.append(el("h4", { textContent: "실행 기록 (이 노트북에만 저장, 명령은 앞 80자와 해시만)" }));
  const auditBox = el("div", { id: "cmd-audit", style: "max-height:240px;overflow:auto;font-size:13px" });
  const clearBtn = el("button", { className: "secondary", textContent: "기록 지우기" });
  host.append(auditBox, clearBtn);

  let busy = false;
  let regs = [];
  const fmt = (ms) => { const d = new Date(ms); return d.toLocaleString(); };

  function renderRegs() {
    regList.replaceChildren();
    if (!regs.length) regList.append(note("등록한 명령이 없어요."));
    regs.forEach((r, i) => {
      const del = el("button", { className: "secondary", textContent: "삭제" });
      del.addEventListener("click", async () => {
        const next = regs.filter((_, j) => j !== i);
        try { await invoke("cmd_set_registered", { list: next }); regMsg.textContent = ""; } catch (e) { regMsg.textContent = String(e); }
        refresh();
      });
      regList.append(el("div", { className: "switch-row" }, [
        el("span", { className: "switch-label", textContent: `${r.name} [${r.id}]  →  ${r.program} ${r.args.join(" ")}` }), del,
      ]));
    });
  }

  addBtn.addEventListener("click", async () => {
    const args = fArgs.value.split("\n").map((s) => s.replace(/\r$/, "")).filter((s) => s.length);
    const item = { id: fId.value.trim(), name: fName.value.trim(), program: fProg.value.trim(), args };
    try {
      await invoke("cmd_set_registered", { list: regs.concat([item]) });
      fId.value = fName.value = fProg.value = fArgs.value = "";
      regMsg.textContent = "등록했어요.";
    } catch (e) { regMsg.textContent = String(e); }
    refresh();
  });

  sw.addEventListener("change", async () => {
    if (sw.checked && !confirm("켜면 내 폰이 이 노트북에서 프로그램을 실행하도록 시킬 수 있어요.\n\n- 화면 잠금·음량·음소거는 확인 창 없이 바로 실행돼요.\n- 자유 명령 방식: 폰이 친 명령을 이 노트북이 실행해요(매번 승인을 받지만, 승인하면 무엇이든 실행돼요).\n- 폰을 잃어버리거나 남이 쓰면 이 노트북이 위험해질 수 있어요.\n- 위험한 명령을 걸러 내는 목록은 실수를 줄이는 장치일 뿐 완전한 방어가 아니에요.\n- 모든 실행은 이 노트북에 기록돼요.\n\n쓰지 않을 때는 꺼 두세요. 켤까요?")) { sw.checked = false; return; }
    try { await invoke("cmd_set_enabled", { on: sw.checked }); } catch (err) { lbSwitchFail(sw, err); }
    refresh();
  });
  mode.addEventListener("change", async () => { try { await invoke("cmd_set_mode", { mode: mode.value }); } catch (_) {} refresh(); });
  via.addEventListener("change", async () => { try { await invoke("cmd_set_via", { via: via.value }); } catch (_) {} refresh(); });
  shell.addEventListener("change", async () => { try { await invoke("cmd_set_shell", { shell: shell.value }); } catch (_) {} refresh(); });
  timeout.addEventListener("change", async () => { try { await invoke("cmd_set_timeout", { secs: Math.max(3, Math.min(120, Number(timeout.value) || 30)) }); } catch (_) {} refresh(); });
  stopBtn.addEventListener("click", async () => { try { await invoke("cmd_stop"); } catch (_) {} refresh(); });
  clearBtn.addEventListener("click", async () => { try { await invoke("cmd_clear_audit"); } catch (_) {} refresh(); });
  const decide = async (approve) => {
    try { await invoke("cmd_decide", { req: modalReq, approve, ackDanger: dangerChk.checked }); mErr.textContent = ""; }
    catch (e) { mErr.textContent = String(e); return; }
    refresh();
  };
  okBtn.addEventListener("click", () => decide(true));
  noBtn.addEventListener("click", () => decide(false));

  function renderAudit(list) {
    auditBox.replaceChildren();
    if (!list.length) { auditBox.append(note("아직 기록이 없어요.")); return; }
    list.forEach((a) => {
      auditBox.append(el("div", { textContent: `${fmt(a.at_ms)} · ${a.device} · ${a.kind} · ${a.hash} · ${a.head} → ${a.result}`, style: "border-bottom:1px solid var(--bg2);padding:2px 0;word-break:break-all" }));
    });
  }

  async function refresh() {
    if (busy) return;
    busy = true;
    try {
      const st = await invoke("cmd_state");
      sw.disabled = false; sw.checked = st.enabled;
      swState.textContent = st.enabled ? "켜짐" : "꺼짐";
      elevNote.textContent = st.elevated ? "이 앱이 관리자(root) 권한으로 실행 중이라 명령을 실행하지 않아요. 일반 권한으로 다시 켜 주세요." : "";
      mode.value = st.mode; via.value = st.via; shell.value = st.shell;
      if (document.activeElement !== timeout) timeout.value = st.timeout_secs;
      shellRow.hidden = !st.windows;
      viaRow.hidden = st.mode !== "free";
      regs = st.registered;
      if (!document.activeElement || !host.contains(document.activeElement) || document.activeElement.tagName === "BUTTON") renderRegs();
      lastP.textContent = st.last ? "마지막: " + st.last : "";
      if (st.running) { runBox.hidden = false; runText.textContent = `실행 중 (${st.running.secs}초) · ${st.running.device}: ${st.running.head}`; }
      else runBox.hidden = true;
      if (st.pending) {
        if (modalReq !== st.pending.req) {
          modalReq = st.pending.req; dangerChk.checked = false; mErr.textContent = "";
          mTitle.textContent = st.pending.kind === "safe:open_url" ? "폰이 이 주소를 노트북에서 열려고 해요" : (st.pending.kind === "free" ? "폰이 이 명령을 실행하려고 해요" : "폰이 이 동작을 하려고 해요");
          mWho.textContent = `기기: ${st.pending.device}`;
          mCmd.textContent = st.pending.text;
          mDanger.textContent = st.pending.danger ? "위험해 보여요: " + st.pending.danger + ". 아래 칸을 체크해야 실행할 수 있어요." : "";
          dangerRow.hidden = !st.pending.danger;
        }
        const phoneOnly = st.pending.via === "phone" && !st.pending.danger;
        okBtn.disabled = phoneOnly;
        mLeft.textContent = (phoneOnly ? "폰 지문 승인만 받는 설정이에요. 폰을 확인하세요. " : (st.pending.phone_waiting ? "폰 지문으로도 승인할 수 있어요. " : "")) + `${st.pending.secs_left}초 안에 답하지 않으면 거절돼요.`;
        modal.hidden = false;
      } else { modal.hidden = true; modalReq = ""; }
      renderAudit(st.audit);
    } catch (_) { swState.textContent = "앱에서만 볼 수 있어요"; }
    busy = false;
  }
  refresh();
  setInterval(refresh, 1000);
  // 앱 창이 숨겨져 있다가 승인 요청 때문에 나타날 때: 타이머를 기다리지 않고 바로 읽는다.
  try { window.__TAURI__.event.listen("cmd-pending", () => refresh()); } catch (_) {}
  document.addEventListener("visibilitychange", () => { if (!document.hidden) refresh(); });
})();
