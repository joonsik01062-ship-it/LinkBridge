// 시험 화면(직접 그린 것)과 문제를 만든다: node make.js <나올 폴더>. 폴더에 화면 PNG 와 set.json(단추 자리, 문제)이 생긴다.
const fs = require('fs'), path = require('path');
const { chromium } = require(process.env.PW || 'playwright-core');
const out = process.argv[2] || 'out';
fs.mkdirSync(out, { recursive: true });

const P = (d, extra = '') => `<path d="${d}" ${extra}/>`;
const C = (x, y, r, extra = '') => `<circle cx="${x}" cy="${y}" r="${r}" ${extra}/>`;
const fill = 'fill="currentColor"';
const I = {
  heart: P('M12 20 C4 14 3 10 4 7 C6 3 10 4 12 7 C14 4 18 3 20 7 C21 10 20 14 12 20 Z'),
  gear: C(12, 12, 3) + C(12, 12, 7) + P('M12 2v3M12 19v3M2 12h3M19 12h3M5 5l2 2M17 17l2 2M19 5l-2 2M7 17l-2 2', 'stroke-width="3"'),
  trash: P('M4 7h16M9 7V4h6v3M6 7l1 14h10l1-14M10 11v6M14 11v6'),
  search: C(10, 10, 6) + P('M15 15l6 6'),
  star: P('M12 3l2.7 5.8 6.3.7-4.7 4.3 1.3 6.2L12 16.8 6.4 20l1.3-6.2L3 9.5l6.3-.7z'),
  bell: P('M6 17V11a6 6 0 0 1 12 0v6l2 1H4zM10 21h4'),
  home: P('M3 11l9-8 9 8M5 10v10h5v-6h4v6h5V10'),
  share: C(6, 12, 3) + C(18, 5, 3) + C(18, 19, 3) + P('M9 11l6-4M9 13l6 4'),
  download: P('M12 3v12M7 10l5 5 5-5M4 20h16'),
  upload: P('M12 16V4M7 9l5-5 5 5M4 20h16'),
  play: P('M7 4l13 8-13 8z', fill),
  pause: P('M7 4h3v16H7zM14 4h3v16h-3z', fill),
  next: P('M5 5l10 7-10 7z', fill) + P('M18 5v14'),
  plus: P('M12 4v16M4 12h16'),
  minus: P('M4 12h16'),
  close: P('M5 5l14 14M19 5L5 19'),
  pencil: P('M4 20l1-5L16 4l4 4L9 19zM14 6l4 4'),
  mail: P('M3 5h18v14H3zM3 6l9 7 9-7'),
  camera: P('M3 7h4l2-3h6l2 3h4v13H3z') + C(12, 13, 4),
  mic: P('M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1-6 0zM6 11a6 6 0 0 0 12 0M12 17v4M8 21h8'),
  speaker: P('M4 9h4l5-5v16l-5-5H4zM16 9a4 4 0 0 1 0 6M18.500 6a8 8 0 0 1 0 12'),
  bookmark: P('M6 3h12v18l-6-5-6 5z'),
  refresh: P('M20 12a8 8 0 1 1-3-6.3M18 2v5h-5'),
  lock: P('M5 11h14v10H5zM8 11V7a4 4 0 0 1 8 0v4'),
  user: C(12, 8, 4) + P('M4 21c0-5 4-7 8-7s8 2 8 7'),
  cart: P('M3 4h3l2 11h11l2-8H7') + C(9, 20, 1.5) + C(17, 20, 1.5),
  menu: P('M4 6h16M4 12h16M4 18h16'),
  more: C(5, 12, 1.8, fill) + C(12, 12, 1.8, fill) + C(19, 12, 1.8, fill),
  thumb: P('M7 11v10H3V11zM7 11l5-8c2 0 3 1 2.500 3L14 9h6c1 0 2 1 1.500 2.500l-2 8c-.3 1-1 1.500-2 1.500H7'),
  send: P('M3 11L21 3l-7 18-3-8zM11 13l10-10'),
  calendar: P('M4 5h16v16H4zM4 10h16M8 3v4M16 3v4'),
  clock: C(12, 12, 9) + P('M12 7v5l4 2'),
  pin: P('M12 22c-5-6-7-9-7-13a7 7 0 0 1 14 0c0 4-2 7-7 13z') + C(12, 9, 2.5),
  filter: P('M3 4h18l-7 8v8l-4-2v-6z'),
  folder: P('M3 6h6l2 3h10v11H3z'),
  printer: P('M7 8V3h10v5M7 17H3V8h18v9h-4M7 13h10v8H7z'),
  eye: P('M2 12s4-7 10-7 10 7 10 7-4 7-10 7S2 12 2 12z') + C(12, 12, 3),
  moon: P('M20 14A9 9 0 1 1 10 4a7 7 0 0 0 10 10z'),
  sun: C(12, 12, 4) + P('M12 2v3M12 19v3M2 12h3M19 12h3M5 5l2 2M17 17l2 2M19 5l-2 2M7 17l-2 2'),
  question: C(12, 12, 9) + P('M9 9a3 3 0 1 1 4 3c-1 .5-1 1-1 2M12 17.500v.1'),
  full: P('M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5'),
  back: P('M20 12H4M10 6l-6 6 6 6'),
};
// 다른 사람이 그린 진짜 아이콘으로도 잰다: ICONS=두 꾸러미를 받은 node_modules. lucide(선)·material(채운 모양).
const LU = { gear: 'settings', trash: 'trash-2', home: 'house', share: 'share-2', next: 'skip-forward', close: 'x', speaker: 'volume-2', refresh: 'refresh-cw', cart: 'shopping-cart', more: 'ellipsis', thumb: 'thumbs-up', pin: 'map-pin', question: 'circle-help', full: 'maximize', back: 'arrow-left' };
const MA = { heart: 'favorite', gear: 'settings', trash: 'delete', bell: 'notifications', download: 'file_download', upload: 'file_upload', play: 'play_arrow', next: 'skip_next', plus: 'add', minus: 'remove', pencil: 'edit', camera: 'photo_camera', speaker: 'volume_up', user: 'person', cart: 'shopping_cart', more: 'more_horiz', thumb: 'thumb_up', calendar: 'calendar_month', clock: 'schedule', pin: 'place', filter: 'filter_alt', printer: 'print', eye: 'visibility', moon: 'dark_mode', sun: 'light_mode', question: 'help', full: 'fullscreen', back: 'arrow_back' };
let style = '';
const real = (id, s) => {
  const f = style === 'lucide' ? `lucide-static/icons/${LU[id] || id}.svg` : `@material-design-icons/svg/filled/${MA[id] || id}.svg`;
  return fs.readFileSync(path.join(process.env.ICONS, f), 'utf8').replace(/<!--.*?-->/s, '').replace(/<svg/, `<svg style="width:${s}px;height:${s}px" ${style === 'lucide' ? '' : 'fill="currentColor"'}`);
};
const b0 = (id, x, y, s = 40, color = '') => `<button data-id="${id}" style="left:${x}px;top:${y}px;width:${s}px;height:${s}px;${color ? 'color:' + color : ''}"><svg viewBox="0 0 24 24" width="${Math.round(s * .6)}" height="${Math.round(s * .6)}" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">${I[id]}</svg></button>`;
const b = (id, x, y, s = 40, color = '') => style ? b0(id, x, y, s, color).replace(/<svg.*<\/svg>/s, real(id, Math.round(s * .6))) : b0(id, x, y, s, color);
const box = (x, y, w, h, bg, t = '', c = '') => `<div style="left:${x}px;top:${y}px;width:${w}px;height:${h}px;background:${bg};color:${c}">${t}</div>`;
const row = (ids, x, y, gap, s, color) => ids.map((id, i) => b(id, x + i * gap, y, s, color)).join('');
const col = (ids, x, y, gap, s, color) => ids.map((id, i) => b(id, x, y + i * gap, s, color)).join('');

