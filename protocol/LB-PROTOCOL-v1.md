# LB Protocol v1 (LinkBridge 통신 규격)

- 문서 상태: 초안 3 (제작 부서 작성, 6부서 검토 + 테스터·오류·연구개발 3부서 검토 결과 반영). 확정 결정의 출처는 `docs/STATE.md`와 `docs/기획서-v1.1.md`.
- 표기: **[검증 필요]** = 구현 전 공식 문서나 실제 기기로 확인해야 하는 기술 사실. 단정하지 않는다. **(초기값)** = 실측 전 임시 수치, 실측 후 바꿀 수 있다.
- 이 문서의 수치(크기, 시간, 한도)는 "v1 기본값"이다. 실측 후 바꿀 수 있으나 바꾸면 버전 규칙(8장)을 따른다.
- 대상 기기: 갤럭시(Kotlin 앱, minSdk 29 가정), 맥북·Windows 노트북(공용 Tauri 앱). 다른 기기는 범위 밖.
- **단위 규칙**: `KiB/MiB/GiB` = 2의 거듭제곱(1 MiB = 1,048,576 바이트). `KB/MB/GB` = 십진(1 GB = 1,000,000,000 바이트). 중계 한도와 1회 한도는 **십진**으로 정한다(월 9 GB = 9,000,000,000 바이트, 1회 2 GB = 2,000,000,000 바이트). 이전 초안의 9663676416(= 9 GiB, 십진 약 9.66 GB)은 폐기한다.
- 구현 구조: 이 규격의 파서·직렬화·SAS/HMAC·페어링 상태기계·재개 비트맵·사용량 계산·파일명 검증은 플랫폼 무관 Rust 크레이트 `lb-core`에 둔다(기획서 부록 C). 테스트 벡터(부록 C)는 Rust와 Android JVM 단위 테스트가 공유한다.

---

## 1. 프레임 구조

### 1.1 기본 원칙
1. 모든 통신은 "프레임" 단위다. 한 프레임 = 고정 헤더 + 본문(payload).
2. **제어 프레임**(본문이 UTF-8 JSON)과 **데이터 프레임**(본문이 파일 바이너리 조각)을 분리한다. 같은 연결에서 섞어 보내지만 헤더의 `채널` 비트로 구분한다.
3. 바이트 순서는 빅엔디언(네트워크 순서).
4. 직접 연결(TCP+TLS)에서는 이 프레임을 그대로 쓴다. 중계(Firebase)에서는 같은 프레임을 AES-256-GCM으로 암호화하고 Base64로 감싸 저장한다(6장).

### 1.2 고정 헤더 (34바이트)

| 오프셋 | 크기 | 필드 | 설명 |
|---|---|---|---|
| 0 | 2 | magic | 고정 `0x4C 0x42` ("LB"). 다르면 연결 즉시 종료 |
| 2 | 1 | version | 프로토콜 주 버전. v1 = `0x01` |
| 3 | 1 | flags | 비트0: 채널(0=제어 JSON, 1=데이터 바이너리). 비트1: 응답 프레임. **비트2~7: 예약(0)** (이전 초안의 "마지막 조각" 비트는 쓰지 않고 예약으로 돌린다) |
| 4 | 2 | msg_type | 메시지 유형 번호(2.1 표) |
| 6 | 16 | sender_id | 발신 기기 ID (UUID v4 원시 16바이트) |
| 22 | 8 | request_id | 프레임 ID (uint64). **프레임마다 유일**(아래) |
| 30 | 4 | length | 본문 길이(바이트, uint32). 데이터 프레임이면 앞머리(1.5)를 포함한 본문 전체 길이 |
| 34 | length | payload | 제어=JSON(UTF-8), 데이터=바이너리 |

**request_id 규칙**
- 보내는 모든 프레임(요청, 응답, 데이터 포함)은 **새 request_id**를 쓴다. 응답이 요청의 id를 되돌려주지 않는다. 응답은 flags의 응답 비트를 켜고 JSON 필드 `in_reply_to`(요청의 request_id, 문자열)로 대상을 가리킨다.
- request_id는 기기가 가진 **영속 단조 카운터**다(직접·중계 공통). 앱이 디스크에 저장하며, 크래시 후에도 줄어들지 않도록 "1000개 앞까지 미리 예약해 저장"하는 방식을 쓴다(재시작하면 예약분 뒤부터 사용, 건너뜀은 허용).
- **백업 복원·기기 복제 대책(확정: 복원 시 재페어링 강제)**: 개인키·RELAY_KEY·request_id 카운터는 **같은 보안 저장소 묶음**에 두고 OS 백업·클라우드 동기화에서 제외한다. 앱이 시작할 때 (a) 이 묶음이 없는데 페어링 기록만 남아 있거나(백업 복원), (b) 카운터가 저장해 둔 "예약 상한"보다 작게 되돌려져 있으면(롤백·복제 의심) **모든 페어링과 RELAY_KEY를 폐기하고 재페어링을 요구**한다. 기기 epoch 필드는 두지 않는다(가장 단순한 방법으로 확정). 앱을 재설치하면 새 `device_id`가 생기므로 역시 재페어링한다. AES-GCM nonce의 유일성은 이 카운터에 의존하지 않는다(6.7: 제어 프레임은 무작위 nonce, 청크는 전송 시도마다 새 salt).
- 받는 쪽은 **직접 경로에서만** `sender_id`별로 마지막 처리 request_id를 저장하고 **그보다 큰 것만** 처리한다. 같거나 작으면 `ERR_REQUEST_ID_REUSED`(1007)로 폐기한다(청크 재전송도 새 request_id로 보내므로 이 검사를 그대로 통과한다). **중계 경로는 request_id만으로 판정하지 않는다**: inbox 항목의 `ke`(key_epoch)와 request_id의 쌍 `(ke, request_id)`을 사전식으로 비교해 마지막 처리값보다 큰 것만 처리한다(6.7). 재페어링으로 key_epoch가 올라가면 카운터가 처음부터 시작해도 정상이다.
- **전송 묶음은 request_id가 아니라 `transfer_id`로만 식별**한다.

### 1.3 크기 제한

| 항목 | v1 제한 | 비고 |
|---|---|---|
| 제어 프레임 본문(JSON) | 최대 64 KiB (65,536 바이트) | 초과 시 `ERR_FRAME_TOO_LARGE` 후 연결 종료 |
| 데이터 프레임 **본문 전체**(앞머리 56바이트 포함) | 최대 1 MiB (1,048,576 바이트) | 따라서 청크 데이터 최대 = 1,048,576 - 56 = **1,048,520 바이트** |
| 인증 전 프레임 본문 | 최대 16 KiB (16,384) | 1.4 |
| 클립보드 텍스트 | 최대 32 KiB 직접 포함, 초과분은 파일 전송으로 | 제어 프레임 한도 안에서 |
| 알림 본문 | 최대 4 KiB | 초과분 잘라냄 |
| 한 번에 열 수 있는 전송 수 | 기본 4개 동시 | 협상 가능(DEVICE_INFO) |
| 한 FILE_OFFER의 파일 수 | 최대 200개 | 제어 한도 64 KiB 안에 들어야 함. 넘으면 나눠 보냄 |
| 중계 1회 전송 | 최대 2 GB (십진 2,000,000,000 바이트) | 6장 |
| 한 파일의 chunk_count | 최대 4,194,304 (2^22) | 넘으면 `ERR_INCONSISTENT_OFFER`(3011). 재개 비트맵·구간 계산의 상한(5.6) |
| 재개 `have` 구간 수 | 메시지 전체에서 최대 2,000개 | 넘으면 `have_bitmap` 사용(5.6). 수신 쪽은 초과분을 `ERR_MALFORMED`로 거부 |
| 같은 Wi-Fi 직접 전송 | 프로토콜상 한도 없음 (uint64 필드). 앱 한도는 미확정 | 기획서 미확정 항목 |

### 1.4 수신 측 검사 순서 (모든 연결 공통)
수신 측은 반드시 다음 순서로 처리한다. 앞 단계에서 실패하면 뒤 단계는 하지 않는다.

1. **헤더 읽기**(읽기 타임아웃 적용, 아래). 헤더가 34바이트 다 오기 전이라도 **처음 2바이트(magic)가 도착하는 대로 즉시 확인**한다.
2. magic이 `0x4C 0x42`가 아니면(첫 바이트만 받았더라도 첫 바이트가 `0x4C`가 아니면 그 즉시) 34바이트를 기다리지 않고 1001로 연결을 종료한다(인증 전 슬로우로리스 방어). version이 자기 지원 범위 밖이면 1002.
3. **length 검사(본문을 읽기 전에)**: 채널별 한도(1.3)와, 연결이 인증 전이면 인증 전 한도(16 KiB)를 모두 만족해야 한다. 위반 시 본문을 읽지 말고 1003을 보내고 연결을 닫는다.
4. 인증 전이면 `msg_type`이 허용 목록(아래)에 있는지 확인. 아니면 1009.
5. 본문 읽기(타임아웃 적용) -> 파싱 -> request_id 검사 -> 필드 검사 -> 처리.

**인증 전 연결 정의와 허용 유형(화이트리스트)**
| 연결 | 상태 | 허용 msg_type |
|---|---|---|
| ALPN `lb-pair/1` (페어링 연결) | 페어링 완료 전 | PAIR_REQUEST, PAIR_ACCEPT, PAIR_REJECT, PAIR_REVEAL, PAIR_CONFIRM, ERROR, BYE |
| ALPN `lb-pair/1` | 양쪽 PAIR_CONFIRM 검증 완료 후 | 위 + RELAY_KEY |
| ALPN `lb/1` (평상시 연결) | TLS 지문 고정 통과, **아직 아무 프레임도 오가지 않은 첫 프레임** | DEVICE_INFO, ERROR, BYE, **UNPAIR(첫 프레임일 때만, 4.7)** |
| ALPN `lb/1` | 첫 프레임 처리 후 DEVICE_INFO 교환 전 | DEVICE_INFO, ERROR, BYE (UNPAIR 불가) |
| ALPN `lb/1` | DEVICE_INFO 교환 후 | 협상된 `features`에 해당하는 모든 유형(UNPAIR 포함) |

- 위 표에 없는 유형은 `ERR_PRE_AUTH_TYPE`(1009, 치명) 후 종료. `lb-pair/1` 연결에서 FILE/CLIPBOARD/EXT 등은 절대 처리하지 않는다.
- `lb/1` 연결에서 TLS 지문이 고정 목록에 없으면 핸드셰이크 직후 종료한다(프레임을 읽지 않는다). 단 **폐기 목록에 있고 UNPAIR가 보류 중인 지문**은 핸드셰이크를 받아 **`lb/1` 첫 프레임으로 UNPAIR 1건만** 보내고 닫는다(4.7). 받는 쪽(해제당한 기기)은 서버 인증서가 고정 목록에 있으므로 이 UNPAIR를 인증된 것으로 취급하되, 위 표처럼 **첫 프레임일 때만** DEVICE_INFO 전에 UNPAIR를 허용한다.

**읽기 타임아웃과 슬로우로리스 방어 (초기값)**
| 항목 | 값 |
|---|---|
| TLS 핸드셰이크 완료 제한 | 10초 |
| 인증 전: 헤더 34바이트를 다 받는 제한 | 5초 |
| 인증 전: 헤더 수신 후 본문을 다 받는 제한 | 10초 |
| 인증 전: 프레임 없이 유휴 | 30초 |
| 인증 전 동시 연결 수 | 페어링 연결 1개(4.3), `lb/1` 핸드셰이크 중 연결 최대 4개 |
| 인증 후: 프레임 헤더 수신 후 본문 완료 제한 | 30초 (큰 데이터 프레임도 같음. 최소 속도가 이보다 느리면 연결 끊김으로 처리) |

시간 제한을 넘으면 `ERR_TIMEOUT`(1010) 후 종료(보낼 수 없으면 그냥 종료).

### 1.5 데이터 프레임 본문 구조
데이터 프레임(FILE_DATA)의 본문은 다음 순서다. 앞머리 56바이트 + 데이터.

| 크기 | 필드 | 설명 |
|---|---|---|
| 16 | transfer_id | 전송 ID (UUID 16바이트). FILE_OFFER에서 정함 |
| 4 | file_index | 이 청크가 속한 파일 번호(uint32, FILE_OFFER의 files 순서) |
| 4 | chunk_index | 파일 내 청크 번호(0부터, uint32) |
| 32 | chunk_sha256 | 이 청크 데이터의 SHA-256. **직접 경로에서는 전부 0이면 "생략"**(TLS가 무결성 보장, 5.3). 중계에서는 필수 |
| 나머지 | data | 파일 바이트. 최대 1,048,520 |

- 길이가 56 미만이면 `ERR_MALFORMED`.

### 1.6 64비트 정수와 JSON 규칙
- **uint64 필드 목록**: 헤더 `request_id`; JSON의 `in_reply_to`, `total_size`, `files[].size`, `files[].mtime`, `bytes_done`, `bytes_total`, `speed_bps`, `saved_size`, `remaining_bytes`, `used_bytes`, `limit_bytes`, `up_bytes`, `down_bytes`, 그리고 TRANSFER_STATUS/ERROR `details`의 바이트 수 필드.
- **JSON에서 위 uint64 필드는 십진 문자열로 쓴다**(예: `"size": "2147483648"`). 자바스크립트·일부 JSON 라이브러리가 2^53 넘는 정수를 잃기 때문이다. 받는 쪽은 숫자로 들어오면 `ERR_MALFORMED`. **문자열은 정규형만 허용**한다: 0-9 ASCII 숫자로만 이루어지고, `"0"` 외에는 **선행 0 금지**(`"01"`, `"+1"`, 공백 포함, 16진, 빈 문자열, 음수, 2^64 이상은 모두 `ERR_MALFORMED`). 헤더의 request_id는 바이너리 uint64라 해당 없음.
- 그 외 정수(`ts`, `exp`, `reset_at`, `chunk_index`, `file_index`, 개수 등)는 2^53 미만이므로 JSON 숫자로 쓴다. `ts`와 `reset_at`은 에포크 **밀리초**, QR의 `exp`는 에포크 **초**.
- 본문은 JSON 객체 하나. 필드 이름은 소문자 스네이크 케이스. 모르는 필드는 **무시**한다(확장 호환, 8장). 같은 키가 두 번 나오면 `ERR_MALFORMED`.
- 모든 제어 메시지는 공통 필드 `ts`(발신 시각)를 가질 수 있다. 보안 판단(재전송 방지)에는 쓰지 않고 `request_id`를 쓴다.
- **시계 오차 허용 ±60초**: `ts`(알림 등 TTL 판단용)와 QR `exp`는 ±60초의 오차를 허용해 판정한다. 중계에서 시간 기준이 필요한 월 경계는 Firebase 서버 시각(`serverTimeOffset`)을 쓴다(6.5).

```json
{
  "ts": 1765000000000,
  "name": "내 맥북",
  "platform": "macos"
}
```

---

## 2. 메시지 유형

### 2.1 유형 번호와 요약

번호 대역: 0x00xx 연결·공통, 0x01xx 페어링, 0x02xx 파일, 0x03xx 클립보드·이어하기, 0x04xx 알림·전화·문자, 0x05xx 화면 공유, 0x0Fxx 확장/오류. 응답은 `flags`의 응답 비트와 `in_reply_to`로 답한다.

| 번호 | 유형 | 채널 | 방향 | 한 줄 설명 |
|---|---|---|---|---|
| 0x0001 | PING | 제어 | 양방향 | 살아있는지 확인 |
| 0x0002 | PONG | 제어 | 양방향 | PING 응답 |
| 0x0003 | DEVICE_INFO | 제어 | 양방향 | 기기 정보·지원 기능 교환 (`lb/1` 연결 직후) |
| 0x0004 | ERROR | 제어 | 양방향 | 오류 통보(7장) |
| 0x0005 | BYE | 제어 | 양방향 | 정상 종료 예고 |
| 0x0101 | PAIR_REQUEST | 제어 | 새 기기 -> 기존 기기 | 페어링 요청 |
| 0x0102 | PAIR_ACCEPT | 제어 | 기존 기기 -> 새 기기 | 페어링 수락 |
| 0x0103 | PAIR_REJECT | 제어 | 기존 기기 -> 새 기기 | 페어링 거절 |
| 0x0104 | PAIR_CONFIRM | 제어 | 양방향 | SAS 대조 결과 + 서명 |
| 0x0105 | UNPAIR | 제어 | 양방향 | 페어링 해제 |
| 0x0106 | RELAY_KEY | 제어 | 한쪽 -> 상대(응답 있음) | 중계 종단 암호화 키 전달(4.8) |
| 0x0107 | PAIR_REVEAL | 제어 | 양방향 | nonce 공개(새 기기: nonce_a + 코드 증거, 기존 기기: nonce_b). 4.4 |
| 0x0201 | FILE_OFFER | 제어 | 보내는 -> 받는 | 파일 전송 제안 |
| 0x0202 | FILE_ACCEPT | 제어 | 받는 -> 보내는 | 제안 수락(재개 위치 포함) |
| 0x0203 | FILE_DATA | 데이터 | 보내는 -> 받는 | 파일 조각 |
| 0x0204 | CHUNK_ACK | 제어 | 받는 -> 보내는 | 조각 받음 확인(직접: 청크별 가능, 중계: 누적) |
| 0x0205 | TRANSFER_COMPLETE | 제어 | 받는 -> 보내는 | 파일(또는 전체) 검증 완료 |
| 0x0206 | TRANSFER_CANCEL | 제어 | 양방향 | 취소 |
| 0x0207 | TRANSFER_PAUSE | 제어 | 양방향 | 일시정지 |
| 0x0208 | TRANSFER_RESUME | 제어 | 양방향 | 재개(5.6) |
| 0x0209 | TRANSFER_STATUS | 제어 | 양방향 | 진행률 보고(11.2) |
| 0x020A | FILE_END | 제어 | 보내는 -> 받는 | 파일의 마지막 청크 후 전체 SHA-256 전달(5.3) |
| 0x0301 | CLIPBOARD_UPDATE | 제어 | 양방향 | 클립보드 내용 전달 |
| 0x0302 | PAGE_HANDOFF | 제어 | 양방향 | 열린 페이지(URL) 이어하기 (직접만) |
| 0x0303 | PAGE_HANDOFF_ACK | 제어 | 받는 -> 보내는 | 이어하기 표시 결과(선택) |
| 0x0401 | NOTIFICATION | 제어 | 폰 -> 노트북 | 알림 전달 |
| 0x0402 | NOTIFICATION_DISMISS | 제어 | 양방향 | 알림 닫기 동기화 |
| 0x0403 | NOTIFICATION_REPLY | 제어 | 노트북 -> 폰 | 알림 답장 |
| 0x0410 | CALL_STATE | 제어 | 폰 -> 노트북 | 전화 수신/상태 알림 (직접만) |
| 0x0411 | CALL_ACTION | 제어 | 노트북 -> 폰 | 받기/거절/끊기 (직접만) |
| 0x0412 | CALL_DIAL | 제어 | 노트북 -> 폰 | 맥에서 걸기(폰이 발신) (직접만) |
| 0x0420 | SMS_LIST_REQUEST | 제어 | 노트북 -> 폰 | 대화 목록 요청 |
| 0x0421 | SMS_LIST | 제어 | 폰 -> 노트북 | 대화 목록 응답 |
| 0x0422 | SMS_NEW | 제어 | 폰 -> 노트북 | 새 문자 수신 알림 |
| 0x0423 | SMS_SEND | 제어 | 노트북 -> 폰 | 문자 보내기/답장 |
| 0x0424 | SMS_SEND_RESULT | 제어 | 폰 -> 노트북 | 보내기 결과 |
| 0x0501 | SCREEN_START_REQUEST | 제어 | 노트북 -> 폰 | 화면 공유 시작 요청 |
| 0x0502 | SCREEN_START_ACCEPT | 제어 | 폰 -> 노트북 | 시작 수락(스트림 정보) |
| 0x0503 | SCREEN_STOP | 제어 | 양방향 | 화면 공유 종료 |
| 0x0504 | SCREEN_STATUS | 제어 | 폰 -> 노트북 | 해상도·프레임 상태 |
| 0x0505 | SCREEN_DATA | 데이터 | 폰 -> 노트북 | 영상 조각 (제안, 2.7) |
| 0x0F01 | EXT_MESSAGE | 제어 | 양방향 | 확장(플러그인) 메시지(9장) |

