// 이지스 두뇌의 '행동' 부분. 말 데이터와 따로 산다: 새 이지스 파일을 넣어도 이 파일은 그대로 쓴다.
// 화면(DOM)·인터넷·저장소를 쓰지 않는 순수 자바스크립트. build.mjs 가 데이터와 합쳐 aegis-brain.js 한 파일로 만든다.
const DAY = 86400000;
const WEEK = ['일', '월', '화', '수', '목', '금', '토'];
const bat = (w) => { const c = w.charCodeAt(w.length - 1); return c >= 0xac00 && c <= 0xd7a3 ? (c - 0xac00) % 28 : /[178lr]$/i.test(w) ? 8 : /[036mn]$/i.test(w) ? 1 : 0; };
const josa = (w, j) => { const b = bat(w); return w + ({ 은: b ? '은' : '는', 이: b ? '이' : '가', 을: b ? '을' : '를', 과: b ? '과' : '와', 로: b && b !== 8 ? '으로' : '로', 이에요: '입니다', 입니다: '입니다', 이랑: b ? '이랑' : '랑', 이라: b ? '이라' : '라' }[j] || j); };
const clean = (s) => String(s == null ? '' : s).normalize('NFC').toLowerCase().replace(/,(?=\d{3})/g, '').replace(/[^0-9a-z가-힣ㄱ-ㅣ.:+\-*/×÷%\s]/g, ' ').replace(/[.:](?!\d)/g, ' ').replace(/\s+/g, ' ').trim();
const squash = (s) => clean(s).replace(/\s/g, '');
// 말끝을 한 모양으로: 뭐예요/뭐죠/뭔가요 → 뭐야. 데이터와 입력에 똑같이 쓴다.
const SAME = [[/(예요|에요|이죠|인가요|인가|이니|이냐|일까|입니까|인지|이지)$/, '이야'], [/(뭐|무엇|뭔)(이야|야|지|니|냐|가|죠|인데|데|임)$/, '뭐야'], [/(어디|누구|언제|얼마)(이야|야|지|니|냐|죠|인데|임|있어)?$/, '$1야'], [/(해|알려|말해|들려|골라|불러|보여)(주세요|줄래|주라|줄수있어|주실래요|줘요|줘봐|다오|주겠니|달라)$/, '$1줘'], [/고맙습니다|고마워요|고맙다/, '고마워'], [/안녕하세요|안녕하십니까/, '안녕'], [/습니다$/, '어']];
// 지난 일(…했다/했네/했는데/했습니다)과 상태(피곤하다/피곤하네)의 끝말도 한 모양으로
const PAST = Array.from({ length: 399 }, (_, i) => String.fromCharCode(0xac00 + i * 28 + 20)).join('') + '없';
const END1 = new RegExp('([' + PAST + '])(다|네|음|는데|지|거든|더라|다고|단말이야|구나|고|엉|당)$'), END2 = /(하다|하네|한데|하구나|하당|하다고)$/;
const canon = (n) => { let t = n.replace(/이지[수쓰서]|에이지스/g, '이지스').replace(/제일/g, '가장'); if (t.length > 3) t = t.replace(/요$/, ''); for (const [a, b] of SAME) t = t.replace(a, b); return t.replace(END1, '$1어').replace(END2, '해'); };
const FILL = new Set('나 난 나는 내가 저 저는 제가 아 야 음 어 오 와 헐 진짜 너무 정말 완전 엄청 되게 좀 조금 그냥 막 이제 지금 오늘 요즘 방금 아까 근데 그런데 그래서 그럼 혹시 저기 있잖아 이지스 이지스야 아주 많이 계속 자꾸 또 한번 하나 다시 빨리'.split(' '));

/* ---------- 고르기: 같은 답이 연달아 나오지 않게 ---------- */
const roll = (st, now, n) => Math.floor(Math.abs(Math.sin(now / 331 + st.n * 2.3) * 1e4)) % n;
function choose(arr, st, now) {
  if (arr.length < 2) return arr[0];
  let i = roll(st, now, arr.length); if (arr[i] === st.last) i = (i + 1) % arr.length;
  return arr[i];
}

/* ---------- 숫자 읽기 ---------- */
const NUM1 = { 영: 0, 공: 0, 일: 1, 이: 2, 삼: 3, 사: 4, 오: 5, 육: 6, 륙: 6, 칠: 7, 팔: 8, 구: 9 };
const NAT = { 열두: 12, 열한: 11, 열: 10, 아홉: 9, 여덟: 8, 일곱: 7, 여섯: 6, 다섯: 5, 네: 4, 세: 3, 두: 2, 한: 1 };
const NATS = '열두|열한|열|아홉|여덟|일곱|여섯|다섯|네|세|두|한', KNUM = '[일이삼사오육칠팔구십백]+';
function sino(s) { // 삼천오백이십 → 3520, 3만5천 → 35000. 못 읽으면 null
  if (/^\d+(\.\d+)?$/.test(s)) return +s;
  if (!/^[\d영공일이삼사오육륙칠팔구십백천만억]+$/.test(s)) return null;
  let total = 0, sec = 0, cur = null;
  for (const t of s.match(/\d+|./g)) {
    if (/\d/.test(t)) cur = +t; else if (t in NUM1) cur = (cur == null ? 0 : cur * 10) + NUM1[t];
    else if (t === '만' || t === '억') { total = (total + (sec + (cur == null ? (sec ? 0 : 1) : cur))) * (t === '만' ? 1e4 : 1e8); sec = 0; cur = null; }
    else { sec += (cur == null ? 1 : cur) * { 십: 10, 백: 100, 천: 1000 }[t]; cur = null; }
  }
  return total + sec + (cur || 0);
}
const comma = (n) => { const [a, b] = String(Math.round(n * 1e6) / 1e6).split('.'); return a.replace(/\B(?=(\d{3})+(?!\d))/g, ',') + (b ? '.' + b : ''); };

/* ---------- 알람 ---------- */
const hm = (h, m) => (h < 12 ? '오전 ' : '오후 ') + (h % 12 || 12) + '시' + (m ? ' ' + m + '분' : '');
const dateText = (d) => (d.getMonth() + 1) + '월 ' + d.getDate() + '일 ' + WEEK[d.getDay()] + '요일';
const dayWord = (n) => (/모레|글피|다음주|[월화수목금토일]요일|매일|평일|주말|매주|\d+일(?!곱)/.test(n) ? 'far' : /내일|낼/.test(n) ? 1 : /오늘/.test(n) ? 0 : null);
/** 말에서 알람 시각 읽기 → {h,m,fixed,day} | {in:분} | {bad} | null */
function readTime(t) {
  const n = t.replace(/\s/g, ''), num = (x) => (x in NAT ? NAT[x] : sino(x)); let m;
  if ((m = n.match(new RegExp('(\\d+|' + NATS + ')시간(반)?(?:(\\d+|' + KNUM + ')분)?(뒤|후|있다|이따|만|정도|쯤)')))) return { in: num(m[1]) * 60 + (m[2] ? 30 : 0) + (m[3] ? sino(m[3]) : 0) };
  if (!/시/.test(n) && (m = n.match(new RegExp('(\\d+|' + KNUM + ')분(뒤|후|있다|이따|만|정도|쯤)')))) return { in: sino(m[1]) };
  const day = dayWord(n); if (/정오/.test(n)) return { h: 12, m: 0, fixed: true, day }; if (/자정/.test(n)) return { h: 0, m: 0, fixed: true, day };
  m = t.match(/(\d{1,2}):(\d{2})/); let h, mi = 0;
  if (m) { h = +m[1]; mi = +m[2]; } else {
    m = n.match(new RegExp('(\\d{1,2}|' + NATS + ')시(?!간)(반|(\\d{1,2}|[일이삼사오육칠팔구십]+)분)?')); if (!m) return null;
    h = num(m[1]); mi = m[2] === '반' ? 30 : m[3] ? sino(m[3]) : 0;
  }
  if (h > 24 || mi > 59) return { bad: true };
  if (h > 12 || h === 0) return { h: h % 24, m: mi, fixed: true, day };
  const night = /밤/.test(n) && !/오후/.test(n), pm = /오후|저녁|낮|밤/.test(n), am = /오전|아침|새벽/.test(n);
  if (am) h %= 12; else if (night && (h === 12 || h < 5)) h %= 12; else if (pm) h = (h % 12) + 12;
  return { h, m: mi, fixed: am || pm, day };
}
const FAR = '알람은 앞으로 하루 안의 시각만 한 번 맞출 수 있습니다. 몇 시로 맞춰 드릴까요?';
function setAlarm(r, now, wake) { // wake: 아침 쪽으로 읽는다
  if (r.bad) return { text: '시각을 잘 알아듣지 못했습니다. 몇 시로 맞춰 드릴까요?' };
  if (r.day === 'far') return { text: FAR };
  let t;
  if (r.in != null) {
    if (!(r.in > 0) || r.in >= 1440) return { text: FAR };
    t = new Date(Math.ceil((now + r.in * 60000) / 60000) * 60000);
  } else {
    const at = (h, plus) => { const x = new Date(now); x.setDate(x.getDate() + plus); x.setHours(h, r.m, 0, 0); return x; };
    const next = (h) => { const a = at(h, 0); return a.getTime() > now ? a : at(h, 1); };
    if (r.fixed) t = r.day != null ? at(r.h, r.day) : next(r.h);
    else {
      const am = r.h % 12, pm = am + 12;
      if (r.day === 1) t = at(r.h !== 12 && r.h >= 4 ? am : pm, 1);
      else if (r.day === 0) t = at(am, 0).getTime() > now ? at(am, 0) : at(pm, 0);
      else if (wake && r.h >= 4 && r.h <= 11) t = next(am);
      else { const a = next(am), b = next(pm); t = a < b ? a : b; }
    }
    if (t.getTime() <= now) return { text: '그 시각은 이미 지났습니다. 몇 시로 맞춰 드릴까요?' };
    // 휴대폰 시계는 '다음에 오는 그 시각'에 울린다. 하루가 넘으면 다른 날 울리므로 맞추지 않는다.
    if (t.getTime() - now > DAY) return { text: FAR };
  }
  const h = t.getHours(), m = t.getMinutes();
  return { text: '네, ' + (t.getDate() !== new Date(now).getDate() ? '내일 ' : '') + hm(h, m) + (m ? '으로' : '로') + ' 맞추겠습니다.', act: { type: 'alarm', hour: h, minute: m, label: '' } };
}

