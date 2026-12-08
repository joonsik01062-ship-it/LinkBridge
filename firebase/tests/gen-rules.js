// database.rules.json 생성기. 사용: node gen-rules.js > ../database.rules.json
// 월 키 목록(현재 달 +-1 검사)이 길어서 손으로 쓰지 않고 이 스크립트로 만든다.
// 한국 시간(KST, UTC+9) 월 경계 기준. 첫 월/끝 월을 바꾸면 규칙의 유효 기간이 바뀐다.
const FIRST = [2026, 11]; // [연, 월] 이 달부터
const LAST = [2035, 12];  // 이 달까지 (이후엔 규칙을 다시 생성해 게시해야 함)
const KST = 9 * 3600 * 1000;
const monthStart = (y, m) => Date.UTC(y, m - 1, 1) - KST; // m은 1~12, 범위를 넘어도 Date.UTC가 보정
const pad = (n) => String(n).padStart(2, '0');

const O = "auth != null && auth.uid === '__OWNER_UID__'";
const UUID = '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$';
const uuidKey = (k) => `${k}.matches(/${UUID}/)`;
const uuidVal = (p) => `newData.isString() && newData.val().matches(/${UUID}/)`;
const num = (min, max) => `newData.isNumber() && newData.val() >= ${min} && newData.val() <= ${max}`;
const FILE_CAP = 9900000000;   // 9,000,000,000 x 1.1 (규격 6.5)
const SMALL_BYTES_CAP = 110000000; // 100,000,000 x 1.1
const SMALL_MSG_CAP = 33000;   // 30,000 x 1.1
const incr = (max, step) =>
  `newData.isNumber() && newData.val() >= 0 && newData.val() <= ${max} && newData.val() - (data.exists() ? data.val() : 0) <= ${step}`;

// usage 월 키: 현재 달 -1 ~ +1 만 허용 (now는 서버 시각, 밀리초)
const months = [];
for (let y = FIRST[0], m = FIRST[1]; y < LAST[0] || (y === LAST[0] && m <= LAST[1]); m++) {
  if (m > 12) { m = 1; y++; if (y > LAST[0]) break; }
  const lo = monthStart(y, m - 1);
  const hi = monthStart(y, m + 2);
  months.push(`($ym === '${y}-${pad(m)}' && now >= ${lo} && now < ${hi})`);
}
const monthRule = `$ym.matches(/^[0-9]{4}-(0[1-9]|1[0-2])$/) && (${months.join(' || ')})`;

// 청크 번호 자릿수 <= chunk_count 자릿수 (규칙에는 문자열->숫자 변환이 없어 자릿수로 상한을 건다)
const CC = "newData.parent().parent().child('meta/chunk_count').val()";
const tiers = [];
for (let d = 1; d <= 7; d++) {
  const lo = d === 1 ? 1 : 10 ** (d - 1);
  const hi = 10 ** d;
  tiers.push(`(${CC} >= ${lo} && ${CC} < ${hi} && $ck.matches(/^[0-9]{1,3}_[0-9]{1,${d}}$/))`);
}
const chunkKeyRule = `newData.parent().parent().child('meta/chunk_count').isNumber() && (${tiers.join(' || ')})`;
const CCF = "newData.parent().parent().parent().child('meta/chunk_count').val()";