### 2.1.1 응답 프레임과 `in_reply_to`

- 응답 비트(flags 비트1)가 켜진 프레임은 JSON 필드 `in_reply_to`(요청의 request_id, uint64 십진 문자열)를 **반드시** 가진다. 없으면 `ERR_MISSING_FIELD`(1006).
- **응답 비트와 `in_reply_to`가 필수인 대상은 다음으로 한정**한다: **PONG**(PING에 대한 응답), **RELAY_KEY 응답**(`ok`), **UNPAIR 응답 = ACK**(4.7), **ERROR**(요청에 대한 오류일 때; 대상 요청이 없으면 `"0"`).
- 그 밖의 메시지(FILE_ACCEPT, CHUNK_ACK, TRANSFER_* 등)는 `transfer_id`·`file_index` 같은 자기 상관 필드로 대응하며 응답 비트를 쓰지 않는다(쓰더라도 `in_reply_to`가 필요 없다).
- 응답 프레임도 **새 request_id**를 쓴다(1.2). `in_reply_to`가 가리키는 요청을 보낸 적이 없으면 호출 측이 폐기한다.

### 2.2 연결·공통

**PING / PONG**
| 필드 | 형식 | 설명 |
|---|---|---|
| nonce | 문자열(16자 이내) | PING이 정한 값. PONG이 그대로 반환 |

- 직접 연결: 화면 켜짐·충전 중 등 평상시 15초마다 PING, 응답이 45초 없으면 연결 끊김으로 판단(초기값). **화면 꺼짐/Doze 상태의 폰은 PING 간격을 60초 이상**으로 늘리고 끊김 판정도 비례해 늘린다(초기값, 11.5).
- 중계 경로: PING 대신 RTDB의 접속 표시(`presence`, 6.3)를 쓰므로 PING은 필요할 때만.

**DEVICE_INFO** (`lb/1` 연결·TLS 인증 직후 양쪽이 1회씩 보냄)
| 필드 | 형식 | 설명 |
|---|---|---|
| device_id | 문자열(UUID) | 기기 ID. 헤더 sender_id와 같아야 함 |
| name | 문자열 | 사용자가 보는 기기 이름 |
| platform | `android` / `macos` / `windows` | 기기 종류 |
| os_version | 문자열 | 참고용 |
| app_version | 문자열 | 앱 버전 |
| proto_min / proto_max | 정수 | 지원하는 프로토콜 주 버전 범위. **협상 기준**(8장) |
| session_nonce | 문자열(Base64, 16바이트) | 이 연결에서 발신 기기가 새로 만든 난수. 같은 기기의 중복 연결 구분·로그 상관(해시 앞 8자만 기록)에 사용. 필수 |
| features | 문자열 배열 | 지원 기능 목록(아래) |
| max_parallel_transfers | 정수 | 동시 전송 수 |
| chunk_size_max | 정수 | 받을 수 있는 최대 청크 크기(최대 1,048,520) |
| relay_enabled | 불리언 | 중계 경로 사용 가능 여부 |
| mode | `mac_only` / `all_devices` | 앱 모드 이름(STATE: 모드 이름으로만 구분) |

`features` 값: `file`, `file_resume`, `clipboard`, `page_handoff`, `notification`, `notification_reply`, `call`, `sms`, `screen_view`, `photo_sync`, `ext`.
상대와 겹치는 기능만 사용한다. 경로(직접/중계)에 따라 쓸 수 없는 기능은 6.6 표를 따른다.

```json
{
  "device_id": "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b",
  "name": "갤럭시",
  "platform": "android",
  "app_version": "0.1.0",
  "proto_min": 1,
  "proto_max": 1,
  "session_nonce": "q83vF2kQ0m1x9Zs7bT4Wdg==",
  "features": ["file", "file_resume", "clipboard", "notification", "sms", "call", "screen_view"],
  "max_parallel_transfers": 4,
  "chunk_size_max": 1048520,
  "relay_enabled": true,
  "mode": "all_devices"
}
```

**ERROR**
| 필드 | 형식 | 설명 |
|---|---|---|
| code | 정수 | 7장 오류 코드 |
| name | 문자열 | 코드 이름(예: `ERR_AUTH_FAILED`) |
| message | 문자열 | 사람이 읽는 설명(민감정보 금지, 10장). 사용자 화면 문구는 부록 D가 따로 정함 |
| in_reply_to | 문자열(uint64) | 어느 요청에 대한 오류인지(없으면 `"0"`) |
| fatal | 불리언 | true면 보낸 쪽이 연결을 닫음 |
| details | 객체(선택) | 코드별 추가 정보. `ERR_RELAY_QUOTA`: `remaining_bytes`(문자열), `reset_at`(에포크 ms), `scope`(`file`/`small`). `ERR_TOO_MANY_TRANSFERS`: `retry_after_s` 등 |

**BYE**: `reason`(문자열, 선택). 보낸 뒤 연결을 닫는다.

### 2.3 페어링 (상세는 4장)

**PAIR_REQUEST** (새 기기 -> 기존 기기. `lb-pair/1` 연결의 첫 프레임)
| 필드 | 형식 | 설명 |
|---|---|---|
| device_id, name, platform | 문자열 | 새 기기 정보 |
| public_key | 문자열(Base64) | 새 기기의 공개키. **SPKI DER 바이트를 Base64**(4.2). **이 연결의 TLS 핸드셰이크에서 새 기기가 제시한 인증서의 공개키와 같아야 한다**(다르면 `ERR_AUTH_FAILED`, 4.2) |
| key_alg | 문자열 | 항상 `p256`. 다른 값이면 `ERR_MALFORMED` |
| relay_uid | 문자열 | 새 기기의 중계용 익명 로그인 UID(6.2). 중계를 쓰지 않으면 생략 |

**PAIR_ACCEPT** (기존 기기 -> 새 기기)
| 필드 | 형식 | 설명 |
|---|---|---|
| device_id, name, platform | 문자열 | 기존 기기 정보 |
| public_key, key_alg | 문자열 | 기존 기기 공개키(SPKI DER Base64), `p256`. **기존 기기가 TLS에서 제시한 인증서의 공개키와 같아야 한다**(다르면 새 기기가 연결을 끊는다) |
| commit_b | 문자열(Base64, 32바이트) | **nonce_b에 대한 커밋** `SHA-256(lp("LB-COMMIT-v1") \|\| lp(nonce_b) \|\| lp(spki_existing))`(4.4). nonce_b 자체는 이 메시지에 없다 |
| relay_uid | 문자열 | 기존 기기의 중계용 익명 로그인 UID(6.2). 없으면 생략 |

**PAIR_REVEAL** (0x0107, 양방향. 방향에 따라 내용이 다르며 방향에 맞지 않는 필드가 있으면 `ERR_MALFORMED`)
| 방향 | 필드 | 설명 |
|---|---|---|
| 새 기기 -> 기존 기기 | `nonce_a`(Base64, 16바이트), `pair_code_proof`(Base64, 32바이트) | PAIR_ACCEPT를 **받은 뒤에만** 보낸다. 코드 증거 계산은 4.3 |
| 기존 기기 -> 새 기기 | `nonce_b`(Base64, 16바이트) | 새 기기의 PAIR_REVEAL(nonce_a)을 받고 **코드 증거가 통과한 뒤에만** 보낸다. 새 기기는 `commit_b`와 대조한다(4.4) |

- **SAS(6자리 대조값)는 네트워크로 보내지 않는다.** 양쪽이 각자 계산해 화면에 띄우고 사람이 비교한다(4.4).

**PAIR_REJECT**: `reason`(문자열). **PAIR_CONFIRM**(양방향): `sas_ok`(불리언), `signature`(Base64, 4.4의 서명 바이트열에 대한 ECDSA P-256 서명, 64바이트 r||s). 양쪽이 모두 `sas_ok:true`와 올바른 서명을 보내야 페어링이 완료된다. `sas_ok:false`는 서명이 없어도 된다(즉시 중단). **UNPAIR**: `unpair_id`(UUID), `key_epoch`(정수, 이 해제가 가리키는 RELAY_KEY epoch), `reason`(선택); 응답(ACK)은 응답 비트 + `unpair_id`, `ok`, `in_reply_to`(4.7). 받은 기기는 상대의 공개키를 즉시 폐기하고 상세는 4.7을 따른다.

**RELAY_KEY**(4.8): `key_epoch`(정수, 첫 값 1), `relay_key`(Base64, 32바이트), 응답 프레임은 `ok`(불리언), `in_reply_to`. **기존 기기(페어링 모드를 켠 쪽)만 보낼 수 있다.** 페어링 완료 후 mTLS 연결 안에서만 보낸다.

### 2.4 파일 (상세는 5장)

**FILE_OFFER**
| 필드 | 형식 | 설명 |
|---|---|---|
| transfer_id | UUID 문자열 | 전송 ID. 보내는 기기가 생성 |
| files | 배열 | 파일 목록(아래 항목). 1~200개 |
| total_size | 문자열(uint64) | 전체 바이트(각 파일 size의 합) |
| chunk_size | 정수 | 청크 크기. 직접 기본 262144, 중계 기본 524288. 범위 5.2 |
| route | `direct` / `relay` | 현재 경로 |
| origin | `manual` / `photo_sync` / `clipboard_file` | 보낸 이유 |
| resume_token | 문자열 | 재개용 토큰(선택, 5.6) |

files 항목: `file_index`(정수, 0부터 순서대로), `name`(문자열, 5.7 검증), `size`(문자열 uint64), `sha256`(전체 파일 해시, hex 64자. **생략 가능**: 생략하면 `FILE_END`로 나중에 전달, 5.3), `mtime`(에포크 ms 문자열, 선택), `mime`(선택), `chunk_count`(정수. `size`가 0이면 0. **최대 4,194,304**, 넘으면 3011).
- 이전 초안의 `chunk_hashes` 배열은 삭제한다(청크 수만큼 해시를 offer에 넣으면 64 KiB를 넘는다. 청크 해시는 FILE_DATA 앞머리에 있다).

**FILE_ACCEPT**: `transfer_id`, `accept`(불리언), `have`(파일별 이미 가진 청크 범위: `[{ "file_index":0, "ranges":[[0,99]] }]`, 재개용), `have_bitmap`(구간이 너무 많은 파일용: `[{ "file_index":0, "bitmap":"<Base64>" }]`, 형식과 한도는 5.6 — TRANSFER_RESUME과 같다), `save_conflict`(`rename`/`overwrite`/`skip`), `reason`(거절 시), `error_code`(거절 시 7장 코드).
**FILE_DATA**: 바이너리(1.5).
**CHUNK_ACK**: `transfer_id`, `file_index`, `ok`(불리언), `ack_through`(그 파일에서 0번부터 **연속으로** 받은 마지막 chunk_index. 아직 하나도 없으면 -1), `chunk_index`(선택: 직접 경로에서 개별 확인 또는 `ok:false`인 청크 번호), `direct_window` 또는 `relay_window`(앞으로 받을 수 있는 청크 수. 직접은 직접 윈도우, 중계는 중계 윈도우를 뜻함, 5.2).
**FILE_END**: `transfer_id`, `file_index`, `sha256`(보내는 쪽이 스트리밍으로 계산한 전체 해시).
**TRANSFER_COMPLETE**: `transfer_id`, `file_index`, `sha256`(받은 쪽이 계산), `ok`, `saved_size`(문자열), `saved_name`(최종 저장 이름), `duplicate`(불리언, 5.4: 이미 같은 파일이 있어 저장 없이 끝났으면 true). 마지막 파일이 끝나면 `all_done: true`.
**TRANSFER_CANCEL**: `transfer_id`, `by`(`sender`/`receiver`/`user`), `reason`(선택), `delete_partial`(불리언). **TRANSFER_PAUSE**: `transfer_id`. **TRANSFER_RESUME**: 5.6. **TRANSFER_STATUS**: 11.2.

### 2.5 클립보드·이어하기

**CLIPBOARD_UPDATE**
| 필드 | 형식 | 설명 |
|---|---|---|
| clip_id | UUID | 항목 ID(중복·되돌림 방지) |
| kind | `text` / `url` / `file_ref` | 종류. 이미지·파일은 `file_ref`(FILE_OFFER 사용) |
| text | 문자열 | 최대 32 KiB |
| source | `auto` / `share_menu` / `quick_tile` | 갤럭시 발신은 공유 메뉴·빠른 설정 타일(수동), 맥 발신은 자동 |
| origin_device_id | UUID | 최초 복사 기기 |
| sensitive | 불리언 | 앱이 민감 가능성 있다고 표시한 경우 true(10.3) |

- 수신 기기는 같은 `clip_id`를 이미 처리했으면 무시(되돌림 루프 방지). 맥에서 받은 내용을 다시 폰으로 보내지 않는다.
- Android 백그라운드 클립보드 읽기 제한 때문에 갤럭시 -> 맥 자동 전송은 하지 않는다(STATE 확정). 근거: Android 10 이상 백그라운드 앱의 클립보드 접근 제한 **[검증 필요: 구체 버전과 One UI 동작]**.

**PAGE_HANDOFF**: `handoff_id`(UUID), `url`(문자열, 최대 4 KiB, http/https만), `title`(선택, 300자), `source`(`share_button`/`quick_tile`/`auto_accessibility`), `app`(선택). 맥에 도착하면 자동으로 열지 않고 사용자가 누르면 연다(미확정 -> 기획서 미확정 항목). 현재 열린 페이지 URL만 보내며 본문·쿠키·입력값은 보내지 않는다. **직접 경로 전용**: 중계로 요청되면 `ERR_ROUTE_NOT_ALLOWED`(6.6). **PAGE_HANDOFF_ACK**: `handoff_id`, `shown`(불리언).
- 기본 방식은 **공유 버튼 / 빠른 설정 타일**(사용자가 누름, `source`=`share_button`/`quick_tile`). 접근성 서비스로 URL을 자동으로 읽는 방식(`auto_accessibility`)은 **Chrome·삼성 인터넷 한정의 선택 기능**이며, 실험 결과 성공률이 낮으면 삭제한다(기획서 7.2 실험표 X6) **[검증 필요]**.

### 2.6 알림·전화·문자

**NOTIFICATION** (폰 -> 노트북)
| 필드 | 형식 | 설명 |
|---|---|---|
| notif_id | 문자열 | 폰이 정한 알림 키 |
| app_package | 문자열 | 앱 패키지명 |
| app_name | 문자열 | 앱 표시 이름 |
| title | 문자열 | 제목 (최대 200자) |
| text | 문자열 | 본문 (최대 4 KiB). 메신저 앱이면 비움 (아래 규칙) |
| redacted | `none` / `app_only` | `app_only` = 앱 이름만 보냄. 차단(blocked) 알림은 아예 보내지 않으므로 이 값은 없다 |
| can_reply | 불리언 | 알림 답장 가능 여부 |
| actions | 배열 | 필요 시 `{index,label}` |
| ts_posted | 정수 | 폰에서 알림이 뜬 시각(에포크 ms) |

- 인증번호(OTP)와 은행 알림은 **전송 자체를 하지 않는다**. 대신 폰이 로컬에서 "차단됨 N건"을 센다(11.4). 메신저 앱은 `app_only`로 앱 이름만 보낸다(STATE 확정). 구체 필터 규칙은 10.3.
- 중계 경로에서도 알림은 허용(STATE). **알림 메시지의 TTL은 5분**: 보낸 시각(`ts_posted`/inbox `exp`)부터 5분이 지나서 도착한 알림은 표시하지 않고 버린다(±60초 허용, 1.6).

**NOTIFICATION_DISMISS**: `notif_id`. **NOTIFICATION_REPLY**: `notif_id`, `action_index`(선택), `reply_text`(최대 4 KiB), 결과는 ERROR 또는 `ok` 응답. 답장은 해당 앱 알림에 "답장 동작"이 있을 때만 가능하다 **[검증 필요: RemoteInput 동작이 앱별로 다름]**.

**CALL_STATE** (폰 -> 노트북): `call_id`, `state`(`ringing`/`active`/`ended`/`missed`), `direction`(`in`/`out`), `number_display`(전화번호 또는 연락처 이름), `contact_name`(선택). **CALL_ACTION**: `call_id`, `action`(`answer`/`reject`/`hangup`). **CALL_DIAL**: `number`(문자열), 폰이 발신하며 **통화 음성은 폰에서 처리**한다(노트북으로 음성 전송 안 함, STATE 확정). 받기가 노트북 스피커로 연결된다는 뜻이 아니다. **전화 메시지 3종은 같은 Wi-Fi 직접 경로에서만 쓴다**(중계 지원 대상 제외로 확정, 6.6).
> 전화 상태 읽기·받기/거절 가능 여부는 Android 권한·API 제한에 달려 있다 **[검증 필요: READ_PHONE_STATE, ANSWER_PHONE_CALLS, 거절은 TelecomManager/역할 필요 여부]**.

