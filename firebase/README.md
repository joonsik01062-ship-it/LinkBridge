# firebase/ - Realtime Database 보안 규칙 (초안)

- 상태: **초안. 에뮬레이터·콘솔에서 아직 한 번도 실행하지 않았다**(이 문서의 시나리오는 "앞으로 할 시험"이다). 규칙 문법과 동작은 구현 전에 반드시 시험한다 **[검증 필요]**.
- 근거: `protocol/LB-PROTOCOL-v1.md` 6장(경로 구조 6.3, 삭제 주체 6.4, 사용량 6.5, 보안 6.7)과 4.7(UNPAIR 중계 차단). 규칙 파일은 `database.rules.json`.
- 대상: 프로젝트 `linkbridge-233ce`, DB `https://linkbridge-233ce-default-rtdb.asia-southeast1.firebasedatabase.app`. 규칙을 콘솔에 붙여넣는 방법은 `docs/FIREBASE-SETUP.md`.
- 이 규칙은 **Cloud Functions 없이** 앱과 규칙만으로 동작하는 것을 전제한다(기획서 3장). 앱 우회에 대한 서버 쪽 강제 차단은 v1 범위 밖이다(프로토콜 6.5 마지막 항목).

## 1. 전체 모양 (프로토콜 6.3과 1:1)

```
/v1/
  devices/{device_id}/presence     내 접속 표시. relay_uid = 내 익명 UID. 이 값이 "이 기기의 주인 UID"다
  devices/{device_id}/peers/{uid}  true. 내가 쓰기를 허용한 상대 UID (최대 16개: 기기 8대 + 옛 UID 여유)
  devices/{device_id}/inbox/{key}  { from, exp, ke, n, ct } 받는 기기 우편함
  transfers/{transfer_id}/meta     { from, to, total_size, chunk_size, chunk_count, created }
  transfers/{transfer_id}/avail/{file_index}   { last, up }       (보내는 쪽이 씀, 받는 쪽이 listen)
  transfers/{transfer_id}/chunks/{file_index}_{chunk_index}  { salt, ct }
  transfers/{transfer_id}/ack/{file_index}     { through }        (받는 쪽이 씀, 보내는 쪽이 listen)
  usage/{yyyy-mm}/file | small | devices/{device_id}
  projects/                        예약(6.8). 지금은 읽기·쓰기 모두 막음
```

핵심 아이디어: **"기기의 주인"은 `presence/relay_uid == auth.uid`로 판정**한다. 기기 ID(UUID)가 경로에 있고, 그 기기의 `presence`에 자기 UID를 처음 쓴 사람이 주인이다. 이후 주인만 바꿀 수 있다(주인 변경 불가).

## 2. 규칙 설명 (경로별)

