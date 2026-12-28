// 말투 다듬기 + 말투 검사기. 새 이지스 파일에도 그대로 쓴다. 이미 좋은 글은 한 글자도 건드리지 않는다.
'use strict';
const S = 0xac00;
const isH = (c) => c >= '가' && c <= '힣';
const parts = (c) => { const n = c.charCodeAt(0) - S; return [Math.floor(n / 588), Math.floor((n % 588) / 28), n % 28]; };
const make = (a, b, c) => String.fromCharCode(S + a * 588 + b * 28 + c);
// 모음 번호: ㅏ0 ㅐ1 ㅑ2 ㅒ3 ㅓ4 ㅔ5 ㅕ6 ㅖ7 ㅗ8 ㅘ9 ㅙ10 ㅚ11 ㅛ12 ㅜ13 ㅝ14 ㅞ15 ㅟ16 ㅠ17 ㅡ18 ㅢ19 ㅣ20 / 받침 ㄹ8 ㅂ17
const EMOJI = /[\u{1F000}-\u{1FAFF}\u{2600}-\u{27BF}\u{2B00}-\u{2BFF}\u{FE0F}]/u;

// ㅂ 불규칙(추워→춥습니다)이 아니라 'ㅜ+어'인 말들(배워→배웁니다)
const U_REG = /(배워|싸워|채워|지워|키워|세워|태워|바꿔|나눠|춰|줘|둬|꿔|깨워|재워|비워|외워|피워|띄워|치워|모셔|미뤄|이뤄|다뤄|겨눠|가둬|낮춰|맞춰|멈춰|늦춰|갖춰|감춰|비춰|부숴|데워|에워|메워|일궈|헹궈|잠궈|담궈|가꿔|거둬|꾸워|뤄|눠|궈|꿔|둬|춰|숴|줘)$/;
// '르' 불규칙
const RU = { 달라: '다릅', 몰라: '모릅', 빨라: '빠릅', 골라: '고릅', 올라: '오릅', 갈라: '가릅', 잘라: '자릅', 불러: '부릅', 흘러: '흐릅', 눌러: '누릅', 서둘러: '서두릅', 게을러: '게으릅', 굴러: '구릅', 길러: '기릅', 질러: '지릅', 찔러: '찌릅', 말라: '마릅', 발라: '바릅', 일러: '이릅', 들러: '들릅', 따라: '따릅', 머물러: '머무릅', 치러: '치릅' };
const WHOLE = { 그래요: '그렇습니다', 이래요: '이렇습니다', 아니에요: '아닙니다', 아니예요: '아닙니다', 해요: '합니다', 돼요: '됩니다', 도와요: '돕습니다', 나아요: '낫습니다', 지어요: '짓습니다', 이어요: '잇습니다', 부어요: '붓습니다', 그어요: '긋습니다', 저어요: '젓습니다', 걸어요: '걷습니다', 깨달아요: '깨닫습니다', 실어요: '싣습니다', 물어요: '묻습니다', 켜요: '켭니다', 펴요: '폅니다', 커요: '큽니다', 써요: '씁니다', 꺼요: '끕니다', 떠요: '뜹니다', 하얘요: '하얗습니다', 파래요: '파랗습니다', 빨개요: '빨갛습니다', 노래요: '노랗습니다', 까매요: '까맣습니다', 모아요: '모읍니다', 와요: '옵니다' };
const SUFFIX = [['깨달아요', '깨닫습니다'], ['도와요', '돕습니다'], ['걸려요', '걸립니다'], ['커요', '큽니다'], ['퍼요', '픕니다'], ['빠요', '쁩니다'], ['뻐요', '쁩니다'], ['고파요', '고픕니다'], ['아파요', '아픕니다'], ['살펴요', '살핍니다'], ['펴요', '폅니다'], ['켜요', '켭니다'], ['써요', '씁니다'], ['떠요', '뜹니다'], ['꺼요', '끕니다'], ['담가요', '담급니다'], ['잠가요', '잠급니다'], ['모아요', '모읍니다'], ['잊어요', '잊습니다'], ['나아요', '낫습니다'], ['그래요', '그렇습니다']];
// 두 뜻이 헷갈려 손으로 봐야 하는 말
const AMBIG = /(들어요|물어요|실어요|이어요|부어요|나아요)$/;