**SMS_LIST_REQUEST**: `limit`, `before_ts`(선택). **SMS_LIST**: `threads` 배열(`thread_id`, `address`, `display_name`, `last_ts`, `snippet`, `unread`). **SMS_NEW**: `msg_id`, `thread_id`, `address`, `display_name`, `body`, `ts`. **SMS_SEND**: `client_msg_id`(UUID, 중복 발송 방지), `address`, `body`(최대 1000자, 길면 폰이 분할 **[검증 필요]**), `thread_id`(선택). **SMS_SEND_RESULT**: `client_msg_id`, `status`(`sent`/`failed`), `error`(선택).
- 문자는 SMS만. MMS, RCS는 1차 제외(기획서).
- 인증번호가 담긴 문자 본문은 `SMS_NEW`에서도 노트북으로 보내지 않는다(10.3).
- 문자 권한(SMS 읽기/보내기)은 Google Play 배포 정책상 제한이 있어 본인용 APK 직접 설치로만 쓴다(STATE 배포 결정과 일치) **[검증 필요: 최신 Play 정책]**.
- `SMS_LIST`가 64 KiB를 넘으면 `limit`을 줄여 여러 번 나눠 응답한다(대화 목록 1회 최대 50개, 초기값).

### 2.7 화면 공유(보기만, 같은 Wi-Fi만)

**SCREEN_START_REQUEST**: `session_id`(UUID), `max_width`, `max_fps`. **SCREEN_START_ACCEPT**: `session_id`, `accept`, `codec`(`h264` / `mjpeg`), `width`, `height`, `fps`, `stream`(영상 전달 방법. 기본: 같은 TLS 연결 위 `SCREEN_DATA` 프레임). **SCREEN_STOP**: `session_id`, `reason`. **SCREEN_STATUS**: `session_id`, `width`, `height`, `fps`, `bitrate`.
- **제안(초기값)**: 폰은 `MediaProjection`으로 화면을 캡처하고 **H.264**로 인코딩해 **720p, 15fps**에서 시작한다. 노트북 화면에서 디코딩은 WebView의 WebCodecs를 가정하나 맥(WKWebView)·Windows(WebView2)에서 지원이 불확실하므로 **[검증 필요]**, 불확실하면 **MJPEG**(프레임마다 JPEG)를 대안으로 쓴다. 코덱은 SCREEN_START_ACCEPT의 `codec`으로 정한다.
- `SCREEN_DATA`(0x0505, 데이터 채널): 본문 앞머리 `session_id`(16) + `frame_seq`(uint32) + `pts_ms`(uint32) + `keyframe`(1바이트) 뒤에 영상 바이트. 크기는 1.3의 데이터 한도를 따른다. 형식은 구현 실험 후 확정 **[검증 필요]**.
- 폰은 화면 캡처 때 Android 시스템의 권한 확인 창(사용자가 직접 허용)을 반드시 거친다 **[검증 필요: MediaProjection 동작]**.
- 보기만 가능. 노트북에서 폰을 조작하는 메시지는 정의하지 않는다(1차 제외).
- 중계 경로에서는 시작 요청을 `ERR_ROUTE_NOT_ALLOWED`로 거절한다.

### 2.8 확장 메시지
**EXT_MESSAGE**: 9장.

---

## 3. 기기 검색 (같은 Wi-Fi)

### 3.1 서비스 광고
| 항목 | 값 |
|---|---|
| 서비스 타입(Bonjour/mDNS) | `_linkbridge._tcp` |
| Android NSD 서비스 타입 | `_linkbridge._tcp.` (Android NsdManager는 끝에 점 필요 여부가 구현마다 다름 **[검증 필요]**) |
| 서비스 인스턴스 이름 | `LB-` + device_id 앞 8자 (충돌 시 시스템이 번호를 붙임) |
| 포트 | 앱이 정함. 기본 선호 47810, 사용 중이면 임의 포트. 실제 포트는 서비스 정보에 실림 |
| 같은 포트 | 평상시(`lb/1`)와 페어링(`lb-pair/1`)이 같은 포트를 쓰고 TLS **ALPN**으로 구분 |

### 3.2 TXT 레코드
TXT는 평문으로 같은 네트워크 누구나 읽는다. 민감정보를 넣지 않는다.

| 키 | 값 | 설명 |
|---|---|---|
| v | `1` | 프로토콜 주 버전 (proto_max) |
| id | device_id 앞 8자 | 목록 표시·중복 제거용. 전체 ID는 연결 후 인증 때 확인 |
| fp | 인증서 지문(SPKI DER SHA-256)의 앞 8~16자 hex | **표시·후보 찾기용일 뿐 보안 수단이 아니다**(앞 8~16자는 같은 망의 누구든 흉내 낼 수 있다). 페어링된 기기를 빨리 찾아 "먼저 인증을 시도해 볼 후보"를 고르는 용도이며, 신뢰 판단은 전체 지문(TLS 단계, QR의 `fp`)으로만 한다 |
| n | 기기 이름 | **UTF-8 기준 최대 32바이트**. 넘으면 **문자 경계에서** 자른다(멀티바이트 문자의 중간에서 자르지 않음. 마지막 문자가 32바이트에 걸치면 그 문자를 통째로 뺀다). 잘렸다고 표시하지 않음. 사용자가 광고를 끌 수 있음(옵션) |
| p | `android` / `macos` / `windows` | 기기 종류 |
| m | `pairing` / `ready` | 페어링 대기 중인지 |
| f | 기능 비트(16진수 문자열, 선택) | 아래 비트 정의 |

**`f` 비트 정의**(uint16을 소문자 hex로, 앞 0 생략 가능. 예: 파일+클립보드+알림 = `7`)
| 비트 | 기능 | 비트 | 기능 |
|---|---|---|---|
| 0 (0x0001) | file | 5 (0x0020) | screen_view |
| 1 (0x0002) | clipboard | 6 (0x0040) | page_handoff |
| 2 (0x0004) | notification | 7 (0x0080) | photo_sync |
| 3 (0x0008) | sms | 8 (0x0100) | relay_enabled |
| 4 (0x0010) | call | 9~15 | 예약(0) |

`f`는 힌트일 뿐이며 실제 기능은 DEVICE_INFO.features가 기준이다.

- TXT 값 한 개 최대 255바이트, 전체 권장 400바이트 이내(DNS-SD 규칙 **[검증 필요]**).
- `fp`로 지문이 일치하면 이미 페어링된 기기로 보고 바로 인증을 시도한다. 일치하지 않는 기기를 목록에 보여도 되지만 인증 전에는 아무것도 보내지 않는다.

### 3.3 검색 동작
- 앱이 켜져 있는 동안 광고와 탐색을 둘 다 한다. 백그라운드 상시 연결(STATE 확정)을 쓰는 안드로이드 앱은 포그라운드 서비스로 유지한다(끌 수 있음). **연결이 성립하면 mDNS 탐색은 멈추고**, 연결이 끊긴 뒤 다시 시작한다(11.5).
- 같은 Wi-Fi여도 공유기의 기기 간 격리(AP isolation)나 게스트망이면 검색이 안 될 수 있다. 이때 "공유기 격리 의심"으로 표시(11.1)하고 중계 경로를 쓸 수 있게 한다 **[검증 필요: 실제 환경 확인]**.
- IP가 바뀌면 서비스 정보를 다시 읽어 재연결한다. 저장된 마지막 IP로의 직접 시도는 보조 수단이다.
- 검색 보조(수동 입력): 기기 이름과 IP:포트를 직접 입력하는 화면을 둔다(검색 실패 대비). 이미 페어링된 기기는 저장된 지문으로 검증하고, 처음 페어링은 4.3의 수동 경로를 따른다.

**플랫폼별 필수 설정**(구현 단계에서 실제 필요 여부를 기기로 확인 **[검증 필요]**)
| 플랫폼 | 필요한 것 |
|---|---|
| Android | `WifiManager.MulticastLock` 획득(mDNS 수신 유지, 화면 꺼짐 시 해제 정책 확인). Android 13(API 33) 이상에서 `NEARBY_WIFI_DEVICES` 권한 요청(기능 스위치를 켤 때 해당 권한만 요청, 10.4). 그 외 `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE`, `INTERNET`, `ACCESS_NETWORK_STATE`. |
| macOS | Info.plist에 `NSLocalNetworkUsageDescription`(로컬 네트워크 사용 이유 문구)와 `NSBonjourServices`(`_linkbridge._tcp`). 첫 실행 때 시스템의 "로컬 네트워크 허용" 창이 뜬다. Tauri 번들에서 이 키를 넣는 방법은 구현 때 확인 **[검증 필요]**. |
| Windows | Windows Defender 방화벽에서 앱의 수신 연결·mDNS(UDP 5353) 허용 필요(처음 실행 때 "개인 네트워크 허용" 확인 창). 공용 네트워크로 분류된 Wi-Fi에서는 차단될 수 있음 -> 안내 문구 필요. Rust mDNS 라이브러리의 Windows 지원 **[검증 필요]**. |

---

## 4. 페어링과 인증

### 4.1 전체 흐름
```
[기존 기기: 맥]                          [새 기기: 갤럭시]
  '폰 연결' -> 페어링 모드 켬 -> QR(코드·전체 지문 포함) 표시
                                          QR 스캔 (또는 코드 직접 입력: 수동 경로)
                     <- TLS 1.3 연결, ALPN `lb-pair/1`, 양쪽 자체서명 인증서 ->
                                          PAIR_REQUEST (SPKI 공개키, relay_uid)   [공개키 == TLS 인증서 공개키 검사]
  PAIR_ACCEPT (공개키, commit_b = H(nonce_b, 공개키), relay_uid)
                                          PAIR_REVEAL (nonce_a, pair_code_proof)
  코드 증거 확인(여기서 코드 1회용 소진) -> PAIR_REVEAL (nonce_b)
                                          commit_b와 대조
  양쪽이 각자 SAS 6자리를 계산해 화면에 표시(TLS exporter 포함) -> 사람이 같은지 확인 (네트워크로 보내지 않음)
  PAIR_CONFIRM(sas_ok, 서명) <------------> PAIR_CONFIRM(sas_ok, 서명)   [서명은 한 곳에서 검증 -> Verified]
  공개키 고정 저장 <-------------------------> 공개키 고정 저장
  (같은 연결 안에서) RELAY_KEY (4.8)
  이후부터는 ALPN `lb/1` 연결에서 상대 지문을 반드시 검증
```

### 4.2 기기별 키쌍과 직렬화 (확정)
- **알고리즘은 ECDSA P-256 하나로 고정**한다(`key_alg` = `p256`). Ed25519는 쓰지 않는다.
- **TLS 인증서 키와 PAIR 서명 키는 같은 키**다. 앱은 설치 후 처음 실행할 때 기기마다 P-256 키쌍 하나를 만들고, 그 키로 **자체서명 X.509 인증서**를 만들어 TLS에 쓴다. 인증서 자체는 신뢰하지 않으며(만료·이름 무시) 키만 고정한다.
- **PAIR 공개키는 TLS 피어 인증서의 공개키와 같아야 한다**: `PAIR_REQUEST.public_key`는 그 연결에서 새 기기가 TLS로 제시한 인증서의 SPKI와, `PAIR_ACCEPT.public_key`는 기존 기기가 제시한 인증서의 SPKI와 **바이트 단위로 같아야** 한다. 다르면 `ERR_AUTH_FAILED`(2001)로 거부하고 연결을 닫는다(코드 실패 횟수에는 세지 않는다). 그렇지 않으면 중간자가 TLS에서는 자기 키를, PAIR 메시지에서는 상대 키를 내세울 수 있다. 공개키는 P-256 SPKI 형식(DER 91바이트: 고정 접두 26바이트 + 비압축 점 `0x04`로 시작하는 65바이트)이 아니면 `ERR_MALFORMED`이며 빈 값은 거부한다.
- **공개키 직렬화는 SPKI DER**(SubjectPublicKeyInfo, 비압축 점). JSON에는 이 DER 바이트의 Base64(표준, 패딩 있음)로 넣는다.
- **인증서 지문(fingerprint) = SHA-256(공개키의 SPKI DER 바이트)**, 32바이트. 사람·QR·TXT에서는 hex 소문자로 표기. 인증서 전체의 해시가 아니다(인증서를 다시 만들어도 같은 키면 지문이 같다).
- **서명 형식**: ECDSA-P256-SHA256, 결과는 **64바이트 r||s(고정 길이)**. Android Keystore는 DER 서명을 주므로 변환 필요.
- **개인키 보관(현실적 표현)**:
  - Android: Android Keystore에 두며 **하드웨어(TEE/StrongBox) 보관이 가능한 경우 개인키가 기기 밖으로 나가지 않는다**. P-256 지원은 문서상 API 23 이상이라 minSdk 29에서 사용 가능 **[검증 필요: 실제 기기, Keystore 키로 TLS 1.3 클라이언트 인증이 되는지]**. 
  - 맥(Keychain)·Windows(자격 증명 관리자/DPAPI): 키를 **OS 보안 저장소에 저장**하지만, 해당 사용자 계정으로 실행되는 다른 프로그램이나 관리자 권한이 키를 꺼낼 가능성을 배제하지 못한다. **"기기 밖으로 나가지 않음"은 보장하지 않는다**(Android만 하드웨어 보관을 기대). rustls에서 Keychain 속 키로 서명하는 방법은 구현 때 확인 **[검증 필요]**, 어려우면 파일에 두되 OS 저장소의 키로 암호화한다.
- 기기 ID(device_id): 설치 때 만든 UUID v4. 인증서 지문과 함께 저장. 앱을 다시 설치하면 새 기기로 다시 페어링한다(1.2).

### 4.3 QR / 일회용 코드 / 수동 입력
- **첫 페어링은 같은 Wi-Fi에서만** 한다(기획서와 동일, 중계로 하는 최초 페어링은 v1 미지원). 페어링 연결은 사설 주소(10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, 169.254.0.0/16, IPv6 ULA/링크로컬)에서 온 것만 받는다.
- 페어링 모드는 사용자가 앱에서 직접 켜야 하며 **코드 사용 가능 시간은 120초**다(120초 후 코드 폐기·모드 종료). **앱이 종료되거나 화면에서 페어링 화면을 벗어나면 즉시 종료**(코드 폐기). 모드가 켜져 있는 동안 mDNS의 `m=pairing`을 광고한다. **120초는 코드가 쓰일 수 있는 시간**이다: 코드 증거가 120초 안에 통과했다면 이미 시작된 SAS 확인(4.4)은 모드 만료와 무관하게 **SAS 60초 구간이 끝날 때까지** 허용한다. 증거가 120초 뒤에 도착하면 거부(`ERR_PAIR_TIMEOUT`)한다.
- **동시 페어링 연결은 1개**: 이미 페어링 연결이 진행 중이면 다른 `lb-pair/1` 연결은 `ERR_PAIR_BUSY`(2009)로 즉시 끊는다.
- **코드 시도 5회 제한은 페어링 모드 전체의 전역 카운트**다(연결 하나당이 아님). 틀린 코드(pair_code_proof 불일치)가 모드 시작 후 누적 5번이 되면 페어링 모드 즉시 종료·코드 폐기. 연결을 새로 열어도 카운트는 초기화되지 않으며, **모드가 살아 있는 동안 '폰 연결'을 다시 눌러도 카운트·타이머는 초기화되지 않는다**(새 모드는 이전 모드가 끝난 뒤에만 시작할 수 있고 이때 새 코드가 만들어진다).
- **코드 1개당 SAS 확인 시도는 1회**: 코드 증거가 한 번 통과하면 그 코드는 폐기된다(1회용). 그 뒤 "달라요"·서명 오류·시간 초과·연결 끊김 등 어떤 실패든 **페어링 모드가 끝나고** 새로 시작하려면 새 코드가 필요하다.
- QR에 들어가는 내용(페어링 정보 JSON, Base64url로 인코딩):

```json
{
  "lb": 1,
  "id": "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b",
  "fp": "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
  "host": "192.168.0.12",
  "port": 47810,
  "code": "Q7K29XMD4P8RZT3V",
  "exp": 1765000120
}
```
  - **QR 경로가 주 경로다.** `fp`는 **전체 32바이트(hex 64자)**: 새 기기는 이 값으로 기존 기기의 TLS 인증서 지문을 **고정**해 연결한다(맞지 않으면 연결 종료). 이로써 QR 경로에서는 중간자가 끼어들 수 없다.
  - `code`는 **16자 일회용 난수(Crockford Base32, 80비트)**다. 화면에는 `Q7K2-9XMD-4P8R-ZT3V`처럼 **4-4-4-4**로 나눠 보여준다. 이전 초안의 10자(50비트)는 폐기한다.
  - **코드 정규화(입력 비교 전에 항상 적용)**: ① ASCII 소문자는 대문자로. ② 하이픈 `-`과 ASCII 공백을 제거. ③ Crockford 별칭: `O`->`0`, `I`와 `L`->`1`. ④ 그 결과가 Crockford Base32 알파벳(`0-9`와 `A-Z` 중 `I L O U` 제외)의 정확히 16자가 아니면 형식 오류. **ASCII가 아닌 문자는 하나라도 있으면 거부**한다(전각 문자, NBSP U+00A0, 결합 문자, `ſ` 같은 대문자 변환으로 ASCII가 되는 문자 포함 — 유니코드 대문자 변환을 쓰지 않는다). 형식 오류는 입력한 기기 안에서 끝나며(네트워크로 나가지 않음) 코드 실패 횟수에 세지 않는다.
  - `host`/`port`는 같은 Wi-Fi에서 직접 연결용 힌트. 검색(3장)으로 찾을 수도 있다. `exp`는 에포크 초(±60초 허용).
- **`pair_code_proof`** = HMAC-SHA-256(key = 정규화한 `code`의 ASCII 16바이트, data = 길이 접두 직렬화(아래) `lp("LB-PAIR-v1") || lp(device_id_new)(원시 16바이트) || lp(commit_b)(원시 32바이트) || lp(nonce_a)(원시 16바이트) || lp(spki_new) || lp(fp_existing)(32바이트) || lp(tls_exporter)(32바이트)`). 코드를 모르는 쪽은 만들 수 없다. 코드 자체는 네트워크에 보내지 않는다.
  - `fp_existing`은 새 기기가 **TLS에서 실제로 본** 기존 기기 지문, `tls_exporter`는 이 TLS 연결의 채널 바인딩 값(4.4). 증거가 **이 세션에 묶여 있어** 다른 연결로 옮겨 재사용할 수 없다.
  - **nonce_b 대신 `commit_b`를 쓴다**: 증거는 기존 기기의 nonce_b가 공개되기 **전에** 만들어져야 하므로(4.4 커밋-공개) nonce_b를 넣을 수 없다. `commit_b`는 기존 기기가 이 세션에서 정한 값이며 nonce_b와 1:1로 묶여 있어 같은 역할(세션 고유 챌린지)을 한다. 기존 기기의 `device_id`는 TLS 지문·SAS에 이미 묶이므로 증거에는 새 기기의 `device_id`를 넣는다.
  - **증거는 1회용**: 기존 기기는 증거가 통과하면 즉시 코드를 폐기한다. 같은 증거를 다시 보내도 받지 않는다.