| 경로 | 읽기 | 쓰기 | 검증 |
|---|---|---|---|
| 루트, `/v1` | 모두 금지 | 모두 금지 | 기본 거부. 목록 조회(`/v1/devices` 전체 읽기) 불가 = 사용자 목록 조회 금지 |
| `devices/$did/presence` | 주인, 또는 주인이 `peers`에 등록한 UID | 주인만(없으면 만들기 = 자기 UID로만). 지우기도 주인만 | `online`(불리언), `last_seen`(숫자), `relay_uid`(= 쓰는 사람 UID). 그 밖의 필드 금지 |
| `devices/$did/peers/$uid` | 주인만 | 주인만. **presence가 먼저 있어야** 쓸 수 있음(주인 판정 때문) | 값은 `true`, 개수 16 이하. 해제(4.7)는 이 항목을 지우는 것 |
| `devices/$did/inbox` | 주인만 | (만들기) `peers`에 등록된 UID **이면서** 그 UID가 `from` 기기의 주인일 때, 기존 항목이 없을 때만. (지우기) 주인만 | 키는 푸시 키 형식(20자, `-`로 시작). `from`(36자 UUID 문자열), `exp`, `ke`(>=1), `n`(Base64 12바이트 = 16자), `ct`(최대 90,000자) |
| `transfers/$tid/meta` | 보내는 기기 주인, 받는 기기 주인 | (만들기) `from` 기기 주인이면서 `to` 기기의 `peers`에 자기 UID가 있을 때. (지우기) `to`(받는 쪽)만 | `total_size` 0~2,000,000,000, `chunk_size` 65,536~524,288, `chunk_count` 0~4,194,304. **파일 이름 필드 없음**(암호문 밖에 이름을 두지 않는다, 6.7) |
| `transfers/$tid` 전체 삭제 | - | 받는 기기 주인만(6.4: 받는 쪽이 `transfers/{id}` 전체 삭제) | |
| `transfers/$tid/avail/$fi` | 받는 쪽만 | 보내는 쪽만 | `last` 0~4,194,303, `up` 숫자 |
| `transfers/$tid/chunks/$ck` | **받는 쪽만**(보내는 쪽은 읽기 규칙이 없다 = 청크가 보내는 쪽으로 다시 내려오지 않는다, 6.4) | 만들기·덮어쓰기: 보내는 쪽만(meta가 있어야 함). 지우기: 보내는 쪽 또는 받는 쪽 | 키 `{file_index}_{chunk_index}`, `salt`(Base64 16바이트 = 24자), `ct`(최대 1,000,000자 = 노드 크기 상한 1 MB) |
| `transfers/$tid/ack/$fi` | 보내는 쪽만 | 받는 쪽만 | `through` -1~4,194,303 |
| `usage/$ym` | 로그인한 누구나(숫자만 있음) | 아래 3.3 | 월 키 `yyyy-mm`. 한 번에 늘 수 있는 양 제한, 음수 금지 |
| `projects` | 금지 | 금지 | 6.8 확장 여지(미구현) |

규칙 안의 UUID(`device_id`, `transfer_id`)는 **소문자 표준 UUID 문자열**이어야 한다(프로토콜 6.3에 같은 문장 추가).

## 3. 알려진 한계 (규칙으로 막지 못하는 것)

1. **익명 로그인은 누구나 할 수 있다.** 앱 설정값(API 키 포함)은 앱 안에 들어 있어 공개 정보로 취급해야 한다. 그래서 규칙은 "UID가 누구냐"로 접근을 막고, 익명 로그인만 한 제3자가 **남의 inbox/transfers를 읽거나 쓰는 것**은 막는다. 하지만 제3자가 **새 기기 ID로 쓸데없는 데이터를 만드는 것**(저장 용량 소모)은 규칙만으로 막지 못한다. 대책: App Check(나중, `docs/FIREBASE-SETUP.md`), 콘솔 사용량 모니터링.
2. **inbox 폭주**: 페어링된(= `peers`에 등록된) 기기는 상대 inbox에 계속 쓸 수 있다. 개수 제한은 규칙으로 걸 수 없어 신뢰하는 기기로 한정한다. 해제는 `peers` 항목 삭제로 즉시 차단된다(4.7).
3. **UID가 바뀌면**(앱 데이터 삭제 등) 옛 UID가 주인인 기기 노드는 새 UID로 인수할 수 없다. 기기 ID도 같이 새로 만들어지므로(프로토콜 1.2, 4.2) 정상 흐름에서는 문제가 아니며 "다시 페어링"으로 해결한다(6.2).
4. **사용량 카운터는 앱 로직이다.** 규칙은 음수 금지, 한 번에 늘어나는 양 상한(파일 2,200,000,000 = 2 GB x 1.1), 월 키 형식만 검사한다. 로그인한 누구나 `usage/{월}/file|small`을 바꿀 수 있어 **조작 가능**하다(앱 우회, 6.5 마지막 항목과 같은 범위 밖).
5. **프로토콜 6.5의 "반환(음수 증가)"과 6.7의 "사용량 노드는 숫자 증가만 허용"이 충돌**한다. 이 초안은 반환을 허용하기 위해 "감소 허용, 0 미만 금지"로 구현했다. `docs/OPEN_QUESTIONS_SPEC.md` 5번.
6. **숫자 타입**: DB의 크기 필드(`total_size` 등)는 JSON 숫자(2^53 미만)로 둔다. 프레임 JSON의 uint64 십진 문자열 규칙(1.6)은 DB 노드에 적용하지 않는다(규칙이 문자열을 숫자로 비교할 수 없기 때문). 프로토콜 6.3에 명시했다.
7. `auth.provider === 'anonymous'` 같은 익명 한정 검사는 넣지 않았다(다른 로그인 방식을 쓰지 않으므로 실익이 작고 표기가 버전마다 다를 수 있다 **[검증 필요]**).

