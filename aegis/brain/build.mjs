#!/usr/bin/env node
// data/ 의 글 파일 + src/ 의 규칙 → aegis-brain.js 하나.  쓰는 법: node aegis/brain/build.mjs [만들 파일] [--grow 5]
// 원본 이지스 파일은 읽지 않는다. 말을 고치려면 data/*.txt 나 src/everyday.js 를 고치고 다시 만들면 된다.
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
const here = path.dirname(fileURLToPath(import.meta.url)), T = createRequire(import.meta.url)('./src/tone.cjs');
const src = (f) => fs.readFileSync(path.join(here, 'src', f), 'utf8');
export const nrm = (s) => s.normalize('NFC').toLowerCase().replace(/[^0-9a-z가-힣ㄱ-ㅣ]/g, '');
// 답에 나오면 안 되는, 두뇌에 없는 기능 이름 (지식 설명은 제외)
export const LEFT = /홀로그램|손 ?인식|손동작|카메라|테마|박수|마이크|연주해|유튜브|볼륨|프로토콜|스캔|메모해 (두|둘|드)|적어 둘|일정에|할 일에|영어 모드|친구 모드|슈트|점으로|화면을 (켜|꺼|바)|주인님|\{address\}/;
const TAG = { 우울: 'sad', 배고픔: 'hungry', 졸림: 'sleepy', '할 일': 'bored', '좋은 기분': 'happy' };
class DataError extends Error {}
const lines = (dir, f) => fs.readFileSync(path.join(dir, f), 'utf8').split('\n').map((l, i) => [l.trim(), f + ' ' + (i + 1) + '번째 줄']).filter(([l]) => l && l[0] !== '#');
const cut = (s) => s.split(' / ').map((x) => x.trim()).filter(Boolean);