function verb(w) { // 어절 하나의 끝 '-요'를 '-니다'로. 못 바꾸면 null
  if (WHOLE[w]) return WHOLE[w];
  if (w === '예요' || w === '이에요') return '입니다';
  if (/(한|은|는|인|던)가요$/.test(w)) return null;
  let m0;
  if ((m0 = w.match(/^(.+)이라서요$/))) return m0[1] + '이기 때문입니다';
  if ((m0 = w.match(/^(.+)(거든|잖아|고)요$/)) && !/(말|그러|이라|라|다|아니)고요$/.test(w)) { // 대답하거든요 → 대답합니다
    const c0 = m0[1].slice(-1), h0 = m0[1].slice(0, -1); if (!isH(c0)) return null; const [a0, b0, k0] = parts(c0);
    return k0 === 0 || k0 === 8 ? h0 + make(a0, b0, 17) + '니다' : m0[1] + '습니다';
  }
  if ((m0 = w.match(/^(.*)(아물|서툴러|알아채|늘어서|물들어|알아들어)요$/))) return m0[1] + { 아물: '아뭅니다', 서툴러: '서툽니다', 알아채: '알아챕니다', 늘어서: '늘어섭니다', 물들어: '물듭니다', 알아들어: '알아듣습니다' }[m0[2]];
  if (w === '아물어요') return '아뭅니다';
  if (/(서|잖아|거든|지만|처럼)요$/.test(w) && !/(나서|들어서|앞서|벗어서)요$/.test(w)) return null;
  for (const k in RU) if (w.endsWith(k + '요') && !/놀라요$|자라요$|바라요$/.test(w)) return w.slice(0, -k.length - 1) + RU[k] + '니다';
  if (/(자라|바라|모자라|놀라)요$/.test(w)) return w.slice(0, -2) + '랍니다';
  if (/없애요$/.test(w)) return w.slice(0, -2) + '앱니다';
  if (/설레요$/.test(w)) return w.slice(0, -2) + '렙니다';
  let m;
  if ((m = w.match(/^(.*[^거])예요$/)) || (m = w.match(/^(.*)이에요$/)) || (m = w.match(/^(.*거)예요$/))) {
    const b = m[1];
    if (/^(거|이거|그거|저거)$/.test(b)) { // 할 거예요 → 할 겁니다 / 하는 거예요 → 하는 것입니다
      return b.slice(0, -1) + '겁니다';
    }
    return b + '입니다';
  }
  if (/(까|나|가|지|죠|세|네|군|데|는데|은데|고|라)요$/.test(w) && !/(나가|들어가|돌아가|올라가|내려가|걸어가|넘어가|다가|지나가|오래가|따라가|찾아가|가|빗나|만나|일어나|나타나|떠나|끝나|생겨나|벗어나|늘어나|지나|태어나|드러나|깨어나|겁나|혼나|사라지)요$/.test(w)) return null;
  if ((m = w.match(/^(.*)대요$/))) return m[1] + '다고 합니다';
  if ((m = w.match(/^(.*)이래요$/))) return m[1] + '이라고 합니다';
  if ((m = w.match(/^(.*)게요$/))) { // 할게요 → 하겠습니다
    const c = m[1].slice(-1); if (!isH(c)) return null; const [a, b, k] = parts(c);
    if (k !== 8) return null; const st = m[1].slice(0, -1);
    if (/들을$/.test(m[1])) return m[1].slice(0, -2) + '듣겠습니다';
    if (/도울$/.test(m[1])) return m[1].slice(0, -2) + '돕겠습니다';
    if (/(을)$/.test(c)) return st + '겠습니다';
    if (/(들|만들|살|알)$/.test(m[1]) && !/드릴$/.test(m[1])) return m[1] + '겠습니다';
    return st + make(a, b, 0) + '겠습니다';
  }
  for (const [x, y] of SUFFIX) if (w.endsWith(x)) return w.slice(0, -x.length) + y;
  const body = w.slice(0, -1), c = body.slice(-1), p = body.slice(-2, -1), pre = body.slice(0, -1);
  if (!isH(c)) return null;
  if ((c === '어' || c === '아') && p && isH(p)) {
    const [a, b, k] = parts(p), st = pre.slice(0, -1);
    if (k === 0) return st + make(a, b, 17) + '니다';           // 쉬어요 → 쉽니다
    if (k === 8) return AMBIG.test(w) && !/(만들|힘들|흔들|떠들|시들|줄어들|스며들|빠져들)어요$/.test(w) ? null : st + make(a, b, 17) + '니다'; // 만들어요 → 만듭니다
    return pre + '습니다';                                      // 먹어요, 했어요, 있어요
  }
  const [a, b, k] = parts(c);
  if (k) return null;
  const add = (v) => pre + make(a, v, 17) + '니다';
  if (b === 1) return c === '해' || /(내|보내|재|깨|매|빼|개|대|새)$/.test(body) ? (c === '해' ? pre + '합니다' : add(1)) : null;
  if (b === 10) return c === '돼' ? pre + '됩니다' : null;
  if (b === 6) return c === '여' && /(하여)$/.test(body) ? null : add(20);  // 져→집, 려→립, 여→입
  if (b === 14) return U_REG.test(body) ? add(13) : (c === '워' && p ? (() => { const [x, y, z] = parts(p); return z ? null : pre.slice(0, -1) + make(x, y, 17) + '습니다'; })() : null);
  if (b === 9) return c === '와' && /(가까와|고와)$/.test(body) ? null : add(8);
  if (b === 0) return add(0);  // 가요 → 갑니다
  if (b === 4) return c === '서' || c === '러' ? (c === '서' ? add(4) : null) : null;
  return null;
}

