// 뜻 조립 층: 처음 듣는 말에서 ① 무엇에 대한 말인지 ② 좋은 일인지 나쁜 일인지 ③ 말의 꼴(이야기·조언·이지스에 대한 물음)을
// 따로 읽고 data/feel.txt 의 답을 이어 붙인다. 뜻을 못 읽으면 null 을 돌려주고, 그때는 모른다고 답한다.
const POS = new Set(['win', 'fun', 'like', 'joy', 'relief']), NEG = new Set(['sad', 'lonely', 'angry', 'tired', 'sleepy', 'hurt', 'worry', 'fail', 'bored', 'dislike', 'lazy', 'conflict', 'broke', 'hard', 'pity', 'short', 'miss', 'hot', 'full', 'forgot', 'missed']);
const PARENT = { hot: 'broke', full: 'broke', forgot: 'fail', missed: 'tired', late: 'done' };
// [느낌, 알아듣는 모양(띄어쓰기 있는 말), 앞뒤에 안·못·않이 붙었을 때의 느낌]. 한 마디에 여럿이면 끝쪽 것이 이긴다.
const FEELS = [
  ['win', /(등|위|순위|티어)까지 ?올라|이겼|이김|합격|붙었|[일1] ?등|(\d|[이삼사오]) ?등 ?(했|이야|안에)|백점|만점|100점|칭찬|상(을|도)? ?(받|탔)|해냈|성공|완성|(보스|스테이지|판|미션|레벨|챕터).{0,6}깼|(점수|성적|등수|등급|티어|레벨|실력|랭크).{0,8}(올랐|올라갔|늘었|좋아졌)|승급했|(게임|롤|배그|랭크|발로).*버스 ?를? ?탔|\d급 ?(을 )?(받|땄)|자격증.*땄|뽑혔|당선|완주|(^| )다 (만들|지었|끝냈|풀었|외웠|했)|드디어.*[가-힣](었|았|했|였|났|됐)|(^| )잘 ?(봤|했|쳤|풀렸|나왔|됐|끝났|끝냈|그렸|만들었|만든)|골.{0,3} ?넣었|내가 ?만든.*(재밌|재미있|좋|잘)/, 'fail'],
  ['fun', /재밌|재미있|재밋|신나|신났|신남|즐거|즐겁|꿀잼|웃겼|웃겨|웃기|웃었|설레|설렜|기대(돼|된|되)|두근두근/, 'bored'],
  ['joy', /행복|기뻐|기뻤|기쁘|기분.{0,4}(좋|최고)|뿌듯|감동|선물.{0,3}받|(^|[가-힣] ?)(사|해|만들어|끓여|도와|챙겨|데려다|빌려|안아|태워) ?(줬|주셨|준대|주신대|준다|주신다)|용돈.{0,8}(주셨|줬|받|올)|(^| )사 ?(왔|오셨)|화해했|사과했|사과 ?받/, 'pity'],
  ['like', /좋아(?!하는|할까|하냐|하니|해\?|져)|좋았|좋다|좋네|좋더|좋은데|좋긴|좋음|좋대|좋습|맛있|(마음|맘)에 ?(들|든|쏙)|예쁘|예뻐|예뻤|이뻐|이쁘|귀여|귀엽|고맙대|고마워하|멋있|멋지|멋졌|최고|(^| )(착해|착하다|친절해|친절하|다정)|(?<!불)편해|(?<!불)편하|(?<!불)편했|완벽|반했|대박/, 'dislike'],
  ['relief', /다행|찾았|고쳤|풀었|괜찮(아|았|네|더|다|은)|나았|나아졌|안심|후련|홀가분|(시험|수능|기말|중간|발표|수업|숙제|과제|방학식|검사|훈련|대회|공연|방|정리|청소|일).{0,8}(끝났|끝냈|끝이다|끝남|끝났다)|별일 ?없|쉬웠|쉽더|할 ?만(했|해|하)|잘 ?지나/, 'tired'],
  ['lonely', /외로|외롭|(^| )혼자(야|다|라| 밥| 먹| 놀)|친구[가는도]? ?(하나도 |한 명도 |진짜 |아예 )?없|같이 .{0,14}(사람|친구|애)[이가도]? ?없|말할 ?사람.{0,3}없|왕따|따돌|안 ?끼워/, 'relief'],
  ['sad', /헤어졌|헤어진|슬프|슬퍼|슬펐|슬픈|속상|서운|섭섭|서럽|서러|눈물|울었|울고|울컥|우울|상처|마음.{0,3}아[파프팠]|기분.{0,5}(별로|나빠|나쁘|나빴|꿀꿀|안 ?좋)|허전|실망|비참|창피|쪽팔|부끄|민망|다른 .{0,6}(사귀|사귄|좋아)|자신.{0,3}없|눈물/, 'relief'],
  ['conflict', /싸웠|싸우|싸움|다퉜|다투|삐졌|삐쳤|삐짐|절교|손절|무시|나만 .{0,5}(?<=[ ])(안|못|빼)|나만 ?빼|나 ?빼|따돌|놀려|놀렸|놀린|놀림|괴롭|험담|뒷담|비밀.*말(하|했)|시비|소문|약속.{0,8}(안|깼|깨|어겼|어기|취소)|배신|거짓말|미워|미움|안 ?읽|읽씹|씹|답장.{0,6}(안 ?[가-힣]|없)|연락.{0,6}(안 ?[가-힣]|없)|말이? ?안 ?통|혼났|혼내|혼냈|혼나|야단|잔소리|(그만 ?하|하지 ?말|하지 ?마|치우|끄|공부하|자|그만하)(라고 ?해|래|라고 ?했)(?=$| )|뭐라고? ?(하셔|했어|해$|그래$)|소리.{0,3}질|사기|안 ?갚|나만 ?(해|하$|시켜|시키)|때렸|때려|말실수|실수로 ?말|사이.{0,6}안 ?좋|어색해졌|차별|나한테만|째려|욕(했|해|하)|밀쳤/, 'relief'],
  ['angry', /(^| )화(가 )?(나|났|난)|짜증|빡[치쳤]|열 ?받|억울|어이.{0,2}없|기가 ?막|킹받|얄미|뺏|훔쳐|안 ?비켜|말도 ?없이|(자꾸|맨날|계속).{0,10}(시켜|건드|방해|귀찮게|따라)|답답|너무하|불공평/, 'relief'],
  ['tired', /힘들|힘드|힘든|지쳤|지친|지쳐|지치|피곤|고단|녹초|벅차|벅찬|빡세|빡셌|빡센|번아웃|(너무|엄청|진짜|되게|완전) ?많(?!이)|바빠|바쁘|바빴|바쁜|부담|기운.{0,3}없|못 ?쉬|쉴 ?시간|(^| )멀(어|다|었|고|기)/, 'relief'],
  ['sleepy', /졸려|졸리|졸렸|졸린|졸다|졸았|(^| )잠[이도]? ?(잘 ?)?안 ?[와온오]|잠.{0,3}부족|못 ?잤|잠 ?설쳤|밤.{0,2} ?[샜새]|피로/, 'relief'],
  ['hurt', /아파|아프|아팠|아픈|다쳤|다친|쑤시|쑤셔|삐었|삐끗|부러졌|토했|열이? ?(나|났)|기침|몸살|코피|어지러|어지럽|쓰려|쓰라|따가/, 'relief'],
  ['worry', /자꾸.*(?<!미루)게 ?(돼|된다|되네)|걱정|불안|무서|무섭|떨려|떨리|떨렸|떨린|긴장|초조|고민|(하나도|아직|전혀) ?(안|못) ?(했|봤|외웠|외운|끝|시작|읽)|(숙제|준비|공부|과제|연습).{0,6}안 ?했|겁나(?!게)|겁이|두려|두렵|눈치|큰일|막막|신경 ?쓰|찝찝|찐 ?(것|거) ?같|살.{0,3} ?(쪘|찐|쪄)|키가? ?안/, 'relief'],
  ['fail', /(^| )졌|(^| )지기만|떨어졌|떨어짐|망했|망쳤|망한|망함|탈락|실패|틀렸|꼴찌|꼴등|까먹|잊어버|잃어|놓쳤|늦었|지각|(?<!시간|분|일|달|이틀|오래|감기) 걸렸|(?<=[다]가? )걸렸|들켰|못 ?(했|봤|풀|맞|끝|깼|외)|실수|깨졌|깨뜨|깨먹|엎었|쏟았|차였|거절당|안 ?됐|안 ?웃|죽었|(점수|성적|등급|티어|등수).{0,8}(내려|낮|떨|나빠|안 ?나)|날렸|날아갔/, 'relief'],
  ['bored', /지루|심심|따분|재미.{0,3}없|노잼|질려|질렸|줄.{0,8}길|안 ?끝나|할 ?게 ?없|할 ?일.{0,3}없/, 'relief'],
  ['lazy', /귀찮|(안 ?[가하먹]|안 ?일어나|그만두|그만하|끊|때려치우|쉬)고 ?싶|[하가]기.{0,3} ?싫|일어나기 ?싫|미루|미뤘|의욕|손에 ?안|(시작|하기|공부)이? ?안 ?돼/, 'relief'],
  ['dislike', /싫|별로(?! ?(안|걱정|어려|힘|못|아프|없|재))|맛.{0,2}없|최악|구려|구렸|구림|징그|더러|시끄|(마음|맘)에 ?안|불편|어색|나쁘|나빠|나빴|안 ?어울|이상하게 ?(잘|됐|나)|못생/, 'relief'],
  ['broke', /안 ?돌아가|안 ?돌아감|안 ?켜|안 ?돼|안 ?되(네|는|고|더|서)|안 ?됨|고장|멈췄|멈춰|느려|느리|렉|끊겨|끊긴|끊김|튕|먹통|오류|에러|버그|안 ?열|안 ?잡|(서버|게임|앱|인터넷).{0,3} ?(터졌|터짐|다운)|접속.{0,3} ?안|이상해|(코드|화면|소리|앱|결과).{0,4}안 ?나|깜빡거|꺼져|꺼졌|안 ?들려/, 'relief'],
  ['hot', /뜨거|발열|뜨끈/], ['full', /꽉 ?찼|꽉 ?차|용량.{0,4}(부족|없)/],
  ['hard', /어려|어렵|이해.{0,3} ?(안|못)|(검색|찾아).{0,4} ?안 ?나|^안 ?나(와|오)|(^| )못 ?[가-힣]{1,3}겠|(^| )(노래|그림|운동|축구|농구|영어|수학|달리기|수영|춤|요리|발표|게임|코딩|공부|정리|글씨|말)[을를은는도]? ?(진짜 |너무 |잘 )?못 ?(해|한다|하는데|하겠)|(^| )못 ?(불러|그려|춰|뛰어|읽어|써|외워|추겠|풀어)|모르겠|막혔|막혀|막힌|헷갈|복잡|안 ?외워|못 ?외우|안 ?늘|집중.{0,3} ?(안|못)|안 ?풀|못 ?하겠|못 ?찾|안 ?빠[져지]|안 ?고쳐/, 'relief'],
  ['short', /비싸|비쌌|비싼|돈.{0,3} ?없|부족|빠듯|모자라|(많이|비싸게) ?나왔|다 ?썼/, 'relief'],
  ['pity', /아쉬|아쉽|아까(워|웠|운)|후회|못 ?(갔|가|샀|놀|만났|만나|먹었|탔|나갔|나가|해|하는|하네|하게|하$)|할 ?걸|취소(됐|돼|됨)|안 ?(왔|올려|올라)|전학.{0,3} ?(간|가|갔)|떠나|떠났|이사.{0,3} ?(간|가|갔)|단종|품절|매진/, 'relief'],
  ['miss', /그리워|그립|그리운|군대.{0,3} ?(갔|간)/],
  ['start', /시작했|시작함|배우기로|새로 ?배우|다니기로|가입했/], ['quit', /그만뒀|그만두기로|(접|끊|그만할|그만둘)을?래$|끊었|탈퇴했/],
  ['late', /(새벽|밤|늦게|시)까지.*(했|봤|놀|깨|읽)/], ['missed', /(밥|아침|점심|저녁|끼니).{0,6}(못|안|거르|걸렀|굶)|먹을 ?시간.{0,3}없|굶었/], ['forgot', /안 ?(가져|챙)|두고 ?왔|놓고 ?왔|깜빡/],
];
const MINE = /(^| )(나|난|나는|나도|나만|나를|나한테|나랑|내|내가|날|저|제|제가|저는|저한테)( |$)/;
const OTHERS = /(^| )(우리 )?(친구|친구들|절친|베프|동생|형|누나|언니|오빠|엄마|아빠|부모님|어머니|아버지|할머니|할아버지|이모|삼촌|고모|선생님|담임|담임쌤|쌤|여친|남친|여자친구|남자친구|짝|짝꿍|걔|선배|후배|사촌)(가|이|도|는|은|께서|께서는|네)? (?!몰래|때문)/;
const INNER = new Set(['win', 'fun', 'like', 'joy', 'relief', 'lonely', 'sad', 'angry', 'tired', 'sleepy', 'hurt', 'worry', 'fail', 'bored', 'lazy', 'short', 'pity']);
const NOUN_END = /^(은|는|이|가|을|를|도|에|만|로|으로|랑|이랑|하고|에서|에도|까지|부터|의|에게|한테|들|들이|들은|들도|이다|이야|야|요|엔|에는|이나|나|마다|보다|처럼|인데|이라|라|이랑은|때문에|땜에)?$/;
const past = (s) => /[가-힣]/.test(s) && [...s].some((ch) => { const v = ch.charCodeAt(0) - 0xac00; return v >= 0 && v <= 11171 && v % 28 === 20 && !/[있겠]/.test(ch); });

