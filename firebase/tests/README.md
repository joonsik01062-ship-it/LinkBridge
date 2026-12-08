# firebase/tests - 규칙 에뮬레이터 시험

필요: Node.js 18 이상, Java 11 이상(에뮬레이터용). 이 폴더에서:

```
npm install        # firebase-tools, @firebase/rules-unit-testing 설치 (node_modules는 git 제외)
npm test           # 규칙 사본 생성(자리표시자 -> 시험용 UID) + 에뮬레이터 실행 + 시험 13개
```

- `prepare-rules.js`가 `../database.rules.json`의 `__OWNER_UID__`를 `owner-uid-test`로 바꾼 사본 `.tmp-rules.json`을 만든다(원본은 그대로).
- `rules.test.js`가 시나리오를 실행한다. 거부 시험은 "정상 허용 시험"과 짝으로 있어서 "전부 거부돼서 통과"를 걸러낸다.
- `gen-rules.js`는 규칙 파일 생성기다(월 키 목록이 길어서). 규칙을 고칠 때는 이 파일을 고치고 `node gen-rules.js > ../database.rules.json`으로 다시 만든다.
- 에뮬레이터 로그 `database-debug.log`, `.tmp-rules.json`, `node_modules`는 `.gitignore`로 제외된다.