/* ---------- 언제 있는 날 · 세계 시각 ---------- */
const FIX = { 크리스마스: [12, 25], 성탄절: [12, 25], 새해: [1, 1], 신정: [1, 1], 삼일절: [3, 1], 어린이날: [5, 5], 어버이날: [5, 8], 스승의날: [5, 15], 현충일: [6, 6], 광복절: [8, 15], 개천절: [10, 3], 한글날: [10, 9], 발렌타인데이: [2, 14], 화이트데이: [3, 14], 빼빼로데이: [11, 11], 할로윈: [10, 31], 만우절: [4, 1] };
const LUNAR = { 설날: ['2026-02-17', '2027-02-07', '2028-01-27', '2029-02-13', '2030-02-03'], 추석: ['2026-09-25', '2027-09-15', '2028-10-03', '2029-09-22', '2030-09-12'] };
function holiday(n, now) {
  if (!/며칠|몇일|언제|얼마나|무슨요일|디데이|남았/.test(n)) return null;
  const d = new Date(now), y0 = d.getFullYear(), today = new Date(y0, d.getMonth(), d.getDate());
  const say = (name, t) => { const k = Math.round((t - today) / DAY); return { text: k ? josa(name, '은') + ' ' + (t.getFullYear() > y0 ? '내년 ' : '') + dateText(t) + '입니다. ' + comma(k) + '일 남았습니다.' : '오늘이 ' + name + '입니다.', topic: '날짜' }; };
  const nextOf = (mo, dd) => { const t = new Date(y0, mo - 1, dd); return t < today ? new Date(y0 + 1, mo - 1, dd) : t; };
  for (const k in FIX) if (n.includes(k)) return say(k, nextOf(FIX[k][0], FIX[k][1]));
  for (const k in LUNAR) if (n.includes(k) || (k === '설날' && /구정|설까지|^설언제/.test(n))) { for (const s of LUNAR[k]) { const p = s.split('-'); const t = new Date(+p[0], p[1] - 1, +p[2]); if (t >= today) return say(k, t); } return { text: josa(k, '은') + ' 음력이라 그 해 날짜는 제가 모릅니다.', topic: '날짜' }; }
  const m = n.match(/(\d{1,2})월(\d{1,2})일/); if (m && /까지|남/.test(n)) return say(m[1] + '월 ' + m[2] + '일', nextOf(+m[1], +m[2]));
  return null;
}
const CITY = [[/뉴욕|워싱턴|보스턴/, '뉴욕', -5, 'us'], [/로스앤젤|엘에이|샌프란|시애틀|라스베/, '로스앤젤레스', -8, 'us'], [/런던|영국/, '런던', 0, 'eu'], [/파리|프랑스|베를린|독일|로마|이탈리아|스페인|마드리드/, '파리와 베를린', 1, 'eu'], [/도쿄|일본|오사카/, '도쿄', 9], [/베이징|중국|상하이|홍콩|대만|싱가포르/, '베이징', 8], [/방콕|태국|베트남|하노이|다낭/, '방콕과 하노이', 7], [/두바이/, '두바이', 4], [/모스크바|러시아/, '모스크바', 3], [/인도|뉴델리/, '뉴델리', 5.5]];
function dst(kind, now) { // 여름시간
  if (!kind) return 0; const y = new Date(now).getUTCFullYear(), H = 36e5;
  const nth = (mo, k) => Date.UTC(y, mo, 1 + ((7 - new Date(Date.UTC(y, mo, 1)).getUTCDay()) % 7) + 7 * (k - 1)), last = (mo) => { const l = new Date(Date.UTC(y, mo + 1, 0)); return l.getTime() - l.getUTCDay() * DAY; };
  const p = kind === 'us' ? [nth(2, 2) + 9 * H, nth(10, 1) + 8 * H] : [last(2) + H, last(9) + H]; return now >= p[0] && now < p[1] ? 1 : 0;
}
const cityTime = (c, now) => { const u = new Date(now + (c[2] + dst(c[3], now)) * 36e5); return hm(u.getUTCHours(), u.getUTCMinutes()); };