/** data/ 폴더를 읽어 두뇌 데이터로 바꾼다. 모양이 틀리면 어느 줄인지 말한다. */
export function load(dir = path.join(here, 'data')) {
  const E = vm.runInNewContext(src('everyday.js') + ';EVERYDAY'), ev = new Map(E.map((e) => [e[0], e]));
  const rules = []; let g = null;
  for (const [l, at] of lines(dir, 'talk.txt')) {
    if (l[0] === '[') { const m = l.match(/^\[(.+?)((?: [<+]\S+)*)\]$/); if (!m) throw new DataError(at + ': [주제] 모양이 아닙니다: ' + l); const o = m[2].split(' ').filter(Boolean); g = { topic: m[1], says: [], reps: [], alarm: o.includes('+alarm'), after: (o.find((x) => x[0] === '<') || '').slice(1), at }; rules.push(g); }
    else if (!g) throw new DataError(at + ': [주제] 보다 먼저 나왔습니다');
    else if (l[0] === '?') g.says.push(...cut(l.slice(1)));
    else if (l[0] === '=') { const r = l.slice(1).trim(); if (r[0] === '@') { const e = ev.get(r.slice(1)); if (!e) throw new DataError(at + ': everyday.js 에 없는 주제입니다: ' + r); g.reps.push(...e[2]); if (e[3] === 'alarm') g.alarm = true; g.tag = TAG[e[0]]; } else g.reps.push(r); }
    else throw new DataError(at + ': 줄은 ? 또는 = 로 시작해야 합니다: ' + l);
  }
  for (const r of rules) if (!r.says.length || !r.reps.length) throw new DataError(r.at + ': [' + r.topic + '] 에 말이나 답이 없습니다');
  const words = [];
  for (const [l, at] of lines(dir, 'keywords.txt')) {
    const f = l.split(' | '); if (f.length < 3) throw new DataError(at + ': 주제 | 조건 | 답 모양이 아닙니다: ' + l);
    const conds = f[1].split(' / ').map((c) => c.trim().split(/\s+/).map((p) => (p[0] === '!' ? [1, p.slice(1).split(',')] : [0, p.split(',')])));
    const reps = f.slice(2).map((x) => x.trim()), al = reps.some((x) => x.endsWith('+alarm')); words.push([f[0].trim(), conds, reps.map((x) => x.replace(/\s*\+alarm$/, '')), al ? 1 : 0]);
  }
  const cats = []; let c = null;
  for (const [l, at] of lines(dir, 'names.txt')) { if (l[0] === '@') cats.push(c = { name: l.slice(1), ents: [] }); else if (!c) throw new DataError(at + ': @갈래 가 먼저 와야 합니다'); else c.ents.push(...cut(l)); }
  const acts = []; let a = null;
  for (const [l, at] of lines(dir, 'situations.txt')) {
    if (l[0] === '?') { if (!a) throw new DataError(at + ': 갈래.상황 이 먼저 와야 합니다'); a.says.push(...cut(l.slice(1))); continue; }
    const [k, ...ko] = l.split('|'), [cat, id] = k.split('.'), ci = cat === '*' ? -1 : cats.findIndex((x) => x.name === cat); if (!id || !ko.length || (cat !== '*' && ci < 0)) throw new DataError(at + ': 갈래.상황|답 모양이 아닙니다: ' + l);
    acts.push(a = { cat: ci, id, ko, says: [] });
  }
  acts.sort((x, y) => (x.cat < 0) - (y.cat < 0));
  const feel = { emo: {}, subj: [] }; let q = null; // 뜻 조립 층의 답 재료
  for (const [l, at] of lines(dir, 'feel.txt')) {
    if (l[0] === '%') q = feel.emo[l.slice(1)] = {};
    else if (l[0] === '@') { const m = l.match(/^@(\S+)( \+사람)? \| (.+)$/); if (!m) throw new DataError(at + ': @주제 | 낱말들 모양이 아닙니다: ' + l); feel.subj.push({ name: m[1], man: m[2] ? 1 : 0, words: m[3].split(' ').map(nrm), r: (q = {}) }); }
    else { const m = l.match(/^([a-z]+) = (.+)$/); if (!q || !m) throw new DataError(at + ': 열쇠 = 답 | 답 모양이 아닙니다: ' + l); q[m[1]] = m[2].split(/ \| /).map((x) => x.trim()); }
  }
  const know = []; let t = null;
  for (const [l, at] of lines(dir, 'knowledge.txt')) {
    if (l[0] === '[') { const m = l.match(/^\[(.+) \| (.+)\]$/); if (!m) throw new DataError(at + ': [이름 | 갈래] 모양이 아닙니다'); know.push(t = [m[1], '', {}, /의학|건강/.test(m[2]) ? '정확한 진단은 병원에서 받으세요.' : /법률/.test(m[2]) ? '실제 문제는 대한법률구조공단 132에 상담하세요.' : 0]); }
    else if (l[0] === 'a' && l[1] === ' ') t[1] = cut(l.slice(2)).map(nrm).join('|'); else if (/^[dwetc] /.test(l)) t[2][l[0]] = l.slice(2); else throw new DataError(at + ': 줄은 a d w e t c 로 시작해야 합니다: ' + l);
  }
  return {
    rules: rules.map((r) => [[...new Set(r.says.map(nrm))].filter(Boolean), [...new Set(r.reps)], r.alarm ? 1 : 0, r.after ? { after: r.after } : 0, r.tag || 0, r.topic]),
    words, gen: { cats: cats.map((x) => ({ name: x.name, ents: x.ents.join('|') })), acts }, know, feel,
  };
}

/** 담은 답 전부를 말투 검사기에 넣는다 → 나쁜 것들 */
export function check(D) {
  const bad = [], see = (where, x, fact) => { const p = T.lint(x, 3, fact).filter((k) => !/없는 기능|느낌 흉내|수다 군말/.test(k) && !(fact && k === '너무 긺')); if (!fact && LEFT.test(x)) p.push('버린 기능'); if (p.length) bad.push(where + ' ' + p.join(',') + ': ' + x); };
  for (const r of D.rules) r[1].forEach((x) => see('[' + r[5] + ']', x)); for (const w of D.words) w[2].forEach((x) => see('<' + w[0] + '>', x)); for (const a of D.gen.acts) a.ko.forEach((x) => see(a.id, x)); for (const k of D.know) for (const f in k[2]) see(k[0], k[2][f], true);
  for (const [k, r] of [...Object.entries(D.feel.emo), ...D.feel.subj.map((x) => [x.name, x.r])]) for (const f in r) for (const x of r[f]) for (const v of ['$1', '$2']) { const y = x.replace(/^~/, '').replace(/\{([^|}]*)\|([^}]*)\}/g, v); see('%' + k + ' ' + f, y); if (!/^(f|me)[.]/.test(k) && f !== 'open' && x[0] !== '~' && y.split(/[.?](?: |$)/).filter(Boolean).length > 2 ) bad.push('%' + k + ' ' + f + ' 앞머리를 붙이면 세 문장이 넘음: ' + y); }
  return bad;
}