- **길이 접두 직렬화(이 문서 전체 공통)**: 각 필드를 `uint32 빅엔디언 길이` + `바이트` 순서로 이어 붙인다. 문자열은 UTF-8, 라벨은 ASCII 그대로 첫 필드. **nonce, 공개키, 기기 ID, 지문, exporter, 커밋은 Base64·hex 텍스트가 아니라 디코드한 원시 바이트를 그대로 해시/HMAC 입력에 넣는다.** 예: `lp("LB-PAIR-v1") || lp(device_id_new) || ...`.
- **QR 없이 코드를 직접 입력하는 수동 경로**(지문을 모름):
  1. 새 기기가 기기 검색에서 `m=pairing`인 기기를 고르고 **16자 코드**를 입력한다(또는 IP:포트와 코드).
  2. 지문을 모르므로 **지문 고정 없이** 연결하되, 연결에서 **실제 받은 상대 인증서의 지문**을 읽어 `pair_code_proof` 계산에 쓴다. 중간자가 끼어 있으면 새 기기가 본 지문·exporter가 중간자의 것이어서 기존 기기가 계산한 값과 달라져 증거가 불일치한다(중간자는 코드를 모르므로 맞는 증거를 못 만든다).
  3. **수동 경로에서도 SAS 확인은 필수**이며 건너뛰는 UI를 두지 않는다. 코드가 80비트이므로 코드를 엿본 공격자의 오프라인 대입도 현실적이지 않다. 화면에 "상대 기기 지문 앞 8자"를 함께 보여 줄 수는 있으나 **표시용이며 보안 수단이 아니다**(보안은 코드 증거 + SAS가 맡는다) **[검증 필요: 사용성 시험]**.
- 같은 Wi-Fi가 아닐 때의 최초 페어링(중계 경로로만 하는 페어링)은 v1에서 지원하지 않는다. 기획서에서도 "확정: 첫 페어링은 같은 Wi-Fi에서만"으로 통일했다.

### 4.4 SAS와 서명 대상 바이트 (확정)
**중간자가 SAS를 맞추는 공격**: SAS는 6자리(약 20비트)라서, nonce를 **마지막에 공개하는 쪽**이 값을 고를 수 있으면 공격자가 두 구간(새 기기-공격자, 공격자-기존 기기)의 SAS를 우연히 같게 만들 때까지 값을 바꿔 가며 시도할 수 있다. 이를 막으려고 **커밋-공개(commit-reveal)**를 쓴다.
- **순서(확정)**: ① 기존 기기가 `nonce_b`(16바이트 난수)를 정하고 PAIR_ACCEPT에는 **커밋 `commit_b`만** 넣는다. ② 새 기기는 PAIR_ACCEPT를 받은 **뒤에** PAIR_REVEAL로 `nonce_a`(와 코드 증거)를 공개한다. ③ 기존 기기는 코드 증거가 통과하면 PAIR_REVEAL로 `nonce_b`를 공개한다. ④ 새 기기는 `commit_b`를 다시 계산해 일치하는지 확인한다(불일치는 `ERR_AUTH_FAILED`, 연결 종료). 기존 기기가 `nonce_b`를 고르는 시점은 `nonce_a`를 보기 전이므로 SAS를 조작할 수 없고, 새 기기는 `commit_b`를 본 뒤에 `nonce_a`를 정해도 `nonce_b`를 알 수 없다.
- **커밋**: `commit_b = SHA-256( lp("LB-COMMIT-v1") || lp(nonce_b) || lp(spki_existing) )`(원시 바이트, 32바이트).
- **채널 바인딩(TLS exporter)**: SAS와 서명 대상 모두 **이 TLS 연결의 exporter 값 32바이트**를 포함한다. RFC 8446 7.5(TLS 1.3 exporter)로 label `"EXPORTER-LinkBridge-pair-v1"`, context 없음(빈 값), 길이 32를 뽑는다. 두 기기가 같은 TLS 세션 안에 있으면 값이 같고, 중간자가 양쪽에 TLS를 따로 맺으면 구간마다 값이 달라 SAS가 어긋난다 **[검증 필요: Android(Conscrypt)·rustls에서 exporter 접근 가능 여부]**.
- **SAS 계산**(양쪽이 각자 계산, 네트워크로 보내지 않음):
  ```
  h = SHA-256( lp("LB-SAS-v1") || lp(spki_new) || lp(spki_existing)
               || lp(nonce_a) || lp(nonce_b)
               || lp(device_id_new_16바이트) || lp(device_id_existing_16바이트)
               || lp(tls_exporter_32바이트) )
  v = (h[0] << 12) | (h[1] << 4) | (h[2] >> 4)      // 앞 20비트, 0 ~ 1,048,575
  SAS = v mod 1,000,000                                // 6자리, 앞을 0으로 채움
  ```
  - 20비트를 10^6으로 나눈 나머지이므로 약간의 편향이 있으나 사람 대조용으로는 충분하다. 6자리는 유지한다. 테스트 벡터(부록 C)로 고정한다. nonce는 정확히 16바이트, exporter는 정확히 32바이트여야 하며 아니면 계산하지 않는다(`ERR_MALFORMED`).
- **시도 횟수**: 코드 1개당 SAS 확인은 **1회**다. 화면에는 큰 숫자 6개로 보여주고 "같아요 / 달라요"를 누르게 한다. "같아요" -> PAIR_CONFIRM(`sas_ok:true`), "달라요" -> `sas_ok:false` 보내고 즉시 중단. 어떤 실패든 **페어링 모드가 끝난다**(재시도하려면 새 코드). 두 기기 모두 저장 없이 폐기. 누르지 않고 60초가 지나면 `ERR_PAIR_TIMEOUT`. **60초는 코드 증거 통과 시점부터** 센다(모드 120초 만료와 별개, 4.3).
- **PAIR_CONFIRM의 서명 대상**: `lp("LB-CONFIRM-v1") || lp(role)`(role은 `"new"` 또는 `"existing"`, 서명하는 쪽) `|| lp(spki_new) || lp(spki_existing) || lp(nonce_a) || lp(nonce_b) || lp(device_id_new) || lp(device_id_existing) || lp(tls_exporter)`. 각자 자기 개인키(TLS와 같은 키)로 서명하고, 받은 쪽은 상대 SPKI로 검증한다. 검증 실패는 `ERR_AUTH_FAILED`.
- **서명 검증 구조(설계)**: 서명 검증은 **한 곳**(`lb-core`의 `verify_peer_confirm`)에서만 하고, 그 함수가 **성공했을 때만 만들어지는 `VerifiedConfirm` 값**을 상태기계(`on_peer_confirm`)에 넘긴다. 상태기계는 `bool`을 받지 않으므로 호출 측이 검증을 건너뛰거나 결과를 잘못 넘겨 페어링을 완료시킬 수 없다. 서명 대상 바이트는 이 함수가 직접 조립하므로 호출 측이 다른 바이트를 검증하게 만들 수도 없다. 실제 ECDSA 검증은 플랫폼이 `SigVerifier`로 제공한다.
- 양쪽의 `sas_ok:true`와 서명 검증이 모두 끝나야 각자 상대 공개키(지문)를 고정 저장한다. 그 전에는 아무것도 저장하지 않는다.

### 4.5 TLS 1.3 사용 방식
- 직접 연결은 **TLS 1.3만** 허용(1.2 이하 거부). 암호 스위트는 TLS 1.3 기본(AES-GCM, ChaCha20-Poly1305) 중 라이브러리 기본. 서명 알고리즘은 `ecdsa_secp256r1_sha256`.
- **상호 인증(mutual TLS)**: 양쪽이 모두 인증서를 제시한다(자체서명, 기기 장기 키 기반).
- **ALPN으로 연결 종류를 구분**한다: 페어링 연결 = `lb-pair/1`, 평상시 연결 = `lb/1`. ALPN이 맞지 않거나 협상되지 않으면 연결을 닫는다. `lb/1`에서는 상대 지문이 고정 목록에 있어야 하고, `lb-pair/1`에서는 지문 고정이 없는 대신(QR 경로는 QR의 `fp`로 고정) 4.3·4.4로 확인한다. `lb-pair/1`은 **페어링 모드가 켜져 있을 때만** 받는다(아니면 `ERR_PAIR_NOT_IN_MODE` 2007 후 종료).
- 인증서 검증은 CA 체인이 아니라 **고정**: 연결 후 상대 인증서의 SPKI 지문이 저장된 페어링 기기 지문과 일치해야 한다. 불일치하면 연결 종료(`ERR_AUTH_FAILED`).
- 페어링 연결로는 PAIR_*와 완료 후의 RELAY_KEY 외 어떤 메시지도 처리하지 않는다(1.4 화이트리스트).
- Android 기본 TLS 스택이 자체서명 클라이언트 인증서와 TLS 1.3 상호 인증을 지원하는지, Keystore 키로 클라이언트 인증이 되는지, Tauri(Rust) 쪽 라이브러리(예: rustls) 사용 가능성은 구현 단계에서 확인 **[검증 필요]**(실기기 mTLS 양방향 실험).

### 4.6 재연결 시 인증
1. 검색(3장) 또는 저장된 주소로 TCP 연결 -> TLS 1.3 상호 인증, ALPN `lb/1`.
2. 지문 고정 확인. 통과하면 `DEVICE_INFO` 교환. `DEVICE_INFO.device_id`가 인증서 지문에 매핑된 기기 ID와 같아야 한다. 버전 협상은 8장.
3. 이미 페어링 해제된 기기이면 4.7의 UNPAIR 재전달 후 종료(또는 `ERR_NOT_PAIRED`).
4. `session_nonce`(DEVICE_INFO 필수 필드)는 연결 세션 식별용이다. 직접 경로에서 오래된 프레임 재생은 TLS가 막는다. `request_id`는 영속 단조 카운터(1.2)이므로 세션마다 새로 시작하지 않는다. 중계 경로에서는 6.7의 별도 처리.
5. 같은 기기에서 연결이 두 개 열리면 새 연결을 우선하고 이전 연결은 닫는다.

### 4.7 페어링 관리와 해제
- 페어링 목록에서 기기별 해제(UNPAIR). **기기 수 상한 8대**: 이미 8대 페어링되어 있으면 새 페어링은 `ERR_DEVICE_LIMIT`(2008)로 거절한다(기획서의 "확정 기기 3대"와 별개로 앱 상한).
- **UNPAIR 절차**:
  1. 해제하는 기기는 즉시 **로컬에서** 상대 지문을 "폐기 목록(revoked)"으로 옮기고 중계 보안 규칙의 허용 목록에서 상대 UID를 지운다(아래 4번). 이후 이 기기는 상대의 어떤 요청도 처리하지 않는다.
  2. 상대가 온라인(직접 연결 중이거나 중계 presence 온라인)이면 `UNPAIR`(`unpair_id`, `key_epoch` 포함)를 보낸다. 상대는 받으면 자기 쪽에서도 지문·중계 키·중계 UID를 폐기하고 **ACK**한다.
  3. **상대가 오프라인이면 UNPAIR를 "보류" 상태로 저장**하고, 상대가 다시 연결하려 할 때(폐기 목록 지문의 TLS 연결이 들어오면 **핸드셰이크는 받아주되** `lb/1` **첫 프레임으로** UNPAIR를 보내고 종료) 재전달한다. 이 첫 프레임 UNPAIR는 1.4의 인증 전 화이트리스트에 있는 **유일한 UNPAIR 예외**다(DEVICE_INFO 교환 전, 첫 프레임에 한함). 보류와 폐기 기록은 상대가 확인할 때까지, 최대 30일 보관 후 삭제.
  4. **중계 차단 절차**: 해제하는 기기는 자기 DB 경로 `/v1/devices/{내_device_id}/peers/{상대_uid}`를 **삭제**한다. 보안 규칙(6.2)은 "peers에 등록된 UID만 내 inbox에 쓰기·내 transfers를 읽기"를 허용하므로, 삭제 즉시 상대는 상대가 오프라인이어도 내 경로에 접근할 수 없다. 이어서 이 경로 아래 남은 데이터(inbox, 관련 transfers)를 정리한다. 상대 UID를 모르는 경우(저장 전 실패)는 전체 재설정(아래)을 쓴다.
  5. 상대가 UNPAIR를 받지 못한 채 남아 있어도(보류 중) 해제한 쪽의 차단은 이미 유효하다. 상대 앱은 다음에 연결 시도가 거부되거나 UNPAIR를 받을 때 "상대가 연결을 해제했어요"로 표시한다.
  6. **ACK 형식**: UNPAIR를 받은 쪽은 **응답 비트가 켜진 UNPAIR 프레임**(msg_type 0x0105, 새 request_id)을 보낸다. 본문은 `{ "unpair_id": "<받은 값>", "ok": true, "in_reply_to": "<UNPAIR 프레임의 request_id>" }`. 해제한 쪽은 ACK를 받으면(또는 30일이 지나면) 보류 기록을 지운다. `ok:false`는 정의하지 않는다(받은 쪽은 항상 폐기하고 ok:true).
  7. **`unpair_id` 중복 제거**: 받는 쪽은 처리한 `unpair_id`를 30일 동안 기억한다. 같은 `unpair_id`가 다시 오면(보류 재전달, 재전송) 폐기 동작은 다시 하지 않고 **ACK만 다시 보낸다**.
  8. **`key_epoch` 바인딩**: UNPAIR의 `key_epoch`는 해제하는 쪽이 그 시점에 쓰던 RELAY_KEY epoch다(RELAY_KEY가 없었으면 0). 받는 쪽은 자기가 상대에 대해 가진 **현재 key_epoch보다 작은 값**의 UNPAIR는 **오래된 해제**이므로 무시한다(ACK는 보낸다). 재페어링으로 새 epoch가 만들어진 뒤에 옛 UNPAIR가 늦게 도착해 새 페어링을 지우는 것을 막는다. 현재 epoch 이상이면 처리한다.
- 분실·교체: 새 기기를 다시 페어링하고 분실 기기를 해제한다. 해제를 못 한 기기에서 쓰이지 않도록 장기 키를 폐기하고 새 키로 모든 기기를 다시 페어링하는 "전체 재설정" 기능을 제공한다. 분실 기기는 다른 기기가 UNPAIR(위 1~4)하면 중계 접근이 막히고 직접 연결도 거부된다.

### 4.8 중계 키 전달: RELAY_KEY (확정)
- 페어링이 끝나 **양쪽 PAIR_CONFIRM 검증이 완료된 직후**, 같은 mTLS 연결 안에서 **기존 기기(페어링 모드를 켠 쪽)가 무작위 32바이트 `relay_key`(마스터 키)를 만들어 `RELAY_KEY`로 전달**한다. **RELAY_KEY는 기존 기기만 보낼 수 있다**: 새 기기가 보낸 RELAY_KEY, 그리고 `PAIR_CONFIRM` 검증 전에 도착한 RELAY_KEY는 `ERR_AUTH_FAILED`로 거부하고 연결을 닫는다. 받은 쪽은 저장 후 응답(`ok:true`, `in_reply_to`). 연결이 끊겨 응답을 못 받았으면 기존 기기가 다음 `lb/1` 연결에서(DEVICE_INFO 이후) 응답 받을 때까지 다시 보낸다.
- **`key_epoch` 규칙**: 첫 값은 1이고 **단조 증가**한다(0은 무효). 받는 쪽은 저장된 epoch보다 **작은** 값을 거부(`ERR_AUTH_FAILED`)하고, **같은 epoch에 다른 키**가 오면 거부(`ERR_AUTH_FAILED`, 기존 키 유지)한다. 같은 epoch에 같은 키는 재전송으로 보고 `ok:true`로 다시 응답만 한다. epoch가 더 큰 값은 새 키로 교체한다(전체 재설정·재페어링).
- 키는 양쪽이 OS 보안 저장소에 저장한다. 다른 곳에 전송하거나 로그에 남기지 않는다. `key_epoch`는 전체 재설정·재페어링 때 새 키와 함께 올린다.
- 방향별 키(6.7): `K_ctl(a->b) = HKDF-SHA-256(IKM=마스터 키, salt 없음, info = "lb-relay/1 ctl" || id_a || id_b, 출력 32바이트)`, 청크는 **전송 시도마다** `K_chunk(a->b, transfer_id, salt) = HKDF-SHA-256(마스터, info = "lb-relay/1 chunk" || id_a || id_b || transfer_id || salt, 32바이트)`. 기기 ID·transfer_id는 UUID 원시 16바이트, `salt`는 16바이트 난수(6.7). 모든 필드가 고정 길이라 `||`는 길이 접두 없이 이어 붙인다.
- **개인용이므로 순방향 비밀성(forward secrecy)은 없다**: 마스터 키가 유출되면 이전에 캡처된 중계 트래픽도 복호화될 수 있다. 단 Firebase에는 암호문만 잠깐(받은 뒤 즉시 삭제) 존재한다. 이 한계를 사용자 문서에도 적는다.

---

## 5. 파일 전송

### 5.1 개요
1. 보내는 쪽이 `FILE_OFFER`(전송 ID, 파일 목록, 크기, 청크 크기)를 보낸다. 파일 전체 SHA-256은 offer에 넣어도 되고 생략하고 `FILE_END`로 나중에 줘도 된다(5.3).
2. 받는 쪽이 파일명·크기·디스크 여유를 검사(5.7)해 `FILE_ACCEPT`로 수락하고 이미 가진 청크(`have`)를 알린다. 거절은 `accept:false` + `error_code`.
3. 보내는 쪽이 `FILE_DATA`로 청크를 보낸다. 받는 쪽은 `CHUNK_ACK`(직접: 필요 시, 중계: 4청크마다 누적).
4. 파일을 다 받으면 전체 SHA-256(받으면서 스트리밍 계산)을 offer 또는 `FILE_END`의 값과 비교, `TRANSFER_COMPLETE`.
5. 사진 모아 보내기(photo_sync)는 한 FILE_OFFER에 파일 **100~200개**를 묶는 것을 기본으로 한다(JSON 64 KiB 안에서). 원본 그대로 보낸다(변환·압축 없음, STATE).