## 4. 에뮬레이터 시험 시나리오 (앞으로 할 시험, 실행 안 함)

도구(예정): Firebase Local Emulator Suite의 `database`·`auth` 에뮬레이터 + `@firebase/rules-unit-testing`. 시험 파일은 `firebase/tests/`에 둘 예정(아직 없음). 아래 "허용/거부"는 기대 결과다.

환경 가정: 사용자 A(uid=uA, 기기 `dA`), B(uid=uB, 기기 `dB`), 제3자 X(uid=uX). A·B는 서로 `peers`에 등록됨.

**기본·목록**
1. 로그인 안 한 클라이언트가 `/v1/devices/dA/presence`를 읽는다 -> 거부.
2. A가 `/v1/devices` 전체를 읽는다 -> 거부(목록 조회 금지). `/v1`, 루트도 거부.
3. A가 `/v1/projects`를 읽고 쓴다 -> 둘 다 거부.

**presence·peers**
4. A가 `dA/presence`를 `{online:true,last_seen:<서버시각>,relay_uid:uA}`로 만든다 -> 허용.
5. X가 같은 경로를 `relay_uid:uX`로 덮어쓴다(주인 가로채기) -> 거부. X가 `relay_uid:uA`를 써도 거부(자기 UID와 불일치).
6. A가 presence에 `extra` 필드를 넣는다 -> 거부. `online`에 문자열 -> 거부.
7. B가 `dA/presence`를 읽는다: A의 `peers`에 uB가 있으면 허용, 없으면 거부. X는 거부.
8. A가 `dA/peers/uB=true` 쓰기 -> 허용(presence가 있을 때). presence가 없는 기기의 peers 쓰기 -> 거부. 값이 `false`나 문자열 -> 거부. 17번째 UID 추가 -> 거부.
9. B가 `dA/peers/uX=true`를 쓴다 -> 거부.

**inbox**
10. B가 `dA/inbox/{푸시키}`에 올바른 `{from:dB,exp,ke:1,n:<16자>,ct:<문자열>}`을 만든다 -> 허용.
11. X가 `dA/inbox`에 쓴다(peers에 없음) -> 거부.
12. B가 `from:dX` 같이 **다른 기기 ID를 사칭**해 쓴다 -> 거부(`from` 기기의 주인이 아님).
13. B가 inbox 항목을 덮어쓰기 -> 거부(만들기만 허용). B가 항목을 지우기 -> 거부. A가 지우기 -> 허용.
14. B가 `dA/inbox`를 읽는다 -> 거부(주인만). A는 허용.
15. 잘못된 키(`abc`), `n` 길이 15, `ct` 90,001자, `ke:0`, 알 수 없는 필드 -> 각각 거부.
16. **UNPAIR 직후 차단**: A가 `dA/peers/uB`를 지운다 -> B의 inbox 쓰기가 즉시 거부되고, B의 `dA/presence` 읽기도 거부. (4.7 중계 차단 절차)