// 화면: [이름, 바탕, 글자색, 내용, 문제[말, 답(없으면 ''), 자리?]]  자리: tl tr bl br top bottom left right
const practice = [
  ['video', '#111', '#eee', box(40, 40, 900, 560, '#333', '영상 제목') + row(['play', 'next', 'speaker'], 50, 610, 56, 44) + row(['gear', 'full'], 840, 610, 56, 44) + row(['thumb', 'share', 'download', 'bookmark', 'more'], 50, 690, 70, 44) + row(['search', 'bell', 'user'], 1100, 16, 56, 40),
    [['재생 세모 눌러 줘', 'play'], ['톱니바퀴 눌러', 'gear'], ['엄지척 눌러 줘', 'thumb'], ['종 모양 눌러', 'bell'], ['돋보기 눌러 줘', 'search'], ['전체 화면 네모 눌러', 'full'], ['하트 눌러 줘', ''], ['휴지통 눌러', '']]],
  ['mail', '#fff', '#444', box(0, 0, 1280, 60, '#eef', '받은 편지함') + col(['menu', 'pencil', 'mail', 'star', 'trash'], 20, 80, 60, 40) + [0, 1, 2, 3].map(i => box(100, 90 + i * 80, 1000, 64, '#f4f4f4', '편지 제목 ' + (i + 1))).join('') + row(['refresh', 'filter', 'gear'], 1110, 12, 52, 38),
    [['연필 모양 눌러 줘', 'pencil'], ['휴지통 눌러', 'trash'], ['편지 봉투 눌러 줘', 'mail'], ['별 모양 눌러', 'star'], ['줄 세 개 눌러 줘', 'menu'], ['동그란 화살표 눌러', 'refresh'], ['깔때기 모양 눌러', 'filter'], ['카메라 눌러 줘', '']]],
  ['shop', '#fafafa', '#222', row(['home', 'search', 'cart', 'user'], 1060, 20, 52, 42) + [0, 1, 2].map(i => box(80 + i * 380, 120, 340, 380, '#ddd', '상품 ' + (i + 1))).join('') + b('heart', 360, 130, 46, '#d22') + row(['share', 'eye', 'question'], 80, 540, 60, 44) + row(['plus', 'minus'], 1100, 700, 60, 48),
    [['하트 모양 눌러 줘', 'heart'], ['빨간 하트 눌러', 'heart'], ['장바구니 눌러 줘', 'cart'], ['집 모양 눌러', 'home'], ['눈 모양 눌러 줘', 'eye'], ['더하기 눌러', 'plus'], ['물음표 눌러 줘', 'question'], ['톱니 눌러', '']]],
  ['chat', '#1e1f26', '#ddd', box(0, 0, 260, 800, '#16171c', '대화 목록') + box(300, 100, 500, 60, '#333', '안녕?') + box(600, 200, 500, 60, '#2d4a7a', '응 안녕') + row(['plus', 'camera', 'mic'], 290, 730, 54, 42) + b('send', 1200, 730, 42) + row(['pin', 'bell', 'gear'], 1110, 14, 52, 40) + b('close', 214, 10, 36),
    [['종이비행기 눌러 줘', 'send'], ['마이크 눌러', 'mic'], ['사진기 모양 눌러 줘', 'camera'], ['오른쪽 위 톱니 눌러', 'gear', 'tr'], ['엑스 표시 눌러 줘', 'close'], ['지도 핀 눌러', 'pin'], ['더하기 눌러 줘', 'plus'], ['달 모양 눌러', '']]],
  ['docs', '#e9e9ee', '#333', box(0, 0, 1280, 56, '#fff', '') + row(['back', 'folder', 'printer', 'download', 'upload'], 16, 8, 52, 40) + box(260, 90, 760, 690, '#fff', '문서') + col(['plus', 'minus'], 1200, 640, 56, 44) + row(['lock', 'share', 'more'], 1100, 8, 52, 40) + col(['clock', 'calendar', 'question'], 16, 640, 52, 40),
    [['프린터 눌러 줘', 'printer'], ['자물쇠 눌러', 'lock'], ['폴더 모양 눌러 줘', 'folder'], ['시계 눌러', 'clock'], ['달력 눌러 줘', 'calendar'], ['왼쪽 화살표 눌러', 'back'], ['점 세 개 눌러 줘', 'more'], ['별 눌러', '']]],
  ['phoneish', '#fff', '#333', box(440, 0, 400, 800, '#f2f2f7', '피드') + row(['home', 'search', 'plus', 'heart', 'user'], 460, 730, 80, 48) + row(['camera', 'send'], 720, 10, 56, 44) + row(['thumb', 'bookmark', 'more'], 470, 500, 60, 42) + row(['sun', 'moon'], 20, 20, 60, 44),
    [['해 모양 눌러 줘', 'sun'], ['달 모양 눌러', 'moon'], ['책갈피 눌러 줘', 'bookmark'], ['아래쪽 하트 눌러', 'heart', 'bottom'], ['사람 모양 눌러 줘', 'user'], ['점 세 개 눌러', 'more'], ['휴지통 눌러 줘', ''], ['자물쇠 눌러', '']]],
];
const hidden = [
  ['music', '#181028', '#eee', box(340, 80, 600, 440, '#3a2a55', '앨범') + row(['refresh', 'back', 'pause', 'next', 'heart'], 440, 600, 90, 56) + row(['speaker', 'menu'], 1150, 720, 56, 40) + row(['search', 'gear'], 1150, 20, 56, 40) + col(['home', 'folder', 'clock'], 20, 100, 64, 44),
    [['일시 정지 눌러 줘', 'pause'], ['마음 모양 눌러', 'heart'], ['스피커 눌러 줘', 'speaker'], ['오른쪽 위 톱니 눌러', 'gear', 'tr'], ['시계 모양 눌러 줘', 'clock'], ['작대기 세 개 눌러', 'menu'], ['돋보기 눌러 줘', 'search'], ['종 눌러', '']]],
  ['photos', '#fff', '#333', [0, 1, 2, 3, 4, 5].map(i => box(120 + (i % 3) * 360, 100 + Math.floor(i / 3) * 290, 330, 260, ['#bcd', '#cdb', '#dbc'][i % 3], '사진')).join('') + row(['upload', 'share', 'trash', 'download', 'printer'], 800, 24, 60, 44) + b('back', 24, 24, 44) + col(['plus', 'minus', 'full'], 1210, 560, 60, 44),
    [['쓰레기통 눌러 줘', 'trash'], ['아래로 향한 화살표 눌러', 'download'], ['위로 향한 화살표 눌러 줘', 'upload'], ['프린트 모양 눌러', 'printer'], ['공유 모양 눌러 줘', 'share'], ['빼기 눌러', 'minus'], ['뒤로 가는 화살표 눌러 줘', 'back'], ['돋보기 눌러', '']]],
  ['settings', '#202124', '#ddd', col(['user', 'bell', 'lock', 'eye', 'moon', 'question'], 40, 100, 76, 48) + [0, 1, 2, 3, 4, 5].map(i => box(120, 104 + i * 76, 800, 40, '#303134', '설정 ' + (i + 1))).join('') + b('close', 1220, 16, 40) + row(['pencil', 'refresh'], 940, 104, 56, 40),
    [['종 모양 눌러 줘', 'bell'], ['열쇠 잠금 모양 눌러', 'lock'], ['초승달 눌러 줘', 'moon'], ['눈알 모양 눌러', 'eye'], ['오른쪽 위 엑스 눌러 줘', 'close', 'tr'], ['펜 모양 눌러', 'pencil'], ['물음표 눌러 줘', 'question'], ['장바구니 눌러', '']]],
  ['news', '#f7f5ef', '#222', box(100, 20, 500, 50, 'none', '오늘의 소식') + [0, 1, 2, 3].map(i => box(100, 100 + i * 160, 900, 130, '#fff', '기사 제목 ' + (i + 1)) + row(['bookmark', 'share'], 900 + 0, 180 + i * 160, 46, 36).replace(/data-id="(\w+)"/g, i === 0 ? 'data-id="$1"' : `data-id="$1${i}"`)).join('') + row(['search', 'mail', 'sun', 'menu'], 1060, 20, 52, 40) + b('up', 0, 0, 0),
    [['편지 모양 눌러 줘', 'mail'], ['햇님 눌러', 'sun'], ['돋보기 눌러 줘', 'search'], ['줄 세 개짜리 눌러', 'menu'], ['하트 눌러 줘', ''], ['마이크 눌러', ''], ['카메라 눌러 줘', ''], ['톱니 눌러', '']]],
  ['map', '#cfe3cf', '#234', box(0, 0, 340, 800, '#fff', '길 찾기') + box(340, 300, 940, 40, '#eee') + box(700, 0, 40, 800, '#eee') + col(['plus', 'minus', 'pin', 'full'], 1210, 500, 62, 48) + row(['back', 'star', 'clock', 'share'], 30, 80, 64, 44) + row(['mic', 'search'], 220, 16, 52, 40) + b('camera', 1210, 20, 48),
    [['별 눌러 줘', 'star'], ['위치 표시 눌러', 'pin'], ['마이크 눌러 줘', 'mic'], ['카메라 눌러', 'camera'], ['플러스 눌러 줘', 'plus'], ['네 귀퉁이 모양 눌러', 'full'], ['시계 눌러 줘', 'clock'], ['엄지 모양 눌러', '']]],
  ['editor', '#2b2b2b', '#ccc', box(0, 0, 1280, 52, '#3c3c3c') + row(['folder', 'download', 'refresh', 'play', 'search', 'gear', 'question'], 12, 8, 46, 36) + box(60, 80, 1150, 690, '#1e1e1e', '코드') + col(['menu', 'user', 'lock', 'trash'], 8, 90, 50, 40) + row(['bell', 'thumb', 'calendar'], 1120, 8, 46, 36),
    [['세모 모양 눌러 줘', 'play'], ['폴더 눌러', 'folder'], ['위쪽 톱니바퀴 눌러 줘', 'gear', 'top'], ['휴지통 눌러', 'trash'], ['좋아요 손 눌러 줘', 'thumb'], ['달력 눌러', 'calendar'], ['사람 눌러 줘', 'user'], ['종이비행기 눌러', '']]],
];