### 5.2 청크와 윈도우
| 항목 | 기본값 | 범위 |
|---|---|---|
| 직접 경로 청크 크기 | 256 KiB (262,144) | 64 KiB(65,536) ~ 1,048,520 |
| 중계 경로 청크 크기 | **512 KiB (524,288) (초기값, 실측 후 결정)** | 64 KiB ~ 512 KiB (RTDB 노드 크기 때문, 6.4) |
| 마지막 청크 | 남은 만큼 | 1 ~ chunk_size |
| **직접 윈도우**(`direct_window`) | ACK 대기 없이 연속으로 보낼 수 있는 청크 최대 8개 | `CHUNK_ACK.direct_window`로 조절 |
| **중계 윈도우**(`relay_window`) | 아직 받는 쪽이 내려받지 않은 채 DB에 올려둘 수 있는 청크 최대 8개(누적 ACK는 4청크마다) | 6.4 |

- 두 윈도우는 **별개의 값이며 이름도 다르다**. 직접 경로에서는 `direct_window`만, 중계에서는 `relay_window`만 쓴다. 경로가 바뀌면 그 경로 윈도우로 새로 시작한다.
- 청크 크기는 전송 중 바꾸지 않는다(재개를 쉽게 하려고). `chunk_size`는 FILE_OFFER에서 정하고 받는 쪽이 `chunk_size_max`를 넘으면 거절한다.

**동시 전송·메모리 상한**
- 받는 기기 기준 동시 전송 기본 4개(`max_parallel_transfers`), 그중 중계는 동시 2개(초기값).
- **윈도우 합산 메모리 상한(초기값)**: 데스크톱 32 MiB, Android 16 MiB. 모든 진행 중 전송의 `청크 크기 x 윈도우`를 합쳐 이 상한을 넘으면 새 FILE_OFFER는 `ERR_TOO_MANY_TRANSFERS`(3007) 또는 윈도우를 줄여 수락한다(직접 256 KiB x 8 x 4개 = 8 MiB, 안쪽이다).

### 5.3 무결성(SHA-256)
- **청크 해시**: FILE_DATA 앞머리의 `chunk_sha256`.
  - **직접 경로에서는 생략 가능**(0으로 채움). TLS 1.3이 전송 구간 무결성을 보장하므로 CPU를 아낀다. 생략한 청크는 받는 쪽이 검사하지 않는다.
  - 값이 있으면(0이 아니면) 받는 쪽이 검사하고, 틀리면 `CHUNK_ACK ok:false`(+`chunk_index`) -> 보내는 쪽이 그 청크를 다시 보낸다(최대 3회, 이후 `ERR_INTEGRITY`로 전송 실패).
  - **중계에서는 필수**(GCM 태그 + SHA-256 이중 확인, 6.7).
- **파일 전체 해시**: 두 방식 중 보내는 쪽이 고른다.
  1. offer의 `files[].sha256`에 미리 넣기(보내기 전에 파일을 한 번 다 읽어야 함).
  2. **스트리밍(큰 파일 시작 지연 방지)**: offer에서 `sha256`을 생략하고, 보내면서 해시를 계산해 마지막 청크 뒤에 `FILE_END`로 전달. 받는 쪽도 받으면서 스트리밍으로 계산해 `FILE_END` 값과 비교한 뒤 `TRANSFER_COMPLETE`.
  - 값이 다르면 임시 파일 삭제하고 `ERR_INTEGRITY`. 스트리밍 방식에서는 `FILE_END` 전에는 완료로 표시하지 않는다.
- 해시는 전송 중 변조 검출용이며 인증 역할은 TLS가 맡는다. 중계 경로의 종단간 보호는 6.7.
- 임시 파일 이름으로 받다가 검증이 끝나면 최종 이름으로 바꾼다. 검증 전 파일은 사용자에게 완료로 보이지 않는다.

### 5.4 중복 처리
- 같은 `transfer_id`로 FILE_OFFER가 다시 오면 진행 중인 전송의 재제안으로 보고 상태를 이어간다(새 전송 아님).
- 받는 쪽 폴더에 같은 이름 파일이 있으면: 이름과 크기와 전체 SHA-256이 같으면 "이미 있음"으로 `skip`(`TRANSFER_COMPLETE ok:true, duplicate:true`). 이름만 같고 내용이 다르면 설정에 따라 `rename`(기본, `이름 (2).확장자`)/`overwrite`/`skip`. 해시를 미리 모르는 스트리밍 방식에서는 받은 뒤 비교해 같으면 임시 파일을 지우고 `duplicate:true`로 끝낸다.
- 사진 모아 보내기에서는 같은 SHA-256 파일을 건너뛰어 재전송을 막는다(보낸 기록은 기기 로컬 DB에 저장). 같은 파일을 다시 계산하지 않도록 **해시 캐시**를 둔다: 키 = (경로, 크기, mtime), 값 = SHA-256. 셋이 모두 같으면 재계산하지 않는다(11.6).
- **받는 쪽 이중 수신**: 같은 `transfer_id`+`file_index`가 이미 `TRANSFER_COMPLETE`로 끝난 상태에서 다시 오면 새로 받지 않고 `duplicate:true`로 응답한다(11.3).

### 5.5 취소 · 일시정지
- **취소**: 양쪽 누구나 `TRANSFER_CANCEL`. 받는 쪽은 `delete_partial`이 true면 임시 파일 삭제, false면 재개 가능하게 보존(기본 보존 7일, 이후 삭제).
- **일시정지**: `TRANSFER_PAUSE`를 보내면 상대는 새 청크 전송을 멈춘다. 이미 보낸 청크는 받아서 ACK. 일시정지 최대 시간은 직접 경로 10분, 이후 취소로 처리(기본값). 재개는 `TRANSFER_RESUME`(5.6).
- 앱 종료·네트워크 끊김은 자동 일시정지로 보고 5.6 재개 규칙을 따른다.

### 5.6 청크 단위 재개 (양방향 TRANSFER_RESUME)
- 받는 쪽은 받아서 검증을 통과한 청크를 로컬에 기록한다(청크 번호 비트맵, **임시 파일에 쓴 뒤** 기록해서 기록된 청크는 항상 디스크에 있음).
- **TRANSFER_RESUME는 양방향이다.**
  - **받는 쪽 -> 보내는 쪽**: `transfer_id`, `have`(파일별 받은 범위 `[{file_index, ranges}]`), `have_bitmap`(`[{file_index, bitmap}]`), `resume_token`(선택). 보내는 쪽은 빠진 청크만 보낸다. 같은 형식이 `FILE_ACCEPT`의 `have`/`have_bitmap`에도 쓰인다.
  - **`have` 한도**: 구간은 닫힌 `[시작, 끝]`(0 <= 시작 <= 끝 < chunk_count, uint32). **한 메시지의 모든 파일을 합쳐 구간 최대 2,000개**, 각 파일에서 구간 길이(겹침 포함)의 합은 그 파일의 chunk_count를 넘을 수 없다(넘으면 `ERR_MALFORMED`). 받는 쪽(수신자)도 2,000개 초과를 `ERR_MALFORMED`(1004)로 거부한다. 구간 수가 한도를 넘는 파일은 `have` 대신 `have_bitmap`을 쓴다.
  - **`have_bitmap` 형식**: `[{ "file_index": 0, "bitmap": "<Base64>" }]`. `bitmap`은 표준 Base64(패딩 있음), 디코드한 길이 = `ceil(chunk_count / 8)`바이트, **비트 순서는 MSB 우선**(청크 0은 첫 바이트의 최상위 비트 `0x80`, 청크 7은 `0x01`, 청크 8은 둘째 바이트의 `0x80`). 남는 비트는 0이어야 하며 1이면 `ERR_MALFORMED`. 같은 `file_index`를 `have`와 `have_bitmap`에 동시에 쓸 수 없다. 이 필드가 64 KiB 제어 프레임에 들어가지 않을 만큼 큰 파일(chunk_count 약 29만 초과)의 재개 방법은 미정이다(OPEN_QUESTIONS).
  - **보내는 쪽 -> 받는 쪽**: `transfer_id`, `request_have:true`. 일시정지를 푼 쪽이 보내는 쪽이거나, 연결 복구 직후 받는 쪽이 아직 모르는 상태일 때 사용한다. 받는 쪽은 위 형식의 TRANSFER_RESUME(`have` 포함)로 응답한다.
  - 재개를 시작하는 쪽이 누구든 항상 `have`가 있는 RESUME가 한 번 오가야 청크 전송이 시작된다.
- 재개 조건: `transfer_id`, 파일 `size`, `chunk_size`, 그리고 (전체 SHA-256을 offer에 넣었다면) `sha256`이 모두 같아야 한다. 스트리밍 방식(해시 없이 시작한 경우)은 (`size`, `mtime`, `chunk_size`)를 쓰고, 받는 쪽은 이미 저장한 청크를 다시 읽어 해시 상태를 복원해야 하므로 재개 시작이 약간 느리다. 하나라도 다르면 `ERR_RESUME_MISMATCH` -> 처음부터.
- 보내는 쪽 파일이 중간에 바뀌었으면(수정 시각·크기 불일치) 재개하지 않고 **새 `transfer_id`로 새 전송**을 만든다(같은 `transfer_id`로 다른 내용을 암호화하면 안 됨, 6.7).
- 경로가 바뀌어도(직접 <-> 중계) 같은 `transfer_id`와 청크 번호로 이어서 보낼 수 있다. 단 청크 크기가 경로별 기본이 다르므로 이미 시작한 전송은 시작 때의 `chunk_size`를 유지하고, 그 값이 새 경로에서 불가하면(예: 직접에서 1 MiB로 시작했는데 중계는 512 KiB 이하만 가능) 새 전송으로 다시 시작한다. 중계에서 이미 올라간 조각 중 받는 쪽이 저장 전에 삭제된 것은 다시 올려야 한다(6.4).
- `resume_token`은 위 조건을 요약한 해시(선택). v1에서는 필수가 아니다.

### 5.7 오퍼 검증 (받는 쪽이 FILE_ACCEPT 전에 수행)
**파일명 규칙(수치)** — 구현은 `lb-core`의 파일명 검증 함수(테스트 벡터: 악성 파일명 목록, 부록 C):
| 검사 | 규칙 | 결과 |
|---|---|---|
| 유효한 UTF-8 | 잘못된 바이트열(단독 서로게이트 포함) 금지 | **경로별로 다르다**: 제어 프레임의 JSON 파싱 단계에서 걸러지면(이스케이프 `\ud800` 포함) **1004**, 파일명을 바이트열로 받는 API(`sanitize_filename_bytes`)에서는 **3008** |
| 길이 | UTF-8 바이트 길이 **1~255**(확장자 포함). 저장 시 " (2)" 같은 접미사가 붙어도 255 이하로 자른다 | 0 또는 255 초과는 3008 |
| 경로 구분자·절대 경로 | `/`, `\`, NUL, `..` 구성요소, 이름이 정확히 `.` 또는 `..`, **드라이브 표기: 이름이 정규식 `^[A-Za-z]:`에 맞는 경우**(`C:`, `c:x`, `a:b` 포함) | 3008 거절 |
| 제어 문자·보이지 않는 서식 문자 | U+0000~U+001F, U+007F~U+009F, 양방향 서식 문자 U+202A~U+202E, U+2066~U+2069, U+200E/U+200F, **U+061C(아랍 글자 표지), U+206A~U+206F(비권장 서식 문자)** | 3008 거절 |
| Windows 금지 문자 | `: * ? " < > \|` | `_`로 치환 |
| 끝의 공백·마침표 | 이름 앞뒤 공백, 끝의 `.` | 제거 |
| Windows 예약 이름 | `CON PRN AUX NUL COM1~COM9 LPT1~LPT9`, **위첨자 숫자 변형 `COM¹ COM² COM³ LPT¹ LPT² LPT³`**(U+00B9, U+00B2, U+00B3), **`CONIN$` `CONOUT$`**. ASCII 대소문자 무관, 첫 `.` 앞부분(끝 공백 제외)이 같으면 확장자가 붙어도 해당(`con.txt`) | 앞에 `_` 붙임 |
| 유니코드 정규화 | 저장·비교 모두 **NFC**로 변환(맥의 NFD 이름 대응) | 자동 |
| 대소문자 충돌 | 같은 offer 안에서 NFC + **전체 대소문자 접기(full case folding)** 한 이름이 같은 파일이 둘 이상. 전체 접기는 한 글자가 여러 글자로 바뀌는 경우를 포함한다(`ß`↔`SS`, `ﬁ`↔`FI`, `İ`↔`i̇`, `ſ`↔`s`, `K`(켈빈 U+212A)↔`k`, 그리스 어말 `ς`↔`σ`). 접은 뒤 다시 NFC로 정규화해 비교 | 뒤의 것은 `이름 (2)`로 자동 변경(`saved_name`으로 알림) |
| 같은 offer 내 중복 | 위와 같은 규칙 | 거절하지 않고 자동 변경 |
| 폴더에 이미 있음 | 5.4 | |
| 0바이트 파일 | **허용**. `size`=0, `chunk_count`=0, FILE_DATA 없음. 전체 해시는 빈 입력의 SHA-256(`e3b0c442...b855`)이어야 하며 파일 생성 후 바로 완료 | |

**크기·청크 일관성(위반은 `ERR_INCONSISTENT_OFFER` 3011, 전송 거절)**
- `chunk_size`는 정수이고 **0이면 거부**. 64 KiB(65,536) 이상 `min(받는 쪽 chunk_size_max, 1,048,520)` 이하(중계는 524,288 이하).
- 각 파일: `chunk_count` = `ceil(size / chunk_size)`(`size`=0이면 0). 어긋나면 거부. **`chunk_count`는 4,194,304를 넘을 수 없다**(넘으면 거부).
- `sum(files[].size)` = `total_size`. 파일 수 1~200, `file_index`는 0부터 연속.
- `total_size`가 경로 한도(중계 2 GB)를 넘으면 `ERR_RELAY_SIZE_LIMIT`.

**디스크 여유**: 수락 전에 저장 폴더의 여유 공간이 `total_size + 여유분(초기값 256 MiB)` 이상인지 확인. 부족하면 `FILE_ACCEPT accept:false, error_code:3005(ERR_DISK_FULL)`. 전송 중 공간이 줄어 쓰기에 실패하면 전송을 일시정지(재개 가능)하고 `ERR_DISK_FULL`을 보낸다.

**청크 수신 규칙**
| 상황 | 동작 |
|---|---|
| 같은 (file_index, chunk_index)가 이미 기록됨(중복) | 다시 쓰지 않고 버린 뒤 ACK는 정상(`ok:true`). 로그에는 숫자만 |
| `file_index` 또는 `chunk_index`가 범위 밖(>= chunk_count) | `ERR_CHUNK_OUT_OF_RANGE`(3009), 해당 전송 취소 |
| 윈도우 초과(`chunk_index > ack_through + window`) | 청크를 버리고 `ERR_WINDOW_EXCEEDED`(3010, 치명 아님). 같은 전송에서 3회 반복되면 전송 취소 |
| 마지막 청크 크기가 `size - (chunk_count-1) x chunk_size`와 다름 | `ERR_INCONSISTENT_OFFER`(3011), 전송 취소 |
| 알 수 없는 `transfer_id` | `ERR_TRANSFER_UNKNOWN`(3001) |

---

## 6. 두 경로: 같은 Wi-Fi 직접 vs Firebase Realtime DB 중계

### 6.1 원칙
- **메시지는 같다.** 헤더와 JSON 본문 규칙, 메시지 유형은 경로와 상관없이 동일하다. 달라지는 것은 "프레임을 실어 나르는 방법"뿐이다.
- 경로 선택(기본): 상대 기기가 같은 Wi-Fi에서 검색되고 TLS 인증이 되면 **직접**, 아니면 **중계**. 사용자가 중계 끄기(항상 직접만)를 선택할 수 있다.
- 직접 경로가 되면 항상 직접을 우선한다. 중계 중에 직접 경로가 생기면 다음 청크부터 직접으로 전환할 수 있다(5.6).
- 중계 대상 Firebase: 프로젝트 `linkbridge-233ce`, DB URL `https://linkbridge-233ce-default-rtdb.asia-southeast1.firebasedatabase.app`(STATE 확정). 프로젝트는 1개이며 목록 확장 여지를 구조에 남긴다(6.8).
- Firebase 보안 규칙 파일은 저장소의 **`firebase/` 폴더**에 둔다(현재 미작성, 1단계 작업).

### 6.2 인증과 기기 식별
- Firebase 익명 로그인을 쓴다(STATE 확정). 앱마다 익명 UID를 받는다. UID는 앱 재설치나 데이터 삭제 시 바뀔 수 있다 **[검증 필요]**.
- 직접 페어링 때 서로의 `relay_uid`를 교환해(PAIR_REQUEST/PAIR_ACCEPT 양쪽) 저장한다. 각 기기는 자기 `/v1/devices/{내 device_id}/peers/{상대 relay_uid} = true`를 쓴다(허용 목록). 보안 규칙은 "그 목록에 있는 UID만 내 inbox에 쓰기, 내 transfers를 읽기/쓰기"로 제한한다. 해제 시 이 항목을 지우는 것이 차단 절차다(4.7).
- UID가 바뀌면 상대에게 직접 경로로 새 UID를 알려야 한다. 직접 경로가 없을 때는 중계 불가 상태가 되고 "다시 페어링" 안내를 표시한다(미확정 처리, 기획서에 기록).
- 익명 UID만으로는 기기 신원을 증명하지 못하므로 중계 메시지는 페어링 때 합의한 키로 암호화·인증한다(6.7).

### 6.3 경로(Path) 구조
기기 ID 기반의 "받는 기기 우편함" 구조. 모든 값은 JSON이며 키는 `/` 구분. 보내는 기기는 **`transfers/` 상위 노드를 listen하지 않는다**(아래 6.4). **Firebase에 평문으로 남는 정보는 기기 ID(UUID), UID, 크기, 시각, 청크 번호뿐이며 파일 이름·메시지 종류·청크 해시 등은 모두 암호문 안에 있다.**

