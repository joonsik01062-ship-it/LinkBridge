// 규칙 사본을 만든다: 자리표시자 __OWNER_UID__ 를 시험용 값으로 바꾼다. 원본은 건드리지 않는다.
const fs = require('fs');
const path = require('path');
const src = fs.readFileSync(path.join(__dirname, '..', 'database.rules.json'), 'utf8');
if (!src.includes('__OWNER_UID__')) throw new Error('자리표시자 __OWNER_UID__ 가 규칙에 없음');
fs.writeFileSync(path.join(__dirname, '.tmp-rules.json'), src.split('__OWNER_UID__').join('owner-uid-test'));
console.log('.tmp-rules.json 작성');