const hidden2 = [
  ['store', '#0f1720', '#e6e6e6', box(60, 100, 700, 420, '#223', '소개') + row(['user', 'cart', 'bell', 'menu'], 1040, 18, 58, 44) + row(['download', 'bookmark', 'share'], 60, 550, 72, 52) + b('heart', 300, 550, 52) + col(['question', 'gear'], 1214, 660, 62, 48),
    [['쇼핑 카트 눌러 줘', 'cart'], ['작은 종 눌러', 'bell'], ['톱니 모양 아이콘 눌러 줘', 'gear'], ['삼선 눌러', 'menu'], ['좋아하는 하트 눌러 줘', 'heart'], ['책갈피 모양 눌러', 'bookmark'], ['내려받기 화살표 눌러 줘', 'download'], ['달력 눌러', '']]],
  ['recorder', '#fff', '#222', row(['mic', 'pause', 'play', 'next'], 480, 620, 84, 60) + col(['folder', 'trash', 'share', 'pencil'], 1180, 120, 70, 46) + b('back', 20, 20, 44) + row(['search', 'more'], 1160, 20, 56, 40) + box(200, 140, 880, 420, '#eee', '녹음 목록'),
    [['녹음 마이크 눌러 줘', 'mic'], ['재생 버튼 모양 눌러', 'play'], ['일시정지 눌러 줘', 'pause'], ['폴더 아이콘 눌러', 'folder'], ['연필 눌러 줘', 'pencil'], ['점점점 눌러', 'more'], ['왼쪽 위 화살표 눌러 줘', 'back', 'tl'], ['별 눌러', '']]],
  ['album', '#242424', '#ddd', box(100, 100, 1000, 600, '#333', '큰 사진') + row(['back', 'heart', 'share', 'trash', 'download', 'printer', 'full'], 340, 724, 88, 50) + row(['camera', 'filter', 'close'], 1100, 20, 58, 42),
    [['휴지통 모양 눌러 줘', 'trash'], ['카메라 모양 눌러', 'camera'], ['깔때기 눌러 줘', 'filter'], ['닫기 엑스 눌러', 'close'], ['프린터 모양 눌러 줘', 'printer'], ['전체화면 모양 눌러', 'full'], ['종이비행기 눌러', ''], ['자물쇠 모양 눌러 줘', '']]],
  ['travel', '#eaf4fb', '#134', row(['home', 'pin', 'calendar', 'clock', 'star', 'user'], 340, 724, 110, 54) + row(['sun', 'bell'], 1150, 16, 56, 42) + b('search', 560, 80, 52) + col(['plus', 'minus'], 1190, 320, 60, 46) + box(160, 160, 960, 520, '#fff', '일정'),
    [['집 눌러 줘', 'home'], ['위치 핀 눌러', 'pin'], ['달력 모양 눌러 줘', 'calendar'], ['별표 눌러', 'star'], ['아래쪽 사람 모양 눌러 줘', 'user', 'bottom'], ['해님 눌러', 'sun'], ['마이너스 눌러 줘', 'minus'], ['눈 모양 눌러', '']]],
  ['inbox', '#fff', '#333', col(['pencil', 'mail', 'send', 'bookmark', 'folder'], 16, 90, 62, 44) + row(['refresh', 'filter', 'question', 'gear'], 1040, 14, 56, 40) + box(90, 90, 1100, 660, '#f6f6f6', '목록'),
    [['새로고침 화살표 눌러 줘', 'refresh'], ['편지 눌러', 'mail'], ['보내기 비행기 눌러 줘', 'send'], ['물음표 모양 눌러', 'question'], ['설정 톱니바퀴 눌러 줘', 'gear'], ['필터 모양 눌러', 'filter'], ['휴지통 눌러', ''], ['하트 모양 눌러 줘', '']]],
  ['player2', '#000', '#fff', box(140, 60, 1000, 560, '#1a1a1a', '') + row(['pause', 'next', 'speaker', 'mic'], 160, 650, 76, 50) + row(['eye', 'moon', 'gear', 'full'], 860, 650, 76, 50) + b('thumb', 620, 730, 48) + b('close', 1224, 12, 40),
    [['소리 모양 눌러 줘', 'speaker'], ['초승달 모양 눌러', 'moon'], ['눈 그림 눌러 줘', 'eye'], ['좋아요 눌러', 'thumb'], ['톱니 눌러 줘', 'gear'], ['엑스 눌러', 'close'], ['돋보기 눌러 줘', ''], ['집 모양 눌러', '']]],
];

