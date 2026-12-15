//! 우편함·모둠판 웹 화면(친구 폰 브라우저에 보이는 HTML). 사용자가 쓴 글은 `textContent`로만 넣는다(`innerHTML` 금지).
pub const NOTICE: &str =
    "이 화면은 같은 Wi-Fi 안에서 암호화 없이(HTTP) 오가요. 비밀 자료는 올리지 마세요.";

pub const MAILBOX: &str = r##"<!doctype html><html lang="ko"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>파일 우편함</title><style>body{font-family:sans-serif;margin:0;padding:16px;background:#f6f7fb;color:#111}h1{font-size:20px}
.c{background:#fff;border-radius:12px;padding:14px;margin-bottom:12px}label{display:block;margin:10px 0 4px;font-size:14px}
input[type=text]{width:100%;box-sizing:border-box;padding:12px;font-size:16px;border:1px solid #bbb;border-radius:8px}
button{width:100%;padding:14px;font-size:17px;border:0;border-radius:10px;background:#2a5bd7;color:#fff;margin-top:14px}button:disabled{background:#999}
.w{font-size:13px;color:#a33}.s{margin-top:10px;font-size:15px}</style></head><body>
<h1>파일 우편함</h1><div class="c"><p class="w" id="n"></p>
<label>내 이름</label><input type="text" id="sd" maxlength="20" autocomplete="off">
<label>과목(선택)</label><input type="text" id="sj" maxlength="20" autocomplete="off">
<label>파일</label><input type="file" id="f">
<button id="b">올리기</button><div class="s" id="st"></div></div>
<p style="font-size:13px;color:#555">노트북 주인이 확인하고 [저장]을 눌러야 저장돼요. 거절되면 파일은 바로 사라져요. 실행 파일은 올릴 수 없어요.</p>
<script>
var base=location.pathname.replace(/\/+$/,''),st=document.getElementById('st'),b=document.getElementById('b');
document.getElementById('n').textContent='%NOTICE%';
function say(t){st.textContent=t}
function poll(id,n){if(n>200){say('승인 확인을 그만둘게요. 노트북에서 확인해 주세요.');return}
fetch(base+'/st?id='+id).then(function(r){return r.json()}).then(function(j){
if(j.state=='pending'){say('노트북 주인의 확인을 기다리는 중…');setTimeout(function(){poll(id,n+1)},3000)}
else if(j.state=='saved'){say('저장됐어요.');b.disabled=false}else{say('저장되지 않았어요(거절·만료).');b.disabled=false}
}).catch(function(){say('연결이 끊겼어요. 다시 시도해 주세요.');b.disabled=false})}
b.onclick=function(){var f=document.getElementById('f').files[0];var sd=document.getElementById('sd').value.trim();
if(!f){say('파일을 골라 주세요.');return}if(!sd){say('이름을 적어 주세요.');return}
b.disabled=true;say('올리는 중…');
fetch(base+'/up',{method:'POST',headers:{'X-Name':encodeURIComponent(f.name),'X-Sender':encodeURIComponent(sd),'X-Subject':encodeURIComponent(document.getElementById('sj').value.trim())},body:f})
.then(function(r){return r.json().then(function(j){return[r.status,j]})}).then(function(a){
if(a[0]==200&&a[1].ok){say('올렸어요. 노트북 주인의 확인을 기다려요…');poll(a[1].id,0)}else{say(a[1].message||'올리지 못했어요.');b.disabled=false}})
.catch(function(){say('올리지 못했어요. 연결을 확인해 주세요.');b.disabled=false})};
</script></body></html>"##;

pub const BOARD: &str = r##"<!doctype html><html lang="ko"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>모둠판</title><style>body{font-family:sans-serif;margin:0;padding:14px;background:#f6f7fb;color:#111}h1{font-size:20px}
.c{background:#fff;border-radius:12px;padding:12px;margin-bottom:10px}.g{border-left:4px solid #2a5bd7}
textarea{width:100%;box-sizing:border-box;padding:10px;font-size:16px;border:1px solid #bbb;border-radius:8px;height:70px}
button{padding:10px 14px;font-size:15px;border:0;border-radius:8px;background:#2a5bd7;color:#fff}button.v{background:#e8eefc;color:#1c3f9e}button.m{background:#1c7a3b;color:#fff}
.w{font-size:13px;color:#a33}.s{font-size:13px;color:#555}.r{display:flex;justify-content:space-between;align-items:center;gap:8px;margin-top:6px}</style></head><body>
<h1>모둠판</h1><p class="w" id="n"></p><p class="s" id="me"></p>
<div class="c"><input id="nk" maxlength="12" placeholder="내 이름(선택, 익명 모드에서는 안 보여요)" style="width:100%;box-sizing:border-box;padding:8px;margin-bottom:6px;font-size:15px"><textarea id="t" maxlength="140" placeholder="내 의견을 적어요(140자까지)"></textarea><div class="r"><span class="s" id="ms"></span><button id="b">의견 올리기</button></div></div>
<div id="l"></div>
<script>
var base=location.pathname.replace(/\/+$/,''),key='lbboard'+base,tok=localStorage.getItem(key)||'',info={};
document.getElementById('n').textContent='%NOTICE%';
function h(){return{'X-Token':tok}}
function join(cb){fetch(base+'/join',{method:'POST',headers:{},body:''}).then(function(r){return r.json()}).then(function(j){
if(j.token){tok=j.token;localStorage.setItem(key,tok);cb()}else{document.getElementById('ms').textContent=j.message||'참여할 수 없어요.'}})}
function el(tag,txt,cls){var e=document.createElement(tag);if(txt!==undefined)e.textContent=txt;if(cls)e.className=cls;return e}
function render(j){var L=document.getElementById('l');L.textContent='';info=j;
document.getElementById('me').textContent=(j.anonymous?'익명 모드 · ':'')+(j.closed?'마감됐어요 · ':'')+'남은 시간 '+Math.max(0,Math.floor(j.expires_in/60))+'분 · 내 투표: '+(j.me.vote===null?'아직 안 했어요':'했어요(한 표)');
document.getElementById('b').disabled=j.closed||j.me.posted>=j.me.max_cards;
j.groups.forEach(function(g){var d=el('div','','c g');d.appendChild(el('div',g.label+'  ('+g.votes+'표)'));
if(g.cards.length>1)d.appendChild(el('div','비슷한 의견 '+g.cards.length+'개','s'));
g.cards.forEach(function(c){var r=el('div','','r');var t=el('span',(c.pending?'[승인 대기] ':'')+c.text+(c.nick?' - '+c.nick:''));r.appendChild(t);
if(!c.pending){var v=el('button',(c.mine_vote?'내 표 취소':'투표')+' '+c.votes,'v');v.disabled=j.closed;v.onclick=function(){vote(c.id)};r.appendChild(v)}
d.appendChild(r)});L.appendChild(d)})}
function poll(){fetch(base+'/state',{headers:h()}).then(function(r){if(r.status==403){join(poll);return null}return r.json()}).then(function(j){if(j)render(j)}).catch(function(){})}
function vote(id){fetch(base+'/vote?card='+id,{method:'POST',headers:h(),body:''}).then(function(r){return r.json()}).then(function(j){document.getElementById('ms').textContent=j.ok?'':(j.message||'');poll()})}
document.getElementById('b').onclick=function(){var t=document.getElementById('t').value.trim();if(!t)return;
fetch(base+'/card',{method:'POST',headers:{'X-Token':tok,'X-Nick':encodeURIComponent(document.getElementById('nk').value.trim())},body:t}).then(function(r){return r.json()}).then(function(j){
document.getElementById('ms').textContent=j.ok?(j.pending?'방장이 확인하면 보여요.':'올렸어요.'):(j.message||'올리지 못했어요.');if(j.ok)document.getElementById('t').value='';poll()})};
function start(){if(tok)poll();else join(poll)}start();setInterval(poll,2500);
</script></body></html>"##;