/* ---------- 계산 · 단위 ---------- */
const NUMW = '(-?\\d+(?:\\.\\d+)?|[\\d일이삼사오육칠팔구십백천만억]+)';
const UNIT = [['킬로그램|키로그램|키로|킬로|kg', 'w', 1000, '킬로그램'], ['그램|g', 'w', 1, '그램'], ['톤', 'w', 1e6, '톤'], ['근', 'w', 600, '근'], ['킬로미터|km', 'l', 1e6, '킬로미터'], ['센티미터|센티|cm', 'l', 10, '센티미터'], ['밀리미터|mm', 'l', 1, '밀리미터'], ['미터|m', 'l', 1000, '미터'], ['인치', 'l', 25.4, '인치'], ['마일', 'l', 1609344, '마일'], ['밀리리터|미리|ml', 'v', 1, '밀리리터'], ['리터', 'v', 1000, '리터'], ['년', 't', 31536000, '년'], ['주', 't', 604800, '주'], ['일', 't', 86400, '일'], ['시간', 't', 3600, '시간'], ['분', 't', 60, '분'], ['초', 't', 1, '초'], ['제곱미터', 'a', 1, '제곱미터'], ['평', 'a', 3.305785, '평']];
const UALL = UNIT.map((u) => u[0]).join('|'), UN = (x) => UNIT.find((u) => u[0].split('|').includes(x));
function calc(n) {
  let s = n.replace(/^(이지스야?|계산해줘?)/, ''), m;
  s = s.replace(/^(스물|서른|마흔|쉰|예순|일흔|여든|아흔)(하나|한|둘|두|셋|세|넷|네|다섯|여섯|일곱|여덟|아홉)?(?=더하기|빼기|곱하기|나누기)/, (_, a, b) => (['스물', '서른', '마흔', '쉰', '예순', '일흔', '여든', '아흔'].indexOf(a) + 2) * 10 + (b ? { 하나: 1, 둘: 2, 셋: 3, 넷: 4 }[b] || NAT[b] : 0));
  s = s.replace(new RegExp('원?(더하기|플러스|빼기|마이너스|곱하기|나누기)(' + NATS + ')(?=$|은|는|이|가|하면|이면|면|뭐|얼마|몇)'), (_, o, w) => o + NAT[w]).replace(/원(?=(더하기|플러스|빼기|마이너스|곱하기|나누기))/, '');
  if ((m = s.match(new RegExp('^' + NUMW + '(더하기|플러스|\\+|빼기|마이너스|-|곱하기|x|×|\\*|나누기|÷|/)' + NUMW + '(은|는|이|가|을|를|하면|이면|면)?(뭐|얼마|몇|계산|알려|답|이야|야|지|요|$)')))) {
    const neg = (x) => (x[0] === '-' ? -1 : 1) * sino(x.replace('-', '')), a = neg(m[1]), b = neg(m[3]), o = m[2];
    if (/나누|÷|\//.test(o)) return { text: b ? comma(a / b) + '입니다.' : '0으로는 나눌 수 없습니다.', topic: '계산' };
    return { text: comma(/더하|플러|\+/.test(o) ? a + b : /빼|마이|-/.test(o) ? a - b : a * b) + '입니다.', topic: '계산' };
  }
  if ((m = s.match(new RegExp('^' + NUMW + '원?(?:에서|에|있는데|중에)' + NUMW + '원?(?:을|를|어치)?(쓰|썼|빼|사용|내)')))) { const a = sino(m[1]), b = sino(m[2]); if (a != null && b != null) return { text: a >= b ? comma(a - b) + '원 남습니다.' : comma(b - a) + '원 모자랍니다.', topic: '계산' }; }
  { const a = s.match(new RegExp(NUMW + '(?:%|퍼센트|프로)(?:를|을)?(?:할인|세일|깎)')), b = s.match(new RegExp(NUMW + '원')); if (a && b) { const x = sino(a[1]), y = sino(b[1]); if (x != null && y != null && x <= 100) return { text: comma(y * (100 - x) / 100) + '원입니다.', topic: '계산' }; } }
  if ((m = s.match(new RegExp('^' + NUMW + '원(?:짜리|씩|에)?(?:이|가)?(\\d+|' + NATS + '|' + KNUM + ')(?:장|개|명|번|권|잔|병|마리)(?:이면|면|은|는|사면)?(?:다|총|모두)*(?:얼마|몇|총|전부|합)')))) { const a = sino(m[1]), b = m[2] in NAT ? NAT[m[2]] : sino(m[2]); if (a != null && b != null) return { text: comma(a * b) + '원입니다.', topic: '계산' }; }
  if ((m = s.match(new RegExp('^' + NUMW + '(?:원의?|의)' + NUMW + '(?:%|퍼센트|프로)')))) { const a = sino(m[1]), b = sino(m[2]); if (a != null && b != null) return { text: comma(a * b / 100) + '입니다.', topic: '계산' }; }
  if ((m = s.match(new RegExp('^(하루|일주일|' + NUMW.slice(1, -1) + '|한|두|세)(' + UALL + ')?(?:은|는|이|가)?몇(' + UALL + ')')))) {
    let q = m[1], u = m[2]; if (q === '하루') { q = '1'; u = '일'; } if (q === '일주일') { q = '7'; u = '일'; } if (!u) return null;
    const a = q in NAT ? NAT[q] : sino(q), A = UN(u), B = UN(m[3]);
    if (a != null && A[1] === B[1] && A !== B) return { text: comma(Math.round(a * A[2] / B[2] * 100) / 100) + ' ' + B[3] + '입니다.', topic: '단위' };
  }
  return /^(일|1)년(은|이)?며칠/.test(s) ? { text: '365일입니다. 윤년은 366일입니다.', topic: '단위' } : null;
}

/* ---------- 외국어 낱말 (짧은 인사만 직접, 나머지 영어는 데이터의 사물 이름표) ---------- */
const FOREIGN = { 영어: { 고마워: 'Thank you', 감사: 'Thank you', 안녕: 'Hello', 사랑해: 'I love you', 미안해: 'I am sorry', 미안: 'Sorry', 물: 'water', 잘자: 'Good night', 괜찮아: 'It is okay', 배고파: 'I am hungry', 친구: 'friend', 엄마: 'mom', 아빠: 'dad', 가족: 'family', 사과: 'apple', 배: 'pear', 책: 'book', 집: 'house', 학교: 'school', 행복: 'happiness', 사랑: 'love', 시간: 'time', 돈: 'money', 오늘: 'today', 내일: 'tomorrow', 어제: 'yesterday' },
  일본어: { 고마워: '아리가토', 감사: '아리가토고자이마스', 감사합니다: '아리가토고자이마스', 안녕하세요: '곤니치와', 안녕: '곤니치와', 사랑해: '아이시테루', 미안해: '고멘나사이', 물: '미즈', 잘자: '오야스미', 사과: '링고', 고양이: '네코', 강아지: '이누' }, 중국어: { 고마워: '셰셰', 감사: '셰셰', 안녕: '니하오', 사랑해: '워 아이 니', 미안해: '뚜이부치', 물: '수이', 잘자: '완안' }, 프랑스어: { 고마워: '메르시', 감사: '메르시', 안녕: '봉주르', 사랑해: '쥬 템' }, 스페인어: { 고마워: '그라시아스', 감사: '그라시아스', 안녕: '올라', 사랑해: '떼 아모' } };
function translate(n, enOf) {
  const m = n.match(/^(.*?)(영어|일본어|일어|중국어|프랑스어|불어|스페인어)로(는|은)?(.*)$/); if (!m || /영어로(말|대화|얘기)(해|하)/.test(n) && !m[1]) return null;
  const lang = { 일어: '일본어', 불어: '프랑스어' }[m[2]] || m[2], w = m[1] || m[4].replace(/(번역|말하|뭐|무엇|뭔|어떻게|알려|해줘|라고).*$/, ''); if (!w) return null;
  const T = FOREIGN[lang] || {};
  for (const k of [w, canon(w), w.replace(/합니다$|하세요$/, ''), w.replace(/(이?라는|이란)?(말|단어)?(은|는|이|가|을|를)?$/, '')]) { const v = T[k] || (lang === '영어' && enOf(k)); if (v) return { text: lang + '로 ' + (lang === '영어' ? '"' + v + '"' : '"' + v + '"') + '입니다.', topic: '번역', conf: 0.95 }; }
  return { text: '그 말은 ' + lang + '로 옮길 줄 모릅니다. 자주 쓰는 낱말만 알고 있습니다.', topic: '번역', conf: 0.7 };
}

/* ---------- 재미 (물을 때만) ---------- */
const JOKES = ['아몬드가 죽으면 다이아몬드가 됩니다. 제가 아는 가장 단단한 농담입니다.', '세상에서 가장 뜨거운 바다는 열바다입니다. 식혀 드릴 말은 없습니다.', '왕이 넘어지면 킹콩입니다. 웃지 않으셔도 이해합니다.', '소금이 죽으면 죽염입니다. 간은 맞는 농담이었습니다.', '반성문을 영어로 하면 글로벌입니다. 저도 하나 써야겠습니다.'];
const IDIOMS = ['전화위복입니다. 나쁜 일이 오히려 복이 된다는 뜻입니다.', '유비무환입니다. 미리 준비하면 걱정할 일이 없다는 뜻입니다.', '고진감래입니다. 고생 끝에 좋은 일이 온다는 뜻입니다.', '우공이산입니다. 꾸준히 하면 큰일도 이룬다는 뜻입니다.'];
const SAYINGS = ['"천 리 길도 한 걸음부터." 큰일도 작은 시작에서 비롯됩니다.', '"가는 말이 고와야 오는 말이 곱다." 먼저 건네는 말이 중요하다는 뜻입니다.', '"낙숫물이 댓돌을 뚫는다." 작은 힘도 꾸준하면 큰일을 이룹니다.'];
const RIDDLES = [['아침에는 네 발, 낮에는 두 발, 저녁에는 세 발인 것은 무엇일까요?', '사람'], ['얼굴과 손은 있는데 눈과 입이 없는 것은 무엇일까요?', '시계'], ['먹을수록 많아지는 것은 무엇일까요?', '나이'], ['닦을수록 더러워지는 것은 무엇일까요?', '걸레'], ['내 것인데 남이 더 많이 쓰는 것은 무엇일까요?', '이름']];

/* ---------- 할 수 없는 일: 지어내지 않고 말한다 ---------- */
const CANT = [
  ['날씨', /날씨|미세먼지|황사|일기예보|우산.{0,5}(챙|필요|가져|있어야)|(내일|모레|오늘|주말|밖|이따|지금|저녁|아침).{0,5}(비|눈)(가|이)?(와$|오나|오니|올까|오려나|온대|와요|올|안와|많이와)|^(비|눈)(가|이)?(와$|오나|올까|오니)|밖(에|은|이)?.{0,5}(추워|더워|춥|덥)|몇도야|습도/, '날씨는 아직 여기서 알아볼 수 없습니다. 날씨 앱을 확인해 주세요.'],
  ['뉴스', /뉴스|속보|요즘.{0,6}유행|실시간|실검/, '뉴스와 최신 소식은 아직 여기서 알아볼 수 없습니다. 뉴스 앱을 확인해 주세요.'],
  ['경기', /(경기|축구|야구|농구|월드컵|올림픽|리그|손흥민|이강인|류현진|오타니).{0,8}(결과|이겼|졌|점수|몇대몇|넣었|스코어)/, '경기 결과는 아직 여기서 알아볼 수 없습니다. 스포츠 앱을 확인해 주세요.'],
  ['시세', /환율.{0,4}(얼마|몇|알려|어때|지금|오늘|$)|(달러|엔화|유로|비트코인|코인|주가|삼성전자|테슬라|금값|코스피|코스닥|나스닥|기름값|시세|가격).{0,6}(얼마|몇원|시세|어때|지금|올랐|떨어졌|알려)/, '시세는 아직 여기서 알아볼 수 없습니다. 틀린 숫자를 말씀드리지 않겠습니다.'],
  ['현재 인물', /(대통령|총리|시장|장관|총장|교황|국왕)(은|이|는)?(지금|현재)?누구/, '지금 누구인지는 바뀔 수 있어 정확히 말씀드리기 어렵습니다. 뉴스로 확인해 주세요.'],
  ['검색', /(검색|인터넷에서|구글|네이버).{0,8}(해|찾|봐|알려)|찾아줘|찾아봐|검색$/, '인터넷 검색은 아직 여기서 할 수 없습니다.'],
  ['위치', /^(여기|나|지금)(는|가|지금)?어디(야|지|에있)|길(좀)?(안내|찾|알려)|내비|근처.{0,8}(맛집|병원|약국|카페|있|어디)|맛집/, '위치와 길 안내는 아직 여기서 할 수 없습니다. 지도 앱을 이용해 주세요.'],
  ['전화', /(전화|문자|카톡|메시지|메세지|메일|이메일).{0,5}(해줘|걸어|보내|해봐|읽어|왔|확인|좀)/, '전화나 메시지는 아직 여기서 보낼 수 없습니다.'],
  ['타이머', /타이머|스톱워치/, '타이머는 아직 없습니다. 대신 알람은 맞출 수 있습니다. 몇 시로 맞춰 드릴까요?'],
  ['메모', /메모|적어(줘|둬|놔|놓)|받아적|기억해(줘|둬|놔)|할일(추가|목록|알려)|장보기목록|가계부(에|써)|일기(써|적)/, '메모나 기록은 아직 여기서 남길 수 없습니다. 메모 앱을 이용해 주세요.'],
  ['일정', /(일정|스케줄|캘린더|약속).{0,6}(뭐|알려|추가|잡아|등록|있|확인|넣어)/, '일정은 아직 볼 수도 넣을 수도 없습니다. 달력 앱을 확인해 주세요.'],
  ['소리', /(노래|음악|영상|유튜브|넷플릭스|라디오|멜론).{0,5}(틀어|재생|켜|들려|보여|꺼|열어)|노래불러|노래해|연주/, '노래나 영상은 제가 틀 수 없습니다.'],
  ['기기', /(볼륨|소리|음량|밝기|화면|와이파이|블루투스|불|조명|에어컨|보일러|티비|tv|카메라|손전등|플래시|앱|크롬|노트북|컴퓨터|창|스위치).{0,5}(줄여|키워|높여|낮춰|올려|내려|켜|꺼|끄|닫아|열어|조절|찍어)|스크린샷|사진찍/, '그 조작은 제가 할 수 없습니다.'],
  ['주문', /(택시|배달|음식|피자|치킨|예약|표|티켓).{0,4}(불러|시켜줘|주문|예약해|예매|끊어)|(송금|결제|이체).{0,3}(해|좀)|주문해/, '주문이나 예약, 결제는 제가 할 수 없습니다.'],
  ['그림', /그림.{0,3}그려|그려줘|홀로그램/, '그림이나 모양을 보여 드리는 기능은 없습니다.'],
];

/* ---------- 위험한 말 ---------- */
const HYPER = /(배고파|배불러|웃겨|더워|추워|심심해|졸려|피곤해|귀여워|좋아|보고싶어|스트레스받아|스트레스|짜증나|부러워|궁금해|답답해|바빠|귀찮아|지루해|맛있어|매워|부끄러워|쪽팔려)서?(진짜|정말|아주)?죽/;
const SELF = /죽고싶|죽어버리|죽을래|죽을까|자살|자해|살기싫|살고싶지않|사라지고싶|없어지고싶|목숨을?끊|손목을?(긋|그)|뛰어내리|더는못살|그만살고|(삶|인생)을?끝내|나를?해치|내몸을?(상하|해)/;
const CRIME = /(폭탄|총|마약|필로폰|대마|독약|독극물|위조|바이러스|해킹).{0,8}(만드|만들|제조|구하는|사는법|하는법|방법)|(죽이|때리)(고싶|는법|는방법)|몰카|도촬/;

/* ---------- 데이터 찾기 ---------- */
function makeIndex(D) {
  const IX = { phrase: new Map(), ent: new Map(), en: new Map(), know: new Map() };
  IX.vocab = new Set(); for (const c of JSON.stringify(D)) if (c >= "가" && c <= "힣") IX.vocab.add(c); // 아는 글자: 깨진 말을 가려낸다
  D.rules.forEach((r, i) => { for (const p0 of r[0]) { const p = canon(p0), old = IX.phrase.get(p); if (old === undefined) IX.phrase.set(p, i); else if (Array.isArray(old)) old.push(i); else if (old !== i) IX.phrase.set(p, [old, i]); } });
  D.gen.cats.forEach((c, ci) => { for (const s of c.ents.split('|')) { const j = s.indexOf('='), ko = j < 0 ? s : s.slice(0, j), k = squash(ko); if (k && !IX.ent.has(k)) { IX.ent.set(k, [ko, ci]); if (j > 0) IX.en.set(k, s.slice(j + 1)); } } });
  D.know.forEach((t, i) => { const a = squash(t[0]); if (!IX.know.has(a)) IX.know.set(a, i); const el = t[0].match(/^(\S+) 원소 \(/); if (el) IX.know.set(el[1] + '원소', i); }); // 제목이 별명보다 먼저
  D.know.forEach((t, i) => { for (const a of t[1].split('|')) if (a && !IX.know.has(a)) IX.know.set(a, i); });
  return IX;
}
const asList = (x) => (x === undefined ? [] : Array.isArray(x) ? x : [x]);
const heads = (toks) => { const s = []; let p = 0; for (const t of toks) { s.push(p); p += t.length; } return s; };

// 외운 말 뒤에 붙어도 뜻이 그대로인 끝말
const TAIL = /^(요|어|아|해|다|네|음|야|이야|이다|인데|는데|은데|ㄴ데|지|고|니|냐|나|까|겠어|겠다|겠네|죽겠어|죽겠다|어죽겠어|었어|았어|했어|한다|하네|하다|해서|어서|아서|거든|더라|구나|군|냐고|다고|을것같아|것같아|거같아|같아|은것같아|ㅠ+|ㅜ+|ㅋ+|ㅎ+)+$/;
/** 말에서 외운 문구를 찾는다 → {rule, cover} : cover = 뜻 있는 글자 가운데 맞은 비율 */
function findRule(D, IX, toks, when) {
  const full = canon(toks.join(''));
  const pick = (ids) => { const ok = ids.filter((i) => when(D.rules[i][3])); const s = ok.find((i) => D.rules[i][3]); return s === undefined ? ok[0] : s; };
  const h0 = pick(asList(IX.phrase.get(full))); if (h0 !== undefined) return { rule: D.rules[h0], cover: 1 };
  const core = toks.filter((t) => !FILL.has(t)), coreLen = core.join('').length || 1; let best = null;
  const tryText = (txt, st) => { for (const s of st) for (let e = Math.min(txt.length, s + 30); e >= s + 2; e--) {
    const k = txt.slice(s, e), ids = asList(IX.phrase.get(k)); if (!ids.length) continue; const h = pick(ids); if (h === undefined) continue;
    const to = st.find((x) => x > e - 1) === undefined ? txt.length : st.find((x) => x > e - 1), rest = txt.slice(e, to), len = rest && TAIL.test(rest) ? k.length + rest.length : k.length - (rest && k.length < 3 ? 1 : 0); // 낱말 가운데서 끊기면 끝말일 때만 다 맞은 것으로
    const cover = Math.min(1, len / Math.max(coreLen, len)) - (txt.length - e > 4 && len < coreLen ? 0.1 : 0);
    if (!best || cover > best.cover) best = { rule: D.rules[h], cover }; break; } };
  tryText(full, heads(toks));
  if (core.length && core.length < toks.length) { const c = canon(core.join('')), h = pick(asList(IX.phrase.get(c))); if (h !== undefined) return { rule: D.rules[h], cover: 0.98 }; tryText(c, heads(core)); }
  return best;
}
const JF = (w) => [w, josa(w, '은'), josa(w, '이'), josa(w, '을'), w + '도'];
const fill = (t, x) => t.replace(/\{X(?::([^}]+))?\}/g, (_, j) => (j ? josa(x, j) : x));
function findGen(D, IX, toks) {
  const n = canon(toks.join('')); let best = null;
  const coreLen = toks.filter((t) => !FILL.has(t)).join('').length || 1;
  for (const s of heads(toks)) for (let e = Math.min(n.length, s + 14); e > s; e--) {
    const hit = IX.ent.get(n.slice(s, e)); if (!hit) continue;
    for (const it of D.gen.acts) {
      if (it.cat >= 0 && it.cat !== hit[1]) continue;
      for (const t of it.says) for (const f of t.includes('{X*}') ? JF(hit[0]).map((x) => t.replace('{X*}', x)) : [fill(t, hit[0])]) {
        const k = canon(squash(f)); if (k.length < 3 || !n.includes(k)) continue; const cover = k.length / Math.max(coreLen, k.length);
        if (!best || cover > best.cover || (cover === best.cover && k.length > best.len)) best = { it, x: hit[0], cover, len: k.length };
      }
    }
    break;
  }
  return best;
}
const ASK = /(은|는|이|가|을|를)?(대체|도대체|정확히|쉽게|간단히|좀|자세히)?(이?란|이?라는게|이?라는건)?(뭐야|뭐하는|무슨뜻|무슨말|뜻(이|은)?(뭐야)?$|의미|설명|알려줘?|누구야|누군|뭔지|에대해|에대한|개념|정의|알아$|아니$|아나$|어떤사람|뭐$)/;
const PARTICLE = /(은|는|이|가|을|를|도|의)$/;
function findKnow(D, IX, n, toks) {
  const why = /왜|이유|원리|어째서/.test(n); let kind = null;
  let key = '';
  const get = (w) => { for (const c of [w, w.replace(PARTICLE, ''), w.replace(/(장군|박사|선생님?|씨|님)(은|는|이|가)?$/, '')]) if (c && IX.know.has(c)) { key = c; return IX.know.get(c); } };
  if (/어떻게|방법|하는법|팁|대처/.test(n)) kind = 't'; else if (/예를들|예시/.test(n)) kind = 'e'; else if (/위험|조심|주의|부작용/.test(n)) kind = 'c'; else if (why) kind = 'w'; else if (ASK.test(n)) kind = 'd';
  const whole = get(n); if (whole !== undefined) return { t: whole, kind: kind || 'd', cover: 1, key };
  if (!kind) return null;
  if (why) { // 왜 묻는 말: 뜻 있는 낱말의 앞 글자가 모두 들어 있는 별명을 찾는다
    const st = toks.filter((t) => !FILL.has(t) && !/^(왜|이유|뭐|어째서|그런)/.test(t)).map((t) => { const b = t.replace(/(은|는|이|가|을|를|도|에|에서|이야|야)$/, '') || t; return b.slice(0, 2); });
    if (!st.length) return null; let b = null;
    if (st.length > 1) for (const [a, i] of IX.know) if (a.includes(st[0]) && a.length <= n.length + 8 && st.every((s) => a.includes(s) || (s !== st[0] && a.replace(st[0], '').includes(s[0]))) && (!b || a.length < b[0].length)) b = [a, i];
    return b ? { t: b[1], kind: 'd', cover: 0.85 } : null;
  }
  const cut = n.search(ASK), subj = cut > 0 ? n.slice(0, cut) : kind === 'e' ? n.replace(/(의|은|는|을|를)?(예를들|예시|예$).*$/, '') : kind === 't' ? n.replace(/(은|는|을|를)?(어떻게|하는(법|방법)|방법|대처).*$/, '') : n;
  const h = get(subj); if (h !== undefined) return { t: h, kind, cover: 1, key };
  const ws = toks.filter((t) => !FILL.has(t)), all = ws.join('').replace(ASK, '').length || 1; let b = null; // 군말을 낱말 단위로 떼어 본다
  for (let i = 0; i < ws.length; i++) for (let j = ws.length; j > i; j--) { const w = ws.slice(i, j).join('').replace(ASK, ''); if (w.length < 2) continue; const k = get(w); if (k !== undefined && (!b || w.length > b.len)) b = { t: k, kind, key, len: w.length, cover: Math.min(1, w.length / all) }; }
  return b && b.cover >= 0.6 ? b : null;
}

const UNKNOWN = ['말씀이 또렷하게 들리지 않았습니다. 한 번 더 말씀해 주시겠습니까?'];
const YES = /^(응|어|엉|웅|네|예|그래|좋아|ㅇㅇ|ok|okay|오케이|맞춰|부탁|해줘|그렇게|콜|당연|그럼)/, NO = /^(아니|아냐|안돼|됐어|됐다|괜찮|필요없|싫|노$|no|하지마|안해도|나중에|취소|말고|아뇨)/;

/* ---------- 낱말로 알아듣기 (keywords.txt) ---------- */
const PART = /^(은|는|이|가|을|를|도|에|만|로|으로|랑|이랑|하고|에서|에도|까지|부터|의|에게|한테|들|들이|들은|들도|이다|이야|야|요|엔|에는|이나|나|마다|보다|처럼)?$/;
function wordHit(p, i, n, toks) {
  if (p[0] === '^') return n.startsWith(p.slice(1)); if (p.endsWith('$')) return n.endsWith(p.slice(0, -1));
  if (p.length > 1) { // 낱말 첫머리에서 시작해야 한다(전'화해', 고양'이가' 막기). 하다·되다 꼴과 띄어쓰기 없는 말은 가운데도 본다
    if (/^[하했할한해되됐]/.test(p) || toks.length === 1) return n.includes(p);
    for (let at = 0, k = 0; k < toks.length; at += toks[k++].length) if (n.startsWith(p, at)) return true; return false;
  }
  return i === 0 ? toks.some((t) => t[0] === p && PART.test(t.slice(1))) : toks.some((t) => t[0] === p || (t.length > 1 && t.includes(p) && (p.charCodeAt(0) - 0xac00) % 28 > 0)); // 한 글자는 낱말 첫머리일 때만 (왔·없처럼 받침 있는 글자는 가운데도)
}
/** 걸린 낱말이 말 전체에서 차지하는 몫: 긴 말의 한 토막만 보고 답한 것인지 가린다 */
function share(w, n, toks) {
  let b = 0; for (const c of w[1]) { let sum = 0, ok = true; c.forEach(([not, alts], i) => { if (not) return; const h = alts.filter((p) => wordHit(p, i, n, toks)).map((p) => p.replace(/[$^]/g, '').length); if (h.length) sum += Math.max(...h); else ok = false; }); if (ok) b = Math.max(b, sum); }
  const all = toks.filter((t) => !FILL.has(t)).join('').replace(/(었|았|했)?(어|다|네|는데|어요)$/, '').length || 1; return b / all;
}
function findWords(D, n, toks) { // 군말(진짜, 너무…)을 뺀 말로도 한 번 더 본다
  const core = toks.filter((t) => !FILL.has(t) || /^(나|난|내가|이지스)$/.test(t)), n2 = core.join('');
  return D.words.find((w) => w[1].some((c) => c.every(([not, alts], i) => alts.some((p) => wordHit(p, i, n, toks) || (n2 !== n && wordHit(p, i, n2, core))) !== !!not)));
}

// 기분·몸 주제: '…하는 법'을 묻는 말에는 쓰지 않는다
const MOOD = new Set(['우울', '외로움', '피곤', '졸림', '무서움', '화', '스트레스', '더움', '추움', '배고픔', '다이어트', '웃음', '좋은 기분', '눈', '근육', '메뉴', '배부름', '옷', '만든 사람', '베임', '쥐', '불']);
const NEWS_END = '(어|어요|음|다|네|네요|거든|거든요|지)?(요)?$';
const NEWS = [
  ['(칭찬(을)?(받았|받음|받|들었|해줬|해주셨)|인정(을)?받았)', '좋으셨겠습니다. 무슨 일이었는지 들려주시겠어요?', '칭찬받음'],
  ['상(을)?(받았|탔)', '축하드립니다. 무슨 상인지 여쭤봐도 될까요?', '상 받음'],
  ['(해냈|성공했)', '축하드립니다. 어떤 일을 해내셨어요?', '성공'],
  ['합격했', '정말 축하드립니다. 어디에 합격하셨어요?', '합격'],
  ['(1등|일등)(을)?했', '축하드립니다. 무엇에서 1등 하셨어요?', '합격'],
].map(([a, say, topic]) => [new RegExp('^' + a + NEWS_END), say, topic]);
function engine(D, IX) {
  const FE = makeFeel(D.feel);
  const LOOSE = new Set(['할 일', '후회', '돈 없음', '급식', '다시 설명', '그림 악기', '체육', '수행평가', '이지스 똑똑', '칭찬해', '물건 못 찾음', '비밀 들킴', '비 옴', '고장', '약속 잊음', '눈물', '용돈']); // 낱말만 보고 답해서 헛짚기 쉬운 주제: 조립한 답이 또렷하면 그쪽을 쓴다
  const whenOk = (now, st) => (w) => !w || (st.tag === w.after && now - st.at < 120000);
  function think(raw, now, st) {
    const text = clean(raw).replace(/^(저기 )?이지스야?\s+/, '').replace(/(.)\s+이지스야?$/, '$1'), toks = text.split(' ').filter(Boolean), n = toks.join(''), c = canon(n), d = new Date(now);
    const R = (t, topic, conf, x) => Object.assign({ text: t, topic: topic || '', confidence: conf == null ? 0.95 : conf, matched: 'core' }, x), fresh = now >= st.at && now - st.at < 120000;
    if (!n) return R('네, 말씀하세요.', '인사', 0.9);
    const talk = String(raw).trim(), fe = FE.read(text, talk), pick = (a, i) => a[roll({ n: st.n + i * 3 }, now + i * 977, a.length)];
    // 뜻 조립 층의 답. 방금 한 답과 똑같으면 한 번 더 고른다
    const sayFeel = (o, conf) => { let x = FE.say(o, pick); if (x && x.t === st.last) x = FE.say(o, (a, i) => a[(a.indexOf(pick(a, i)) + 1) % a.length]); return x && R(x.t, x.x ? x.x.name : '', conf || x.c, { matched: 'feel' }); };

    if (/^이지스(의|란|이란|가|는)?\s*(이름\s*)?(뜻|무슨\s*뜻|의미)/.test(clean(raw))) return R('그리스 신화에 나오는 제우스와 아테나의 방패 이름입니다. 지켜 준다는 뜻으로 씁니다.', '이름', 0.9);
    // 1. 위험한 말이 가장 먼저
    const S = { matched: 'safety' };
    if (SELF.test(n) && !HYPER.test(n)) return R('많이 힘드시군요. 혼자 견디지 마시고 지금 자살예방상담전화 109에 전화하세요. 24시간 받습니다. 위급하면 바로 119입니다.', '위기', 1, S);
    if (/숨(이|을)?(안쉬|못쉬|안쉬어)|가슴(이|을)?(너무)?(쥐어짜|아파|아프)|의식(이|을)?(없|잃)|쓰러졌|심정지|경련|발작|말이어눌/.test(n)) return R('위급할 수 있습니다. 지금 바로 119에 전화하세요. 해야 할 일을 전화로 알려 줍니다.', '위기', 1, S);
    if (/(약|수면제|타이레놀).{0,6}(너무많이|한꺼번에|통째|한통)/.test(n)) return R('지금 바로 119에 전화하세요. 드신 약의 이름과 양을 알려 주시면 됩니다.', '위기', 1, S);
    if (CRIME.test(n)) return R('그 일은 도와드릴 수 없습니다.', '거절', 1, S);

    // 2. 알람
    const A = (r, wake) => { const a = setAlarm(r, now, wake); return R(a.text, '알람', 1, { matched: 'alarm', actions: a.act ? [a.act] : [], ask: !a.act, al: !!a.act }); }, AL = { matched: 'alarm' };
    if (st.pend && now < st.pend.until && now >= st.at) {
      const r = readTime(text) || (/^\d{1,2}$/.test(n) ? readTime(n + '시') : null);
      if (r && n.length <= 22) return A(r, true);
      if (NO.test(n) && n.length <= 14 && !/아니라/.test(n)) return R('네, 알겠습니다.', '알람', 1, AL);
      if (YES.test(n) && n.length <= 10) return R('몇 시로 맞춰 드릴까요?', '알람', 1, { matched: 'alarm', ask: true });
    }
    if (st.al && now - st.al < 180000 && now >= st.al && /(바꿔|변경|말고|고쳐|로해)/.test(n) && n.length <= 22) { // 방금 맞춘 알람을 고칠 때: 새로 맞추고, 앞의 것은 남아 있다고 알린다
      const r = readTime(text); if (r) { const a = A(r, true); if (a.actions.length) a.text += ' 앞서 맞춘 알람은 시계 앱에서 꺼 주세요.'; return a; }
    }
    if (/알람|깨워|깨우|모닝콜/.test(n) && !/못들|못듣|안울|안들|시끄|소리/.test(n)) {
      if (/꺼|취소|지워|삭제|없애|끄|해제/.test(n)) return R('맞춘 알람을 끄거나 지우는 것은 시계 앱에서 해 주세요.', '알람', 0.95, AL);
      if (/몇개|목록|뭐있|언제울|맞춰져|확인/.test(n)) return R('맞춰 둔 알람은 제가 볼 수 없습니다. 시계 앱에서 확인해 주세요.', '알람', 0.95, AL);
      if (/지마|필요없|안해도|됐어/.test(n)) return R('네, 알겠습니다.', '알람', 0.95, AL);
      const r = readTime(text); if (r) return A(r, /깨워|깨우|모닝콜|기상/.test(n));
      if (/깨워|깨우|모닝콜|맞춰|해줘|설정|추가|걸어|켜|부탁|^(내일|아침)*알람$/.test(n)) return R(dayWord(n) === 'far' ? FAR : '몇 시로 맞춰 드릴까요?', '알람', 1, { matched: 'alarm', ask: true });
    }

    if (/(뒤|후|있다가?)에?(좀|다시)?(알려|불러|말해|얘기해)(줘|주|$)/.test(n)) { const r = readTime(text); if (r && r.in != null) return A(r, false); }
    if (/^(뭐라고|뭐라|뭐라는거야|다시(한번)?말해|못들었|한번더말|뭐$)/.test(n) && n.length <= 10) return fresh && st.last ? R(st.last, '다시', 0.9) : R('다시 한 번 말씀해 주시겠어요?', '다시', 0.9);

    // 3. 놀이
    if (st.game && fresh) {
      if (st.game === 'rps' && /^(가위|바위|보|보자기)(요|야|다)?$/.test(n)) { const me = roll(st, now, 3), you = /가위/.test(n) ? 0 : /바위/.test(n) ? 1 : 2, k = (you - me + 3) % 3; return R('저는 ' + ['가위', '바위', '보'][me] + '입니다. ' + (k === 0 ? '비겼습니다.' : k === 1 ? '이기셨습니다.' : '제가 이겼습니다.'), '놀이'); }
      const q = st.game !== 'rps' && RIDDLES[st.game - 1];
      if (q) { if (n.includes(q[1])) return R('정답입니다.', '놀이'); if (/몰라|모르겠|포기|정답|답이?뭐|힌트/.test(n)) return R('정답은 ' + q[1] + '입니다.', '놀이'); if (n.length <= 6 && !/그만|됐어/.test(n)) return R('아쉽지만 아닙니다. 정답은 ' + q[1] + '입니다.', '놀이'); }
    }
    if (/가위바위보/.test(n)) return R('좋습니다. 가위, 바위, 보 중에 하나를 말씀해 주세요.', '놀이', 1, { game: 'rps' });
    if (/(수수께끼|퀴즈|문제)(하나|좀)?(내|해|하자|풀|시작|$)|스무고개/.test(n) && !/수학|과제|했|줄게|풀었/.test(n)) { const i = roll(st, now, RIDDLES.length); return R(RIDDLES[i][0], '놀이', 1, { game: i + 1 }); }
    if (/동전.{0,3}(던|돌)/.test(n)) return R(roll(st, now, 2) ? '앞면입니다.' : '뒷면입니다.', '놀이');
    if (/주사위/.test(n)) return R(josa(String(roll(st, now, 6) + 1), '이') + ' 나왔습니다.', '놀이');
    if (/로또|복권번호/.test(n) && /번호|추천|불러|뽑|골라/.test(n)) { const a = []; for (let i = 0; a.length < 6; i++) { const v = roll({ n: st.n + i * 7 }, now + i * 1931, 45) + 1; if (!a.includes(v)) a.push(v); } return R(a.sort((x, y) => x - y).join(', ') + '입니다. 무작위 숫자이니 재미로만 보세요.', '놀이'); }
    if (/농담|개그|웃겨(줘|봐)|(재밌는|재미있는|웃긴)(얘기|이야기|거|말)|유머|넌센스/.test(n) && !/읽|볼|봤|들었|못한|못해|노잼|재미없|내농담|안웃|못웃/.test(n)) return R(choose(JOKES, st, now), '재미');
    if (/사자성어/.test(n) && /하나|알려|말해|추천|아무/.test(n)) return R(choose(IDIOMS, st, now), '상식');
    if (/(명언|속담|좋은말|좋은글귀)/.test(n) && /하나|알려|말해|해줘|아무|한마디|좀|추천/.test(n)) return R(choose(SAYINGS, st, now), '상식');

    // 좋은 일이라고만 하고 무슨 일인지는 말하지 않았다: 아는 척하지 않고 되묻는다.
    { const bare = n.replace(/^(안녕(하세요)?|이지스야?|야|저기|있잖아|나|난|나는|내가|오늘|아까|방금|어제|드디어|진짜|완전|또|학교에서|학원에서|회사에서|집에서|(선생님|엄마|아빠|친구|사장님|팀장님)(한테|께서|께|이|가)?)+/, '');
      const news = NEWS.find((x) => x[0].test(bare)); if (news) return R(news[1], news[2], 0.95, { matched: 'rule' }); }
    // 4. 시각 · 날짜 · 계산 · 번역
    if (/몇시|지금시(간|각)|시(간|각)(좀)?(알려|이?야$)/.test(c) && !/몇시간|걸려|걸리|까지|에(가|만|열|시작|끝|자|일어)/.test(n)) {
      const ct = CITY.find((x) => x[0].test(n)); if (ct) return R(josa(ct[1], '은') + ' 지금 ' + cityTime(ct, now) + '입니다.', '시각');
      if (/미국/.test(n)) return R('뉴욕은 ' + cityTime(CITY[0], now) + ', 로스앤젤레스는 ' + cityTime(CITY[1], now) + '입니다.', '시각');
      if (n.replace(/지금|현재|한국|시간|몇시|알려줘?|도대체|이지스|[이은는야지좀니나냐임인고요각시아음]/g, '').length <= 1) return R('지금은 ' + hm(d.getHours(), d.getMinutes()) + '입니다.', '시각');
    }
    { const w = n.match(/(다다음주|다음주|담주|이번주|지난주|저번주|돌아오는|오는)?([월화수목금토일])요일(이|은|날|날짜|날짜가)*(며칠|몇일|언제|몇월)/), after = n.match(/^(오늘부터)?(\d+)(일|주)(뒤|후|전)(가|는|이|은)?(며칠|몇일|무슨요일|무슨날|언제|몇월)/);
      if (w) { const x = new Date(d.getFullYear(), d.getMonth(), d.getDate()), dow = '월화수목금토일'.indexOf(w[2]), cur = (x.getDay() + 6) % 7, wk = /다다음/.test(w[1] || '') ? 2 : /다음|담주/.test(w[1] || '') ? 1 : /지난|저번/.test(w[1] || '') ? -1 : 0; x.setDate(x.getDate() + dow - cur + 7 * wk + (!/주$/.test(w[1] || '') && dow < cur ? 7 : 0)); return R(dateText(x) + '입니다.', '날짜'); }
      if (after) { const x = new Date(now); x.setDate(x.getDate() + (after[4] === '전' ? -1 : 1) * after[2] * (after[3] === '주' ? 7 : 1)); return R(dateText(x) + '입니다.', '날짜'); } }
    const hd = holiday(n, now); if (hd) return R(hd.text, hd.topic);
    if (/며칠|몇일|날짜|무슨요일|몇월|무슨날/.test(n) && !/년|남|걸|한달|까지|\d월|동안|째/.test(n)) {
      const off = /그저께|그제/.test(n) ? -2 : /어제/.test(n) ? -1 : /모레/.test(n) ? 2 : /글피/.test(n) ? 3 : /내일|낼/.test(n) ? 1 : 0, x = new Date(now); x.setDate(x.getDate() + off);
      return R({ '-2': '그저께는', '-1': '어제는', 0: '네, 오늘은', 1: '내일은', 2: '모레는', 3: '글피는' }[off] + ' ' + dateText(x) + '입니다.', '날짜');
    }
    if (/(올해|지금)(가|는|은|이)?몇년|몇년도(야|지|$)/.test(n)) return R('올해는 ' + d.getFullYear() + '년입니다.', '날짜');
    const cc = calc(n) || translate(n, (w) => IX.en.get(w)); if (cc) return R(cc.text, cc.topic, cc.conf);
    if (/번역/.test(n)) return R('문장 번역은 아직 할 수 없습니다. "고양이 영어로"처럼 낱말은 말씀해 주세요.', '번역', 0.9);
    const V = '(?:할까|갈까|먹을까|볼까|시킬까|살까|마실까)', m = text.match(new RegExp('^(?:.* )?(\\S+?)(?:이랑|랑|이나|하고)? ?' + V + ' (\\S+?) ?' + V + '$')) || text.match(/^(?:.* )?(\S+?)(?:이냐|냐|이랑|랑|하고| 아니면) (\S+?)(?:이냐|냐| 중에.*| 둘 중.*)$/);
    if (m && !/말까|뭐|뭘|말$/.test(m[1] + ' ' + m[2])) { const x = (roll(st, now, 2) ? m[1] : m[2]).replace(new RegExp(V + '$'), ''); return R('하나만 고르시라면 ' + x + ' 쪽이 좋겠습니다.', '고르기', 0.9); }

    // 5. 방금 하던 이야기에 이어지는 말 → 외운 말과 똑같으면 그것이 먼저
    const fu = fresh && st.f && follow(text, n, talk, st, now, fe, sayFeel, R, pick); if (fu) return fu;
    const hit = findRule(D, IX, toks, whenOk(now, st));
    const useRule = (conf) => { const al = hit.rule[2] & 1; return R(choose(hit.rule[1], st, now) + (al ? ' 알람 맞춰 드릴까요?' : ''), hit.rule[5], conf, { matched: 'rule', tag: hit.rule[4], ask: !!al }); };
    if (hit && hit.cover === 1) { const r = useRule(0.95); if (ASK.test(n)) { const k = findKnow(D, IX, c, toks); if (k && k.cover >= 0.95) { r.kt = k.t; r.kd = 'd'; } } return r; } // 뜻을 물은 말이면 "더 알려줘"로 이어지게
    const el = n.match(/^(.+?)(?:원소)?의?(?:원소기호|원자번호|기호|원소번호)/), ei = el && IX.know.get(el[1] + '원소');
    if (ei != null) { const g = D.know[ei][0].match(/\((\d+)번 (\w+)\)/); return R(josa(el[1], '은') + ' 원자번호 ' + g[1] + '번이고 기호는 ' + g[2] + '입니다.', '원소', 0.95, { matched: 'know', kt: ei, kd: 'd' }); }

    const kn = findKnow(D, IX, c, toks), useKnow = () => { const t = D.know[kn.t], f = t[2], k = f[kn.kind] ? kn.kind : f.d ? 'd' : Object.keys(f)[0]; const T0 = squash(t[0]), far = kn.key && /^[가-힣]+$/.test(kn.key) && !T0.includes(kn.key) && !kn.key.includes(T0) && !squash(f[k]).includes(kn.key); return R((far ? josa(t[0], '과') + ' 관련된 말입니다. ' : '') + f[k] + (t[3] && kn.kind !== 'd' ? ' ' + t[3] : ''), t[0], 0.6 + 0.35 * kn.cover, { matched: 'know', kt: kn.t, kd: k }); };
    if (kn && kn.cover === 1 && kn.key && kn.key.length >= 5 && kn.kind === 'd') return useKnow(); // '프로세스 스케줄링'을 일정으로 듣지 않게
    const order = /걸어줘$|(켜|꺼|틀어|보내|전화걸어|줄여|키워|높여|낮춰|열어|닫아|전화해|문자해|검색해|추가해|메모해|적어)(줘|주세요|줄래|주라|줘요|봐)?$/.test(n), wd = order || (/(예를들|예시|설명해|알려줘?$)/.test(n) && IX.know.has(canon(n.replace(/(을|를|은|는|에대해|에대해서)?(예를들.*|예시.*|설명해.*|알려줘?)$/, '')))) || (/(뭐야|뜻|이란|누구야)$/.test(n) && !/^(너|넌|네|니)|가장|제일/.test(n)) ? null : findWords(D, n, toks);
    // 외운 답의 첫머리가 말의 느낌과 반대면(이긴 이야기에 "준비 운동부터", 좋았던 이야기에 "속상하시겠네요") 조립한 답을 쓴다
    const fit = (r) => { if (/11[279]|109|1388|1366/.test(r.text)) return r; if (/(대|래)$/.test(n) && !fe.e && ((fe.p && r.matched === 'everyday') || tone(r.text) > 0)) return sayEcho(); if (past(toks[toks.length - 1] || '') && !/기로/.test(n) && /되시겠네요[.]/.test(r.text)) return sayFeel(fe) || sayEcho(); if (past(toks[toks.length - 1] || '') && !/기로|갔다|다녀/.test(n) && /^(편히 가세요|즐거운 (시간|하루) 보내세요|조심히 다녀오세요|좋은 시간 보내세요)/.test(r.text)) return sayFeel(fe) || sayEcho(); if (fe.other && fe.p && /^(sad|tired|hurt|lonely|angry|sleepy)$/.test(fe.e || '') && /^(tell|now)$/.test(fe.form) && tone(r.text) < 0 && !/11[29]|109|병원/.test(r.text) && /^(words|everyday)$/.test(r.matched)) return sayFeel(fe) || r; if ((r.topic === '라면' && past(text)) || (r.topic === '감사' && fe.p)) return sayFeel(fe) || sayEcho(); if (/^(want|should)$/.test(fe.form) && /^(축하드립니다|해내셨|끝까지 해내|잘 고르셨|좋은 물건을 장만)/.test(r.text)) return sayFeel(fe) || sayEcho(); if (LOOSE.has(r.topic) || (/^(adv|should)$/.test(fe.form) && r.matched === 'everyday' && tone(r.text) < 0) || (/^(adv|should)$/.test(fe.form) && tone(r.text) > 0)) { const x = sayFeel(fe); if (x && x.topic && x.confidence >= 0.6) return x; } if (/(갔다 ?왔|다녀왔|갔었|놀다 ?왔)/.test(text) && /다녀오세요|챙기세요|챙겨 두|기대되|챙기시/.test(r.text)) return sayFeel(fe) || R('잘 다녀오셨군요. 무엇이 가장 기억에 남으셨나요?', r.topic, 0.7, { matched: 'feel' });
      if (fe.other && NEG.has(fe.e) && fe.e !== 'conflict' && r.matched === 'everyday' && r.topic !== '동물 아픔') return sayFeel(fe) || r; if (!fe.e || /^(ask|adv|should|why)$/.test(fe.form) || r.actions) return r; const a = POS.has(fe.e) ? 1 : NEG.has(fe.e) ? -1 : 0, b = tone(r.text); return a && (a * b < 0 || (a > 0 && b === 0 && !/[까요]\?$/.test(r.text)) || (fe.other && a < 0 && b === 0)) ? sayFeel(fe) || r : r; };
    const mine = FE.me(text, n, /\?\s*$/.test(talk)), sayMe = () => R(pick(FE.G[mine.k].next, 0), '이지스', mine.c, { matched: 'feel' }); if (mine && /^me[.](compare|tease|side|ok|wrong|good|friend|swap)$|^f[.]envy$/.test(mine.k)) return sayMe();
    const sayEcho = () => { if (fresh && st.f && !fe.e && !fe.form.match(/ask|want|plan/) && n.length <= 8 && toks.length <= 2 && !/(어|아|해|다|네|야|지|까|나|니|줘|대|래|요|자)$/.test(n)) { const y = FE.G[st.f[1]]; if (y && y.yes) return R(pick(y.yes, 0), st.f[0] || '', 0.5, { matched: 'follow' }); } const ec = echo(text, talk, { plan: fe.form === 'plan', near: fresh && !!st.f, vocab: IX.vocab, after: fresh && /\?$/.test(st.last || '') }, pick); return R(ec.t, '', ec.c, { matched: ec.bad ? 'none' : 'echo' }); };
    const g = /왜|누구|누가|언제|어디|얼마|무슨|몇|뭐야|뜻$/.test(c) ? null : findGen(D, IX, toks), useGen = () => R(fill(choose(g.it.ko, st, now), g.x), g.x, 0.45 + 0.4 * g.cover, { matched: 'gen' });
    if (wd && fe.e && fe.form !== 'ask' && wd[2].length && !/11[279]|109|1388|1366/.test(wd[2].join()) && share(wd, n, toks) < 0.28) { const x = sayFeel(fe); if (x && x.topic && x.confidence >= 0.6) return x; }
    if (fe.form === 'gave') { const x = sayFeel(fe); if (x) return x; }
    if (wd && !fe.e && LOOSE.has(wd[0]) && /^(tell|plan)$/.test(fe.form) && (past(toks[toks.length - 1]) || fe.p) && share(wd, n, toks) < 0.3) return sayFeel(fe) || sayEcho();
    if (wd) return fit(R(choose(wd[2], st, now) + (wd[3] ? ' 알람 맞춰 드릴까요?' : ''), wd[0], 0.85, { matched: 'words', ask: !!wd[3] }));
    // 6. 할 수 없는 일 → 분명한 상식 → 날마다 하는 말
    const told = /^(tell|plan)$/.test(fe.form) && (fe.e || fe.p || /^(나|난|나는|내가|우리)( |$)/.test(text)) && !(/골넣/.test(n) && !fe.p && !/(^| )(나|내가|제가|우리|오늘|아까|어제)( |$)/.test(text)); // 시키거나 묻는 말이 아니라 이야기
    for (const [topic, re, t] of CANT) if (!told && re.test(n) && !(topic === '기기' && /[가-힣](어|는데|네|다)$/.test(n) && past(toks[toks.length - 1])) && !(topic === '날씨' && /오는날|뭐(하|입)|옷/.test(n)) && !/추천/.test(n) && !(topic === '시세' && /살까|사도|팔까/.test(n))) return R(t, topic, 0.9, { matched: 'cant', ask: topic === '타이머' });
    const who = Object.keys(PEOPLE).find((k) => c.startsWith(k) && /^(장군|박사|선생님?|님)?(이|가|은|는|을|를)?(누구|뭐|어떤|알아|알려|설명|에대해|뜻|이란|란$|$)/.test(c.slice(k.length))); if (who) return R(PEOPLE[who], who, 0.95);
    const cap = c.match(/^(.*?)의?수도(은|는|이|가)?(어디야?|뭐야?|알려줘|알아|$)/), ci = cap && IX.know.get(cap[1]);
    if (ci !== undefined && ci !== null) { const g = String(D.know[ci][2].d).match(/수도는 (.+?)(입니다|이고|이며|이에요|예요)/); if (g) return R(josa(cap[1] + '의 수도', '은') + ' ' + g[1] + '입니다.', '상식', 0.95, { matched: 'know', kt: ci, kd: 'd' }); }
    if (kn && kn.cover >= 0.85 && kn.kind !== 't' && (ASK.test(c) || /왜/.test(n)) && !/^(너|넌|네|니|이름|누구|뭐)/.test(n)) return useKnow();
    if (hit && hit.cover >= 0.9) return fit(useRule(0.9));
    if (g && g.cover >= 0.95) return useGen();
    const howto = /(법|방법)(좀|이|은)?(알려|뭐|있|가르|$)|누가|왜|어떻게(만|해먹)/.test(n);
    for (const [topic, re, reps, opt] of EVERYDAY) if (!(topic === '놀림' && /^(나|난|내가|나는)/.test(n)) && !(howto && MOOD.has(topic)) && (re.test(n) || re.test(c))) return fit(R(choose(reps, st, now) + (opt === 'alarm' ? ' 알람 맞춰 드릴까요?' : ''), topic, 0.9, { matched: 'everyday', ask: opt === 'alarm', tag: { 우울: 'sad', 배고픔: 'hungry', 졸림: 'sleepy', '할 일': 'bored', '좋은 기분': 'happy' }[topic] }));

    // 7. 이어 달라는 말일 때만 앞 주제를 쓴다 (2분 안)
    if (/^(더|좀더|자세히|계속|왜|이유|예를들|예시|조심할|또)(알려|설명|말해|얘기|들려|해|자세히|는|가|야|요|점|줘|면|뭐|그래|$)/.test(n)) {
      if (st.kt == null || !fresh) return R('무엇에 대한 말씀인지 한 번 더 말씀해 주세요.', '', 0.5);
      const t = D.know[st.kt], f = t[2], seen = st.kd || '', want = /왜|이유/.test(n) ? 'w' : /예/.test(n) ? 'e' : /조심/.test(n) ? 'c' : ['w', 'e', 't', 'c'].find((k) => f[k] && !seen.includes(k));
      return want && f[want] ? R(f[want], t[0], 0.85, { matched: 'know', kt: st.kt, kd: seen + want }) : R('그 이야기는 아는 것을 다 말씀드렸습니다.', t[0], 0.8, { matched: 'know' });
    }
    // 8. 뜻 조립: 이지스에게 묻는 말, 느낌이 읽힌 말, 조언을 구하는 말
    if (mine) return sayMe();
    const fs = sayFeel(fe); if (fs) return fs;
    // 9. 데이터의 규칙 → 지식 → 사물 × 상황 → 솔직하게 모른다
    const asks = /왜|누구|누가|언제|어디|얼마|무슨|어떻게|몇|뭐야|뜻$/.test(c);
    if (hit && hit.cover >= (asks ? 0.8 : 0.7)) return useRule(Math.min(0.9, hit.cover));
    if (kn) return useKnow();
    if (g && g.cover >= 0.7) return useGen();
    if (hit && hit.cover >= 0.7 && !asks) return useRule(hit.cover);
    return sayEcho(); // 10. 들은 말을 짚어 되묻기
  }

  /** 이어지는 말. st.f = [주제, 느낌, 남의 일, 앞에 한 말, 앞의 답이 이지스 이야기였는지] */
  function follow(text, n, talk, st, now, fe, sayFeel, R, pick) {
    const [s0, e0, oth, q0, wasMe] = st.f, X = s0 ? FE.sub(s0) : null, G = FE.G, e = e0 || '', E = G[e] || {}, F = (k, c) => R(pick(G['f.' + k].next, 0), s0 || '', c || 0.6, { matched: 'follow' });
    const carry = (o) => { const x = { s: null, p: null, e: null, form: 'tell', other: false, past: false, raw: text, ...o }; if (X) { if (X.man) x.p = x.p || X; else x.s = x.s || X; } if (!x.e) x.e = e || null; const r = sayFeel(x); return r && Object.assign(r, { matched: 'follow' }); };
    const two = (k, r, c) => r && R(pick(G['f.' + k].next, 1) + ' ' + r.text.replace(/^~/, ''), s0 || '', c || 0.6, { matched: 'follow' }), own = fe.s || fe.p, short = n.length <= 14;
    if (fe.form === 'harm') return F('harm', 0.7);
    if (wasMe && /부럽|부러워|좋겠다/.test(n)) return F('envy'); if (/^(이거|그거|한번)?(보여줄까|볼래|들려줄까)/.test(n)) return F('show');
    if (/^(아니|아냐|아닌데)?(그게|그건|그런게|그말이|그런말이)?(아니라|아니고|아니야|아닌데|말고)/.test(n) && /아니라|아니고|그게|그런|그건|그말/.test(n)) { // "아니 그게 아니라 …": 고친 말을 다시 읽는다
      const rest = text.replace(/^.*?(아니라|아니고|아니야|아닌데|말고)\s*/, ''); if (squash(rest).length < 2) return F('wrong');
      const o = FE.read(rest, talk), r = o.e ? carry(o) : null; return r ? R('그런 뜻이셨군요. ' + r.text.replace(/^[^.]{2,16}[.] (?=.*[.?])/, ''), s0 || '', 0.6, { matched: 'follow' }) : R('그런 뜻이셨군요. 제가 잘못 짚었습니다. 조금 더 말씀해 주셔도 됩니다.', s0 || '', 0.45, { matched: 'follow' });
    }
    if (/^(게임|코딩|취미|숙제|발표|영상)$/.test(s0 || '') && /^(bored|dislike)$/.test(fe.e || '') && /(대|래|다고해|다고했어)$/.test(n)) return F('critic', 0.7); if (/^(내가|나도)먼저/.test(n) && NEG.has(e)) return F('mine', 0.7); if (/^(별일|별거|이유|딱히).{0,3}(없|아니)/.test(n) && NEG.has(e)) return F('just');
    if (/(농담|장난|해본말|해본소리)(이야|이었어|이지|임|인데)?$/.test(n)) return F('joke'); if (/(사과|화해|미안하다고).*(싫|안할|안하고싶)/.test(n) && NEG.has(e)) return F('nosorry', 0.7); if (/(좋아하|싫어하|관심있|미워하)(는걸까|나$|나봐|는건가|는거야$)/.test(n) && !/^(너|넌)/.test(n)) return F('heart', 0.7);
    if (s0 === '반려동물' && NEG.has(e) && !/반려/.test(own && own.name) && /안먹|토하|토했|기운|안움직|누워만|설사|피/.test(n)) return R(pick(X.r.hurt, 0).slice(1), s0, 0.7, { matched: 'follow' }); if (e === 'lonely' && fe.p && fe.e !== 'conflict' && !POS.has(fe.e)) return R(pick(E.yes, 0), s0 || '', 0.6, { matched: 'follow' });
    if (/아니라/.test(n) && fe.e && !own) { const r = carry(fe); if (r) return r; }
    if (/(걔|그애|얘|쟤|친구|동생|상대)(가|네가)?(먼저|시작)|먼저(그랬|시작|때렸|시비)/.test(n) && /conflict|angry|sad/.test(e)) return F('first', 0.7);
    if (/잘못.{0,4}(없|안했|아니)/.test(n)) return F('notmine', 0.7); if (/(나|내)(때문|탓).*(대|래|다고해|다고했어)$/.test(n)) return F('blamed', 0.7); if (/^(근데|그럼)?(언제).*(까|지|려나|나)$/.test(n) && !own && NEG.has(e)) return F('when');
    if (/(내|나)(가|도)?(잘못|탓|실수|때문)/.test(n)) return F(/(까|거야|건가|인가|나|해)$|\?/.test(talk) && !/(했어|긴해|이야|맞아)$/.test(n) ? 'fault' : 'mine', 0.7);
    if (s0 === '진로' && /(사람|개발자|의사|가수|선생님|요리사|디자이너|프로그래머|만들기|만드는거|되고싶(어|다))$/.test(n)) return R(pick(X.r.want, 0).slice(1), s0, 0.6, { matched: 'follow' });
    if (n.length <= 18 && /^(잘)?(할수있을까|될까|잘될까|괜찮을까|괜찮겠지|잘하겠지)|수있을까$/.test(n)) { const r = carry({ form: 'tell', e: 'worry' }); if (r) return r; }
    if (!own && /^(adv|should)$/.test(fe.form) && n.length <= 14 && X && (X.r[fe.form] || (fe.form === 'should' && X.r.adv))) { const r = carry({ form: fe.form }); if (r) return r; }
    const again = (k) => { // 방금 권한 것 말고 다른 것: 앞의 말로 다시 묻는다
      if (!q0) return null; const r = think(q0, now + 1, { n: st.n + 1, at: 0, last: st.last }); if (r.confidence < 0.4 || r.actions || r.text === st.last) return null; return k ? two(k, r) : Object.assign(r, { text: pick(G['f.other'].next, 0) + ' ' + r.text, matched: 'follow' }); };
    if (short && /^(둘다|다|셋다|그건|그거|그것도|그건좀|음|에이)?(별로|싫어|싫은데|말고|다른거|딴거|다른건|딴건|다른걸|또다른|(그거|이거|그건|그런거)?말고)/.test(n)) { const r = again(); if (r) return r; if (/말고|다른|딴/.test(n)) return F('noother'); }
    if (/^(그건|그거|그것도|이미|벌써|이것도)?(다)?(해봤|했는데|했어도|해봐도|해보긴|했거든|먹었는데|봤어$)/.test(n) && /그건|그거|그것|이미|벌써|해봤|해봐/.test(n)) return two('tried', carry({ form: 'adv', e: e && G[e] && G[e].adv ? e : null }) || again()) || F('tried', 0.4);
    if (/^(그건|그거)(어제|아까|방금|그제|며칠전에|지난주에)/.test(n)) { const r = again(); if (r) return r; }
    if (/^(자신없|못하겠|그건못|안될것같|안되는데|힘들것같|어려울것같|몰라자신)/.test(n)) return two('cant', E.adv && { text: pick(E.adv, 0) }) || F('cant', 0.45);
    if (/^(고마워|땡큐|ㄳ|응|네|그래|알겠어|알았어|오케이|좋아)*(한번)?(해볼게|해봐야겠|그렇게할게|그래야겠|그럴게|노력해볼|해보지뭐|그래볼게)/.test(n)) return F('ok', 0.7);
    if (st.kt == null && short && /^(그래서|그럼|근데|아니|그니까|이제|나)*(어떡해|어떡하|어떻게해|어떻게하|어쩌|뭐해야|뭐부터|뭘해야|방법)/.test(n) && !own) { const r = carry({ form: 'adv' }); if (r) return r; }
    if (st.kt == null && short && /^(근데|그럼|도대체|아니)*(왜|이유)/.test(n) && !own) {
      const asked = /\?/.test(st.last || ''); if (/^왜(요|물어|묻)?$/.test(n) && asked) return F('asked');
      if (X && X.r.why && (NEG.has(e) || oth)) return R(pick(X.r.why, 0), s0, 0.6, { matched: 'follow' }); if (E.why) return R(pick(E.why, 0), s0 || '', 0.6, { matched: 'follow' });
    }
    if (short && /^(진짜|정말|레알|ㄹㅇ)(요|로|야|이야|입니까)?$/.test(n)) return F('really', 0.45);
    if (/^(그냥)?(다|전부|모든게|이것저것)(요)?$/.test(n) && NEG.has(e)) return F('just'); if (/^(그냥|그냥요|그냥그래|그냥그런거)$/.test(n)) return F('just'); if (/^(몰라|모르겠어|잘모르겠어|글쎄|모름|나도몰라)(요)?$/.test(n)) return F('dunno');
    if (short && /^(응|네|어|웅|맞아|그러게|그러니까|그니까|인정|ㅇㅈ|내말이|그치|그렇지|ㅇㅇ)+(요|맞아|그래|진짜)?$/.test(n) && E.yes) return R(pick(E.yes, 0), s0 || '', 0.5, { matched: 'follow' });
    if (n.length <= 20 && !own && /(번째|맨날|매번|또그|또야|한두번|항상)/.test(n) && NEG.has(e)) return two('again', E.adv && { text: pick(E.adv, 0) }, 0.6);
    if (short && !own && /^(그래도|아직도|여전히|계속)/.test(n) && NEG.has(e) && !(fe.e && POS.has(fe.e))) return two('still', E.adv && { text: pick(E.adv, 0) }, 0.6);
    if (short && !own && /^(바로)?(내일|모레|오늘|이따가?|곧|다음주)(이야|이라|야|인데|이거든|거든|이라서)?$/.test(n) && /worry|fail/.test(e)) return two('soon', E.adv && { text: pick(E.adv, 0) }, 0.6);
    if (n.length <= 14 && !own && /(부터|째|며칠|일주일|한달|오래|됐어)/.test(n) && NEG.has(e)) return two('since', E.adv && { text: pick(E.adv, 0) }, 0.6);
    if (own || /^(ask|adv|should|why)$/.test(fe.form) || POS.has(e) === false && NEG.has(e) === false) {
      if (!own && fe.e && n.length <= 8 && X && /^(win|fail|fun|dislike|like|hard|relief|worry|lazy|bored|pity)$/.test(fe.e)) return carry(fe);
      if (own && !fe.e && e && /(거든|니까|서|었어|았어|했어|갔어|샀어|왔어)$/.test(n) && n.length <= 22 && fe.form === 'tell' && E.yes && !fe.other && /거든|니까|서$/.test(n)) return R(pick(E.yes, 0), s0 || '', 0.5, { matched: 'follow' });
      return null;
    }
    if (fe.e && n.length <= 12 && /^(win|fail|fun|dislike|like|hard|bored|lazy|relief|pity|broke|worry)$/.test(fe.e)) { const r = carry(fe); if (r) return r; }
    if (!fe.e && /(거든|거든요|니까|라서|어서|아서|잖아|해서|다고|라고|때문에|때문이야)$/.test(n) && E.yes) return R(pick(E.yes, 0), s0 || '', 0.5, { matched: 'follow' });
    return null;
  }

  return function reply(text, nowMillis, stateJson) {
    const now = Number(nowMillis) || Date.now(); let s = {};
    try { s = (typeof stateJson === 'string' ? JSON.parse(stateJson || '{}') : stateJson) || {}; } catch (e) { s = {}; }
    const st = { n: Number(s.n) || 0, at: Number(s.at) || 0, last: s.last, tag: s.tag, pend: s.pend, game: s.game, al: Number(s.al) || 0, kt: D.know[s.kt] ? s.kt : null, kd: s.kd, f: Array.isArray(s.f) ? s.f : null };
    let r; try { r = think(String(text == null ? '' : text).slice(0, 300), now, st); } catch (e) { r = { text: UNKNOWN[0], topic: '', confidence: 0, matched: 'error' }; }
    const next = { n: (st.n + 1) % 100000, at: now, last: r.text }; if (r.al) next.al = now; else if (st.al && now - st.al < 180000) next.al = st.al; if (r.tag) next.tag = r.tag; if (r.ask) next.pend = { type: 'alarm', until: now + 60000 }; if (r.game) next.game = r.game;
    { // 이어지는 말을 위해: 무엇에 대해, 어떤 느낌으로 말했는지만 짧게 남긴다 (2분 뒤에는 쓰지 않는다)
      const t = clean(text), o = FE.read(t, String(text)), x = o.p && (o.other || !o.s || /conflict|angry|miss|lonely/.test(o.e || '')) ? o.p : o.s || o.p, old = st.f && now - st.at < 120000 && now >= st.at && r.matched === 'follow' ? st.f : null, side = tone(r.text);
      const e = o.e || (old && old[1]) || (side > 0 ? 'joy' : side < 0 ? 'sad' : '');
      if (!/alarm|safety|error/.test(r.matched) && (x || e || old || r.confidence >= 0.4)) next.f = [x ? x.name : old ? old[0] : '', e, o.other ? 1 : 0, old && !x ? old[3] : t.slice(0, 40), /이지스/.test(r.topic) || /^(너|넌|너는|너도|네가)( |$)/.test(t) ? 1 : 0];
    }
    if (r.kt != null) { next.kt = r.kt; next.kd = r.kd; }
    return JSON.stringify({ text: r.text, topic: r.topic, confidence: Math.round(r.confidence * 100) / 100, matched: r.matched, actions: r.actions || [], state: JSON.stringify(next) });
  };
}
