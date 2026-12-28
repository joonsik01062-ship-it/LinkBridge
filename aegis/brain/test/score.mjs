// 문장 200개를 두뇌에 넣어 보고 사람이 읽어 채점하기 좋게 보여 준다. node aegis/brain/test/score.mjs [dev|held|all] [두뇌파일]
import fs from 'node:fs'; import path from 'node:path'; import { createRequire } from 'node:module';
const req = createRequire(import.meta.url), dir = import.meta.dirname, set = process.argv[2] || 'dev', B = req(path.resolve(process.argv[3] || path.join(dir, '..', 'aegis-brain.js')));
const now = new Date(2026, 11, 28, 14, 0).getTime(); let i = 0, low = 0;
for (const x of JSON.parse(fs.readFileSync(path.join(dir, 'everyday-200.json')))) { if (set !== 'all' && x.set !== set) continue; const r = JSON.parse(B.reply(x.q, now + i * 61777, '{}')); i++; if (r.confidence < 0.4) low++; console.log(i + '\t' + x.q + '\t→ ' + r.text + '\t[' + r.matched + ' ' + r.confidence + (r.actions.length ? ' ' + JSON.stringify(r.actions) : '') + ']\t바라는 답: ' + x.want); }
console.log('문장', i, '모르겠다고 한 것', low);