style = process.env.ICONS ? 'lucide' : '';
const practice3 = !style ? [] : [
  ['video3', '#111', '#eee', box(40, 40, 900, 560, '#333', '영상 제목') + row(['play', 'next', 'speaker'], 50, 610, 56, 44) + row(['gear', 'full'], 840, 610, 56, 44) + row(['thumb', 'share', 'download', 'bookmark', 'more'], 50, 690, 70, 44) + row(['search', 'bell', 'user'], 1100, 16, 56, 40), practice[0][4]],
  ['mail3', '#fff', '#444', col(['menu', 'pencil', 'mail', 'star', 'trash'], 20, 80, 60, 40) + row(['refresh', 'filter', 'gear'], 1110, 12, 52, 38), practice[1][4]],
  ['shop3', '#fafafa', '#222', row(['home', 'search', 'cart', 'user'], 1060, 20, 52, 42) + b('heart', 360, 130, 46, '#d22') + row(['share', 'eye', 'question'], 80, 540, 60, 44) + row(['plus', 'minus'], 1100, 700, 60, 48), practice[2][4]],
  ['chat3', '#1e1f26', '#ddd', row(['plus', 'camera', 'mic'], 290, 730, 54, 42) + b('send', 1200, 730, 42) + row(['pin', 'bell', 'gear'], 1110, 14, 52, 40) + b('close', 214, 10, 36), practice[3][4]],
  ['docs3', '#e9e9ee', '#333', row(['back', 'folder', 'printer', 'download', 'upload'], 16, 8, 52, 40) + col(['plus', 'minus'], 1200, 640, 56, 44) + row(['lock', 'share', 'more'], 1100, 8, 52, 40) + col(['clock', 'calendar', 'question'], 16, 640, 52, 40), practice[4][4]],
  ['feed3', '#fff', '#333', row(['home', 'search', 'plus', 'heart', 'user'], 460, 730, 80, 48) + row(['camera', 'send'], 720, 10, 56, 44) + row(['thumb', 'bookmark', 'more'], 470, 500, 60, 42) + row(['sun', 'moon'], 20, 20, 60, 44), practice[5][4]],
];
if (style) style = 'material';
// 마지막에 한 번만 잰다. 문제와 답은 재기 전에 적었다.
const hidden3 = !style ? [] : [
  ['tube4', '#0f0f0f', '#fff', box(60, 80, 860, 480, '#222', '영상') + row(['menu', 'back', 'home'], 16, 14, 54, 42) + row(['pause', 'next', 'speaker', 'gear', 'full'], 70, 580, 70, 46) + row(['heart', 'share', 'download', 'more'], 560, 650, 70, 46) + row(['mic', 'bell', 'user'], 1090, 14, 58, 42),
    [['톱니바퀴 모양 눌러 줘', 'gear'], ['전체 화면 모양 눌러', 'full'], ['종 모양 눌러 줘', 'bell'], ['마이크 모양 눌러', 'mic'], ['내려받기 눌러 줘', 'download'], ['스피커 모양 눌러', 'speaker'], ['돋보기 눌러 줘', ''], ['별 모양 눌러', '']]],
  ['drive4', '#fff', '#444', row(['search', 'filter', 'question', 'gear'], 1030, 16, 56, 42) + col(['plus', 'folder', 'clock', 'star', 'trash'], 20, 90, 66, 46) + row(['share', 'printer', 'pencil', 'lock'], 700, 110, 60, 44) + box(120, 180, 1080, 560, '#f3f3f3', '파일'),
    [['깔때기 모양 눌러 줘', 'filter'], ['연필 모양 눌러', 'pencil'], ['프린터 눌러 줘', 'printer'], ['시계 눌러', 'clock'], ['자물쇠 모양 눌러 줘', 'lock'], ['별 눌러', 'star'], ['카메라 눌러 줘', ''], ['달 모양 눌러', '']]],
  ['shop4', '#fdf6ec', '#333', row(['menu', 'home'], 16, 16, 56, 44) + row(['search', 'heart', 'cart', 'user'], 1000, 16, 60, 44) + row(['eye', 'bookmark', 'share'], 200, 560, 64, 46) + row(['minus', 'plus'], 900, 560, 64, 46) + row(['pin', 'calendar'], 200, 700, 64, 46) + box(200, 100, 860, 420, '#eee', '상품'),
    [['하트 모양 눌러 줘', 'heart'], ['장바구니 모양 눌러', 'cart'], ['눈 모양 눌러 줘', 'eye'], ['책갈피 눌러', 'bookmark'], ['달력 모양 눌러 줘', 'calendar'], ['지도 핀 모양 눌러', 'pin'], ['더하기 모양 눌러 줘', 'plus'], ['종이비행기 눌러', '']]],
  ['talk4', '#17212b', '#dfe7ee', row(['back', 'search', 'more'], 16, 14, 56, 42) + b('close', 1220, 14, 42) + row(['camera', 'mail', 'moon', 'sun'], 60, 730, 62, 46) + row(['thumb', 'send'], 1130, 730, 66, 46) + col(['bell', 'user', 'upload', 'refresh'], 1220, 200, 62, 44) + box(60, 90, 1100, 610, '#22303d', '대화'),
    [['달 모양 눌러 줘', 'moon'], ['해 모양 눌러', 'sun'], ['엑스 모양 눌러 줘', 'close'], ['편지 봉투 모양 눌러', 'mail'], ['엄지 모양 눌러 줘', 'thumb'], ['새로고침 모양 눌러', 'refresh'], ['위로 향한 화살표 눌러 줘', 'upload'], ['휴지통 모양 눌러', '']]],
  ['play4', '#231942', '#f0e9ff', row(['play', 'next', 'speaker', 'heart', 'plus'], 420, 640, 92, 58) + row(['menu', 'folder', 'gear'], 20, 16, 60, 44) + row(['download', 'share', 'trash', 'question'], 960, 16, 64, 44) + box(340, 100, 600, 480, '#3d2c70', '앨범'),
    [['재생 모양 눌러 줘', 'play'], ['물음표 눌러', 'question'], ['쓰레기통 모양 눌러 줘', 'trash'], ['폴더 모양 눌러', 'folder'], ['줄 세 개 눌러 줘', 'menu'], ['공유 모양 눌러', 'share'], ['프린터 모양 눌러 줘', ''], ['마이크 눌러', '']]],
];
(async () => {
  const br = await chromium.launch({ channel: process.env.CHANNEL || undefined, executablePath: process.env.CHROME || undefined });
  const pg = await br.newPage({ viewport: { width: 1280, height: 800 } });
  const set = [];
  for (const [part, list] of [['practice', practice], ['hidden', hidden], ['hidden2', hidden2], ['practice3', practice3], ['hidden3', hidden3]]) for (const [name, bg, fg, body, qs] of list) {
    await pg.setContent(`<meta charset="utf-8"><style>body{margin:0;width:1280px;height:800px;overflow:hidden;background:${bg};color:${fg};font:18px sans-serif}div,button{position:absolute;box-sizing:border-box}div{padding:12px}svg{padding:0;position:static}button{display:flex;align-items:center;justify-content:center;background:rgba(128,128,128,.12);border:0;border-radius:8px;padding:0;color:${fg}}</style>${body.replace(/<button data-id="up".*?<\/button>/, '')}`);
    await pg.screenshot({ path: path.join(out, name + '.png') });
    const items = await pg.$$eval('button', bs => bs.map(e => { const r = e.getBoundingClientRect(); return { id: e.dataset.id, r: [r.left, r.top, r.right, r.bottom].map(Math.round) }; }));
    const qx = qs.map(([q, a, where]) => { if (a && !items.some(i => i.id === a)) throw new Error(name + ' 에 ' + a + ' 없음'); return { q, a, where: where || '' }; });
    set.push({ part, name, items, qs: qx });
  }
  await br.close();
  // 자바 쪽에서 읽기 쉬운 줄 모양: S 묶음 화면 / I 이름 x1 y1 x2 y2 / Q 말 답 자리
  fs.writeFileSync(path.join(out, 'set.tsv'), set.map(s => [`S\t${s.part}\t${s.name}`, ...s.items.map(i => `I\t${i.id}\t${i.r.join('\t')}`), ...s.qs.map(q => `Q\t${q.q}\t${q.a || '-'}\t${q.where || '-'}`)].join('\n')).join('\n') + '\n');
  for (const p of ['practice', 'hidden', 'hidden2', 'practice3', 'hidden3']) console.log(p, set.filter(s => s.part === p).length, 'screens', set.filter(s => s.part === p).reduce((n, s) => n + s.qs.length, 0), 'questions');
})();
