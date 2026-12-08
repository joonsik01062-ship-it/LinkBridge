const { test, before, after } = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const path = require('path');
const { initializeTestEnvironment, assertSucceeds, assertFails } = require('@firebase/rules-unit-testing');

const OWNER = 'owner-uid-test';
const DA = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa';
const DB = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb';
const T1 = 'cccccccc-cccc-4ccc-8ccc-cccccccccccc';
const PUSH = '-Oabcdefghij1234567_'.slice(0, 20); // '-' + 19자
let env, owner, other, anon;

const kstYm = (offsetMonths = 0) => {
  const d = new Date(Date.now() + 9 * 3600e3);
  const t = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + offsetMonths, 1));
  return `${t.getUTCFullYear()}-${String(t.getUTCMonth() + 1).padStart(2, '0')}`;
};
const db = (c) => c.database();
const ok = (p) => assertSucceeds(p);
const bad = (p) => assertFails(p);
const meta = (o = {}) => ({ from: DA, to: DB, total_size: 1000, chunk_size: 65536, chunk_count: 20, created: Date.now(), ...o });
const chunk = (o = {}) => ({ salt: 'A'.repeat(24), ct: 'x'.repeat(100), ...o });
const msg = (o = {}) => ({ from: DA, exp: Date.now() + 60000, ke: 1, n: 'n'.repeat(16), ct: 'c'.repeat(100), ...o });

before(async () => {
  env = await initializeTestEnvironment({
    projectId: 'demo-linkbridge',
    database: { host: '127.0.0.1', port: 9000, rules: fs.readFileSync(path.join(__dirname, '.tmp-rules.json'), 'utf8') },
  });
  owner = env.authenticatedContext(OWNER);
  other = env.authenticatedContext('other-uid');
  anon = env.unauthenticatedContext();
});
after(async () => { await env.cleanup(); });
const reset = () => env.clearDatabase();
const seed = (fn) => env.withSecurityRulesDisabled(async (c) => fn(c.database()));