```
/v1/
  devices/{device_id}/
    presence            { online: true, last_seen: <서버시각>, relay_uid: "..." }
    peers/{peer_uid}    true        ← 내가 쓰기를 허용한 상대 UID 목록(4.7, 6.2)
    inbox/{msg_key}/    { from: <device_id>, exp: <ms>, ke: <key_epoch>, n: "<Base64: 12바이트 무작위 nonce>", ct: "<Base64: 암호화된 프레임>" }
  transfers/{transfer_id}/
    meta/               { from, to, total_size, chunk_size, chunk_count, created }
    avail/{file_index}  { last: <올린 마지막 chunk_index>, up: <서버시각> }   ← 받는 쪽이 listen(작은 노드)
    chunks/{file_index}_{chunk_index}/  { salt: "<Base64: 16바이트, 전송 시도마다 새 값>", ct: "<Base64: 암호화된 FILE_DATA 본문>" }
    ack/{file_index}    { through: <누적 ACK chunk_index> }   ← 보내는 쪽이 listen(작은 노드)
  usage/{yyyy-mm}/                  ← 월은 한국 시간(KST) 기준(6.5)
    file/                { reserved_bytes: N, down_bytes: N }                 ← 파일 중계(월 9 GB 한도)
    small/               { msg_count: N, bytes: N }                            ← 소형 메시지(별도 상한)
    devices/{device_id}/ { reserved_bytes, down_bytes, msg_count }             ← 기기별 참고용
  projects/               (확장 여지: 6.8)
```
- 위 `{device_id}`는 전체 UUID. 목록 조회를 막기 위해 보안 규칙으로 다른 사람의 inbox 읽기를 금지한다.
- `inbox/{msg_key}`: 푸시 키(시간순). `ke`(RELAY_KEY epoch, 평문)와 `n`(제어 프레임용 12바이트 무작위 nonce, 평문)을 함께 쓰고, `ct`는 4~6.7의 방식으로 암호화한 **프레임 전체(헤더 34바이트 + 본문)**를 Base64로 쓴 값이다. `exp`는 만료 시각(에포크 ms): 알림 5분, 클립보드 10분, 그 외 소형 메시지 1시간, `FILE_OFFER`/`FILE_ACCEPT` 24시간(초기값). 받는 기기는 처리 후 **즉시 삭제**한다. 만료된 것은 처리하지 않고 삭제만 한다.
- 제어 메시지의 최대 크기 64 KiB(1.3)는 중계에서도 같다.

### 6.4 조각 올림 -> 수신 저장 -> 즉시 삭제
**삭제 주체는 "받는 기기"로 확정**한다. 보내는 기기는 올리고 `ack`만 본다.

1. 보내는 쪽: `transfers/{id}/meta` 기록 + 받는 쪽 `inbox`에 `FILE_OFFER` 프레임 올림. **보내는 쪽은 `transfers/` 전체나 `transfers/{id}` 상위를 listen하지 않고, `transfers/{id}/ack`와 자기 `inbox`만 listen한다**(상위를 listen하면 청크 데이터가 보내는 쪽으로 다시 내려와 다운로드 대역폭이 낭비된다).
2. 받는 쪽: 수락 -> `FILE_ACCEPT`를 보내는 쪽 inbox에 올림. 받는 쪽은 `avail`(작은 노드)을 listen하고, 새 청크가 올라왔다고 알리면 해당 `chunks/{file_index}_{chunk_index}` 노드만 **개별 조회**한다(`chunks/` 전체를 listen하지 않는다. 다시 listen하면 남은 청크를 중복으로 내려받을 수 있으므로).
3. 보내는 쪽: **사용량 예약**(6.5)을 통과한 뒤 청크를 `chunks/{...}`에 올리고(노드마다 이 **전송 시도**의 `salt`를 함께 쓴다) `avail`을 갱신한다. 올려두고 아직 받는 쪽이 지우지 않은 청크는 **최대 8개**(= **중계 윈도우**).
4. 받는 쪽: 청크를 내려받아 AES-GCM 태그와 SHA-256 확인 -> 로컬 임시 파일에 저장 -> **재개 비트맵을 디스크에 기록** -> 그 청크 노드를 **삭제** -> **누적 ACK**: 연속으로 받은 청크가 4개 늘어날 때마다(그리고 파일의 마지막 청크 때) `ack/{file_index}.through`를 갱신. 처리 순서는 반드시 "저장 -> 비트맵 기록 -> 노드 삭제 -> ACK"이다.
5. 보내는 쪽: `ack`를 보고 윈도우를 앞으로 민다(`through`까지는 다 받은 것으로 본다).
6. 파일 완료 후 받는 쪽이 전체 SHA-256 검증 -> `TRANSFER_COMPLETE`를 보내는 쪽 inbox로 -> **받는 쪽이 `transfers/{id}` 전체를 삭제**한다.
- 취소: 보내는 쪽은 `TRANSFER_CANCEL`을 inbox로 보내고 받는 쪽이 `transfers/{id}`를 삭제한다. 보내는 쪽은 아직 받는 쪽이 내려받지 않은 자기 청크 노드만 지울 수 있다(보안 규칙: 보내는 쪽은 자기 `meta.from`인 `chunks/*` 삭제 허용, `meta` 삭제는 받는 쪽만).
- **삭제 실패·이중 수신·ACK 후 크래시** 규칙은 11.3.
- **조각 정리 규칙**: 받는 기기는 **앱 시작 때**와 **그 뒤 6시간마다**, 자기가 `to`인 `transfers/*/meta.created`가 **24시간** 지난 것과 만료된 inbox 항목을 삭제한다(서버 측 자동 삭제는 쓰지 않는다. Cloud Functions 쓰지 않음, 미확정). 받는 기기가 오래 꺼져 있으면 그 사이 남은 조각은 다음 시작 때 지워지며 그 동안의 저장·다운로드 비용은 없다(저장 용량 기준 비용 **[검증 필요]**).

**조각 크기 수치**
| 항목 | v1 기본값 | 근거/비고 |
|---|---|---|
| 청크 원본 크기 | **512 KiB (초기값)** | 실측 후 결정. 처리량·재시도 비용 균형 |
| 암호화 후 | 원본 + 16바이트(GCM 태그) | 청크 본문(앞머리 56 포함) 기준 |
| Base64 후 크기 | 약 699,100 바이트(암호문의 4/3) | |
| 한 노드 크기 상한 | 설계 안전 상한 1 MB(십진 1,000,000) | RTDB 단일 쓰기 최대 크기는 16 MB로 알려져 있으나 **[검증 필요]**. 512 KiB 청크는 상한 안 |
| 중계 윈도우 | 최대 8개 | DB에 쌓이는 양 = 8 x 약 0.7 MB = 약 5.6 MB |
| 누적 ACK 주기 | 4청크마다(마지막 청크는 즉시) | 쓰기 횟수 절감 |
| 청크 수 한도 | 2,000,000,000 / 524,288 = 약 3,815 청크 | 청크 번호는 uint32이므로 충분 |

### 6.5 중계 사용량 카운트와 한도
- **목적**: Firebase 무료 한도 등 비용 초과 방지. 앱이 직접 센다. 월 9 GB(십진, 9,000,000,000 바이트)까지 사용 후 파일 중계 정지(STATE의 "월 약 9GB"의 십진 확정). Firebase 요금제·한도 기준 **[검증 필요]**이며 9 GB는 안전 마진을 둔 앱 쪽 목표값이다.
- **한도 판정 기준은 `reserved_bytes`(보내는 기기가 청크를 올리기 전에 하는 예약)**이고, **받는 기기가 보고한 `down_bytes`로 보정**한다. 청크 노드를 읽을 때 받는 기기가 내려받는 바이트(Base64 4/3 팽창·JSON 키 오버헤드 포함, RTDB는 다운로드 대역폭이 과금·한도 기준이라는 가정 **[검증 필요]**)를 센다.
  - 두 카운터 모두 **+10% 가산 계수**를 곱한다(프로토콜·키 이름·재시도 오버헤드 보정, **초기값**, Firebase 콘솔 값과 대조 실험 후 조정, 기획서 실험표).
  - **보정된 사용량** `used = max(reserved_bytes, down_bytes)`. `down_bytes`가 더 크면(예약보다 많이 내려받은 경우) `down_bytes`를 쓴다. **새 예약을 하기 전에 `reserved_bytes`를 `used`까지 끌어올린 뒤** 그 위에 새 예약량을 더한다. `remaining_bytes`(= 9,000,000,000 − `used`)와 아래 80% 경고, 한도 판정은 모두 이 보정값(`used`) 기준이다.
  - 업로드(up) 바이트는 기록하되(참고) 한도 판정에는 쓰지 않는다.
- **사용량 예약(청크 올리기 전)**: 보내는 기기는 청크를 올리기 **전에** 자기 몫을 예약한다. 예약 단위는 **5 MB(십진) 블록**이며, 현재 블록을 다 쓰면 다음 블록을 트랜잭션으로 예약한다. 트랜잭션은 `used + 블록 x 1.10`(`used`는 위의 보정값)이 한도(9,000,000,000)를 넘으면 실패하고 `ERR_RELAY_QUOTA`로 이어진다. 전송이 끝나거나 취소되면 쓰지 않은 예약분을 **반환**(음수 증가, 배치)한다. **반환은 전송별로 정확해야 한다**: 한 전송이 예약한 가산량(올림 포함)의 합을 넘겨 돌려주지 않으며, 그 전송의 미사용 원본 바이트를 모두 반환하면 반환 합계가 그 전송이 예약한 가산량과 정확히 같다(작게 나눠 여러 번 반환해도 호출마다 올림이 누적되어서는 안 된다).
- **반영 주기**: 사용량 카운터는 **청크마다 올리지 않는다.** 각 기기가 로컬에 누적하고 **5 MB 쌓이거나 30초가 지나면 1회 트랜잭션**으로 반영한다(`down_bytes`, 예약 반환, `small` 카운터 포함). 앱 종료 때도 한 번 반영한다. 오프라인 중 센 값은 재접속 때 합산한다. 동시성은 트랜잭션으로 처리.
- **월 경계는 한국 시간(KST, UTC+9) 기준**: `usage/{yyyy-mm}`의 월은 KST다(KST는 서머타임 없음). 기기 시계 오차를 피하려고 월 판정에는 Firebase 서버 시각(`.info/serverTimeOffset`)을 쓴다. 초기화 시각 `reset_at`은 다음 달 1일 00:00 KST의 에포크 ms. **월 키는 앞으로만 간다**: 기기가 이미 본 가장 큰 월보다 이전 월로 계산되는 시각(시계가 거꾸로 감, `serverTimeOffset` 오류, 수동 조작)은 **무시**하고 이미 본 최대 월을 계속 쓴다. 따라서 시계를 지난달로 되돌렸다 되돌려도 사용량이 초기화되지 않는다.
- 제어 메시지(JSON)도 `small` 카운터에 센다. 정확한 Firebase 청구량과 완전히 같지 않으므로 Firebase 콘솔의 값이 최종 기준이며, 앱 카운트와의 차이를 점검하는 것을 테스트 항목으로 둔다.
- **한도 동작**:
  | 사용량 | 동작 |
  |---|---|
  | 파일 80% 도달(7.2 GB) | 사용자에게 경고 알림(1회) |
  | 파일 100% 도달(9 GB) | **파일 전송 중계만 정지**: 새 파일 전송 거부(`ERR_RELAY_QUOTA`), 진행 중 전송은 현재 청크까지만 올리고 일시정지, 알림 표시. **알림·클립보드·문자·페이지 같은 소형 메시지는 계속 허용**한다(페이지 이어하기는 직접만이므로 해당 없음) |
  | 소형 메시지 별도 상한 | 월 **100 MB(십진) 또는 30,000건 중 먼저 닿는 쪽**(초기값). 넘으면 `ERR_RELAY_QUOTA`(`details.scope = "small"`) |
  | 다음 달 1일 00:00 KST | 카운터 새로 시작(새 월 경로 사용). 정지돼 있던 파일 전송은 **사용자가 확인(재개 버튼)한 뒤** 이어간다 |
- **`ERR_RELAY_QUOTA`에는 `details.remaining_bytes`(문자열)와 `details.reset_at`(초기화 시각, 에포크 ms)를 넣는다.** `scope=file`이면 `remaining_bytes`는 보정된 이번 달 남은 파일 중계 용량(위 `used` 기준)이다. **`scope=small`이면 `remaining_bytes`는 이번 달 남은 소형 바이트(100,000,000 − 사용 바이트)이되, 남은 건수가 0이거나 남은 바이트가 0이면 0**이다(건수 한도로 막혔는데 바이트가 남았다고 알리지 않기 위함). UI 문구는 "이번 달 x/9GB, N일 뒤 초기화(한국 시간)" 형식(11.1, 부록 D).
- 정지는 앱 로직이다. 한 기기가 앱을 수정·재설치하면 우회할 수 있으므로 보안 규칙에서도 가능한 범위 내(예: 청크 노드 크기 제한)로 제한한다. 서버 쪽 강제 차단은 v1 범위 밖(서버 기능 사용 안 함).

### 6.6 1회 전송 제한과 기능별 경로 허용
- **중계 1회 전송 최대 2 GB**(STATE 확정, 십진 2,000,000,000 바이트). `FILE_OFFER.total_size`가 이를 넘고 경로가 중계이면 `ERR_RELAY_SIZE_LIMIT`. 같은 Wi-Fi가 되면 직접으로 안내.
- 직접 경로 1회 한도: 프로토콜상 제한 없음. 앱 한도는 미확정.

| 기능 | 직접 | 중계 |
|---|---|---|
| 파일 전송 | 가능 | 가능(2 GB 이하, 월 파일 한도 안) |
| 클립보드 | 가능 | 가능(소형 메시지) |
| 알림(받기·닫기·답장) | 가능 | 가능(소형 메시지, TTL 5분) |
| 문자(SMS 목록·수신·보내기) | 가능 | 가능(소형 메시지) |
| 전화(알림·받기/거절·걸기) | 가능 | **불가**(LAN만, **확정**) |
| 작업 이어하기(PAGE_HANDOFF) | 가능 | **불가**(LAN만, **확정**) |
| 사진 모아 보내기 | 가능 | 불가(같은 Wi-Fi만, STATE) |
| 화면 공유 | 가능 | 불가(같은 Wi-Fi만, STATE) |

불가 기능이 중계로 요청되면 `ERR_ROUTE_NOT_ALLOWED`. 불가 기능의 메시지가 중계 inbox에서 발견되면 처리하지 않고 삭제한다.

### 6.7 중계 경로 보안 (종단 암호화, 확정)
- Firebase 연결 자체는 TLS지만 Firebase 서버(구글)가 내용을 볼 수 있으므로, **중계로 올리는 모든 프레임은 4.8에서 받은 마스터 키로 파생한 방향별 키로 AES-256-GCM 종단 암호화**한다. 파일 청크도 포함. 알고리즘: AES-256-GCM, 키 파생 HKDF-SHA-256.
- **무엇을 암호화하나**: 프레임 **전체**(헤더 34바이트 + 본문)를 평문으로 보고 암호화한다. 따라서 메시지 종류, 파일 이름·크기 목록·전체 해시, 청크 해시(FILE_DATA 앞머리), 요청 ID가 모두 암호문 안에 있다. Firebase에는 평문 정보가 남지 않는다(위 6.3에 적은 기기 ID·크기·시각·청크 번호 제외).
- **키와 nonce (모두 12바이트 nonce, 키는 방향별)**
  | 대상 | 키 | nonce | AAD(인증만 되는 데이터) |
  |---|---|---|---|
  | 제어 프레임(inbox) | `K_ctl(보내는->받는)` | **무작위 12바이트**(프레임마다 새로 뽑아 inbox 항목의 `n`에 평문으로 둔다) | `sender_id \|\| receiver_id \|\| exp(8바이트 BE) \|\| ke(4바이트 BE)` |
  | 파일 청크 | `K_chunk(보내는->받는, transfer_id, salt)` | `file_index`(4바이트 BE) \|\| `chunk_index`(4바이트 BE) \|\| `0x00000000` | `transfer_id \|\| file_index \|\| chunk_index \|\| sender_id` |
  - 방향별 키라서 같은 (키, nonce)가 두 방향에서 겹치지 않는다. **제어 프레임의 nonce는 카운터가 아니라 무작위**라서 백업 복원·기기 복제로 request_id 카운터가 되돌아가도 (키, nonce) 중복이 생기지 않는다(96비트 무작위 nonce 충돌 확률은 개인용 사용량에서 무시할 수준).
  - **청크는 전송 시도마다 새 `salt`(16바이트 난수)를 HKDF `info`에 넣어** 키를 새로 파생한다. "시도"는 보내는 쪽이 한 전송의 청크 올리기를 (재)시작할 때마다 하나다(앱 재시작·경로 전환·재개 포함). 같은 시도 안에서는 `(file_index, chunk_index)`가 유일하므로 nonce가 겹치지 않고, 같은 청크를 다른 시도에서 다시 올리면 키 자체가 다르다. `salt`는 청크 노드에 평문으로 함께 둔다(6.3).
  - **같은 `transfer_id`·`file_index`·`chunk_index`에서 평문이 달라지면 거부**한다. 받는 쪽은 이미 저장한 청크와 같은 번호의 청크가 다시 오면 평문의 SHA-256이 저장된 청크와 같은지 확인하고, **다르면 `ERR_INTEGRITY`(3003)로 그 전송을 취소**한다(파일이 도중에 바뀐 것은 새 `transfer_id`로 보내야 한다, 5.6). 같으면 중복으로 보고 버린다.
- **순방향 비밀성은 없다.** 마스터 키가 노출되면 과거 캡처분을 복호화할 수 있다(개인용 v1의 단순화, 4.8).
- 재전송 방지: 받는 쪽은 `sender_id`별로 마지막으로 처리한 `(ke, request_id)`(영속 저장)를 사전식으로 비교해 **그보다 큰 것만** 처리한다(직접 경로의 단순 request_id 비교와 다르다, 1.2). `ke`가 자기가 가진 현재 key_epoch와 다르면 폐기한다. 처리 후 삭제하므로 재전송 위험은 작다. AAD에 `exp`와 `ke`를 넣어 만료 시각·epoch 조작도 검출한다.
- 복호화 실패(태그 불일치)는 해당 항목을 폐기하고 `ERR_INTEGRITY`를 소형 오류 메시지로 보내거나(가능하면) 무시한다. 연속 3회 실패하면 중계 키 문제로 보고 `ERR_RELAY_KEY_MISSING`(4006)을 사용자에게 알리고 "다시 페어링" 안내를 띄운다.
- 청크는 AES-GCM 인증 태그로 변조를 검출하고 그 뒤 SHA-256(필수)으로 다시 확인한다(이중 확인).
- 크기 정보(meta.total_size 등)와 시각은 Firebase에 보인다. `meta`에 파일 이름을 넣지 않는다.
- DB 읽기 규칙 요점(구체 파일은 `firebase/`에서): 자신이 받는 경로만 읽기, `peers`에 등록된 UID만 자기 경로에 쓰기, 노드 크기 제한, 사용자 목록 조회 금지, 사용량 노드는 숫자 증가만 허용.