/** 한 마디에서 가장 끝에 있는 느낌 */
function feeling(cl) {
  let best = null;
  for (const [emo, re, neg] of FEELS) {
    const g = new RegExp(re.source, 'g'); let m;
    while ((m = g.exec(cl))) {
      if (!m[0]) { g.lastIndex++; continue; }
      const a = m.index, z = a + m[0].length, before = cl.slice(0, a), rest = cl.slice(z), tok = rest.match(/^[가-힣]*/)[0], nxt = rest.slice(tok.length + 1);
      if (/^[가-힣]* ?줄 ?(알|은)/.test(rest)) continue; // 재밌을 줄 알았는데
      if (/^(을|ㄹ)? ?(까|래)/.test(rest)) continue;
      const w = (m[0].match(/[가-힣]+$/) || [''])[0] + tok, lastC = w.charCodeAt(w.length - 1) - 0xac00; // 재미있는 거, 좋은 노래: 꾸미는 말은 느낌으로 치지 않는다
      const isnt = rest.match(/^[가-힣]* ?(건|거는|것은|게|정도는|편은|것도) ?아니[가-힣]*/);
      if (!isnt && !/지는$/.test(w) && nxt && (tok || !/(안|못|칭찬|불안)$/.test(m[0])) && lastC >= 0 && lastC % 28 === 4 && !/^(것|거) ?같|^듯|^(가|건) ?[봐지가]|^데|^편|^하루|^날|^일이|^기분/.test(nxt) && !/(인|는|은|한|운)데$/.test(w)) continue;
      const nb = /(^| )(안|못)\s?$/.test(before) && !/^(안|못)/.test(m[0]), na = isnt || rest.match(/^[가-힣]*?(지|진|질|지는|지도|지가) ?(않|못|안)[가-힣]*/) || (/(걱정|긴장|고민|부담|무시|이해|기대|실수|오류|버그|에러|별일|칭찬|후회)$/.test(m[0]) && rest.match(/^(이|은|는|도|을|를)? ?(하나도|별로|전혀|아예|이제)? ?(안|없)[가-힣 ]*/));
      let e = emo, end = z + (na ? na[0].length : 0); if (nb || na) { if (!neg) continue; e = neg; }
      if (!best || end > best.end) best = { emo: e, end, at: a, past: past(cl.slice(a)), flip: !!(nb || na), w: m[0] };
    }
  }
  return best;
}