const rules = {
  rules: {
    '.read': false,
    '.write': false,
    v1: {
      devices: {
        $did: {
          '.validate': uuidKey('$did'),
          presence: {
            '.read': O,
            '.write': O,
            '.validate': "newData.hasChildren(['online', 'last_seen'])",
            online: { '.validate': 'newData.isBoolean()' },
            last_seen: { '.validate': 'newData.isNumber()' },
            relay_uid: { '.validate': 'newData.isString() && newData.val().length >= 1 && newData.val().length <= 128' }, // 호환 필드: 선택
            $other: { '.validate': false },
          },
          peers: {
            '.read': O,
            '.write': O,
            $peer_uid: { '.validate': 'newData.val() === true && $peer_uid.length >= 1 && $peer_uid.length <= 128' },
          },
          inbox: {
            '.read': O,
            $msg_key: {
              '.write': `${O} && (!data.exists() || !newData.exists())`,
              '.validate': "$msg_key.matches(/^-[A-Za-z0-9_-]{19}$/) && newData.hasChildren(['from', 'exp', 'ke', 'n', 'ct'])",
              from: { '.validate': uuidVal() },
              exp: { '.validate': 'newData.isNumber() && newData.val() > 0 && newData.val() <= now + 90000000' },
              ke: { '.validate': num(1, 4294967295) },
              n: { '.validate': 'newData.isString() && newData.val().length === 16' },
              ct: { '.validate': 'newData.isString() && newData.val().length > 0 && newData.val().length <= 90000' },
              $other: { '.validate': false },
            },
          },
          $other: { '.validate': false },
        },
      },
      transfers: {
        $tid: {
          '.validate': uuidKey('$tid'),
          '.write': `${O} && data.exists() && !newData.exists()`,
          meta: {
            '.read': O,
            '.write': `${O} && (!data.exists() || !newData.exists())`,
            '.validate': "newData.hasChildren(['from', 'to', 'total_size', 'chunk_size', 'chunk_count', 'created']) && newData.child('from').val() !== newData.child('to').val()",
            from: { '.validate': uuidVal() },
            to: { '.validate': uuidVal() },
            total_size: { '.validate': num(0, 2000000000) },
            chunk_size: { '.validate': num(65536, 524288) },
            chunk_count: { '.validate': num(0, 4194304) },
            created: { '.validate': 'newData.isNumber() && newData.val() > now - 172800000 && newData.val() <= now + 600000' },
            $other: { '.validate': false },
          },
          avail: {
            '.read': O, // 받는 쪽이 avail 상위를 listen (청크 상위 read는 계속 금지)
            $fi: {
              '.read': O,
              '.write': O,
              '.validate': "$fi.matches(/^[0-9]{1,3}$/) && newData.hasChildren(['last', 'up'])",
              last: { '.validate': `newData.isNumber() && newData.val() >= 0 && newData.val() < ${CCF}` },
              up: { '.validate': 'newData.isNumber()' },
              $other: { '.validate': false },
            },
          },
          chunks: {
            $ck: {
              '.read': O,
              '.write': O,
              '.validate': `${chunkKeyRule} && newData.hasChildren(['salt', 'ct'])`,
              salt: { '.validate': 'newData.isString() && newData.val().length === 24' },
              ct: { '.validate': 'newData.isString() && newData.val().length > 0 && newData.val().length <= 1000000' },
              $other: { '.validate': false },
            },
          },
          ack: {
            '.read': O, // 보내는 쪽이 ack 상위를 listen
            $fi: {
              '.read': O,
              '.write': O,
              '.validate': "$fi.matches(/^[0-9]{1,3}$/) && newData.hasChildren(['through'])",
              through: { '.validate': `newData.isNumber() && newData.val() >= -1 && newData.val() < ${CCF}` },
              $other: { '.validate': false },
            },
          },
          $other: { '.validate': false },
        },
      },
      index: {
        // 받는 기기별 고아 transfer 색인. 청크를 포함하지 않아 listen해도 데이터가 내려오지 않는다.
        $did: {
          '.validate': uuidKey('$did'),
          '.read': O,
          $tid: {
            '.write': `${O} && (!data.exists() || !newData.exists())`,
            '.validate': `${uuidKey('$tid')} && newData.hasChildren(['created']) && newData.parent().parent().parent().child('transfers').child($tid).child('meta/to').val() === $did`,
            created: { '.validate': 'newData.isNumber() && newData.val() > now - 172800000 && newData.val() <= now + 600000' },
            $other: { '.validate': false },
          },
        },
      },
      usage: {
        $ym: {
          '.validate': monthRule,
          '.read': O,
          file: {
            '.write': O,
            reserved_bytes: { '.validate': incr(FILE_CAP, 2200000000) },
            down_bytes: { '.validate': incr(FILE_CAP, 2200000000) },
            up_bytes: { '.validate': incr(FILE_CAP, 2200000000) }, // 기록용(한도 판정에 쓰지 않음)
            $other: { '.validate': false },
          },
          small: {
            '.write': O,
            msg_count: { '.validate': incr(SMALL_MSG_CAP, 30000) },
            bytes: { '.validate': incr(SMALL_BYTES_CAP, 100000000) },
            $other: { '.validate': false },
          },
          devices: {
            $did: {
              '.validate': uuidKey('$did'),
              '.write': O,
              reserved_bytes: { '.validate': incr(FILE_CAP, 2200000000) },
              down_bytes: { '.validate': incr(FILE_CAP, 2200000000) },
              msg_count: { '.validate': incr(SMALL_MSG_CAP, 30000) },
              $other: { '.validate': false },
            },
          },
          $other: { '.validate': false },
        },
      },
      projects: { '.read': false, '.write': false },
      $other: { '.validate': false },
    },
  },
};
process.stdout.write(JSON.stringify(rules, null, 2) + '\n');