### 6.8 프로젝트 목록 확장 여지
- 현재 Firebase 프로젝트는 1개. 나중에 월 한도를 넓히려고 프로젝트를 늘릴 수 있게 **앱은 프로젝트 정보를 하드코딩하지 않고 설정 목록으로 읽는다**.
- 설정 형식 예(앱 내부 설정 또는 최초 페어링 때 교환):

```json
{
  "relay_projects": [
    {
      "id": "linkbridge-233ce",
      "db_url": "https://linkbridge-233ce-default-rtdb.asia-southeast1.firebasedatabase.app",
      "monthly_limit_bytes": "9000000000",
      "priority": 1,
      "enabled": true
    }
  ]
}
```
- 여러 프로젝트가 되면 `usage`는 프로젝트별로 센다. 한 전송은 시작할 때 프로젝트 하나를 골라 끝까지 쓴다(전송 중 프로젝트 이동 금지). 현재 프로젝트가 정지(한도)되면 다음 우선순위 프로젝트를 쓴다.
- 프로젝트 목록 배포 방식, 기기 간 동기화, 앱 키(`google-services` 등 설정) 보관 방식은 미확정(기획서 미확정 항목). 현재는 1개이므로 구현하지 않고 구조만 열어둔다.
- 여러 프로젝트로 한도를 늘리는 것이 Firebase 약관·요금제에 문제가 없는지 **[검증 필요]**.

---

## 7. 오류 코드

`ERROR.code`는 아래 번호를 쓴다. 대역: 1xxx 프레임·프로토콜, 2xxx 인증·페어링, 3xxx 전송, 4xxx 경로·중계, 5xxx 기능·권한, 9xxx 내부. 사용자 화면 문구는 부록 D.

| 코드 | 이름 | 의미 | 치명적 | 받은 쪽 동작 |
|---|---|---|---|---|
| 1001 | ERR_BAD_MAGIC | magic 불일치 | 예 | 연결 종료 |
| 1002 | ERR_VERSION_UNSUPPORTED | 지원하지 않는 주 버전, 또는 `proto_min > proto_max`인 DEVICE_INFO | 예 | 8장 협상 실패 안내 |
| 1003 | ERR_FRAME_TOO_LARGE | 길이 제한 초과(채널·인증 전 한도) | 예 | 본문을 읽지 않고 연결 종료 |
| 1004 | ERR_MALFORMED | JSON 파싱 오류, uint64를 숫자로 보냄, 중복 키 등 | 아니오 | 해당 요청 폐기 |
| 1005 | ERR_UNKNOWN_TYPE | 모르는 메시지 유형(인증 후) | 아니오 | 무시 후 ERROR(필수 유형이면) |
| 1006 | ERR_MISSING_FIELD | 필수 필드 없음 | 아니오 | 요청 거절 |
| 1007 | ERR_REQUEST_ID_REUSED | request_id가 마지막 처리값 이하(직접 경로, 중계는 `(ke, request_id)` 기준) | 아니오 | 요청 거절 |
| 1008 | ERR_RATE_LIMITED | 너무 자주 요청 | 아니오 | 대기 후 재시도 |
| 1009 | ERR_PRE_AUTH_TYPE | 인증 전에 허용되지 않은 메시지 유형 | 예 | 연결 종료 |
| 1010 | ERR_TIMEOUT | 읽기·핸드셰이크 시간 초과(슬로우로리스 방어) | 예 | 연결 종료 |
| 1011 | ERR_CLOCK_SKEW | 시계 오차 ±60초 초과(QR 만료 판정 등) | 아니오 | 안내 |
| 2001 | ERR_AUTH_FAILED | 인증서 지문 불일치, 서명 검증 실패 등 | 예 | 연결 종료, 사용자 알림 |
| 2002 | ERR_NOT_PAIRED | 페어링 안 된(해제된) 기기 | 예 | 연결 종료 |
| 2003 | ERR_PAIR_CODE_INVALID | 코드 증거 불일치·코드 만료(모드 전체 5회 초과 시 모드 종료) | **예** | 연결 종료. 모드 종료 여부는 전역 카운트로 판단 |
| 2004 | ERR_PAIR_REJECTED | 사용자 거절 | **예** (페어링 연결 종료) | 종료 |
| 2005 | ERR_PAIR_SAS_MISMATCH | SAS 불일치("달라요") | 예 | 폐기 |
| 2006 | ERR_PAIR_TIMEOUT | 페어링 시간 초과(120초 또는 SAS 60초) | 예 | 종료 |
| 2007 | ERR_PAIR_NOT_IN_MODE | 페어링 모드가 아닌 기기에 `lb-pair/1`로 연결 | 예 | 종료 |
| 2008 | ERR_DEVICE_LIMIT | 페어링 기기 8대 초과 | 예 | 종료 |
| 2009 | ERR_PAIR_BUSY | 이미 페어링 연결이 진행 중 | 예 | 종료 |
| 3001 | ERR_TRANSFER_UNKNOWN | 모르는 transfer_id | 아니오 | 전송 폐기 |
| 3002 | ERR_TRANSFER_REJECTED | 받는 쪽 거절 | 아니오 | 전송 종료 |
| 3003 | ERR_INTEGRITY | SHA-256/GCM 불일치 | 아니오 | 청크 재전송 또는 실패 |
| 3004 | ERR_RESUME_MISMATCH | 재개 조건 불일치 | 아니오 | 처음부터 |
| 3005 | ERR_DISK_FULL | 저장 공간 부족 | 아니오 | 전송 취소 또는 일시정지 |
| 3006 | ERR_FILE_UNREADABLE | 보내는 쪽 파일 읽기 실패 | 아니오 | 전송 취소 |
| 3007 | ERR_TOO_MANY_TRANSFERS | 동시 전송·메모리 상한 초과 | 아니오 | 대기 |
| 3008 | ERR_INVALID_FILENAME | 위험한 파일 이름(5.7) | 아니오 | 거절 |
| 3009 | ERR_CHUNK_OUT_OF_RANGE | file_index/chunk_index 범위 밖 | 아니오 | 전송 취소 |
| 3010 | ERR_WINDOW_EXCEEDED | 윈도우 초과 청크 | 아니오 | 청크 버림, 3회면 취소 |
| 3011 | ERR_INCONSISTENT_OFFER | size/chunk_count/chunk_size/total_size 불일치, chunk_size=0 등 | 아니오 | 전송 거절 |
| 4001 | ERR_ROUTE_NOT_ALLOWED | 이 경로에서 불가한 기능 | 아니오 | 안내 |
| 4002 | ERR_RELAY_QUOTA | 월 중계 한도 도달(`details`: remaining_bytes, reset_at, scope) | 아니오 | 중계 정지 안내 |
| 4003 | ERR_RELAY_SIZE_LIMIT | 중계 1회 2 GB 초과 | 아니오 | 직접 경로 안내 |
| 4004 | ERR_RELAY_UNAVAILABLE | Firebase 연결 실패·로그인 실패 | 아니오 | 재시도 |
| 4005 | ERR_PEER_OFFLINE | 상대 기기 오프라인(중계) | 아니오 | 대기 또는 취소 |
| 4006 | ERR_RELAY_KEY_MISSING | 중계 키 없음·복호화 연속 실패 | 아니오 | 다시 페어링 안내 |
| 4007 | ERR_PEER_REVOKED | 상대가 페어링을 해제함(UNPAIR 수신 또는 중계 접근 거부) | 아니오 | 목록에서 제거 안내 |
| 5001 | ERR_PERMISSION_DENIED | 앱 권한 없음(알림 접근, SMS 등) | 아니오 | 사용자 안내 |
| 5002 | ERR_FEATURE_DISABLED | 상대가 기능 끔 | 아니오 | 안내 |
| 5003 | ERR_FEATURE_UNSUPPORTED | 지원 안 함 | 아니오 | 안내 |
| 5004 | ERR_USER_DECLINED | 사용자가 거절(화면 공유 허용 창 등) | 아니오 | 안내 |
| 9001 | ERR_INTERNAL | 예상 못한 내부 오류 | 아니오 | 로그(민감정보 제외) |

---

## 8. 버전 호환성 규칙

1. **협상 기준은 `DEVICE_INFO`의 `proto_min`~`proto_max`**다. 양쪽 범위가 겹치면 **겹치는 가장 높은 값**(= `min(proto_max_a, proto_max_b)`, 단 `max(proto_min_a, proto_min_b)` 이상일 때)을 연결의 주 버전으로 쓴다. 겹치지 않으면 `ERR_VERSION_UNSUPPORTED`(1002) 후 종료하고 "앱 업데이트 필요"를 표시한다.
2. **`proto_min > proto_max`인 DEVICE_INFO는 잘못된 값이므로** 1002로 거부한다.
3. **헤더 `version`이 다른 주 버전이면**(DEVICE_INFO 교환 전 포함) 자기 지원 범위 밖인 프레임에 1002를 보내고 닫는다. 협상이 끝난 연결에서는 모든 프레임의 헤더 `version`이 협상된 값과 같아야 한다.
4. **같은 주 버전 안**에서는 하위 호환만 허용한다:
   - JSON에 필드를 **추가**하는 것은 허용(받는 쪽은 모르는 필드 무시).
   - 필수 필드 삭제, 필드 의미·형식 변경, 헤더 크기 변경은 금지(주 버전을 올림).
   - 새 메시지 유형 추가는 허용. 모르는 유형은 1005로 처리하되 연결은 유지(인증 전에는 1009).
5. 기능 사용은 `features` 교집합으로만 한다.
6. 앱 버전(`app_version`)과 프로토콜 버전은 별개다. 프로토콜 변경은 이 문서 개정 이력에 기록한다.
7. **헤더 고정성**: v1 헤더(34바이트)는 바꾸지 않는다. 헤더 변경이 필요하면 v2로 올린다. ALPN 문자열(`lb/1`, `lb-pair/1`)도 주 버전을 따른다(v2는 `lb/2`).
8. 중계 경로 접두사 `/v1/`도 주 버전을 따른다. 새 주 버전은 `/v2/`를 새로 쓰고 기존 `/v1/`과 병행한다.
9. 예약(`flags` 비트2~7)은 0으로 보내고 받는 쪽은 무시.
10. 현재 상태: v1은 초안이며 구현 전까지 호환 약속을 하지 않는다(0.x 단계에서 변경 가능).

---

## 9. 확장(플러그인) 방식

- v1 범위: 새 기능을 **메시지 유형 추가 없이** 붙일 수 있도록 `EXT_MESSAGE`(0x0F01) 하나를 열어둔다. 앱 내부에서 기능 모듈을 추가하는 용도이며, 외부 사용자가 임의 코드를 올리는 플러그인은 v1 범위 밖.
- 구조:

```json
{
  "ext": "com.linkbridge.example",
  "ext_version": 1,
  "kind": "request",
  "data": { }
}
```
| 필드 | 설명 |
|---|---|
| ext | 확장 이름(역도메인 형식). `com.linkbridge.*`는 공식 확장용 예약 |
| ext_version | 확장 자체 버전 |
| kind | `request` / `response` / `event` |
| data | 확장이 정한 JSON(전체 본문 64 KiB 한도 적용. 64비트 정수는 1.6 규칙) |

- 기능 광고: DEVICE_INFO의 `features`에 `ext:<이름>` 형태로 적는다. 상대가 모르면 보내지 않는다.
- 모르는 확장 메시지를 받으면 무시하고 `ERR_FEATURE_UNSUPPORTED`로 응답(요청형일 때만).
- 확장은 인증된 연결(`lb/1`, DEVICE_INFO 이후)에서만 처리. 페어링 전 연결에서는 거부(1009).
- 확장은 이 문서의 보안 요구(10장)를 지켜야 한다. 확장 데이터가 민감하면 로그에 남기지 않는다.
- 새 기능이 오래 쓰이면 정식 메시지 유형(번호 대역 할당)으로 승격하고 문서에 올린다.
- 미확정: 확장 등록·관리 방식, 확장별 권한 모델 -> 기획서 미확정 항목.

---

## 10. 보안 요구

### 10.1 일반
1. 모든 직접 연결은 TLS 1.3 상호 인증 + 공개키 고정(4.5). 인증 전에는 1.4의 화이트리스트 유형만 처리하며, 허용 크기·시간 제한(1.4)을 지킨다.
2. 중계 경로의 모든 프레임은 종단 암호화(6.7). RELAY_KEY가 없으면 중계를 켜지 않는다(`ERR_RELAY_KEY_MISSING`).
3. 받은 파일 이름은 5.7의 규칙으로 검증한다(`ERR_INVALID_FILENAME`). 저장 위치는 앱이 정한 폴더 안으로 제한.
4. 받은 파일은 자동 실행하지 않는다. 열기는 사용자 동작으로만.
5. 받은 URL은 http/https만. 자동 열기는 하지 않고 사용자 확인 후.
6. 페어링되지 않은 기기의 요청에는 응답하지 않는다(연결 종료). 페어링 연결은 페어링 모드에서 1개만.
7. 장기 개인키는 OS 보안 저장소에 두고(4.2: Android만 하드웨어 보관을 기대) 로그·백업·크래시 보고에 포함하지 않는다.
8. 중계 마스터 키(RELAY_KEY)도 같은 수준으로 보관한다.

### 10.2 로그에 남기지 말 것
로그(콘솔, 파일, 크래시 보고, 분석)에 **다음을 절대 남기지 않는다**:
- 개인키, 일회용 페어링 코드, 중계 마스터 키·파생 키, Firebase 인증 토큰, 공유 비밀
- 클립보드 내용 전체
- 알림 제목·본문, 문자 본문, 전화번호, 연락처 이름
- 열린 페이지 URL 전체(쿼리·경로 포함)
- 파일 내용. 파일 이름도 원칙적으로 남기지 않고 필요하면 해시 앞 8자나 크기로 대신 기록
- 화면 공유 프레임
- 민감 알림 "차단됨"의 내용(개수만 기록)

남겨도 되는 것: 메시지 유형 번호, 오류 코드, 크기, 청크 번호, 전송 ID, 기기 ID 앞 8자, 경로 종류(직접/중계), 시각.
- 디버그 로그는 기본 꺼짐. 켜도 위 항목은 가린다(마스킹).
- 사용자가 지원을 위해 로그를 내보낼 때 위 항목이 없는지 검사한다.

### 10.3 민감 알림·문자 필터 (폰 앱 안에서 수행)
필터는 **폰에서 전송 전에** 적용한다. 노트북이나 중계 서버에 민감 내용이 한 번도 나가지 않는 것이 요구사항이다.

| 대상 | 처리 |
|---|---|
| 인증번호(OTP) 알림·문자 | 전송하지 않음 (로컬 차단, 개수만 셈 11.4) |
| 은행·금융 앱 알림 | 전송하지 않음 (로컬 차단) |
| 메신저 앱(카카오톡 등) | 앱 이름만 전송(`app_only`) |
| 그 외 앱 | 제목·본문 전송 |

- 판별 방법: ① 앱 패키지명 목록(은행·금융·메신저). 목록은 사용자가 편집 가능하고 기본 목록은 앱에 내장. ② 문자열 패턴(예: "인증번호", "verification code", "OTP", 4~8자리 숫자와 인증 단어의 조합 등) ③ 알림 채널/카테고리 정보 **[검증 필요: Android 알림 카테고리로 구분 가능한 범위]**.
- 은행 앱 패키지명 전체 목록과 패턴 규칙은 미확정. 구현 때 초기 목록을 만들고 오탐·미탐 테스트를 한다.
- 필터 판단이 불확실하면 **차단 쪽**으로 한다(안전 기본).
- 사용자는 앱별로 **3택**(전부 보냄 / 앱 이름만 / 차단)을 설정할 수 있다.
- 클립보드: 앱이 민감 표시를 한 항목(비밀번호 관리자 등이 설정하는 민감 플래그)은 전송하지 않는다 **[검증 필요: Android ClipDescription 민감 플래그, 맥 클립보드의 비밀 표시 방식]**. 인증번호처럼 보이는 텍스트도 클립보드 자동 전송(맥 -> 갤럭시)에서는 제외할지 미확정.

### 10.4 권한 최소화
- 알림 접근, SMS, 전화, 화면 캡처, 접근성(작업 이어하기), 근처 Wi-Fi 기기(`NEARBY_WIFI_DEVICES`) 권한은 **해당 기능 스위치를 켤 때 그 권한만** 요청한다.
- 접근성 서비스는 **URL만 읽고 저장하지 않으며** URL 읽기 외 용도로 쓰지 않는다. 읽은 화면 내용을 저장·전송하지 않는다. 읽을 수 없으면 공유 버튼 방식으로 대체한다(STATE). 접근성 서비스는 Chrome·삼성 인터넷 한정 선택 기능이다(2.5).
- 각 기능은 설정에서 개별로 끌 수 있다. 끄면 해당 메시지를 보내지도 처리하지도 않고 `ERR_FEATURE_DISABLED`로 응답한다.
- 상시 연결 중임을 알림(포그라운드 서비스 알림 등)으로 사용자가 항상 알 수 있어야 한다.

---

## 11. 상태·진행률·정리 규격

### 11.1 연결 상태 정의
기기별로 아래 6가지 중 하나를 표시한다. 상태 이름은 UI 문구(`부록 D`)와 같다.

| 상태 | 조건 | 표시 |
|---|---|---|
| 연결됨 - 직접 | `lb/1` TLS 연결 성립 + DEVICE_INFO 교환 완료 | 초록 점, "같은 Wi-Fi로 연결됨" |
| 연결됨 - 인터넷 중계 | 직접 연결은 없고 중계로 통신 가능(presence 온라인 + 키 있음 + 한도 안) | 파란 점, "인터넷으로 연결됨(중계)". 이번 달 사용량 `x/9GB, N일 뒤 초기화(한국 시간)` 함께 표시 |
| 찾는 중 | 앱이 켜졌고 아직 직접 연결도 없고 중계 presence도 확인되지 않음(최대 약 15초, 초기값) | 회전 아이콘 |
| 상대 꺼짐 | 직접 연결이 없고 중계 presence가 오프라인이거나 최근 `last_seen`이 임계(초기값 90초)를 넘음 | 회색 점, "상대 기기가 꺼져 있거나 앱이 닫혀 있어요" |
| 인증 실패 | TLS 지문 불일치(`ERR_AUTH_FAILED`), 해제됨(`ERR_NOT_PAIRED`/`4007`) | 빨간 점, "다시 페어링이 필요해요" |
| 공유기 격리 의심 | 같은 Wi-Fi로 보이는데(같은 SSID/서브넷, 중계로는 상대 online) 30초 동안 mDNS 응답도 없고 저장된 IP로의 직접 연결도 실패 | 노란 점, 안내 문구 **[검증 필요]**(오탐 가능) |