export function build({ dir, grow = 1 } = {}) {
  const D = load(dir), base = [D.rules.length, D.know.length, D.gen.cats.length], bad = check(D);
  for (let g = 1; g < grow; g++) { // 크기 시험용: 겹치지 않는 가짜 말로 데이터를 불린다
    const tag = String.fromCharCode(0xac00 + g * 37) + '뷁';
    for (let i = 0; i < base[0]; i++) { const r = D.rules[i]; D.rules.push([r[0].map((s) => tag + s), r[1].map((s) => s + tag), ...r.slice(2)]); }
    for (let i = 0; i < base[2]; i++) D.gen.cats.push({ name: tag, ents: D.gen.cats[i].ents.split('|').map((e) => tag + e).join('|') });
    for (let i = 0; i < base[1]; i++) { const k = D.know[i]; D.know.push([tag + k[0], k[1].split('|').map((a) => tag + a).join('|'), Object.fromEntries(Object.entries(k[2]).map(([a, v]) => [a, v + tag])), k[3]]); }
  }
  const lit = JSON.stringify(JSON.stringify(D)).replace(/\u2028/g, '\\u2028').replace(/\u2029/g, '\\u2029').replace(/<\/script/gi, '<\\/script');
  const js = '// 자동으로 만든 파일입니다. 직접 고치지 마세요. 만드는 법: node aegis/brain/build.mjs\n(function (root) {\n\'use strict\';\n' + src('everyday.js') + src('feel.js') + src('echo.js') + src('layer.js')
    + '\nconst DATA = JSON.parse(' + lit + ');\nconst INDEX = makeIndex(DATA);\nconst API = { reply: engine(DATA, INDEX), info: function () { return JSON.stringify({ rules: DATA.rules.length, phrases: INDEX.phrase.size, topics: DATA.know.length, things: INDEX.ent.size }); } };\nroot.AegisBrain = API;\nif (typeof module !== \'undefined\' && module.exports) module.exports = API;\n})(typeof window !== \'undefined\' ? window : globalThis);\n';
  return { js, data: D, bad };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const a = process.argv.slice(2), gi = a.indexOf('--grow'), grow = gi >= 0 ? +a.splice(gi, 2)[1] : 1, out = a[0] || path.join(here, 'aegis-brain.js');
  try {
    const r = build({ grow }), D = r.data;
    if (r.bad.length) { console.error('말투 검사에서 걸린 답 ' + r.bad.length + '개. 고친 뒤 다시 만드세요.\n' + r.bad.slice(0, 60).join('\n')); process.exit(1); }
    fs.writeFileSync(out, r.js);
    console.log('대화 묶음 ' + D.rules.length + ', 알아듣는 말 ' + D.rules.reduce((n, x) => n + x[0].length, 0) + ', 낱말 규칙 ' + D.words.length + ', 대화 답 ' + new Set(D.rules.flatMap((x) => x[1]).concat(D.words.flatMap((x) => x[2]))).size + ', 지식 ' + D.know.length + ', 사물 이름 ' + D.gen.cats.reduce((n, c) => n + c.ents.split('|').length, 0) + ', 사물 상황 ' + D.gen.acts.length);
    console.log('만들었습니다: ' + out + ' ' + (Buffer.byteLength(r.js) / 1048576).toFixed(2) + 'MB');
  } catch (e) { if (!(e instanceof DataError)) throw e; console.error(e.message); process.exit(1); }
}