test('01 규칙이 로드되고 소유 UID가 쓰기/읽기 가능(presence)', async () => {
  await reset();
  await ok(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: Date.now(), relay_uid: OWNER }));
  await ok(db(owner).ref(`v1/devices/${DA}/presence`).get());
});
test('02 소유 UID: peers, inbox 만들기/읽기/삭제', async () => {
  await reset();
  await ok(db(owner).ref(`v1/devices/${DA}/peers/someuid`).set(true));
  await ok(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg()));
  await ok(db(owner).ref(`v1/devices/${DA}/inbox`).get());
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg({ ct: 'z' }))); // 덮어쓰기 금지
  await ok(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).remove());
});
test('03 소유 UID: transfers meta/chunk/avail/ack 정상 흐름', async () => {
  await reset();
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).set(meta()));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk()));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_19`).set(chunk()));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk({ salt: 'B'.repeat(24) }))); // 새 시도로 덮어쓰기
  await ok(db(owner).ref(`v1/transfers/${T1}/avail/0`).set({ last: 3, up: Date.now() }));
  await ok(db(owner).ref(`v1/transfers/${T1}/ack/0`).set({ through: 3 }));
  await ok(db(owner).ref(`v1/transfers/${T1}/ack/0`).set({ through: -1 }));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).get());
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).get());
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).remove());
  await ok(db(owner).ref(`v1/transfers/${T1}`).remove()); // 전체 삭제
});
test('04 소유 UID: usage 정상 증가', async () => {
  await reset();
  const ym = kstYm();
  await ok(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(5500000));
  await ok(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(11000000));
  await ok(db(owner).ref(`v1/usage/${ym}/small`).set({ msg_count: 3, bytes: 1000 }));
  await ok(db(owner).ref(`v1/usage/${ym}/devices/${DA}`).set({ reserved_bytes: 1, down_bytes: 1, msg_count: 1 }));
  await ok(db(owner).ref(`v1/usage/${ym}`).get());
  await ok(db(owner).ref(`v1/usage/${kstYm(-1)}/file/down_bytes`).set(100)); // 이전 달 허용
  await ok(db(owner).ref(`v1/usage/${kstYm(1)}/file/down_bytes`).set(100)); // 다음 달 허용
});
test('05 다른 UID: inbox/transfers/usage/presence 모든 읽기 거부', async () => {
  await reset();
  const ym = kstYm();
  await seed(async (d) => {
    await d.ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: OWNER });
    await d.ref(`v1/devices/${DA}/peers/x`).set(true);
    await d.ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg());
    await d.ref(`v1/transfers/${T1}/meta`).set(meta());
    await d.ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk());
    await d.ref(`v1/transfers/${T1}/avail/0`).set({ last: 0, up: 1 });
    await d.ref(`v1/transfers/${T1}/ack/0`).set({ through: 0 });
    await d.ref(`v1/usage/${ym}/file/reserved_bytes`).set(5);
  });
  for (const p of [`v1/devices/${DA}/presence`, `v1/devices/${DA}/peers`, `v1/devices/${DA}/inbox`,
    `v1/transfers/${T1}/meta`, `v1/transfers/${T1}/chunks/0_0`, `v1/transfers/${T1}/avail/0`,
    `v1/transfers/${T1}/ack/0`, `v1/usage/${ym}`, `v1/usage/${ym}/file`, 'v1']) {
    await bad(db(other).ref(p).get());
  }
  await bad(db(other).ref().get()); // 루트
});
test('06 다른 UID: 모든 쓰기/삭제 거부', async () => {
  await reset();
  const ym = kstYm();
  await seed(async (d) => {
    await d.ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: OWNER });
    await d.ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg());
    await d.ref(`v1/transfers/${T1}/meta`).set(meta());
    await d.ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk());
  });
  await bad(db(other).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: 'other-uid' }));
  await bad(db(other).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: OWNER }));
  await bad(db(other).ref(`v1/devices/${DA}/presence`).remove());
  await bad(db(other).ref(`v1/devices/${DA}/peers/other-uid`).set(true));
  await bad(db(other).ref(`v1/devices/${DA}/inbox/-Oabcdefghij1234567_x`).set(msg()));
  await bad(db(other).ref(`v1/devices/${DA}/inbox/${PUSH}`).remove());
  await bad(db(other).ref(`v1/transfers/${T1}/meta`).remove());
  await bad(db(other).ref(`v1/transfers/${T1}`).remove());
  await bad(db(other).ref(`v1/transfers/${T1}/chunks/0_1`).set(chunk()));
  await bad(db(other).ref(`v1/transfers/${T1}/chunks/0_0`).remove());
  await bad(db(other).ref(`v1/transfers/${T1}/avail/0`).set({ last: 0, up: 1 }));
  await bad(db(other).ref(`v1/transfers/${T1}/ack/0`).set({ through: 0 }));
  await bad(db(other).ref(`v1/usage/${ym}/file/reserved_bytes`).set(1));
  await bad(db(other).ref(`v1/usage/${ym}/small/msg_count`).set(1));
  await bad(db(other).ref(`v1/usage/${ym}/devices/${DA}/msg_count`).set(1));
  await bad(db(other).ref('v1/projects').set(1));
});
test('07 로그아웃(미인증) 상태: 읽기/쓰기 모두 거부', async () => {
  await reset();
  const ym = kstYm();
  await seed(async (d) => { await d.ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: OWNER }); });
  await bad(db(anon).ref(`v1/devices/${DA}/presence`).get());
  await bad(db(anon).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: OWNER }));
  await bad(db(anon).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg()));
  await bad(db(anon).ref(`v1/transfers/${T1}/meta`).set(meta()));
  await bad(db(anon).ref(`v1/usage/${ym}/file/reserved_bytes`).set(1));
  await bad(db(anon).ref(`v1/usage/${ym}`).get());
});
test('08 크기 상한 초과 거부(inbox ct, chunk ct, meta 값)', async () => {
  await reset();
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg({ ct: 'c'.repeat(90001) })));
  await ok(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg({ ct: 'c'.repeat(90000) })));
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).set(meta()));
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk({ ct: 'x'.repeat(1000001) })));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk({ ct: 'x'.repeat(1000000) })));
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/0_1`).set(chunk({ salt: 'A'.repeat(23) })));
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/0_1`).set({ ...chunk(), extra: 1 }));
  const T2 = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ total_size: 2000000001 })));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ chunk_size: 1048520 })));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ chunk_count: 4194305 })));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set({ ...meta(), name: 'secret.txt' }));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ to: DA })));
});
test('09 청크 키 범위 밖 거부 / meta 없는 transfer 거부 / 삭제된 transfer 거부', async () => {
  await reset();
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).set(meta({ chunk_count: 20 })));
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/999_9999999`).set(chunk()));
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/0_100`).set(chunk())); // 20개짜리에 3자리
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/0-1`).set(chunk()));
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/1234_0`).set(chunk()));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_99`).set(chunk())); // 자릿수 상한(알려진 여유): 2자리까지는 허용
  const T3 = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee';
  await bad(db(owner).ref(`v1/transfers/${T3}/chunks/0_0`).set(chunk())); // meta 없음
  await ok(db(owner).ref(`v1/transfers/${T1}`).remove());
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk())); // 삭제된 transfer(해제 후 쓰기)
  await bad(db(owner).ref(`v1/transfers/${T1}/avail/0`).set({ last: 0, up: 1 }));
  await ok(db(owner).ref(`v1/transfers/${T3}/meta`).set(meta({ chunk_count: 0 })));
  await bad(db(owner).ref(`v1/transfers/${T3}/chunks/0_0`).set(chunk())); // 청크 0개짜리
  const T4 = 'ffffffff-ffff-4fff-8fff-ffffffffffff';
  await ok(db(owner).ref(`v1/transfers/${T4}/meta`).set(meta({ chunk_count: 3000 })));
  await ok(db(owner).ref(`v1/transfers/${T4}/chunks/0_2999`).set(chunk()));
  await bad(db(owner).ref(`v1/transfers/${T4}/chunks/0_10000`).set(chunk()));
  await bad(db(owner).ref(`v1/transfers/${T4}/avail/0`).set({ last: 3000, up: 1 })); // last >= chunk_count
  await bad(db(owner).ref(`v1/transfers/${T4}/ack/0`).set({ through: 3000 }));
  // meta와 chunk를 한 번에(멀티 경로) 쓰기
  const T5 = '11111111-1111-4111-8111-111111111111';
  await ok(db(owner).ref().update({ [`v1/transfers/${T5}/meta`]: meta({ chunk_count: 5 }), [`v1/transfers/${T5}/chunks/0_0`]: chunk() }));
});
test('10 사용량: 음수 거부', async () => {
  await reset();
  const ym = kstYm();
  await bad(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(-1));
  await bad(db(owner).ref(`v1/usage/${ym}/small/msg_count`).set(-5));
  await bad(db(owner).ref(`v1/usage/${ym}/devices/${DA}/down_bytes`).set(-100));
  await ok(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(1000));
  await bad(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(-1)); // 반환해도 0 미만 금지
  await ok(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(0));
});
test('11 사용량: 월 키 범위 밖/형식 오류 거부', async () => {
  await reset();
  for (const k of [kstYm(-2), kstYm(2), kstYm(14), '2026-13', '26-12', '2025-01', '2099-01', '2026-00']) {
    await bad(db(owner).ref(`v1/usage/${k}/file/reserved_bytes`).set(1));
  }
  await bad(db(owner).ref(`v1/usage/${kstYm()}/file/bogus`).set(1)); // 알 수 없는 필드
});
test('12 사용량: 1회 증가 상한 초과 거부(최초 쓰기 포함)', async () => {
  await reset();
  const ym = kstYm();
  await bad(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(2200000001)); // 노드 없을 때 첫 쓰기
  await ok(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(2200000000));
  await bad(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(2200000000 + 2200000001));
  await ok(db(owner).ref(`v1/usage/${ym}/file/reserved_bytes`).set(4400000000));
  await bad(db(owner).ref(`v1/usage/${ym}/file/down_bytes`).set(100000000001));
  await bad(db(owner).ref(`v1/usage/${ym}/small/msg_count`).set(30001));
  await ok(db(owner).ref(`v1/usage/${ym}/small/msg_count`).set(30000));
  await bad(db(owner).ref(`v1/usage/${ym}/small/bytes`).set(100000001));
  await bad(db(owner).ref(`v1/usage/${ym}/devices/${DA}/msg_count`).set(30001));
});
test('13 구조: 목록 읽기(transfers, chunks 상위) 거부, 형식 오류 거부', async () => {
  await reset();
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).set(meta()));
  await bad(db(owner).ref('v1/transfers').get());
  await bad(db(owner).ref(`v1/transfers/${T1}`).get());
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks`).get());
  await bad(db(owner).ref('v1/devices/not-a-uuid/presence').set({ online: true, last_seen: 1, relay_uid: OWNER }));
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/abc`).set(msg()));
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg({ exp: Date.now() + 10 * 86400000 })));
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg({ n: 'short' })));
  await bad(db(owner).ref('v1/projects').set(1));
  await bad(db(owner).ref('v1/unknown').set(1));
});