**transfers**
17. B(보내는 쪽)가 `transfers/{t}/meta`를 `{from:dB,to:dA,...}`로 만든다 -> 허용(dA의 peers에 uB 있음). `from`을 남의 기기로 -> 거부. `to` 기기의 peers에 없는 UID가 만들기 -> 거부.
18. meta에 `total_size:2000000001`, `chunk_size:1048520`(중계 한도 초과), `chunk_count:4194305` -> 각각 거부. 이름 필드(`name` 등) 추가 -> 거부.
19. 보내는 쪽 B가 `chunks/0_0`을 올린다(`salt` 24자, `ct` 문자열) -> 허용. meta가 없는 transfer에 올리기 -> 거부. `salt` 23자, `ct` 1,000,001자, 키 `0-0` -> 거부.
20. **보내는 쪽 B가 `chunks`를 읽는다 -> 거부**(6.4: 보내는 쪽은 `ack`·inbox만 listen). `transfers/{t}` 상위 읽기 -> 거부. 받는 쪽 A는 `chunks/0_0` 읽기 -> 허용.
21. 받는 쪽 A가 `chunks/0_0`을 지운다 -> 허용. 보내는 쪽 B가 자기 청크를 지운다 -> 허용. 제3자 X -> 거부. A가 청크를 **덮어쓰기** -> 거부(받는 쪽은 지우기만).
22. 보내는 쪽 B가 `avail/0`을 갱신 -> 허용, A가 `avail/0` 쓰기 -> 거부. A가 `avail`을 읽기 -> 허용, B가 읽기 -> 거부.
23. 받는 쪽 A가 `ack/0={through:3}` -> 허용, `through:-1` -> 허용, `through:-2` -> 거부. B가 `ack` 쓰기 -> 거부, B가 `ack` 읽기 -> 허용.
24. 받는 쪽 A가 `transfers/{t}` 전체를 지운다 -> 허용(6.4 6번). 보내는 쪽 B가 `transfers/{t}` 전체를 지운다 -> 거부. B가 `meta`를 지운다 -> 거부(meta 삭제는 받는 쪽만).
25. 같은 `transfer_id`로 meta를 두 번째 만들기(덮어쓰기) -> 거부.

**usage**
26. 로그인한 사용자가 `usage/2026-12/file/reserved_bytes`를 0에서 5,500,000으로 올린다 -> 허용. 한 번에 +2,200,000,001 -> 거부. 값을 음수로 -> 거부. 이전보다 작게(반환) -> 허용(OPEN_QUESTIONS_SPEC 5번이 정해지면 바뀔 수 있음).
27. 월 키 `2026-13`, `26-12` -> 거부. 알 수 없는 필드 -> 거부.
28. `usage/2026-12/devices/dA`는 A만 쓴다 -> B가 쓰면 거부.
29. 로그인 안 한 클라이언트가 usage를 읽는다 -> 거부.

**로그인·UID 변경**
30. 같은 기기 ID로 새 UID(uA2)가 `dA/presence`를 쓴다(옛 주인 uA가 있음) -> 거부. 이 경우 앱은 "다시 페어링"을 안내해야 한다(6.2).
31. A가 `dA/presence`를 지운다 -> 허용. 그 뒤 `peers`/`inbox`는 주인 판정이 불가능해 주인도 못 쓴다 -> 다시 presence부터 만들어야 함(앱 시작 절차에 반영).

**에뮬레이터 실행 절차(예정, 실행하지 않음)**
- `firebase.json`의 `database.rules`가 `firebase/database.rules.json`을 가리키게 하고 `firebase emulators:start --only database,auth`로 띄운 뒤 `@firebase/rules-unit-testing`의 `initializeTestEnvironment`로 위 시나리오를 자동화한다. 명령·옵션은 도구 버전에 따라 다르다 **[검증 필요]**.
- 규칙을 바꾸면 이 시나리오 전체를 다시 통과시킨 뒤에만 콘솔에 게시한다.