const q0 = (w) => { const m = w.match(/([가-힣])래$/), v = m && m[1].charCodeAt(0) - 0xac00; return !!m && v % 28 === 8 && !/달래$/.test(w); }; // 접을래, 안 할래: 하겠다는 말
const iwill = (w) => { const m = w.match(/([가-힣])까$/), v = m && m[1].charCodeAt(0) - 0xac00; return !!m && v % 28 === 8 && !/(일|있을|없을|올|될|나을|그럴|저럴|질|걸|좋을|어떨|괜찮을|이길|풀릴|나올|끝날|생길|않을|그칠|클|했을|였을|갔을)까$/.test(w); }, q1 = (t) => /(^| )(왜|누가|언제|어디|얼마|몇|뭐|뭘|무슨|어떤|어떻게)/.test(t);
const CUT = /(?:는데도|는데|은데|인데|한데|던데|지만|(?:어|아|워|해|려|와|봐)도|근데|그런데|그래도|하지만|그치만)(?= |$)/;
/** 말 → {s 주제, p 사람 주제, e 느낌, form, other, past}. 못 읽으면 빈 칸으로 둔다. */
function readFeel(S, text, raw) {
  const t = text.replace(/\s+/g, ' ').trim(), toks = t.split(' '), n = toks.join('');
  const o = { s: null, p: null, e: null, form: '', other: false, past: false };
  // ① 무엇
  const hit = (w) => { let at = 0; for (const k of toks) { if (w.length === 1 ? k[0] === w && NOUN_END.test(k.slice(1)) : n.startsWith(w, at)) return true; at += k.length; } return false; };
  for (const x of S) if (x.words.some(hit)) { if (x.man) { if (!o.p) o.p = x; } else if (!o.s) o.s = x; }
  if (o.s && o.s.name === '게임' && /게임.{0,8}(만들|만드|개발)/.test(t)) o.s = S.find((x) => x.name === '코딩') || o.s;
  // ② 어떤 일: 뒤바뀐 말은 끝쪽 마디부터 본다
  const cl = t.split(new RegExp(CUT.source, 'g')).map((x) => x.trim()).filter(Boolean); let f = null, last = cl[cl.length - 1] || '';
  for (let i = cl.length - 1; i >= 0 && !f; i--) if ((f = feeling(cl[i]))) f.cl = cl[i];
  if (f) { o.e = f.emo; o.past = f.past; o.flip = f.flip; }
  if (/(때리|패|죽이)고 ?싶/.test(t)) o.form = 'harm';
  if (/보고 ?싶/.test(t) && (o.p || /너|네가|그 ?사람/.test(t)) && !o.s) o.e = 'miss';
  const who = ((f ? f.cl : t) + ' ').match(OTHERS);
  if (who && f && INNER.has(o.e) && !(/^(fun|like)$/.test(o.e) && !/(가|이|도|는|은|께서|네)? $/.exec(who[0])[1]) && !/방해|시켜|건드|귀찮게|따라|뺏|비켜|말도 ?없이|놀[려렸린]/.test(f.w) && !(o.e === 'joy' && /(줬|주셨|주신|준다|준대|왔|오셨)/.test(f.w)) && !MINE.test(t) && !/(서|니까|때문에) [^ ]+$/.test(t)) o.other = true;
  if (f && o.e === 'broke' && /이상/.test(f.w) && (who || /(님|상사|팀장|애들?|사람|놈)( |이|은|는|가|도)/.test(t))) { o.e = 'dislike'; o.other = false; }
  if (f && /도와줬|해줬|상담해|들어줬|알려줬|가르쳐줬/.test(n) && /(한테|에게) /.test(t) && o.e === 'joy') { o.e = null; o.form = 'gave'; }
  if (f && o.e === 'win' && /칭찬/.test(f.w)) o.other = false;
  if (who && f && /(싫어|좋아)[하해]/.test(f.cl.slice(f.at)) && /(가|이|는|은|께서) /.test(who[0])) o.other = true;
  if (who && (!f || /^(broke|fail|late)$/.test(f.emo)) && MINE.test(t) && /(가져갔|만졌|만지|다 ?먹|써 ?버|썼|부쉈|망가|물어뜯|입고|버렸|숨겼|건드|고장 ?[냈내]|베꼈|베껴|날렸|날려|지웠|떨어뜨|잃어버)/.test(t)) { o.e = 'angry'; o.past = past(last); }
  if (who && (o.e === 'late' || (o.e === 'worry' && /안 ?했/.test(f.w)))) { o.e = null; o.other = false; }
  // ③ 말의 꼴
  const q = /\?\s*$/.test(raw), wont = /(^| )안 [가-힣]+ ?줘$/.test(last) || (!!who && /(가|이|께서)? $/.exec(who[0])[1] && /줘$/.test(last)); // '안 비켜 줘'는 부탁이 아니다
  if (!o.form && /(은|는|을|를) .*(뭐|무엇이)라고 ?(해|하지|부르|불러|하나)[가-힣]*$/.test(t)) o.form = 'ask';
  if (!o.form) {
    if (/까 ?말까|야 ?(되나|하나|될까|할까|돼\?)$|(해도|가도|먹어도|써도|봐도) ?(될까|돼\?|되나)|꼭 .{1,14}(돼|하나|해|할까)$|(걸어|나가|해|가|말해|써|자|먹어|사|배워) ?볼까$|(나갈|갈|할|살|자|먹을|배울)까$/.test(last) || (iwill(last) && !q1(t))) o.form = 'should';
    else if (/어떡|어쩌|어떻게 ?(해|하|말|풀|할|고백|사과|돌려|참|부탁)|어떻게$|뭐(라고|부터) ?(하|해|말|배)|(말|얘기)해야 ?(할|될|되)|(하면|해야) ?(좋|할까|될까|하나|하지|되지|될지|할지|되나)|방법|잘하려면|할 ?수 ?있을까|(커서|나중에|앞으로).*뭐 ?하지$|뭐 ?해야|어디 ?갈지|뭘 ?할지|뭐 ?할지|뭐 ?사지|고르지/.test(last)) o.form = 'adv';
    else if (/(^| )왜( |$)|왜(이|그)/.test(t)) o.form = 'why';
    else if (!wont && (q || /누구|누가|언제|어디|얼마|무슨|어떻게|어떤|몇|(^| )(뭐|뭘|뭔|무엇)|(까|니|냐|나요|줘|주라|주세요|줄래)$/.test(last) && !/(하|말|가|치우|시키|재밌|맛있|좋)(대|래)$|모르겠[가-힣]*$|(것|거) ?같(아|은데|네|다)$/.test(last))) o.form = 'ask';
    else if (q0(last)) o.form = 'plan';
    else if (/고 ?싶|고파$|갖고싶|(으면|면) ?좋겠|사고싶/.test(last)) o.form = 'want';
    else if (/야 ?(돼|해|지|되는|하는|겠|됨|한다|된다)/.test(last)) o.form = 'must';
    else if (/(거야|거다|거임|려고|려고 ?해|기로 ?했|예정|계획)[가-힣]*$/.test(last) || (/내일|모레|주말|다음 ?주|이따|이번 ?주|방학에|다음 ?달|토요일|일요일/.test(t) && !past(last)) || (!who && !past(last) && /(^| )(나가|간다|나간다|가|출전해|참가해)$/.test(last) && !/안 |못 /.test(last))) o.form = 'plan';
    else if (/고 ?있|는 ?중|(^| )(보|하|치|읽|듣)는 ?중/.test(last)) o.form = 'now';
    else o.form = 'tell';
  }
  return o;
}