test('14 (a) ack/avail 상위 listen 허용, 청크 상위·transfer 상위 read 거부', async () => {
  await reset();
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).set(meta()));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk()));
  await ok(db(owner).ref(`v1/transfers/${T1}/avail/0`).set({ last: 0, up: Date.now() }));
  await ok(db(owner).ref(`v1/transfers/${T1}/ack/0`).set({ through: 0 }));
  await ok(db(owner).ref(`v1/transfers/${T1}/avail`).get());
  await ok(db(owner).ref(`v1/transfers/${T1}/ack`).get());
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).get());
  await bad(db(owner).ref(`v1/transfers/${T1}/chunks`).get());
  await bad(db(owner).ref(`v1/transfers/${T1}`).get());
  await bad(db(other).ref(`v1/transfers/${T1}/avail`).get());
  await bad(db(other).ref(`v1/transfers/${T1}/ack`).get());
});
test('15 (b) 색인: 목록 listen, 청크 미포함, meta와 동시 생성, 삭제, 거부', async () => {
  await reset();
  const T2 = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
  const mk = (t, o = {}) => ({ [`v1/transfers/${t}/meta`]: meta(o), [`v1/index/${DB}/${t}`]: { created: Date.now() } });
  await ok(db(owner).ref().update(mk(T1)));
  await ok(db(owner).ref().update(mk(T2)));
  await ok(db(owner).ref(`v1/transfers/${T1}/chunks/0_0`).set(chunk({ ct: 'x'.repeat(5000) })));
  const snap = await db(owner).ref(`v1/index/${DB}`).get();
  await ok(Promise.resolve());
  assert.deepStrictEqual(Object.keys(snap.val()).sort(), [T1, T2].sort());
  assert.ok(!JSON.stringify(snap.val()).includes('xxxx'), '색인에 청크가 섞이면 안 됨');
  assert.deepStrictEqual(Object.keys(snap.val()[T1]), ['created']);
  await ok(db(owner).ref(`v1/index/${DB}/${T1}`).get());
  // meta 없이 / to가 다른 기기인 색인 거부
  const T3 = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee';
  await bad(db(owner).ref(`v1/index/${DB}/${T3}`).set({ created: Date.now() }));
  await bad(db(owner).ref().update({ [`v1/transfers/${T3}/meta`]: meta(), [`v1/index/${DA}/${T3}`]: { created: Date.now() } }));
  // 형식/덮어쓰기/추가 필드
  await bad(db(owner).ref(`v1/index/${DB}/${T1}`).set({ created: Date.now() })); // 덮어쓰기 금지
  await bad(db(owner).ref().update({ [`v1/transfers/${T3}/meta`]: meta(), [`v1/index/${DB}/${T3}`]: { created: Date.now(), x: 1 } }));
  await bad(db(owner).ref().update({ [`v1/transfers/${T3}/meta`]: meta(), [`v1/index/${DB}/${T3}`]: { created: Date.now() - 3 * 86400000 } }));
  await bad(db(owner).ref(`v1/index/not-a-uuid/${T3}`).set({ created: Date.now() }));
  // 다른 UID 거부
  await bad(db(other).ref(`v1/index/${DB}`).get());
  await bad(db(other).ref(`v1/index/${DB}/${T1}`).remove());
  await bad(db(anon).ref(`v1/index/${DB}`).get());
  await bad(db(owner).ref('v1/index').get()); // 상위 목록은 거부
  // transfer 삭제와 함께 색인 삭제, 재삭제는 허용(변화 없음) / transfer 재삭제는 거부(멱등: 앱이 성공으로 취급)
  await ok(db(owner).ref().update({ [`v1/transfers/${T1}`]: null, [`v1/index/${DB}/${T1}`]: null }));
  await ok(db(owner).ref(`v1/index/${DB}/${T2}`).remove());
  await bad(db(owner).ref(`v1/transfers/${T1}`).remove());
  const left = await db(owner).ref(`v1/index/${DB}`).get();
  assert.strictEqual(left.exists(), false);
});
test('16 (c) presence: relay_uid 없어도 허용, 있으면 문자열 길이 상한', async () => {
  await reset();
  await ok(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: Date.now() }));
  await ok(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: false, last_seen: 1, relay_uid: 'x'.repeat(128) }));
  await bad(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: 'x'.repeat(129) }));
  await bad(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, relay_uid: 5 }));
  await bad(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: true }));
  await bad(db(owner).ref(`v1/devices/${DA}/presence`).set({ online: true, last_seen: 1, extra: 1 }));
});
test('17 (d) 월 상한: 초과 거부, 정상 범위 허용(1회 증가 상한 유지)', async () => {
  await reset();
  const ym = kstYm();
  const f = `v1/usage/${ym}/file`;
  const step = 2200000000;
  for (const v of [step, 2 * step, 3 * step, 4 * step, 9900000000]) await ok(db(owner).ref(`${f}/reserved_bytes`).set(v));
  await bad(db(owner).ref(`${f}/reserved_bytes`).set(9900000001));
  await bad(db(owner).ref(`${f}/reserved_bytes`).set(9900000000 + step)); // 상한 초과(증가량은 범위 안)
  await ok(db(owner).ref(`${f}/down_bytes`).set(step));
  await bad(db(owner).ref(`${f}/down_bytes`).set(step + 9900000001));
  await ok(db(owner).ref(`${f}/reserved_bytes`).set(8000000000)); // 반환(감소)은 허용
  await ok(db(owner).ref(`v1/usage/${ym}/small/bytes`).set(110000000 - 10000000)); // 증가 1억 이하
  await ok(db(owner).ref(`v1/usage/${ym}/small/bytes`).set(110000000));
  await bad(db(owner).ref(`v1/usage/${ym}/small/bytes`).set(110000001));
  await ok(db(owner).ref(`v1/usage/${ym}/small/msg_count`).set(30000));
  await ok(db(owner).ref(`v1/usage/${ym}/small/msg_count`).set(33000));
  await bad(db(owner).ref(`v1/usage/${ym}/small/msg_count`).set(33001));
  await ok(db(owner).ref(`v1/usage/${ym}/devices/${DA}/msg_count`).set(30000));
  await bad(db(owner).ref(`v1/usage/${ym}/devices/${DA}/msg_count`).set(63001));
  await bad(db(owner).ref(`v1/usage/${ym}/devices/${DA}/reserved_bytes`).set(9900000001));
});
test('18 (e) ke: u32 최대까지 허용, 초과·0 거부', async () => {
  await reset();
  await ok(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg({ ke: 4294967295 })));
  const P2 = '-Oabcdefghij1234568_';
  await ok(db(owner).ref(`v1/devices/${DA}/inbox/${P2}`).set(msg({ ke: 2147483648 })));
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/-Oabcdefghij1234569_`).set(msg({ ke: 4294967296 })));
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/-Oabcdefghij123456a_`).set(msg({ ke: 0 })));
});
test('19 (f) usage file.up_bytes: 허용, 음수 거부', async () => {
  await reset();
  const ym = kstYm();
  await ok(db(owner).ref(`v1/usage/${ym}/file/up_bytes`).set(1000));
  await ok(db(owner).ref(`v1/usage/${ym}/file`).update({ reserved_bytes: 10, down_bytes: 5, up_bytes: 2000 }));
  await bad(db(owner).ref(`v1/usage/${ym}/file/up_bytes`).set(-1));
  await bad(db(owner).ref(`v1/usage/${ym}/file/up_bytes`).set(2200002001));
  await bad(db(other).ref(`v1/usage/${ym}/file/up_bytes`).set(1));
});
test('20 (g)(h) created 범위 경계, 멱등 재작성/재삭제는 거부(앱이 성공 취급)', async () => {
  await reset();
  const T2 = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd';
  await ok(db(owner).ref(`v1/transfers/${T1}/meta`).set(meta({ created: Date.now() - 47 * 3600e3 })));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ created: Date.now() - 49 * 3600e3 })));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ created: Date.now() + 11 * 60e3 })));
  await ok(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta({ created: Date.now() + 5 * 60e3 })));
  await bad(db(owner).ref(`v1/transfers/${T2}/meta`).set(meta())); // 이미 있는 meta 재작성
  await ok(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg()));
  await bad(db(owner).ref(`v1/devices/${DA}/inbox/${PUSH}`).set(msg())); // 이미 있는 inbox 재작성
  await ok(db(owner).ref(`v1/transfers/${T2}`).remove());
  await bad(db(owner).ref(`v1/transfers/${T2}`).remove()); // 이미 지운 transfer 재삭제
});