// 앱에 없는 기능, 느낌 흉내, 덧붙인 수다 → 그 문장만 뺀다
const CLAIM = /타이머|홀로그램|프로토콜|스캔|메모|할 일에|일정|적어 둘|적어 드|기억해 ?(둘|두|드)|기억할게|저장|링크|카메라|손동작|브리핑|편집 화면|유튜브|검색해 드|찾아 ?드|찾아볼|틀어 드|연주|알려 드릴까요|이거 배워|가르쳐 주|배우고 있|제 점|반짝이|별 천 개|로딩|화면 (속|안)|클립보드|가동|임무|이 화면|이 기기|이 앱|화면|모드|점으로|점 그림|이천|슈트|탭하|모양이 있|점 하나|점 몇|제 몸|점마다|음성|말 속도|목소리|다른 앱|브라우저|고화질|점을|["”](이?라고|이나|나|처럼)[ .요]/;
const FEEL = /쑥스|제 (취향|꿈|노래|몸 색)|(저도|저는|저 |제가|제 마음|전 )[^.?!]*(기뻐|기쁘|좋아|좋네|설레|설렜|신나|신났|뿌듯|궁금|슬프|슬퍼|속상|즐거|행복|외로|그리|보고 싶|쑥스|부끄|상처|삐|서운|감동|반가|무서|무섭|웃음|배고|졸려|먹고 싶|관심|기다렸)|군침|기분이 좋아지네요|마음이 (좀 )?쓰여요|덩달아|(돼서|셔서|시다니|시니) (저도 )?기[뻐쁩]|이야기하는 건 좋아|기대돼요/;
const BANTER = /^(후후|하하|헤헤|에이|앗|어머|짠|와|헐|대박|오|우와|크|흠|아이고)[,.! ~]|농담이에요|장난이에요|랄랄라|월급|찐친|티격|제 자랑|이야기를 (듣는|나누)|말씀해 주시는 만큼|편한 만큼만|들을 수 있어서|효과음|점들|점이 |흑흑|꺄|오오|쉿|요원|연습해 두|첫 번째 질문|평생 친구|곁에 있겠|사극|한 줄 요약|들려주|들려 주|이야기해 주세요|얘기해 주세요|들을게요|말씀해 보세요/;
const ADDR = [
  [/,?\s*(\{address\}|주인님)(께서|께|에게|한테)(는|도)?\s*/g, ' '], [/,\s*(\{address\}|주인님)(?=[.!?]|$)/g, ''], [/^(\{address\}|주인님),\s*/g, ''],
  [/,\s*(\{address\}|주인님)[,!]?\s*/g, ' '], [/(\{address\}|주인님)[가는은이도를을의]?(\s+|(?=[.!?]))/g, ''],
];
const split = (t) => t.split(/(?<=[.!?…]|[.!?…]["”'])\s+/).map((x) => x.trim()).filter(Boolean);

const imper = (v) => { const m = v.match(/^(.*)(.)니다$/); if (!m || !isH(m[2])) return null; const [a, b, k] = parts(m[2]); return m[2] === '습' ? m[1] + '으세요' : k === 17 ? m[1] + make(a, b, 0) + '세요' : null; };
const URGE = /(^|\s)(일단|우선|틈틈이|같이|푹|어서|얼른|조심히|천천히|마음껏|실컷|우리|편하게)\s/;
function sentence(s, fact) {
  let end = (s.match(/[.!?…~]+["”']?$/) || [''])[0], b = s.slice(0, s.length - end.length).trim();
  const q = /\?/.test(end);
  if (!q) {
    b = b.replace(/([가-힣]*[^나가\s]) ?봐요$/, (m, a) => fact ? m : a + ' 보세요').replace(/([나가]) 봐요$/, '$1 봅니다').replace(/봐요$/, fact ? '봅니다' : '보세요').replace(/줘요$/, fact ? '줍니다' : '주세요').replace(/([가-힣]+)이죠$/, '$1입니다');
    if (!fact) b = b.replace(/여기까지 해요$/, '여기까지 하겠습니다').replace(/([으가-힣]로) 해요$/, '$1 하시죠').replace(/쉬어 가요$/, '쉬어 가세요').replace(/수다 떨어요$/, '말씀하세요');
    const m = b.match(/(\S+)$/);
    if (m && /요$/.test(m[1])) { let v = verb(m[1]);
      if (/힘내요$/.test(b)) v = imper(v);
      if (/(환영|축하|응원|감사|중요|충분|필요|편|비슷|가능|흔|당연|소중|유명|안전|위험|정확|다양|대단|훌륭)해요$/.test(m[1])) fact = true;
      if (v && /(^|\s)잘 (자|가|다녀와)요$/.test(b)) v = imper(v);
      if (m[1] === '들어요') v = /([이가]|마음에|눈에) 들어요$/.test(b) && !/말이/.test(b) ? '듭니다' : '듣습니다';
      if (m[1] === '걸어요' && /[을를] 걸어요$/.test(b)) v = '겁니다';
      if (v && !fact && /(다녀|놀고|놀러|먹고|쉬고|보고) ?와요$/.test(b)) v = imper(v);
      if (v && !fact && URGE.test(b) && /(해|가|와|내|쉬어|먹어|자|마셔|챙겨|둬|웃어)요$/.test(m[1])) v = imper(v) || v;
      if (v) b = b.slice(0, b.length - m[1].length) + v; }
    b = b.replace(/^(\S+요), /, (x, w) => { const v = verb(w); return v ? v + '. ' : x; }).replace(/([가-힣])가 아프/, (x, c) => (isH(c) && parts(c)[2] ? c + '이 아프' : x)).replace(/\{([XN]):이에요\}/g, '{$1:입니다}');
    end = end.replace(/!+$|~+/g, '.').replace(/\.{2,}|…/g, '.') || '.';
  } else end = '?';
  return b + end;
}

const BANMAL = /(^|\s)\S*(했어|했지|거야|이야|할래|할게|하자|해라|한다|이다|구나|잖아|줄게|볼까|있어|없어|좋아|맞아|몰라|그래)[.!?]?$/;
function lint(text, max, fact) {
  const p = [], ss = split(text.replace(/"[^"]*"|“[^”]*”/g, 'ㅁ'));
  if (/주인님|\{address\}/.test(text)) p.push('호칭');
  if (EMOJI.test(text)) p.push('이모지');
  if (/!(\s|$)/.test(text)) p.push('느낌표');
  if (ss.length > (max || 3)) p.push('문장 많음');
  if (ss.filter((x) => /\?/.test(x)).length > 1) p.push('물음 여러 개');
  if (/\{[^#}]*\}/.test(text.replace(/\{[XN](:[^}]+)?\}|\{#\}/g, ''))) p.push('빈칸 남음');
  if (!fact && CLAIM.test(text)) p.push('없는 기능');
  if (!fact && FEEL.test(text)) p.push('느낌 흉내');
  if (!fact && BANTER.test(text)) p.push('수다 군말');
  for (const s of ss) {
    const b = s.replace(/[.!?…~"”'\s]+$/, '');
    if (/요$/.test(b) && !/\?/.test(s) && !/(세요|네요|군요|지요|죠|까요|나요|데요|천만에요|별말씀을요)$/.test(b)) p.push('해요체');
    if (BANMAL.test(b)) p.push('반말');
    if (/(습습니다|ㅂ니다|갸|으습니다|하합|됩니다니다|입니다고|읍습|\s{2,}|^[는을를의]\s)/.test(b)) p.push('깨진 끝말');
    if (/([가-힣])(예요|이에요|입니다)\?*$/.test(b) && /[^가-힣]입니다$/.test(b) === true && /\s입니다$/.test(b)) p.push('깨진 끝말');
    if (b.length > 95) p.push('너무 긺');
  }
  return [...new Set(p)];
}

/** 답 하나를 다듬는다. opt.max 문장 수, opt.fact 지식이면 물음·문장을 덜 자른다. → {text, changed, problems} (text=null 이면 쓸 문장이 없음) */
function tidy(raw, opt) {
  opt = opt || {}; const max = opt.max || (opt.fact ? 3 : 2);
  if (!lint(raw, 3, opt.fact).length) { const g = split(raw); if (g.length <= 3 && !(opt.dropQ && /\?/.test(raw))) return { text: raw, changed: false, problems: [] }; }
  let t = raw;
  t = t.replace(/(\{address\}|주인님)(가|는) /g, '').replace(/,?\s*(저희?|하지만|근데|그런데)?\s*(\{address\}|주인님),\s*/g, (m, a) => ' ' + (a ? a + ' ' : ''));
  for (const [a, b] of ADDR) t = t.replace(a, b);
  t = t.replace(/\{name\}예요/g, '이지스입니다').replace(/\{name\}/g, '이지스').replace(/\([^)]*\.\)/g, '').replace(/\s+([.,!?])/g, '$1').replace(/\s{2,}/g, ' ').replace(/^[,\s]+/, '').trim();
  const qm = []; t = t.replace(/"[^"]*"|“[^”]*”/g, (m) => { qm.push(m); return '\u0001' + (qm.length - 1) + '\u0002'; });
  const un = (x) => x.replace(/\u0001(\d+)\u0002/g, (_, i) => qm[+i]);
  let ss = split(t);
  if (!opt.fact) {
    ss = ss.filter((s) => !CLAIM.test(un(s)) && !FEEL.test(s) && !BANTER.test(s) && !EMOJI.test(s));
  }
  else ss = ss.filter((s) => !/이 앱|이지스|저는|저에게|제가 |이 데모/.test(s));
  ss = ss.filter((s) => /[가-힣]|\u0001|\{#\}/.test(s) && !/\{address\}|주인님/.test(s));
  const st = ss.filter((s) => !/\?/.test(s));
  if (st.length) ss = st;                       // 관련 없는 되묻기 떼기
  else ss = opt.dropQ ? [] : ss.slice(0, 1);
  ss = ss.slice(0, max).map((s) => sentence(s, opt.fact));
  if (ss.length && !raw.replace(/^(\{address\}|주인님)[,.]?\s*/, '').startsWith(ss[0].slice(0, 3))) ss[0] = ss[0].replace(/^(그리고|대신|하지만|그래도|그럼|근데|그런데|그러니|그러니까|그다음엔?|아니면|그렇다면)[, ]+/, '');
  let out = un(ss.join(' ')).replace(/\s{2,}/g, ' ').trim();
  if (!out || out.replace(/[^가-힣0-9#]/g, '').length < 3 && !/#/.test(out) || /^(네|그렇군요|맞습니다|괜찮습니다)\.$/.test(out) && raw.length > 12) return { text: null, changed: true, problems: ['남는 문장 없음'] };
  return { text: out, changed: out !== raw, problems: lint(out, 3, opt.fact) };
}
module.exports = { tidy, lint, split, verb, sentence };