/** 답 조립기. pick(답들, 몇 번째 고르기) 은 고르는 함수 */
function makeFeel(F) {
  const S = F.subj, G = F.emo, sub = (k) => S.find((x) => x.name === k) || null;
  const tense = (x, p) => x.replace(/\{([^|}]*)\|([^}]*)\}/g, p ? '$1' : '$2');
  const fresh = (a, x) => { const b = a.filter((w) => !x.includes(w.replace(/^많이 |^정말 |^좋은 /, '').slice(0, 2))); return b.length ? b : a; }; // 앞머리와 본문이 같은 말로 시작하지 않게
  const line = (x, e, o, pick) => (x[0] === '~' ? x.slice(1) : (G[e] || G[PARENT[e]] || {}).open ? tense(pick(fresh((G[e] || G[PARENT[e]]).open, x), 1), o.past) + ' ' + x : x);
  // 그 일을 정말 '한' 말인지: 게임했어(○) 게임 삭제했어(×) 롤 정지 먹었어(×)
  const DID = { 음식: /(먹었|마셨)$/, 급식: /먹었$/, 영상: /(봤|들었|읽었)$/, 시험: /(봤|쳤)$/, 숙제: /냈$/, 코딩: /(올렸|짰)$/, 취미: /(그렸|찍었)$/, 돈: /(썼|모았)$/, 잠: /(?<!시간)잤$/, 정리: /치웠$/, 외모: /(샀|잘랐|깎았)$/, 운동: /(뛰었|찼)$/ };
  const didIt = (x, n) => (DID[x.name] && DID[x.name].test(n)) || x.words.some((w) => n.endsWith(w + '했') || n.endsWith(w + '를했') || n.endsWith(w + '을했'));
  /** 주제와 느낌으로 답 하나 → {t, c} | null */
  function say(o, pick) {
    const e = o.e, side = POS.has(e) ? 'good' : NEG.has(e) ? 'bad' : '', both = [o.p, o.s].filter(Boolean);
    const man = o.p && (o.other || /^(conflict|angry|miss|lonely)$/.test(e || '')), order = man ? both : both.slice().reverse();
    if (o.form === 'gave') return { t: pick(G['f.gave'].next, 0), c: 0.6, x: o.p };
    if (o.form === 'harm') return { t: pick(G['f.harm'].next, 0), c: 0.7 };
    if (o.form === 'should' || o.form === 'adv') {
      const ks = o.form === 'should' ? ['should'] : ['adv'];
      if (o.p && /^(conflict|angry)$/.test(e || '') && o.form === 'adv') return { t: pick(G[e].adv, 0), c: 0.6, x: o.p };
      if (/[가-힣]까 [가-힣 ]{1,8}까$/.test(o.raw) && !/말까$/.test(o.raw)) return { t: G['f.two'].next[0], c: 0.5 };
      for (const x of o.p ? [o.p, o.s].filter(Boolean) : order) for (const k of ks) if (x.r[k]) return { t: pick(x.r[k], 0).replace(/^~/, ''), c: 0.6, x };
      if (e && G[e] && G[e].adv) return { t: pick(G[e].adv, 0), c: 0.5 };
      if (o.form === 'should') return { t: pick(G.should.next, 0), c: 0.4 };
      return null; // 무엇에 대한 물음인지 모르면 아는 척하지 않는다
    }
    if (o.form === 'why') { if (side !== 'bad' && !/나만|자꾸|맨날|이렇게|계속/.test(o.raw)) return null; for (const x of order) if (x.r.why) return { t: pick(x.r.why, 0), c: 0.5, x }; return e && G[e] && G[e].why ? { t: pick(G[e].why, 0), c: 0.5 } : null; }
    if (o.form === 'ask') return null;
    if (e && o.other && G[e] && G[e].other) return { t: pick(G[e].other, 0), c: 0.6, x: o.p };
    if (e && !(o.form === 'want' && side === 'good')) {
      for (const x of order) if (x.r[e]) return { t: line(pick(x.r[e], 0), e, o, pick), c: 0.7, x };
      if (e === 'dislike' || e === 'tired' || e === 'hard' || e === 'bored' || e === 'broke') { const i = order.findIndex((x) => x.man); if (i >= 0 && (order.length > 1 || !/(가|이|는|은|께서) /.test(o.raw.match(OTHERS) || ''))) order.splice(i, 1); } // 사람 때문이 아닌 불평에 사람 대하는 법을 말하지 않는다
      if (side && !/^(lonely|miss|sleepy|worry|sad|lazy|hurt|relief|forgot|fail)$/.test(e)) for (const x of order) if (x.r[side]) return { t: line(pick(x.r[side], 0), e, o, pick), c: 0.6, x };
      if (G[e] && G[e].open) return { t: line(pick(G[e].next, 0), e, o, pick), c: 0.5 };
      if (PARENT[e] && G[PARENT[e]] && G[PARENT[e]].open) return { t: line(pick(G[PARENT[e]].next, 0), PARENT[e], o, pick), c: 0.5 };
    }
    const k = o.form === 'tell' ? 'done' : o.form, did = (x) => k !== 'done' || (!o.p && !/(^| )(안|못) ?[가-힣]/.test(o.raw) && didIt(x, o.raw.replace(/ /g, '').replace(/(어|다|네|음|는데|지|거든|더라|어요|습니다)$/, '')));
    for (const x of both.slice().reverse()) if (x.r[k] && !(k === 'done' && x.man) && (did(x) || x.name === '반려동물')) return { t: pick(x.r[k], 0).replace(/^~/, ''), c: 0.45, x };
    return null;
  }
  /** 이지스에게 묻거나 이지스를 두고 하는 말 */
  function me(t, n, q) {
    if (/^(너|이지스)(랑|하고|덕분).*(좋|재밌|재미있|편해|고마)/.test(n)) return { k: 'me.good', c: 0.6 };
    if (/^(너랑|너와|우리)(나랑|나는|나|내가)?(친구|베프|절친)(야|지|맞지|인가|일까|냐|될까)?$/.test(n)) return { k: 'me.friend', c: 0.6 };
    if (!/^(야 |근데 |혹시 |그럼 )?(너|넌|너는|너도|네가|니가|너가|너의|네|니|널|너한테|이지스는|이지스도|이지스가)( |$)/.test(t) || /^(네|니) (알|그|맞|좋)/.test(t)) return null;
    if (/^(너랑|너와|우리)(나랑|나는|나|내가)?(친구|베프|절친)(야|지|맞지|인가|일까|냐|될까)?$/.test(n)) return { k: 'me.friend', c: 0.6 }; if (/^(넌|너는|너)?(은)?좋겠다|좋겠다너는?$/.test(n) && /너|넌/.test(n)) return { k: 'f.envy', c: 0.6 };
    if (/(말고|대신).*(다른|딴).*(까|래|거야)$|바꿀까$|지울까$|삭제할까$/.test(n)) return { k: 'me.swap', c: 0.6 };
    const g = (k, c) => ({ k: 'me.' + k, c: c || 0.6 });
    if (/이름/.test(n)) return g('name'); if (/놀리|놀려/.test(n)) return g('tease');
    if (/도움.{0,2}(안|못)|농담.*못|멍청|바보|못하|못알|말.{0,2}(많|길)|별로|답답|이상해|왜이래|쓸모|짜증|싫어$|느려/.test(n)) return g('bad');
    if (/똑똑해$|최고|멋지|멋있|귀여|귀엽|잘하네|잘한다|착하|재밌네|재밌다|좋다|마음에들/.test(n) && !q && !/보다/.test(n)) return g('good');
    if (/보다|이길수|누가더/.test(n)) return g('compare'); if (/나중에|미래|커서|더똑똑해/.test(n)) return g('future');
    if (/무서|무섭|슬퍼|슬프|기뻐|외로|외롭|힘들|아파|아프|행복|심심|피곤|졸려|배고|화나|화났|감정|마음|느껴|지루|부끄|떨려|걱정/.test(n)) return g('feel');
    if (/좋아하|좋아해|좋아$|싫어하|취향|최애/.test(n)) return g('like');
    if (/편이야|편들/.test(n)) return g('side'); if (/^(너|넌|너는|너도)(가끔|자주|왜|또|맨날)?(틀려|틀리|틀릴|실수)/.test(n)) return g('wrong'); if (/해도되|말해도|물어봐도/.test(n)) return g('ok');
    if (/적있/.test(n)) return g('do');
    if (/있어$|있니$|있냐$|있나$|있어요$|몇개|몇살/.test(n) && !/할수|수있/.test(n)) return g('have');
    if (/뭐해$|하냐$|해봤|해$|하니$|할줄|먹|자$|안자|놀|봤|봐$|가$|마셔|씻|읽|들어$|해요$|살아$/.test(n) && !/왜|수있/.test(n)) return g('do');
    if (/^(너|넌|너는)왜|어떻게|무슨생각/.test(n)) return g('why'); if (/줄(알아|아니|아냐)$/.test(n)) return g(/화|울|웃|사랑/.test(n) ? 'feel' : 'can'); if (/알아$|아니$|아냐$/.test(n) && n.length > 5) return g('know', 0.5);
    return null;
  }
  return { sub, G, say, me, read: (t, raw) => Object.assign(readFeel(S, t, raw), { raw: t }) };
}

// 외운 답의 첫머리가 좋은 일에 하는 말인지, 나쁜 일에 하는 말인지. 말의 느낌과 반대면 그 답을 쓰지 않는다.
const GLAD = /좋은 분|잘 챙겨|잘 드셨|맛있게|축하|반가운|기대되|다행|즐거|재미있으셨|보람|뿌듯|잘하셨|해내셨|대단|좋은 (소식|날|시간|일|선택|꿈|하루|생각|습관|시작)|기분 ?좋|기쁘|새로우시|설레|좋으시|멋진|훌륭|수고 많으셨|고생하셨|편히 쉬/, GRIM = /속상|아쉬|걱정|무거우|힘드|답답|난처|지치|무리하|불편하|아프|놀라|괴로|서운|억울|가라앉|편치 않|당황|부담|낯설|고된|어려우시|무거운|죄송|화가/;
const tone = (x) => { const h = x.split('. ')[0]; return GLAD.test(h) ? 1 : GRIM.test(h) ? -1 : 0; };
