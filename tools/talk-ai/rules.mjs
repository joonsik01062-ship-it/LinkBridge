// 앱의 규칙 두뇌(aegis-brain.js)가 문제마다 무엇이라 답하는지 적는다. Talk 이 앱처럼 규칙과 AI를 이어 볼 때 쓴다. node rules.mjs 문제.json > 답.json
import fs from 'node:fs'; import { createRequire } from 'node:module';
const B = createRequire(import.meta.url)('../../aegis/brain/aegis-brain.js'), now = Date.UTC(2026, 11, 29, 5, 0);
console.log(JSON.stringify(JSON.parse(fs.readFileSync(process.argv[2])).map((x, i) => {
  const a = B.reply(x.q, now + i * 61777, '{}'); let s = JSON.parse(a).state;
  return x.next ? [a, B.reply(x.next, now + i * 61777 + 9000, typeof s === 'string' ? s : JSON.stringify(s ?? {}))] : [a];
})));