### 11.2 TRANSFER_STATUS 진행 규칙
- 필드: `transfer_id`, `bytes_done`(문자열), `bytes_total`(문자열), `speed_bps`(문자열, 바이트/초), `eta_s`(정수 초 또는 null), `file_index`(현재 파일, 선택).
- 직접 경로: **받는 쪽이 최대 초당 1회**(UI 갱신과는 별개, 11.5 참조) 보낸다. 보내는 쪽은 자기 쓰기 진행으로 계산해도 된다. 중계 경로: TRANSFER_STATUS를 보내지 않는다(소형 메시지 낭비). 양쪽이 각자 누적 ACK와 업로드 진행으로 UI를 계산한다.
- `speed_bps`: 최근 **5초 이동 평균**. `eta_s` = 남은 바이트 / `speed_bps`.
- **남은 시간 표시 규칙(초기값)**: 전송 시작 후 3초 이내 또는 1 MB 미만 전송 동안은 "계산 중"으로 표시. 이후 1초에 한 번만 갱신, 값이 갑자기 흔들리지 않게 지수 이동 평균으로 보정. 표시 단위: 60초 미만 "N초", 1시간 미만 "N분", 그 이상 "N시간 M분", 24시간 이상 "하루 이상". 속도가 0이면(일시정지·끊김) "대기 중".
- UI 진행률 이벤트는 **초당 4~10회**(초기값, 11.5)로 제한한다.

### 11.3 중계 inbox·조각 처리 규칙
- **삭제 주체**: 중계 조각과 `transfers/{id}`는 **받는 기기**가 삭제한다(6.4). inbox 항목도 받는 기기가 처리 후 삭제한다.
- **삭제 실패**: 삭제 요청이 실패(네트워크 오류 등)하면 로컬 "삭제 대기 목록"에 넣고 지수 백오프(초기값 5초 시작, 최대 5분)로 재시도한다. 24시간 정리 규칙(6.4)이 마지막 안전망이다. 삭제 실패는 사용자에게 오류로 보이지 않는다(로그만).
- **이중 수신**: 받는 기기는 (1) 제어 프레임은 `sender_id`별 마지막 처리 `request_id`로, (2) 파일은 (`transfer_id`, `file_index`)의 완료 기록(저장 DB)으로 중복을 거른다. 이미 처리한 것은 다시 적용하지 않고 `duplicate`로 응답하거나 조용히 삭제한다. 알림·클립보드는 `notif_id`/`clip_id`로도 거른다.
- **ACK 후 크래시**: 순서가 "저장 -> 비트맵 기록 -> 노드 삭제 -> ACK"이므로, 크래시가 어디서 나도 (a) 비트맵 기록 전이면 노드가 남아 있어 다시 받고, (b) 비트맵 기록 후·삭제 전이면 재시작 때 비트맵을 보고 이미 저장했으므로 노드만 삭제하며, (c) 삭제 후·ACK 전이면 재시작 때 `through`를 비트맵 기준으로 다시 쓴다. 재시작 시 받는 쪽은 `TRANSFER_RESUME`(have 포함)로 상태를 맞춘다.
- **inbox 조각 정리**: 앱 시작 시 즉시, 그 뒤 6시간마다 받는 기기가 자기 inbox의 만료 항목(`exp` 지남)과 자기가 `to`인 24시간 지난 `transfers/*`를 삭제한다(6.4).

### 11.4 민감 알림 "차단됨 N건"
- 폰은 인증번호·은행 등으로 **차단한 알림의 개수만** 로컬에 저장한다(내용·앱 이름·시각은 저장하지 않음). 앱을 열면 대시보드·알림 설정에 "차단됨 N건"이 보이고, 사용자가 숫자를 눌러 초기화할 수 있다. 네트워크로는 보내지 않는다(노트북에서 "N건 차단됨"을 보여주려면 별도 메시지가 필요한데 v1은 폰 화면에서만 보임, 미확정).

### 11.5 최적화 초기값 (실측 전 임시)
| 항목 | 초기값 | 측정 방법은 기획서 부록 D |
|---|---|---|
| PING 간격 | 평상시 15초, 화면 꺼짐/Doze 60초 이상 | |
| mDNS 탐색 | 연결 성립 후 중지, 끊기면 재시작 | |
| 진행률 UI 이벤트 | 초당 4~10회 | |
| 데스크톱 유휴 | CPU 1% 미만, 메모리 150 MB 이하 | |
| 소형 메시지 지연 | 직접 300 ms, 중계 2초 | |

### 11.6 사진 동기화 처리 규칙(참고)
- 해시 캐시(경로, 크기, mtime -> SHA-256)로 재계산 방지. **충전 중에** 대량 처리(배터리 소모 방지). 한 FILE_OFFER에 100~200개 묶음(5.1). 같은 Wi-Fi + 노트북 연결 시에만(F8).

---

## 부록 A. 개정 이력
| 날짜 | 변경 |
|---|---|
| 2026-12-07 | 초안 1 작성 |
| 2026-12-07 | 초안 2: 6부서 검토 결과 반영. P-256 고정, ALPN 구분, RELAY_KEY·중계 종단 암호화 확정, 사용량 기준을 받는 기기 다운로드로 변경, 프레임 request_id/데이터 상한/길이 검사/uint64 규칙, SAS 비송신·직렬화 확정, 파일명·오퍼 검증, 양방향 재개, 오류 코드 확장, 상태·UX 규격(11장, 부록 D), 테스트 벡터 목록(부록 C) |
| 2026-12-07 | 초안 3: 테스터·오류·연구개발 3부서 검토 반영. SAS 커밋-공개(PAIR_ACCEPT는 `commit_b`만, PAIR_REVEAL 신설)와 TLS exporter 채널 바인딩, 코드 80비트(16자)·정규화·수동 경로 SAS 필수, PAIR 공개키=TLS 인증서 키·서명 검증 구조(Verified), 중계 nonce(제어 무작위·청크 시도별 salt)·복원 시 재페어링, UNPAIR 인증 전 예외·ACK·중복 제거·key_epoch, RELAY_KEY 권한·단조 epoch, 2003 치명, 응답 `in_reply_to` 대상, have_bitmap 형식·한도·chunk_count 상한, 코드 정규화, 120초=코드 사용 시간, 파일명 규칙 보강(full case folding·위첨자·장치 이름·U+061C/206A~F), uint64 선행 0 금지, flags 마지막 조각 비트 예약화, 인증 전 magic 즉시 거부, 중계 한도 보정(`reserved`/`down`)·월 역행 무시·소형 remaining_bytes, 테스트 벡터 위치 `core/tests/vectors/` |

## 부록 B. 이 문서의 미확정 사항 요약
(상세는 `docs/기획서-v1.1.md` 맨 아래 '미확정 항목'과 '1단계 전/중 실험' 표)
- 실기기 mTLS 양방향(Android Keystore P-256 포함), rustls에서 OS 저장소 키 서명
- 화면 공유 코덱·전달 방식(H.264/WebCodecs 가능 여부, MJPEG 대안)
- 중계 단일 노드 최대 크기·청크 크기 최종값, 중계 처리량, 앱 카운트와 콘솔 값 대조 계수(+10% 초기값)
- Firebase 실제 요금제·한도 기준, 소형 메시지 상한 수치
- 접근성 URL 읽기 성공률, 직접 설치 마찰(제한된 설정, Auto Blocker, 개발자 확인 정책)
- 멀티 프로젝트 배포·동기화 방식, 익명 UID 변경 시 재연결
- 문자(SMS) 길이·MMS/RCS 지원 범위, 민감 필터 목록

## 부록 C. 테스트 벡터 작성 목록 (값은 구현 단계에서 계산)
위치(확정): **`core/tests/vectors/*.json`**(생성기 `gen_vectors.py`와 같은 폴더. 이전 표기 `protocol/testvectors/`는 폐기). `lb-core`의 `cargo test`와 Android JVM 단위 테스트가 **같은 파일**을 읽어 같은 결과를 내야 한다. 기대값은 `gen_vectors.py`가 Rust 구현과 독립적으로(Python 표준 라이브러리, TV-11은 `cryptography`) 계산한다. 아래는 각 벡터의 내용이다.

| 번호 | 이름 | 입력 | 기대 출력 |
|---|---|---|---|
| TV-01 | 고정 바이트 헤더 | 제어/데이터/응답 비트 조합별 헤더 필드값 | 34바이트 hex (필드 오프셋 확인) |
| TV-02 | 헤더 오류 | magic 불일치, 미지원 버전, length 한도 초과(제어 64 KiB+1, 인증 전 16 KiB+1, 데이터 1 MiB+1) | 오류 코드 1001/1002/1003 |
| TV-03 | 데이터 앞머리 | transfer_id, file_index, chunk_index, 해시 생략(0)/있음 | 56바이트 앞머리 hex, 최대 데이터 1,048,520 경계 |
| TV-04 | uint64 문자열 | 2^53 이상 size, 숫자로 온 uint64, 중복 키 JSON | 파싱 결과/1004 |
| TV-05 | 길이 접두 직렬화 | 임의 필드 목록 | 바이트열 hex |
| TV-06 | SAS 계산 | 고정 `nonce_a`, `nonce_b`, SPKI 2개, device_id 2개, **TLS exporter 32바이트** | h의 앞 3바이트, 20비트 값, 6자리 SAS (앞 0 패딩 사례 포함). 커밋 `commit_b` 계산·대조 사례 포함 |
| TV-07 | pair_code_proof HMAC | 고정 16자 code, device_id_new, commit_b, nonce_a, SPKI, 지문, exporter | HMAC 기대값 hex, 코드 정규화 사례(대소문자·하이픈·공백·Crockford 별칭 O/I/L)와 거부 사례(NBSP·전각·길이 오류·`U`) |
| TV-08 | PAIR_CONFIRM 서명 대상 | 고정 입력(exporter 포함), role 2종 | 서명 대상 바이트열 hex (서명 자체는 키 의존이라 `SigVerifier` 목(mock)으로 Verified 생성 경로를 확인) |
| TV-09 | 지문 | 고정 SPKI DER | SHA-256 hex, TXT용 앞 8/16자 |
| TV-10 | TXT n 잘림 | 32바이트 경계의 한글·이모지·결합 문자 이름 | 잘린 UTF-8 바이트열 |
| TV-11 | 중계 nonce·키 파생 | 고정 마스터 키, id_a, id_b, transfer_id, salt, file_index, chunk_index, 제어 nonce·exp·ke | HKDF 출력 hex(`K_ctl`, `K_chunk`), 청크 nonce hex, AAD hex, AES-256-GCM 암호문·태그 hex, 복호 라운드트립과 변조 거부 |
| TV-12 | 악성 파일명 목록 | `../a`, `a/b`, `a\b`, `.`, `..`, `con`, `CON.txt`, `a.`, `a `, 255/256바이트, NFD/NFC 쌍, 대소문자만 다른 쌍, 제어문자·양방향 서식 문자, 빈 이름, 잘못된 UTF-8, 드라이브 표기 | 결과(거절/치환/통과)와 최종 이름 |
| TV-13 | 오퍼 일관성 | chunk_size=0, chunk_count 불일치, 합계 불일치, 0바이트 파일, 마지막 청크 크기 | 허용/3011 |
| TV-14 | 재개 비트맵 | 청크 수신 순서(중복·역순·범위 밖) | `have` 범위, `ack_through`, 3009 |
| TV-15 | 사용량 계산 | 예약 블록·+10% 계수·월 경계(KST 23:59:59/00:00:00)·반환 | 예약 허용/거부, `remaining_bytes`, `reset_at` |
| TV-16 | 버전 협상 | proto 범위 조합(겹침, 불겹침, min>max) | 선택 버전/1002 |
| TV-17 | 페어링 상태기계 | 이벤트 시퀀스(코드 5회 오류, 동시 연결, 120초, SAS 달라요, 기기 8대) | 상태 전이와 오류 코드 |
| TV-18 | 코드 형식 | 80비트 난수 10바이트 | 16자 Crockford 인코딩, 4-4-4-4 표기, 정규화 왕복 |

## 부록 D. 오류 코드별 사용자 문구표
각 문구는 **한 줄에 "무슨 일 + 다음에 할 일"**을 담는다. 앱 화면에는 오류 코드 숫자를 보여주지 않고(상세 보기에서만), 이 문구를 쓴다.

| 코드 | 사용자 문구 |
|---|---|
| 1001, 1004, 1006 | 상대 앱과 통신 형식이 맞지 않았어요. 두 기기 모두 최신 앱인지 확인해 보세요. |
| 1002 | 상대 앱 버전이 너무 달라 연결할 수 없어요. 두 기기의 앱을 모두 업데이트해 주세요. |
| 1003, 1009 | 이상한 데이터가 들어와 연결을 끊었어요. 잠시 후 다시 연결해 보세요. |
| 1005 | 상대 앱이 아직 지원하지 않는 기능이에요. 상대 앱을 업데이트해 주세요. |
| 1007 | 같은 요청이 두 번 들어와 무시했어요. 별도 조치는 필요 없어요. |
| 1008 | 요청이 너무 많아요. 잠시 후 다시 시도해 주세요. |
| 1010 | 연결이 너무 느려 끊겼어요. Wi-Fi 상태를 확인하고 다시 연결해 보세요. |
| 1011 | 두 기기의 시계가 1분 넘게 달라요. 날짜·시간을 자동으로 맞추고 다시 시도해 주세요. |
| 2001 | 상대 기기를 확인하지 못했어요. 설정에서 이 기기를 지우고 다시 페어링해 주세요. |
| 2002, 4007 | 상대가 페어링을 해제했어요. 계속 쓰려면 다시 페어링해 주세요. |
| 2003 | 코드가 맞지 않아요. 상대 화면의 코드를 다시 확인해 입력해 주세요. |
| 2004 | 상대가 연결을 거절했어요. 상대 기기에서 '허용'을 누른 뒤 다시 시도해 주세요. |
| 2005 | 숫자가 달라서 연결을 취소했어요. 주변에 낯선 기기가 없는지 보고 처음부터 다시 해 주세요. |
| 2006 | 시간이 지나 페어링이 끝났어요. 맥에서 '폰 연결'을 다시 눌러 새로 시작해 주세요. |
| 2007 | 상대가 아직 페어링 모드가 아니에요. 상대 기기에서 '폰 연결'을 먼저 눌러 주세요. |
| 2008 | 연결할 수 있는 기기는 8대까지예요. 안 쓰는 기기를 목록에서 지우고 다시 시도해 주세요. |
| 2009 | 다른 기기가 이미 연결 중이에요. 잠시 후 다시 시도해 주세요. |
| 3001 | 이미 끝났거나 취소된 전송이에요. 필요하면 파일을 다시 보내 주세요. |
| 3002 | 상대가 파일 받기를 거절했어요. 상대에게 받을 수 있는지 물어봐 주세요. |
| 3003 | 파일이 전송 중 손상됐어요. 같은 파일을 다시 보내 주세요. |
| 3004 | 이어 보내기를 할 수 없어요(파일이 바뀜). 처음부터 다시 보내 주세요. |
| 3005 | 저장 공간이 부족해요. 공간을 비우고 '이어 받기'를 눌러 주세요. |
| 3006 | 보내려는 파일을 읽을 수 없어요. 파일이 아직 있는지 확인하고 다시 선택해 주세요. |
| 3007 | 한 번에 보낼 수 있는 파일이 많아요. 진행 중인 전송이 끝난 뒤 다시 보내 주세요. |
| 3008 | 파일 이름이 안전하지 않아 받지 않았어요. 보내는 쪽에서 이름을 바꿔 다시 보내 주세요. |
| 3009, 3010, 3011 | 전송 정보가 맞지 않아 취소했어요. 파일을 다시 선택해 처음부터 보내 주세요. |
| 4001 | 이 기능은 같은 Wi-Fi에서만 쓸 수 있어요. 두 기기를 같은 Wi-Fi에 연결해 주세요. |
| 4002 (파일) | 이번 달 인터넷 중계 사용량을 다 썼어요. {N}일 뒤({날짜}, 한국 시간)에 다시 쓸 수 있어요. 급하면 같은 Wi-Fi로 보내 주세요. |
| 4002 (소형) | 이번 달 인터넷 중계 알림·메시지 한도를 다 썼어요. {N}일 뒤 다시 쓸 수 있어요. 지금은 같은 Wi-Fi에서만 동작해요. |
| 4003 | 인터넷 중계로는 2GB까지만 보낼 수 있어요. 같은 Wi-Fi에서 보내거나 파일을 나눠 보내 주세요. |
| 4004 | 인터넷 중계 서버에 연결하지 못했어요. 인터넷 연결을 확인하고 잠시 뒤 다시 시도해 주세요. |
| 4005 | 상대 기기가 꺼져 있어요. 상대 앱을 켜면 이어서 보낼게요. 기다리지 않으려면 '취소'를 눌러 주세요. |
| 4006 | 인터넷 중계용 보안 키가 없어요. 두 기기를 같은 Wi-Fi에서 다시 페어링해 주세요. |
| 5001 | 필요한 권한이 꺼져 있어요. 설정에서 '{권한 이름}' 권한을 켜 주세요. |
| 5002 | 상대 기기에서 이 기능이 꺼져 있어요. 상대 앱 설정에서 켜 주세요. |
| 5003 | 상대 앱이 이 기능을 지원하지 않아요. 상대 앱을 업데이트해 주세요. |
| 5004 | 상대가 요청을 허용하지 않았어요. 필요하면 상대 화면의 허용 창에서 '허용'을 눌러 주세요. |
| 9001 | 예상치 못한 문제가 생겼어요. 앱을 다시 켜 보고, 계속되면 설정의 '로그 내보내기'로 알려 주세요. |

연결 상태 문구(11.1): 연결됨-직접 "같은 Wi-Fi로 연결됨", 연결됨-인터넷중계 "인터넷으로 연결됨 · 이번 달 x/9GB, N일 뒤 초기화(한국 시간)", 찾는 중 "기기를 찾고 있어요...", 상대 꺼짐 "상대 기기가 꺼져 있거나 앱이 닫혀 있어요. 앱을 켜 보세요.", 인증 실패 "이 기기를 확인할 수 없어요. 다시 페어링해 주세요.", 공유기 격리 의심 "같은 Wi-Fi인데 기기를 못 찾아요. 공유기의 '기기 간 격리'나 게스트 Wi-Fi 설정을 확인하거나, 인터넷 중계를 쓰세요."
