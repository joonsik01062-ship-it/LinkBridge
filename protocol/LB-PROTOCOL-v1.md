# LB Protocol v1 (LinkBridge 통신 규격)

- 문서 상태: **초안 4** (제작 부서 작성). 초안 3(6부서 검토 + 테스터·오류·연구개발 3부서 검토 결과 반영)에 **사용자 요구로 빠져 있던 8개 항목**을 덧붙였다: 폴더 전송·드래그 앤 드롭(5.8~5.9), 연결 품질(12장), 설정 동기화(13장), 기기 상태·끊김 알림(14장), 로컬 SQLite(15장), 앱 모드(16장), Firebase 규칙 초안(`firebase/`, 6.1·6.3). 새 항목의 수치는 모두 **(초기값)**이고 사용자 승인 전 제안이다. 기존 확정과 부딪히는 점은 `docs/OPEN_QUESTIONS_SPEC.md`에 적었다. 확정 결정의 출처는 `docs/STATE.md`와 `docs/기획서-v1.1.md`.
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
- request_id는 기기가 가진 **영속 단조 카운터**다(직접·중계 공통; **보내는 쪽**의 규칙). 앱이 디스크에 저장하며, 크래시 후에도 줄어들지 않도록 "1000개 앞까지 미리 예약해 저장"하는 방식을 쓴다(재시작하면 예약분 뒤부터 사용, 건너뜀은 허용).
- **백업 복원·기기 복제 대책(확정: 복원 시 재페어링 강제)**: 개인키·RELAY_KEY·request_id 카운터는 **같은 보안 저장소 묶음**에 두고 OS 백업·클라우드 동기화에서 제외한다. 앱이 시작할 때 (a) 이 묶음이 없는데 페어링 기록만 남아 있거나(백업 복원), (b) 카운터가 저장해 둔 "예약 상한"보다 작게 되돌려져 있으면(롤백·복제 의심) **모든 페어링과 RELAY_KEY를 폐기하고 재페어링을 요구**한다. 기기 epoch 필드는 두지 않는다(가장 단순한 방법으로 확정). 앱을 재설치하면 새 `device_id`가 생기므로 역시 재페어링한다. AES-GCM nonce의 유일성은 이 카운터에 의존하지 않는다(6.7: 제어 프레임은 무작위 nonce, 청크는 전송 시도마다 새 salt).
- **받는 쪽(직접 경로)은 request_id를 "연결 단위"로 검사한다**(확정, 2026-12): 한 연결 안에서 받은 request_id는 **엄격히 증가**해야 한다(TLS가 순서를 보장하므로 연결 안에서는 이 검사로 충분하다). 같거나 작으면 `ERR_REQUEST_ID_REUSED`(1007)로 폐기한다(청크 재전송도 새 request_id로 보내므로 통과한다). 연결 사이의 기준은 `sender_id`별로 저장한 **영속 하한(마지막으로 받아들인 값)** 하나뿐이며, **연결이 시작될 때만** 비교한다: 연결에서 받은 첫 request_id가 이 하한보다 커야 하고, 그 뒤에는 연결 안의 직전 값만 본다. 하한은 연결이 끝날 때(와 앱이 꺼질 때) 그 연결에서 받아들인 마지막 값으로 올린다(내려가지 않는다). 그래서 **새 연결은 작은 request_id로 시작해도 된다고 가정하지 않는다**: 보내는 쪽은 영속 카운터를 쓰므로 새 연결도 이전보다 큰 값으로 시작한다. 보낸 쪽이 1007을 받으면 카운터를 상대가 말한 값 이상으로 올려 **한 번만** 다시 연결을 이어 가고, 같은 연결에서 1007을 또 받으면 연결을 닫는다(카운터 불일치가 계속되는 것을 막는다). **중계 경로는 request_id만으로 판정하지 않는다**: inbox 항목의 `ke`(key_epoch)와 request_id의 쌍 `(ke, request_id)`을 사전식으로 비교해 마지막 처리값보다 큰 것만 처리한다(6.7). 재페어링으로 key_epoch가 올라가면 카운터가 처음부터 시작해도 정상이다.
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
| 폴더 전송(5.8, 초기값) | 깊이 16, `rel_path` 512바이트(받은 원문과 NFC·치환·`(2)` 접미 뒤 최종 경로 둘 다), 폴더 전체 파일 5,000개(중계 1,000개), 빈 폴더 1,000개, **중계는 파트 20개 이하** | 넘으면 `ERR_FOLDER_LIMIT`(3012). 중계는 폴더 전체 합계 2 GB 이하 |
| 설정 동기화(13장) | 설정 항목 2,000개, 키 128자, 값 16 KiB, `SETTINGS_SYNC` 한 쪽 100항목(본문 64 KiB 안) | 넘으면 `ERR_MALFORMED` |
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
| ALPN `lb/1`, **ACK 전용 지문**(4.7-9: 이미 해제를 받은 기기가 ACK만 하러 옴) | 첫 프레임 | UNPAIR(첫 프레임, `unpair_id` 중복 제거로 ACK만 응답)·ERROR·BYE. 그 밖의 유형은 `ERR_NOT_PAIRED`(2002) |

- 위 표에 없는 유형은 `ERR_PRE_AUTH_TYPE`(1009, 치명) 후 종료. `lb-pair/1` 연결에서 FILE/CLIPBOARD/EXT 등은 절대 처리하지 않는다.
- **예외(4.8이 우선)**: `lb-pair/1` 연결에서 양쪽 PAIR_CONFIRM 검증이 끝나기 **전에** 도착한 RELAY_KEY는 표상 허용 목록에 없지만 `ERR_PRE_AUTH_TYPE`(1009)이 아니라 **`ERR_AUTH_FAILED`(2001)** 로 거부하고 연결을 닫는다. 새 기기가 보낸 RELAY_KEY도 2001이다(4.8). 구현은 이 두 경우에 1009를 쓰지 않는다.
- `lb/1` 연결에서 TLS 지문이 고정 목록에 없으면 핸드셰이크 직후 종료한다(프레임을 읽지 않는다). 단 **폐기 목록에 있고 UNPAIR가 보류 중인 지문**과 **ACK 전용 지문**(4.7-9: 이미 해제를 받은 기기가 ACK만 하러 오는 경우)은 핸드셰이크를 받아 **`lb/1` 첫 프레임으로 UNPAIR 1건만** 보내고 닫는다(4.7). 받는 쪽(해제당한 기기)은 서버 인증서가 고정 목록에 있으므로 이 UNPAIR를 인증된 것으로 취급하되, 위 표처럼 **첫 프레임일 때만** DEVICE_INFO 전에 UNPAIR를 허용한다.

**읽기 타임아웃과 슬로우로리스 방어 (초기값)**
| 항목 | 값 |
|---|---|
| TLS 핸드셰이크 완료 제한 | 10초 |
| 인증 전: 헤더 34바이트를 다 받는 제한 | 5초 |
| 인증 전: 헤더 수신 후 본문을 다 받는 제한 | 10초 |
| 인증 전: 프레임 없이 유휴 | **`lb/1`은 15초**(TLS가 끝나면 양쪽이 곧바로 DEVICE_INFO를 보내므로 짧게 두어 빈 연결이 슬롯을 쥐는 시간을 줄인다. 구현 확정: 이전 30초 표기는 15초로 통일). **`lb-pair/1`은 30초**(사람이 숫자를 비교하는 동안 기다려야 하므로. 단 **첫 프레임 PAIR_REQUEST까지는 5초**: 연결만 열고 슬롯을 쥐고 있는 기기를 줄인다) |
| 인증 전: TLS ClientHello의 **첫 바이트**가 오기까지 | 3초 (접속만 하고 아무것도 보내지 않는 연결을 빨리 끊는다) |
| 인증 전: ClientHello 크기 | 최대 16 KiB (넘으면 읽기를 멈추고 닫는다) |
| 인증 전: 건너뛸 수 있는 프레임 수(치명적이지 않은 오류·알 수 없는 프레임) | 최대 4개 (그 뒤에는 DEVICE_INFO가 없어도 연결을 닫는다. 같은 연결을 오래 끌지 못하게) |
| 인증 전 동시 연결 수 | 페어링 연결 1개(4.3: PAIR_REQUEST를 보낸 진행 중 연결 기준. 아직 PAIR_REQUEST를 보내지 않은 연결은 새 연결이 밀어낼 수 있다). 핸드셰이크 중인 연결은 슬롯과 별도로 **전체 최대 6개, 같은 IP 최대 2개**(`lb-pair/1`과 `lb/1` 합산. 근거: 폰 8대가 같은 공유기에서 동시에 다시 연결해도 6개면 충분하고, 한 기기가 여러 개를 쥐고 있는 것은 막는다. 이전의 "lb/1은 4개"는 이 값으로 통일). 핸드셰이크 자리는 접속마다 번호를 붙여 관리한다(같은 IP의 다른 접속 자리를 지우지 않는다) |
| 인증 후: 프레임 하나를 처음부터 끝까지 받는 제한 | **30초만 적용**한다(별도의 헤더 5초 제한 없음. 화면이 꺼진 느린 폰도 허용. 큰 데이터 프레임도 같음. 최소 속도가 이보다 느리면 연결 끊김으로 처리) |
| 인증 후: 잘못된 프레임(파싱 실패 등 치명적이지 않은 오류) | 60초 안에 20번을 넘으면 연결을 닫는다(`ERR_RATE_LIMITED`(1008) 후 종료. 창이 지나면 다시 센다: 오래 켜 둔 연결이 드문 오류로 언젠가 끊기지 않게 하고, 폭주는 짧은 시간에 잡는다) |
| 인증 후: PING 빈도 | 5초 안에 10개를 넘으면 `ERR_RATE_LIMITED`(1008) 후 닫는다(정상 폰은 15~120초 간격). 잘못된 PING(본문 없음 등)도 위 "잘못된 프레임"으로 센다 |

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

번호 대역: 0x00xx 연결·공통, 0x01xx 페어링, 0x02xx 파일, 0x03xx 클립보드·이어하기, 0x04xx 알림·전화·문자, 0x05xx 화면 공유, **0x06xx 설정·기기 상태(초안 4)**, 0x0Fxx 확장/오류. 응답은 `flags`의 응답 비트와 `in_reply_to`로 답한다.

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
| 0x0302 | PAGE_HANDOFF | 제어 | 양방향 | 열린 페이지(URL) 이어하기 (직접·중계, 중계는 소형 메시지) |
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
| 0x0501 | SCREEN_START_REQUEST | 제어 | controller -> source | 화면 공유·원격 조작 시작 요청 |
| 0x0502 | SCREEN_START_ACCEPT | 제어 | source -> controller | 시작 수락(스트림 정보) |
| 0x0503 | SCREEN_STOP | 제어 | 양방향 | 화면 공유 종료 |
| 0x0504 | SCREEN_STATUS | 제어 | 양방향 | 해상도·프레임 상태 / 수신 상태 |
| 0x0505 | SCREEN_DATA | 데이터 | source -> controller | 영상 조각 (2.7) |
| 0x0506 | INPUT_EVENT | 제어 | controller -> source | 원격 조작 입력(포인터·키·글자, 2.7) |
| 0x0601 | SETTINGS_SYNC | 제어 | 양방향 | 기기 간 설정 동기화: 요약·변경분·값 요청(13.3) |
| 0x0602 | SETTINGS_SYNC_RESULT | 제어 | 받은 쪽 -> 보낸 쪽 | 설정 반영·확인 대기·거절 결과(13.3) |
| 0x0603 | LAYOUT_LIST_REQUEST | 제어 | 폰 -> 노트북 | 열린 창·모니터 목록 요청(2.9) |
| 0x0604 | LAYOUT_LIST | 제어 | 노트북 -> 폰 | 모니터·창 목록 또는 오류(2.9) |
| 0x0605 | LAYOUT_APPLY | 제어 | 폰 -> 노트북 | 그린 칸대로 창 배치(2.9) |
| 0x0606 | LAYOUT_RESULT | 제어 | 노트북 -> 폰 | 배치·되돌리기 결과(2.9) |
| 0x0607 | LAYOUT_UNDO | 제어 | 폰 -> 노트북 | 마지막 배치 되돌리기(2.9) |
| 0x0610 | DEVICE_STATUS | 제어 | 양방향 | 배터리·네트워크 등 바뀌는 기기 상태(14.2) |
| 0x0701 | WEB_TABS_REQUEST | 제어 | 폰 -> 노트북 | 브라우저 탭 목록 요청(2.10) |
| 0x0702 | WEB_TABS | 제어 | 노트북 -> 폰 | 탭 목록과 연결 상태(2.10) |
| 0x0703 | WEB_CMD | 제어 | 폰 -> 노트북 | 브라우저 조작 명령: 클릭·글자 입력·스크롤·이동 등(2.10) |
| 0x0704 | WEB_RESULT | 제어 | 노트북 -> 폰 | 명령 결과(상태·요소 목록 등, 2.9) |
| 0x0901 | QUICK_SEND | 제어 | 폰 -> 노트북 | 글·서명 그림 보내기: 클립보드·커서 입력·파일 저장(2.12) |
| 0x0902 | QUICK_RESULT | 제어 | 노트북 -> 폰 | 보낸 결과(2.11) |
| 0x0B01 | VAULT_STATUS_REQUEST | 제어 | 폰 -> 노트북 | 안전 금고 상태 요청(이 폰을 받는 쪽으로 기억시킴, 2.11) |
| 0x0B02 | VAULT_STATUS | 제어 | 노트북 -> 폰 | 금고 상태(켜짐·폴더 이름·추적 파일 수, 2.11) |
| 0x0B03 | VAULT_OFFER | 제어 | 노트북 -> 폰 | 새 버전 알림(상대 경로·해시·크기, 내용 없음, 2.11) |
| 0x0B04 | VAULT_WANT | 제어 | 폰 -> 노트북 | 알린 버전의 내용 요청(2.12) |
| 0x0B05 | VAULT_DATA | 제어 | 노트북 -> 폰 | 버전 내용(base64, 40 KiB 이하, 2.12) |
| 0x0B06 | VAULT_RESTORE | 제어 | 폰 -> 노트북 | 복원 요청: 이름과 내용을 보내 '복원본' 폴더에 새 파일로(2.12) |
| 0x0B07 | VAULT_RESTORE_RESULT | 제어 | 노트북 -> 폰 | 복원 결과(2.12) |
| 0x0B08 | VAULT_PIN | 제어 | 폰 -> 노트북 | 버전 고정·해제를 노트북 보관소에도 알림(2.12) |
| 0x0C01 | AUDIO_START_REQUEST | 제어 | 폰 -> 노트북 | 소리 넘겨받기 시작 요청: 노트북 소리를 폰으로(`audio_cast`, 직접 연결만) |
| 0x0C02 | AUDIO_START_ACCEPT | 제어 | 노트북 -> 폰 | 위 요청의 수락·거절과 형식(48 kHz·16비트·스테레오 PCM) |
| 0x0C03 | AUDIO_STOP | 제어 | 양방향 | 소리 넘겨받기 끝내기 |
| 0x0C04 | AUDIO_DATA | 데이터 | 노트북 -> 폰 | 소리 조각(PCM 10~20 ms) |
| 0x0C05 | AUDIO_STATE | 제어 | 폰 -> 노트북 | 소리 받는 쪽의 상태(밀림 등, 노트북이 조각 크기를 맞춘다) |
| 0x0D01 | CMD_REQ | 제어 | 폰 -> 노트북 | 글과 명령 실행 요청: 목록·실행·안전 동작·취소(2.21, 직접 연결만) |
| 0x0D02 | CMD_STATE | 제어 | 노트북 -> 폰 | 위 요청의 진행·결과(승인 대기·실행 중·출력, 2.21, 직접 연결만) |
| 0x1301 | FIND_REQ | 제어 | 폰 -> 노트북 | 내 자료 찾기·질문·열기·폰으로 받기 요청(2.25) |
| 0x1302 | FIND_RES | 제어 | 노트북 -> 폰 | 위 요청의 결과(2.25) |
| 0x1303 | SNAP_REQ | 제어 | 폰 -> 노트북 | 화면 조준: 창 목록·창/영역 사진 요청(2.25) |
| 0x1304 | SNAP_RES | 제어 | 노트북 -> 폰 | 위 요청의 결과(2.25) |
| 0x1305 | BLOB_REQ | 제어 | 폰 -> 노트북 | 노트북이 올려 둔 덩어리(파일·사진)를 한 조각씩 요청·삭제(2.25) |
| 0x1306 | BLOB_RES | 제어 | 노트북 -> 폰 | 덩어리 한 조각(base64, 32 KiB 이하)(2.25) |
| 0x1501 | SCREEN_CURSOR | 제어 | 노트북 -> 폰 | 노트북 커서 위치·모양(영상과 따로, 2.40) |
| 0x1502 | SCREEN_CLOCK_PING | 제어 | 폰 -> 노트북 | 시계 맞춤 질문(지연 측정, 2.40) |
| 0x1503 | SCREEN_CLOCK_PONG | 제어 | 노트북 -> 폰 | 시계 맞춤 답(2.40) |
| 0x1504 | SCREEN_FRAME_TIMING | 제어 | 노트북 -> 폰 | 영상 한 장의 캡처·압축 시간(2.40) |
| 0x0A01 | GUARD_CMD | 제어 | 폰 -> 노트북 | 지킴이 켜기·끄기·잠금 취소·상태(2.20) |
| 0x0A02 | GUARD_STATE | 제어 | 노트북 -> 폰 | 지킴이 상태·경보(2.20) |
| 0x0A11 | WATCH_CMD | 제어 | 폰 -> 노트북 | 끝나면 알림 지정·해제·프로그램 목록(2.20) |
| 0x0A12 | WATCH_STATE | 제어 | 노트북 -> 폰 | 감시 목록 또는 끝남 알림(2.20) |
| 0x0A21 | PERF_CMD | 제어 | 폰 -> 노트북 | 느린 노트북 진단·프로그램 닫기/종료(2.20) |
| 0x0A22 | PERF_STATE | 제어 | 노트북 -> 폰 | 진단 목록·종료 결과(2.20) |
| 0x0A31 | POWER_CMD | 제어 | 폰 -> 노트북 | 배터리 상태 요청·구독·구조대 신청(2.20) |
| 0x0A32 | POWER_STATE | 제어 | 노트북 -> 폰 | 배터리 상태(2.20) |
| 0x0A33 | RESCUE_DATA | 제어 | 노트북 -> 폰 | 배터리 구조대 내용(클립보드·주소, 2.20) |
| 0x0A41 | FOCUS_STATE | 제어 | 폰 -> 노트북 | 집중 모드 켜짐·꺼짐 신호(2.20) |
| 0x0A42 | FOCUS_CTL | 제어 | 노트북 -> 폰 | 집중 모드 확인·노트북에서 끝내기(2.20) |
| 0x0A51 | APPROVAL_REQUEST | 제어 | 노트북 -> 폰 | 지문 승인 요청(2.20) |
| 0x0A52 | APPROVAL_DECISION | 제어 | 폰 -> 노트북 | 승인·거절(2.20) |
| 0x0A53 | APPROVAL_CANCEL | 제어 | 노트북 -> 폰 | 승인 요청 취소·만료(2.20) |
| 0x0A61 | SCHED_CMD | 제어 | 폰 -> 노트북 | 조건 예약 추가·목록·삭제(2.20) |
| 0x0A62 | SCHED_STATE | 제어 | 노트북 -> 폰 | 조건 예약 목록·발동 알림(2.20) |
| 0x0E01 | STANDBY_STATE | 제어 | 노트북 -> 폰 | 대기 모드 상태·깨우기용 MAC(2.22, 직접 연결만) |
| 0x0E02 | STANDBY_CMD | 제어 | 폰 -> 노트북 | 대기 모드 상태 문의(2.22, 직접 연결만) |
| 0x0E11 | SCREEN_ACK | 제어 | 받는 쪽 -> 보내는 쪽 | 화면 영상 수신확인(2.23, 직접 연결만) |
| 0x1101 | CAPSULE_CMD | 제어 | 폰 -> 노트북 | 작업 바통·타임캡슐·동작 녹화 명령(2.24) |
| 0x1102 | CAPSULE_STATE | 제어 | 노트북 -> 폰 | 위 응답과 복원 진행 알림(2.24) |
| 0x0801 | UNI_START | 제어 | 노트북 -> 폰 | 통합 입력 시작 요청(2.13) |
| 0x0802 | UNI_ACCEPT | 제어 | 폰 -> 노트북 | 시작 수락·거절(2.13) |
| 0x0803 | UNI_FOCUS | 제어 | 양방향 | 입력 주인 넘기기(2.13) |
| 0x0804 | UNI_STATE | 제어 | 폰 -> 노트북 | 폰 상태: 언어·비밀번호 칸·화면(2.13) |
| 0x0805 | UNI_BEAT | 제어 | 양방향 | 2초 임대 갱신 심장박동(2.13) |
| 0x0806 | UNI_STOP | 제어 | 양방향 | 종료(2.13) |
| 0x0807 | UNI_CLIP | 제어 | 양방향 | 공유 클립보드 글자(2.13) |
| 0x0F01 | EXT_MESSAGE | 제어 | 양방향 | 확장(플러그인) 메시지(9장) |

### 2.1.1 응답 프레임과 `in_reply_to`

- 응답 비트(flags 비트1)가 켜진 프레임은 JSON 필드 `in_reply_to`(요청의 request_id, uint64 십진 문자열)를 **반드시** 가진다. 없으면 `ERR_MISSING_FIELD`(1006).
- **응답 비트와 `in_reply_to`가 필수인 대상은 다음으로 한정**한다: **PONG**(PING에 대한 응답), **RELAY_KEY 응답**(`ok`), **UNPAIR 응답 = ACK**(4.7), **ERROR**(요청에 대한 오류일 때; 대상 요청이 없으면 `"0"`). **ERROR는 항상 응답 비트를 켜고 `in_reply_to`를 넣는다**(대상이 없어도 `"0"`, 구현 확정).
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

**연결 중 재전송(하위 호환 추가)**: 노트북은 연결이 유지되는 동안 허용 스위치가 바뀌어 `features`가 달라지면(예: 화면 보기·조종·소리 넘겨받기·알림·페이지 넘기기 허용을 켜거나 끔) **같은 연결로 DEVICE_INFO를 다시 보낼 수 있다**(확인 간격 1초 이상). 재전송은 `device_id`·`name`·`session_nonce` 등은 그대로이고 `features`(와 `ts`)만 바뀐다. 받는 쪽은 인증 뒤에 도착한 DEVICE_INFO가 **요청 모양(응답 비트 없음)이고 같은 기기의 정상 본문일 때** 상대의 기능 목록을 새 값으로 바꾸고 화면을 갱신한다. 그 밖의 인증 뒤 DEVICE_INFO(응답 비트·다른 기기·깨진 본문)는 예전처럼 비치명 `ERR_MALFORMED`로 거절하고 연결은 유지한다. **옛 앱**은 재전송을 받으면 비치명 `ERR_MALFORMED`로 답하고(연결 유지) 기능 목록을 그대로 둔다(다음 연결 때 반영). 보내는 쪽은 이 오류를 연결 오류로 취급하지 않는다(비치명 ERROR는 건너뛴다).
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
| mode | `mac_only` / `all_devices` | 앱 모드 이름(16장). **표시용**이며 동작은 `features`로만 판단. 모르는 값은 `all_devices`로 취급 |

`features` 값: `file`, `file_resume`, `clipboard`, `page_handoff`, `notification`, `notification_reply`, `call`, `sms`, `screen_view`, `remote_control`(2.7), `photo_sync`, `ext`, **`folder`(5.8), `settings_sync`(13장), `device_status`(14.2), `mac_browser_url`(16.2, `mac_only` = 화면 이름 "맥 기능도 쓰기"일 때만), `layout`(2.9, Windows 노트북만), `web`(2.10), `unified_input`(2.13), `quick_file`·`quick_clip`·`quick_image`·`quick_paste`(2.11), `quick_big`(2.30), `quick_place`(2.32), `vault`·`vault_big`(2.12), `vault_admin`(2.31), `guard`·`watch`·`perf`·`power`·`focus`·`approve`·`sched`(2.20), `cmd`(2.21), `standby`(2.22), `screen_ack`(2.23), `capsule`(2.24), `find`·`ask_docs`·`snap`(2.25), `macro_safe`(2.33), `summon`(2.35), `screen_cursor`(2.40), `audio_cast`(2.1 표 0x0C01~0x0C05, 소리 넘겨받기)**. 초안 4에서 추가한 이름은 8장 4~5항(추가 허용, 교집합으로만 사용)을 따른다. 코드가 광고하는 이름과 이 목록은 같아야 한다(새 기능을 광고하면 여기에도 적는다).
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

**BYE**: `reason`(문자열, 선택). 보낸 뒤 연결을 닫는다. 권장 값 `user_quit`, `bg_off`, `shutdown`, `mode_changed`, `unpair`(14.3: 이 값이면 끊김 알림을 내지 않는다), **`duplicate`**(같은 기기의 중복 연결을 정리해 닫을 때, 4.6-5·4.6-7. 끊김 알림은 14.3대로 "목록에 없는 값"이므로 세지만, 새 연결이 이미 있어 알림은 나가지 않는다).

### 2.3 페어링 (상세는 4장)

**PAIR_REQUEST** (새 기기 -> 기존 기기. `lb-pair/1` 연결의 첫 프레임)
| 필드 | 형식 | 설명 |
|---|---|---|
| device_id, name, platform | 문자열 | 새 기기 정보 |
| public_key | 문자열(Base64) | 새 기기의 공개키. **SPKI DER 바이트를 Base64**(4.2). **이 연결의 TLS 핸드셰이크에서 새 기기가 제시한 인증서의 공개키와 같아야 한다**(다르면 `ERR_AUTH_FAILED`, 4.2) |
| key_alg | 문자열 | 항상 `p256`. 다른 값이면 `ERR_MALFORMED` |
| relay_uid | 문자열 | **호환 필드(v1에서 쓰지 않음)**. 모든 기기가 같은 Firebase 계정으로 로그인하므로(6.2) 교환할 UID가 없다. 보내지 않고, 받아도 무시한다(오류 아님, 1.6). 코드 반영 필요: `docs/OPEN_QUESTIONS_SPEC.md` 27번 |

**PAIR_ACCEPT** (기존 기기 -> 새 기기)
| 필드 | 형식 | 설명 |
|---|---|---|
| device_id, name, platform | 문자열 | 기존 기기 정보 |
| public_key, key_alg | 문자열 | 기존 기기 공개키(SPKI DER Base64), `p256`. **기존 기기가 TLS에서 제시한 인증서의 공개키와 같아야 한다**(다르면 새 기기가 연결을 끊는다) |
| commit_b | 문자열(Base64, 32바이트) | **nonce_b에 대한 커밋** `SHA-256(lp("LB-COMMIT-v1") \|\| lp(nonce_b) \|\| lp(spki_existing))`(4.4). nonce_b 자체는 이 메시지에 없다 |
| relay_uid | 문자열 | **호환 필드(v1에서 쓰지 않음)**. PAIR_REQUEST의 같은 필드와 같다: 보내지 않고, 받아도 무시한다 |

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
- **폴더 전송(초안 4)**: `features`에 `folder`가 있을 때 FILE_OFFER에 `folder`(객체), `files[].rel_path`, `dirs`가 추가될 수 있다. FILE_ACCEPT에는 `saved_root`, TRANSFER_COMPLETE에는 `saved_path`가 추가될 수 있다. 상세와 검증은 5.8.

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

**PAGE_HANDOFF**: `handoff_id`(UUID), `url`(문자열, 최대 4 KiB, http/https만), `title`(선택, 300자), `source`(`share_button`/`quick_tile`/`auto_accessibility`/**`auto_browser_read`**: "맥 기능도 쓰기"(`mac_only`)에서 맥이 브라우저의 **현재 페이지 URL을 읽어 폰으로 자동 전송**한 경우, **확정**, 16.2), `app`(선택). 현재 열린 페이지 URL만 보내며 본문·쿠키·입력값은 보내지 않는다. **경로: 직접·중계 모두 허용(10차 결정 2, 6.6)**. 중계에서는 **소형 메시지**로 취급해 `small` 사용량에 센다(6.5). 보내는 쪽은 보내기 전에 아래 URL 검사를 먼저 하고 통과한 것만 보낸다. **PAGE_HANDOFF_ACK**: `handoff_id`, `shown`(불리언: URL을 **열었으면** `true`, 열지 않았거나 아직 묻는 중이면 `false`), `state`(선택, 문자열, 아래 표). `state`가 없으면(옛 상대) `shown`만으로 해석한다. 모르는 `state` 값은 무시하고 `shown`으로 해석한다. 같은 `handoff_id`에 ACK가 여러 번 갈 수 있다(`asked` 다음에 `opened`/`dismissed`). 보내는 쪽은 **마지막 ACK**를 결과로 본다. **중계 TTL**: PAGE_HANDOFF는 `exp` = 보낸 시각 + **5분**, PAGE_HANDOFF_ACK는 2분(6.3). 받는 쪽은 `exp`가 지났으면 처리하지 않고 삭제한다.

| `state` | `shown` | 뜻 / 보내는 때 |
|---|---|---|
| `opened` | true | 열었다(신뢰 사이트는 연 뒤, 확인 창에서 [이번만 열기]·[이 사이트는 항상 열기]를 고른 뒤) |
| `asked` | false | 처음 보는 사이트라 확인 창을 띄웠고 답을 기다린다. **확인 카드를 만들 때 즉시** 보낸다(보내는 쪽이 "확인 못 받음"으로 끝나지 않게). 같은 id가 다시 오면 이 값을 되풀이 |
| `dismissed` | false | 사용자가 [열지 않기]를 골랐거나 대기에서 밀려났다 |
| `rejected` | false | URL 검사 실패(아래 ①) 또는 브라우저 열기 실패 |
| `duplicate` | true | 5초 안(연타)에 같은 URL이 다른 `handoff_id`로 다시 와서 열지 않았다(먼저 온 것이 이미 열렸을 때) |
| `disabled` | false | 받는 쪽이 이 기능을 꺼 두었다(끄는 순간 대기 중이던 카드에도 보낸다) |
- **도착한 URL 처리(확정, 10차 결정 2, 10.1 5번)**: ① **검사**: http/https만 허용한다. 그 밖의 스킴(`javascript:`·`file:`·`data:`·`//host` 등), 4 KiB(4,096바이트) 초과, 제어문자·눈에 안 보이는 서식 문자(U+200B–U+200F, U+202A–U+202E, U+2060–U+2064, U+2066–U+2069, U+FEFF, U+00AD)·**역슬래시**·(경로·쿼리·프래그먼트의) **큰따옴표 `"`**, 공백, 사용자정보(`user:pass@`)가 있는 URL, 호스트가 없는 URL은 열지 않고 `PAGE_HANDOFF_ACK`(`shown=false`, `state=rejected`)로 답한다(`ERROR`는 보내지 않는다). 검사 순서·거부 사유 코드·호스트 정규화는 `core/src/page_handoff.rs`(`validate_url`)가 기준이다. ② **신뢰 목록**: 호스트가 받는 기기의 **신뢰 목록**에 있고 **https이며 기본 포트(생략 또는 443)**이면 **바로 연다**(http나 다른 포트는 목록에 있어도 확인한다. 호스트에 영문이 아닌 글자가 있으면 "항상 열기"로 목록에 넣지 않는다). 처음 보는 도메인이면 **사용자 확인 후 연다**(확인 창: [이번만 열기]/[이 사이트는 항상 열기]/[열지 않기]. "항상 열기"를 누른 도메인이 신뢰 목록에 쌓이고 설정에서 지울 수 있다). 신뢰 목록은 **받는 기기 로컬에만** 두고 **동기화하지 않는다**(13장 설정 키로도 보내지 않는다). 목록 키는 호스트를 소문자로 하고 앞의 `www.`를 뗀 값이며 공개 접미사 목록은 쓰지 않는다(정확히 같은 호스트만 같은 사이트). 노트북(받는 기기)에는 설정 "처음 보는 사이트도 묻지 않고 바로 열기"(기본 꺼짐)가 있다: 켜면 신뢰 목록에 없어도 **https·기본 포트·영문 호스트**는 바로 열고, 그 밖(http·다른 포트·영문이 아닌 호스트)은 계속 묻는다. 폰의 "바로 열기/알림 후 열기" 선택은 없다(화면이 켜져 있으면 바로, 아니면 알림, 10차 결정 5). ③ **중복 방지**: 같은 `handoff_id`는 한 번만 처리하고(다시 와도 열지 않고 **이전에 보낸 ACK를 그대로 되풀이**한다. `duplicate`로 바꾸지 않는다), **같은 URL**이 다른 `handoff_id`로 다시 오면, 먼저 온 것이 아직 확인 대기·여는 중이면 60초 동안 한 번으로 본다(`asked`로만 답한다). 먼저 온 것이 이미 끝났으면(열림·열지 않음·실패) **5초 안의 연타만** 한 번으로 보고(열지 않고 열림→`shown=true, state=duplicate`, 열지 않음→`dismissed`, 실패→`rejected`), 5초 뒤에 다시 오면 **새 요청으로 처리한다**(신뢰 사이트는 다시 열고, 아니면 다시 묻는다). 거부된 것은 중복 기록에 넣지 않는다. 기록은 메모리에만 두며 재시작하면 비워진다. ④ `title`은 300자를 넘으면 잘라내고(앞에서부터), 표시 문자열의 제어문자는 공백으로 바꾼다. `app`은 128자로 자른다. 모두 일반 글자로만 표시한다(링크로 만들지 않는다).
- **방향별 정리(확정)**: **갤럭시→맥**은 공유 버튼/빠른 설정 타일이 기본(`share_button`/`quick_tile`)이고 접근성 자동 읽기(`auto_accessibility`)는 선택이다. **맥→갤럭시**는 사용자가 승인한 "현재 페이지 자동 전송"이며 맥 기능도 쓰기를 켠 경우에만 `auto_browser_read`로 자동 전송한다(STATE·기획서 F9와 같음). 둘 다 직접(같은 Wi-Fi)과 중계(인터넷) 모두에서 동작한다(10차 결정 2). 단 맥→갤럭시 자동 전송의 중계 허용 여부는 `docs/OPEN_QUESTIONS_SPEC.md` 해당 항목 참고.
- **이사 규칙 — 넘기면 원래 기기의 페이지를 지운다(확정, 새 필드·새 MsgType 없음)**: 상대가 연 **뒤에만** 보낸 쪽이 자기 쪽 원본을 정리한다. 기준은 기존 `PAGE_HANDOFF_ACK`이다. ① `shown=true`이고 `state`가 `opened`이거나 없으면(옛 상대) **열렸다**. 모르는 `state`는 `shown`으로 본다. ② `asked`는 아직 열린 것이 아니므로 **닫지 않고** 기다린다(같은 `handoff_id`의 다음 ACK를 마지막 결과로 본다). ③ `dismissed`·`rejected`·`disabled`·`duplicate`·ACK 없음(5분 TTL이 지남)은 **닫지 않는다**. ④ 같은 `handoff_id`의 열림 ACK가 다시 와도(중계 재전달) **한 번만** 처리한다. 원본 정리는 각 기기 안에서만 일어나고 상대에게 알리지 않는다: **노트북→폰**은 노트북이 연결된 브라우저 확장(`handoff_close` 명령, 확장 ↔ 앱 로컬 통신이며 폰과 주고받는 프레임이 아니다)으로 **원래 탭 한 개**를 닫는다(주소가 그대로·창에 다른 탭이 남음·고정 탭 아님·쓰다 만 입력 없음일 때만. 하나라도 어긋나면 닫지 않고 "직접 닫아 주세요"를 알린다). 노트북 설정 "넘기면 원래 탭 닫기"(기본 켜짐)로 끈다. **폰→노트북**은 다른 앱(브라우저)의 탭을 이 앱이 닫을 수 없으므로 폰은 "넘어갔어요. 폰 탭은 직접 닫아 주세요"를 알리고 **우리 앱 화면의 입력 사본만** 비운다. 스크롤 위치는 보내지 않는다(받는 쪽 기본 브라우저에 전달할 방법이 없다).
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

### 2.7 화면 공유와 원격 조작 (양방향, 같은 Wi-Fi만; 11차 결정, 5단계)

**용어**: **조종하는 쪽(controller)** = 사용자가 "동기화"를 켠 기기(조종 주인). 상대의 화면을 보며 조작한다. **보여 주는 쪽(source)** = 화면을 캡처해 보내고 입력을 받아 적용하는 기기. 폰이 주인이면 source=노트북, 노트북이 주인이면 source=폰이다. 한 연결에서 **동시에 세션은 하나**다(진행 중에 다른 시작 요청이 오면 `accept=false, reason="busy"`).

| 메시지 | 방향 | 본문 |
|---|---|---|
| SCREEN_START_REQUEST (0x0501) | controller -> source | `session_id`(UUID), `max_width`(기본 1280), `max_height`(기본 720), `max_fps`(기본 30), `codecs`(선호 순서 배열, `h264`·`mjpeg`), `control`(불리언: 조작도 하려는가), `orientation`(`landscape`/`portrait`: controller 화면 방향 힌트), `video`(불리언, 기본 `true`: `false`이면 영상 없이 조작만 받는 세션 — 핸드폰 마우스. source는 캡처하지 않고 수락 응답의 `width`·`height`는 0) |
| SCREEN_START_ACCEPT (0x0502) | source -> controller (응답) | `session_id`, `accept`, `reason`(거절 사유: `busy`·`denied`·`unsupported`·`disabled`·`no_permission`), 수락 시 `codec`, `width`, `height`, `fps`, `control_granted`(불리언), `source_os`(`windows`·`mac`·`android`), `monitor`(노트북: 캡처하는 모니터 번호) |
| SCREEN_STOP (0x0503) | 양방향 | `session_id`, `reason`: `user`(우측 상단 종료 버튼)·`peer_gone`·`permission_lost`(예: 안드로이드 화면 공유 권한 회수)·`error`·`busy` |
| SCREEN_STATUS (0x0504) | 양방향 | source가 보내면 `width`,`height`,`fps`,`bitrate`(화면 방향 전환·해상도 조절 알림); controller가 보내면 `recv_fps`,`queue_ms`,`dropped`(source가 해상도·fps를 조절하는 근거) |
| SCREEN_DATA (0x0505, 데이터) | source -> controller | 본문: `session_id`(16) + `frame_seq`(uint32 BE) + `pts_ms`(uint32 BE) + `flags`(1바이트: bit0 키프레임, bit1 코덱 설정(SPS/PPS) 포함) + 영상 바이트(H.264는 Annex-B 액세스 유닛 1개, MJPEG는 JPEG 1장) |
| INPUT_EVENT (0x0506) | controller -> source | `session_id`, `seq`(uint, 순서 확인), `events`(배열, 최대 32개) |

**영상 코덱 협상 (`mjpeg`·`h264`)**: controller는 풀 수 있는 것을 `codecs`에 선호 순서로 싣는다(`["h264","mjpeg"]`; `mjpeg`는 항상 포함). source는 `h264`가 있고, `screen_ack: true`가 함께 왔고, 인코더가 실제로 만들어질 때만 `codec: "h264"`로 수락하고 그 밖에는 `"mjpeg"`다(옛 source는 `codecs`의 `h264`를 무시한다). `h264` 세션 규칙:
- SCREEN_DATA 하나 = Annex-B 접근 단위 1개. 첫 장은 SPS·PPS를 앞에 붙인 IDR(flags bit0). B 프레임 없음. 색은 BT.709 제한 범위.
- 양쪽 모두 H.264 장을 **버리지 않는다**(뒤 장이 앞 장에 이어진다). 흐름은 SCREEN_ACK로 묶고, source는 보낼 수 없으면 압축 **전에** 건너뛴다.
- source는 세션 중에도 **언제든 JPEG 장을 보낼 수 있다**(인코더 실패 등). controller는 장마다 앞머리로 가린다: JPEG는 `FF D8`, H.264는 `00 00 01` 또는 `00 00 00 01`.
- controller는 SCREEN_ACK에 선택 필드를 실을 수 있다: `need_key: true`(화면을 다시 만들어 키프레임이 필요함), `codec: "mjpeg"`(풀 수 없으니 이 세션은 JPEG로).
- H.264를 그릴 곳이 없는 동안(화면이 뒤에 있음) controller는 장을 버리되 확인은 보내고, 다시 그릴 수 있게 되면 `need_key`를 보낸다.

**INPUT_EVENT 의 `events` 항목** (좌표는 **캡처 프레임 기준 0~10000 정규화**: 해상도가 바뀌어도 같은 위치):
- `{"k":"ptr","a":"move|down|up","x":..,"y":..,"b":"l|r|m"}`: 포인터 이동·누름·뗌(드래그 = down -> move... -> up). `b` 생략 시 `l`.
- `{"k":"click","x":..,"y":..,"b":"l|r"}`: 짧은 터치 = 좌클릭, 길게 누름 = 우클릭(controller가 변환해서 보낸다).
- `{"k":"scroll","x":..,"y":..,"dx":..,"dy":..}`: 스크롤(노치 단위 정수, 위로 = 양수 `dy`).
- `{"k":"rel","dx":..,"dy":..}`: 커서를 지금 위치에서 픽셀만큼 상대 이동(핸드폰 마우스. 한 번에 ±1000으로 제한).
- `{"k":"btn","b":"l|r|m","a":"down|up|click"}`: 위치 없는 버튼. source는 세션이 끝날 때 눌린 왼쪽 버튼을 놓는다. `scroll`은 `x`·`y`를 생략할 수 있다(현재 커서에서).
- `{"k":"key","key":"Enter","mods":["ctrl","alt","shift","meta"],"a":"press"}`: 이름 있는 키(`Enter`·`Escape`·`Tab`·`Backspace`·`Delete`·`ArrowUp/Down/Left/Right`·`Home`·`End`·`PageUp`·`PageDown`·`F1`~`F12`·글자 `a`~`z`·숫자). `a`는 `press`(누르고 뗌, 기본)·`down`·`up`.
- `{"k":"text","text":"안녕"}`: 폰 키보드로 입력한 글자(최대 256자). source가 글자 그대로 넣는다(유니코드 입력).
- source는 `control_granted=false`이면 INPUT_EVENT를 **전부 무시**한다(오류도 보내지 않는다). 처리율 상한 초당 120 이벤트(넘으면 버린다). 모르는 `k`·필드는 무시. 좌표가 범위 밖이면 버린다.
- **늦은 이동 버리기·합치기(선택 필드, 모르는 상대는 무시)**: 묶음에 `ts`(보낸 순간 폰의 단조 시계 ms)를 실을 수 있다. source는 "도착 시각 - ts"의 최솟값(시계 차이, 초당 1ms씩 올려 드리프트를 따라감)보다 150ms를 넘게 늦은 묶음, 또는 이미 처리한 `seq` 이하의 묶음은 `rel`·`scroll`·`ptr move`를 **버린다**(버튼 `btn`·`up`·`click`·`key`·`text`는 절대 버리지 않는다). 남은 `rel`은 이어진 것끼리 합치고 이벤트당 한 축 300px·묶음 합계 600px로 자른다. 폰은 전송이 막힌 동안 이동을 보내지 않고 모았다가(150ms 넘은 조각은 버림) 한 번에 보낸다. `{"k":"center"}`: source가 눌린 왼쪽 버튼을 놓고 커서를 주 모니터 가운데로 옮긴다(폰 [가운데] 버튼). 같은 폰이 새 `SCREEN_START_REQUEST`를 보내면(또는 앞 세션의 폰과 연결이 끊겼으면) source는 앞 세션을 정리하고 이어받는다(`busy`로 막지 않는다).
- **Windows source 한계**: 관리자 권한(상승된) 창, UAC 보안 데스크톱, 잠금 화면에는 입력이 들어가지 않는다(OS 차단, 우회하지 않는다). `Ctrl+Alt+Del`은 보내지 않는다.
- **Android source**: 접근성 서비스 제스처(`dispatchGesture`)로 탭·길게·드래그·스와이프를 넣고, 글자 입력은 포커스된 입력 칸에 접근성으로 넣는다. `FLAG_SECURE` 화면(은행·DRM)은 캡처가 검게 나오고, 잠금 화면 해제·비밀번호 입력은 막힐 수 있다(우회하지 않는다).

**동작 규칙**
- **시작 허용**: source가 **내 등록 기기**의 요청이면 노트북은 **허용 창 없이 바로 시작**하되 트레이·창에 "원격 제어 중" 표시와 종료 수단을 둔다. 폰은 **안드로이드가 강제하는 화면 공유 허용 창**(`MediaProjection`)을 매번 거치며(Android 14+는 1회성), 접근성 서비스가 꺼져 있으면 `control_granted=false`로 수락하고 조작은 못 한다고 알린다.
- **종료**: controller 화면 **우측 상단 종료 버튼**이 `SCREEN_STOP(reason=user)`를 보낸다. source도 자기 화면의 종료 수단(알림·트레이)으로 같은 메시지를 보낼 수 있다. 연결이 끊기면(BYE·45초 무응답) 양쪽이 세션을 끝낸다. controller가 앱을 떠나도(백그라운드) 영상 전송은 중단한다.
- **화질 적응(지연 최소 우선)**: `max_*`가 아닌 **720p·30fps에서 시작**한다. controller의 SCREEN_STATUS(`queue_ms`·`dropped`)가 안정적일 때만(10초 연속) 1080p까지 올리고, 나빠지면 즉시 내린다. 최대 비트레이트 12 Mbps. 키프레임 간격 2초이고 controller가 `SCREEN_STATUS`로 키프레임을 요청(`need_key: true`)할 수 있다.
- **방향**: 폰이 controller일 때는 가로 모드로 노트북 화면 전체(열린 창 포함)를 보인다. 노트북 모니터가 여러 개면 기본은 마우스가 있는 모니터(`monitor`로 알림).
- **경로**: 직접 연결(같은 Wi-Fi/핫스팟)만. 중계에서는 모든 SCREEN_*·INPUT_EVENT를 `ERR_ROUTE_NOT_ALLOWED`로 거절한다. 협상: DEVICE_INFO `features`에 source가 될 수 있으면 `screen_view`(화면 보내기), 입력을 받을 수 있으면 `remote_control`을 넣는다.
- **로그**: 입력 내용(`text`·키)과 영상 바이트·화면 내용은 로그·진단에 남기지 않는다(10.2).
- **[검증 필요]**: 노트북 화면 디코딩(폰이 보내 노트북이 보는 방향)은 WebView의 WebCodecs 지원이 맥·Windows에서 불확실하다. 불확실하면 MJPEG로 대체한다. 노트북 H.264 하드웨어 인코딩(Media Foundation)과 실제 지연 목표(X8)는 실기기에서 측정한다.

### 2.10 웹 조작: 폰이 노트북 브라우저의 페이지 안쪽을 조작 (직접 연결만; 번호 0x0701~0x0704)

노트북에 설치한 브라우저 확장(Chrome·Edge)이 페이지의 요소를 직접 찾아 누르고, 글자를 넣고, 스크롤한다. **화면 좌표를 쓰지 않으므로** 브라우저 창이 최소화돼 있어도 동작한다. 노트북 앱이 이 기능을 받을 수 있으면 `features`에 **`web`**을 넣는다(스위치가 꺼져 있어도 넣는다: 꺼져 있으면 모든 요청에 `disabled`로 답해 폰이 이유를 알려 줄 수 있게). 모든 메시지는 제어 채널, 인증된 `lb/1` 연결에서만. **중계로는 보내지 않는다**(`ERR_ROUTE_NOT_ALLOWED`). 응답 비트·`in_reply_to`는 쓰지 않고 `req`로 짝을 짓는다(2.1.1).

| 메시지 | 방향 | 필드 |
|---|---|---|
| WEB_TABS_REQUEST (0x0701) | 폰 -> 노트북 | `req`(문자열 1~64자, 영문·숫자·`-_:.`) |
| WEB_TABS (0x0702) | 노트북 -> 폰 | `req`, `status`, `message`(선택), `enabled`(허용 스위치), `extension`(확장 연결됨), `tabs`(최대 80개: `id`, `window_id`, `title`≤120자, `host`≤100자, `path`≤60자(`?`·`#` 뒤는 보내지 않음), `active`(그 창에서 앞 탭), `minimized`(창이 최소화됨), **추가 필드** `browser`·`browser_name`·`backend`), **추가 필드** `why`·`dedicated`·`backends`(아래) |
| WEB_CMD (0x0703) | 폰 -> 노트북 | `req`, `cmd`, `tab_id`(정수; `new_tab`만 없음), `args`(객체) |
| WEB_RESULT (0x0704) | 노트북 -> 폰 | `req`, `cmd`, `status`, `message`(선택, 100자 이하), `enabled`, `extension`, `data`(선택), **추가 필드** `why`·`dedicated`·`backends` |

`cmd`와 `args`: `snapshot`(없음) · `click`(`snap`, `el` 1~80) · `type`(`snap`, `el`, `text` ≤500자, `enter` 불리언, `append` 불리언) · `scroll`(`dir`: `up`·`down`·`top`·`bottom`, `px` 1~10000 선택) · `navigate`(`url`: http·https만, ≤2000자) · `reload` · `back` · `forward` · `activate_tab`(`restore` 불리언, 기본 거짓 = 최소화된 창을 복원하지 않음) · `new_tab`(`url` 선택, `window_id` 선택) · `close_tab` · `screenshot` · `open_dedicated`(위). 모르는 `cmd`·검사에 실패한 값은 `invalid`.

`data`: `snapshot` -> `snap`(이 목록의 번호; `click`·`type`에 그대로 돌려준다), `title`, `host`, `truncated`, `elements`(최대 80개: `n`(1부터), `role`(`button`·`link`·`input`·`textarea`·`select`·`checkbox`·`radio`·`tab`·`other`), `label`≤60자, `kind`(입력칸 종류)). **입력칸에 적힌 값은 어떤 경우에도 보내지 않는다**(비밀번호 포함). `new_tab`·`open_dedicated` -> `tab_id`. `screenshot` -> `mime`(`image/jpeg`), `b64`(≤52000자: 제어 프레임 64 KiB 한도 때문에 작은 사진만), `w`, `h`.

**두 길(추가).** 노트북은 페이지를 두 가지로 조작한다: (1) `ext` = 브라우저 확장(크롬·엣지 등, 브라우저·프로필마다 하나씩 동시에 여러 개 연결 가능), (2) `cdp` = **전용 창**: 앱이 크롬·엣지를 따로(전용 프로필 폴더, 임의 포트, 127.0.0.1 전용) 띄워 CDP 로 조작. 전용 창은 **별도 스위치 없이 노트북의 "웹 조작 허용" 하나를 따른다**(2026-12-17: 그 스위치가 꺼져 있으면 `cdp_allowed:false`, 켜져 있으면 `true`). 폰 화면은 두 길을 같은 메시지로 쓴다.
- **자동 폴백(2026-12-17, 하위 호환)**: 허용이 켜져 있고 연결된 확장이 하나도 없으면, 노트북은 `WEB_TABS_REQUEST`나 탭 번호 없는 명령(`new_tab`) 한 번만으로 **전용 창을 스스로 띄워** 그 요청을 처리한다(폰이 `open_dedicated`를 보내지 않아도 된다). 띄우는 동안(최대 8초 기다림)은 `status:"loading"` + `why:"cdp_starting"`로 답하고 폰은 몇 초 뒤 다시 묻는다. 띄우지 못하면 `cdp_no_browser`·`cdp_failed`(이유가 `ext_never` 등보다 우선). 확장이 하나라도 연결돼 있으면 확장을 쓰며 전용 창을 자동으로 띄우지 않는다. 사용자가 노트북에서 [전용 창 닫기]를 누른 뒤에는 폰의 `open_dedicated`나 노트북 [전용 창 열기]가 있기 전까지 자동으로 다시 띄우지 않는다(`ext_never` 안내가 나온다). 전용 창만 쓰는 중이면 응답의 `dedicated:true`·`extension:false`이고, 폰은 "전용 창으로 연결됨(로그인이 필요한 사이트는 그 창에서 한 번)"이라 안내한다. 옛 폰은 새 `why` 코드를 모르면 `status`·`message`로 안내한다(`message`에 이유 문장이 들어 있다).
- **탭 번호 이름 공간**: `tab_id`·`window_id`는 `(슬롯 << 32) | 지역번호`인 정수(2^53 미만). 슬롯 1~254는 확장 인스턴스, 255는 전용 창. 폰은 번호를 **불투명한 값**으로 다루어 그대로 되돌려 보낸다(그래서 크롬·엣지에 같은 지역 번호가 있어도 섞이지 않고, 명령은 그 탭이 속한 길로만 간다). 슬롯은 노트북 앱이 켜져 있는 동안 바뀌지 않는다.
- 탭 항목의 `browser`(`edge`·`chrome`·`brave`·`opera`·`vivaldi`·`dedicated`), `browser_name`(화면에 보일 이름: "Edge", 같은 브라우저가 둘이면 "Edge 1"·"Edge 2", 전용 창은 "전용 창 (Edge)"), `backend`(`ext`·`cdp`). 옛 노트북은 보내지 않는다(폰은 `ext`로 본다).
- **`why`(이유 코드, 실패일 때만)**: `switch_off`(허용 스위치 꺼짐) · `browser_closed`(브라우저가 꺼져 있음) · `ext_never`(브라우저는 켜져 있는데 확장이 한 번도 연결되지 않음 = 설치 안 함·꺼 둠) · `ext_lost`(연결됐다가 끊김) · `ext_no_token`(확장이 암호 없이 옴) · `ext_bad_token`(확장의 암호가 다름) · `browser_slow` · `no_tab` · `page_changed` · `page_loading` · `protected_page` · `no_site_permission` · `cdp_off`(웹 조작 허용 꺼짐으로 전용 창을 못 씀) · `cdp_starting`(전용 창을 자동으로 여는 중) · `cdp_no_browser`(크롬·엣지를 못 찾음) · `cdp_failed`. 모르는 코드는 무시하고 `status`로 안내한다. 연결 진단은 노트북이 한다(최근 5분 안에 틀린 암호로 온 요청이 있으면 `ext_bad_token`, 암호 없이 온 요청이면 `ext_no_token`, 브라우저 프로세스 유무는 윈도에서만 확인).
- **전용 창 여는 진행·프로필 알림(선택 필드, 하위 호환)**: 노트북은 전용 창을 띄우는 동안 락을 쥐지 않고(최대 약 105초) 진행한다. `why:"cdp_starting"` 응답에 `why_step`(문자열 `"n/m"`, 예 `"2/4"`: 지금 몇 번째 방법을 시도 중인가)이 붙을 수 있고, 폰은 "여는 중이에요 (2/4단계 · …)"처럼 보인다. 노트북에서 [전용 창 닫기]를 누르면 진행 중 시도가 끊긴다. 직전 프로필을 못 써서 새 프로필로 열렸으면 응답에 `profile_changed:true`가 붙는다(사이트에 다시 로그인해야 함; 옛 프로필은 직전 것 하나까지 보존). 모르는 폰은 무시한다.
- `dedicated`(전용 창이 열려 있음), `backends`: `{ext: [{browser, name, connected}], cdp: "off"|"stopped"|"running"|"no_browser"|"failed", cdp_allowed}`.
- 추가 명령 `open_dedicated`(`tab_id` 없음, `args.url` 선택, http·https): 전용 창을 (필요하면) 띄워 새 탭을 연다. 결과 `data.tab_id`. 띄우는 데 8초 넘게 걸리면 `loading`으로 답하고, 폰이 다시 보낸다. `click`의 `args.trusted`(불리언, 선택): 브라우저가 만든 진짜 마우스 클릭(확장은 사용자가 확장 설정에서 디버거 권한을 허용한 경우만, 아니면 `no_extension_permission`; 전용 창은 항상 진짜 클릭).
- 추가 `status`: `cdp_off` · `cdp_no_browser` · `cdp_failed`.

`status`: `ok` · `disabled`(노트북 앱의 허용 스위치가 꺼짐, 기본값) · `no_extension`(확장이 최근 35초 안에 연결하지 않음) · `timeout`(10초 안에 결과 없음) · `rate_limited`(분당 120개 초과) · `busy`(처리 중 요청이 너무 많음) · `invalid`(값 오류) · `too_large` · 확장이 정하는 값: `tab_not_found` · `stale`(snapshot 뒤 페이지가 바뀜: 다시 snapshot) · `loading`(로딩 중, 5초 기다린 뒤에도) · `blocked`(chrome://·확장·웹 스토어 등 보호 페이지) · `no_extension_permission` · `unsupported`(예: 최소화된 창은 사진을 못 찍음) · `error`(`message`에 짧은 이유). 모르는 `status`는 실패로 취급한다. **모든 요청은 결과 메시지 하나를 받는다**(시간 초과 포함). 확장이 돌려준 값은 노트북 앱이 모양·길이를 다시 검사해서 보낸다.

보안: 허용 스위치는 **기본 꺼짐**이고 사용자가 노트북 앱에서 켠다. 등록된 기기의 요청만 처리한다. 노트북 앱과 확장은 `127.0.0.1`에서만 통신하고, 설치 토큰(앱이 만든 임의 문자열을 확장 옵션에 붙여 넣음)이 맞아야 한다. 입력한 글자·페이지 내용은 로그에 남기지 않는다. 한계: 사이트가 프로그램이 만든 이벤트를 무시하면 `ok`여도 동작하지 않을 수 있다(판정 불가).

### 2.11 빠른 전달: 폰이 노트북으로 글·서명 그림을 보냄 (직접 연결만; 번호 0x0901~0x0902)

도구 탭의 받아쓰기·작업 주머니·손 서명 배달이 쓴다. 노트북 앱이 받을 수 있으면 `features`에 **`quick_file`**(그림 파일 저장; 모든 OS)을, 클립보드·커서 입력까지 되면(Windows 노트북) **`quick_clip`**도 넣는다. 사용자 스위치("폰이 보낸 글·그림 받기", **기본 꺼짐**)가 꺼져 있어도 기능 이름은 넣고, 꺼져 있으면 모든 요청에 `disabled`로 답한다. 제어 채널, 인증된 `lb/1` 연결에서만. **중계로는 보내지 않는다**(`ERR_ROUTE_NOT_ALLOWED`). 응답 비트는 쓰지 않고 `req`로 짝을 짓는다.

| 메시지 | 방향 | 본문 |
|---|---|---|
| QUICK_SEND (0x0901) | 폰 -> 노트북 | `req`(영문·숫자·`-`·`_`, 64자 이하), `kind`, 그리고 `text`(글 종류) 또는 `png`(그림 종류, Base64) |
| QUICK_RESULT (0x0902) | 노트북 -> 폰 | `req`, `status`, `message`(쉬운 말) |

- `kind`: `clip_text`(노트북 클립보드에 글 넣기), `type_text`(지금 커서가 있는 곳에 입력; 줄바꿈은 Enter 키), `image_clip`(PNG를 클립보드의 "PNG" 형식으로), `image_file`(PNG를 노트북 "다운로드/LinkBridge" 폴더에 새 파일로 저장; 파일 이름은 노트북이 정한다).
- **큰 그림·문서 파일 청크 전송**(`features`에 **`quick_image`**, 모든 OS): `kind`가 `image_begin`/`file_begin` → `image_chunk` 반복 → `image_end`/`file_end`. 새 메시지 번호 없이 QUICK_SEND·QUICK_RESULT를 그대로 쓴다.
  - `image_begin`(그림) 필드: `xfer`(전송 ID, 영숫자·`-`·`_` 64자 이하), `size`(1~8 MiB), `chunk`(8 KiB~**40 KiB**; 제어 프레임 64 KiB 안에 base64로 들어가야 해서 48 KiB가 아니라 40 KiB가 상한, 기본 32 KiB), `count`(=`ceil(size/chunk)`), `sha`(전체 SHA-256 소문자 hex), `dest`(`clip`: PNG만, 노트북 클립보드 / `file`: PNG·JPEG, 다운로드\LinkBridge에 새 파일). `file_begin`(문서 파일): 같은 필드에 `dest` 대신 `name`, `size` 상한 20 MiB. **이름은 노트북이 평탄화**(폴더 구분·금지 글자·예약 이름 처리)하고 **확장자 허용 목록**(txt md csv rtf doc docx hwp hwpx pdf ppt pptx xls xlsx odt png jpg jpeg)만 받는다. 저장은 `create_new`만(같은 이름이 있으면 `이름 (2)`처럼 번호, 덮어쓰기 없음).
  - `image_chunk`: `xfer`, `idx`(0부터), `data`(base64), `csha`(그 청크의 SHA-256). 하나 보내고 `QUICK_RESULT`를 받은 뒤 다음 것을 보낸다. 노트북은 **순서(idx=next만 받음)·중복(이미 받은 idx는 다시 쓰지 않고 `ok`)·누락(`missing`+`next`)·청크 해시(`bad_hash`)·청크 크기**를 검사한다. 결과 본문에 `next`(다음에 받을 idx)가 들어간다.
  - `image_end`/`file_end`: 청크가 다 왔고 전체 크기·SHA-256이 맞으면(`bad_hash`면 전체 폐기) 헤더 검사(PNG: 가로세로 8000 이하, JPEG 머리말) 후 처리한다. 같은 `req`의 `end`가 다시 오면 다시 저장하지 않고 이전 결과를 돌려준다. 이어받기는 없고, 전체 해시가 틀리면 보내는 쪽이 처음부터 한 번 더 한다.
  - 한 번에 한 기기·한 전송만(다른 기기가 진행 중이면 `busy`), 전송 시작 분당 10번, **청크 사이 30초·전체 5분이 넘으면 노트북이 버린다**(`unknown`).
  - 추가 `status`: `busy`, `missing`, `bad_hash`, `unknown`(전송이 없거나 시간 초과), `cancelled`.
- **붙여넣기까지 하기**(`features`에 **`quick_paste`**, Windows 노트북만): `kind`=`image_paste`, `png`(서명 PNG 48,000바이트 이하, `image_clip`과 같은 검사), `pos`·`of`(몇 번째/전체, 1~20). 노트북이 PNG를 클립보드에 넣고 **3초 카운트다운을 화면(항상 위 작은 창)에 보여 준 뒤 Ctrl+V를 누른다**. 카운트다운 중 노트북 화면의 [취소]로 멈출 수 있다(`cancelled`, 그림은 클립보드에 남는다). **별도 허용 스위치**("폰이 붙여넣기 키를 누르도록 허용", 기본 꺼짐)가 꺼져 있으면 `disabled`. 한 번에 하나(`busy`). 여러 위치는 폰이 위치마다 요청을 새로 보낸다(클립보드를 매번 다시 채운다). 문서 프로그램을 조작하지 않는다: 위치는 사용자가 먼저 클릭해 둔다.
- 한도: 글 1~4000자(줄바꿈 외 제어문자·방향 제어 문자 거절), PNG 원본 48,000바이트 이하·PNG 머리말과 IHDR 검사·가로세로 1~4000픽셀. 분당 60개(넘으면 `rate`). 같은 `req`가 다시 오면 다시 하지 않고 이전 결과를 돌려준다.
- `status`: `ok`, `disabled`, `rate`, `unsupported`(이 OS가 못 함), `invalid`, `failed`. 알 수 없는 `kind`는 `invalid`. `req`가 없거나 올바르지 않으면 답하지 않는다.
- 글·그림 내용은 로그에 남기지 않는다.
### 2.13 통합 입력: 노트북 키보드·마우스로 폰 조작 (직접 연결만; 번호 0x0801~0x0807)

노트북 마우스가 화면 가장자리를 넘으면 폰에 가상 커서가 나타나고, 클릭·끌기·스크롤·키 입력이 폰으로 간다. 폰이 이 기능을 받을 수 있으면(접근성 서비스 사용 가능) `features`에 **`unified_input`**을 넣고, 노트북은 Windows일 때만 넣는다. 양쪽에 모두 있어야 시작할 수 있다. 모든 메시지는 제어 채널, 인증된 `lb/1` 직접 연결에서만. **중계로는 보내지 않는다**(`ERR_ROUTE_NOT_ALLOWED`). 입력 이벤트는 기존 `INPUT_EVENT`(0x0506)를 `session_id = uni_id`로 재사용한다.

| 메시지 | 방향 | 필드 |
|---|---|---|
| UNI_START (0x0801) | 노트북 -> 폰 | `uni_id`(1~64자), `layout`(`peer_side`: `left`·`right`·`top`·`bottom` = 폰이 놓인 쪽), `caps`(`clip`, `ime`), `emergency`(비상 해제 키 이름) |
| UNI_ACCEPT (0x0802) | 폰 -> 노트북 | `uni_id`, `accept`; 거절이면 `reason`(`denied`·`timeout`·`disabled`·`busy`·`no_accessibility` 등). 수락이면 `width`·`height`·`density`·`rotation`·`overlay_ok`·`caps`·`lang` |
| UNI_FOCUS (0x0803) | 양방향 | `uni_id`, `seq`, `to`(`peer` = 폰으로 넘김 / `local` = 노트북으로 돌려줌), `edge`, `pos`(0~10000, 가장자리 위치 비율), `reason` |
| UNI_STATE (0x0804) | 폰 -> 노트북 | `uni_id`, `lang`(`ko`·`en`), `sensitive`(비밀번호 칸에 초점), `rotation`, `screen`(`on`·`off`·`locked`) |
| UNI_BEAT (0x0805) | 양방향 | `uni_id`, `t`, `ack` |
| UNI_STOP (0x0806) | 양방향 | `uni_id`, `reason`(`user`·`emergency`·`lease`·`error`) |
| UNI_CLIP (0x0807) | 양방향 | `uni_id`, `kind`(`text`만), `text`(UTF-8 32 KiB 이하). 노트북 -> 폰은 가로채기 시작 때 자동. **폰 -> 노트북은 폰 앱 카드의 [노트북으로 복사 보내기]를 사용자가 누른 순간에만**(안드로이드 10+ 백그라운드 읽기 제한): 허용이 끝난 세션에서 `caps.clip`일 때만 받는다 |

`INPUT_EVENT` 확장: 기존 `rel`·`btn`·`scroll`에 더해 `{"k":"key","code":"KeyG","a":"down|up","repeat":false}`(`code`는 위치 기반 키 이름). 한 프레임에 이벤트 32개까지.
- `btn` 왼쪽 버튼 `down`에는 `hold_ms`(450)를 실을 수 있다: 누른 뒤 `hold_ms` 이상 가만히 있다가 처음 움직이면 폰은 제자리에서 길게 누른 뒤 끈다(글자 선택·끌어다 놓기). 더 빨리 움직이면 일반 끌기(스와이프). 모르는 폰은 무시한다. 누른 채 50초가 지나거나 연결이 끊기면 폰이 손가락을 뗀다.
- `scroll`의 `dx`: 양수 = 화면이 오른쪽으로 스크롤(손가락은 왼쪽으로). Shift+세로 휠은 폰이 가로로 바꾼다.
- 비문자 키 `code`: `ArrowLeft/Right/Up/Down`·`Home`·`End`·`Delete`·`Tab`·`PageUp`·`PageDown`. 폰은 입력칸이면 커서 이동·글자 지우기, 아니면 포커스 이동·화면 넘기기로 처리한다. 폰이 할 수 없는 키(F1~F12·Insert 등)는 노트북이 보내지 않는다.

임대(lease) 규칙: 노트북은 입력을 가로채는 동안 2초짜리 임대를 250 ms마다 갱신하고, 폰이 1.5초 넘게 `UNI_BEAT`·입력 응답이 없으면 스스로 가로채기를 푼다. 노트북 훅은 임대가 끝나면 입력을 그대로 통과시킨다. 총 30분·5분 무입력 한도. 비상 해제 `Ctrl+Alt+Shift+F12`는 노트북 안에서 처리하며 네트워크와 무관하다. 폰은 비밀번호 칸·잠금 화면에서는 키 입력을 받지 않고(`sensitive`·`screen`) 보호 화면(FLAG_SECURE)은 우회하지 않는다. 시작할 때마다 폰 사용자의 허용이 필요하다(기본 꺼짐). 입력 내용은 로그·저장에 남기지 않는다. 폰이 이 기능을 모르면 15초 뒤 노트북은 "폰이 응답하지 않았어요"로 끝낸다.

### 2.8 확장 메시지
**EXT_MESSAGE**: 9장.

### 2.12 과제 안전 금고·실수 되돌리기 (폰 <-> 노트북, 직접 연결만; 번호 0x0B01~0x0B08)

사용자가 **노트북 앱에서 직접 입력한 폴더 하나**의 작은 파일이 저장되어 내용이 바뀔 때마다 그 버전을 폰이 보관한다. 노트북 앱이 받을 수 있으면 `features`에 **`vault`**를 넣는다(스위치가 꺼져 있어도 넣는다: 꺼져 있으면 상태 응답의 `enabled`가 false). 모든 메시지는 제어 채널, 인증된 `lb/1` 연결에서만. **중계로는 보내지 않는다**(`ERR_ROUTE_NOT_ALLOWED`). 응답 비트·`in_reply_to`는 쓰지 않는다. 노트북 허용 스위치 기본 꺼짐.

| 메시지 | 방향 | 필드 |
|---|---|---|
| VAULT_STATUS_REQUEST | 폰 -> 노트북 | `req`, `resync`(선택, true면 모든 파일을 다시 알림) |
| VAULT_STATUS | 노트북 -> 폰 | `req`, `enabled`, `ready`(폴더 선택됨), `folder`(폴더 **이름만**), `tracked`, `max_file`(40960), `restore_dir`(`복원본`) |
| VAULT_OFFER | 노트북 -> 폰 | `rel`(폴더 안 상대 경로, `/` 구분, 200자 이하), `sha`(SHA-256 소문자 hex), `size`, `mtime_ms` |
| VAULT_WANT | 폰 -> 노트북 | `rel`, `sha` |
| VAULT_DATA | 노트북 -> 폰 | `rel`, `sha`(실제로 읽은 내용의 해시), `size`, `mtime_ms`, `data`(base64) |
| VAULT_RESTORE | 폰 -> 노트북 | `req`, `name`(파일 이름), `sha`, `data`(base64) |
| VAULT_RESTORE_RESULT | 노트북 -> 폰 | `req`, `status`, `saved_as`(성공 시, 파일 이름만), `folder`, `message` |
| VAULT_PIN (0x0B08) | 폰 -> 노트북 | `rel`, `sha`, `mtime_ms`(선택), `pinned`(불리언): 노트북 보관소에서 이 버전을 한도로 지우지 않도록 고정·해제(응답 없음) |

**확장(`features`에 `vault_big`)**:
- **노트북 로컬 버전 보관소**: 노트북은 지킬 폴더 **밖**의 앱 데이터 폴더 `vault/<폴더 경로 해시>`(안에 있으면 쓰지 않는다)에 내용이 바뀐 모든 버전을 보관한다(`index.json` + `blobs/<sha256>`, 같은 내용은 한 번만, 파일 이름은 검증된 해시뿐이라 경로로 쓰이지 않는다). 한도: 파일당 30개, 전체 1500개·512 MiB, 오래된 것부터 삭제, 고정 버전(50개까지)은 삭제하지 않는다. 폰이 끊겨 있던 동안 생긴 **중간 버전도 남고**, 폰이 `VAULT_STATUS_REQUEST`(`resync:true`는 연결이 새로 보일 때 폰이 보낸다)를 보내면 노트북이 보관소의 **모든 버전을 오래된 것부터** `VAULT_OFFER`(`pinned` 포함)로 알려 폰이 놓친 것을 따라잡는다. 폰은 이미 가진 버전(같은 `rel`·`sha`·`mtime_ms`)은 `VAULT_WANT`하지 않는다. `VAULT_WANT`는 `mtime_ms`(선택)를 더해 같은 내용의 여러 버전 중 하나를 고른다. 보관소를 못 여는 경우는 예전처럼 최신 한 개만 알린다(상태 `store:false`).
- **큰 파일**: 한 파일 상한 **20 MiB**(`VAULT_STATUS.max_big`; 훑기·보관·읽기 모두). `VAULT_DATA`가 40 KiB(`max_file`)를 넘으면 노트북이 **32 KiB 청크**로 나눠 순서대로 보낸다: 추가 필드 `idx`, `count`, `csha`(청크 SHA-256). `rel`·`sha`·`size`·`mtime_ms`는 모든 청크에 들어 있다. 폰은 청크 해시를 확인하고 전부 모이면 전체 해시·크기를 확인한다. **순서가 어긋나거나 해시가 틀리거나 20초 넘게 멈추면 버리고 처음부터 다시 `VAULT_WANT`**(같은 버전 최대 3번, 이어받기 없음). 노트북은 큰 파일을 한 번에 하나씩 보낸다.
- **큰 파일 복원**: `VAULT_RESTORE`에 `data`가 없고 `rel`·`sha`(·`mtime_ms`)가 있으면 노트북이 **자기 보관소의 그 버전**으로 `복원본`에 새 파일을 쓴다(없으면 `gone`). 40 KiB 이하는 예전처럼 폰이 `data`를 실어 보낸다(그 경로는 40 KiB 초과를 `too_large`로 거절).
- `VAULT_STATUS`에 `max_big`, `chunk`, `store` 추가. `status`에 `gone` 추가. 경로 탈출·링크 불추종·덮어쓰기 금지·복원본 새 파일 규칙은 그대로다.

동작과 규칙:
- 노트북은 3초마다 폴더를 훑어(깊이 4, 훑는 항목 3000개, 추적 파일 300개) **40 KiB(40960바이트) 이하의 비어 있지 않은 파일**만 해시로 비교하고, 바뀌면 `VAULT_OFFER`를 **마지막으로 상태를 물은 폰 한 대**에게 보낸다. 같은 내용은 다시 알리지 않는다. 폰이 연결돼 있지 않으면 알림은 쌓이고(파일 하나당 최신 것 하나) 연결되면 이어서 보낸다. 방금 수정(1.2초 이내)된 파일은 다음 훑기로 미룬다. 숨김(`.` 시작)·`~$`·`.tmp` 등 임시 파일, `복원본`·`node_modules` 폴더는 건너뛴다.
- 폰은 이미 가장 최근 버전으로 가진 해시면 `VAULT_WANT`를 보내지 않는다. **`VAULT_WANT`의 `rel`은 노트북이 직접 훑어 둔 목록의 열쇠로만 쓴다**: 목록에 없으면 응답 없이 버리고, 있으면 폴더 밖으로 못 나가는지(링크·`..`·절대 경로 거절, 실제 경로가 폴더 안인지) 다시 확인해 읽는다.
- **심볼릭 링크(바로 가기)는 따라가지 않는다**(훑을 때 건너뛰고, 읽기 직전에 다시 확인). 폴더 지정 자체도 링크·드라이브 루트·집 폴더·운영체제 폴더는 거절한다.
- 복원: 노트북은 `name`에서 **파일 이름 부분만** 남기고(폴더 구분자·금지 글자·윈도 예약 이름 처리) 폴더 안 `복원본` 폴더(없으면 만든다, 링크면 거절)에 `이름 (복원).확장자`, 있으면 `(복원 2)`… 로 **`create_new`로만** 쓴다. 기존 파일을 **덮어쓰지 않는다**. `sha`가 없거나 내용과 다르면 거절한다. 분당 20번, `복원본`에 200개까지.
- `status`: `ok`, `disabled`, `no_folder`, `invalid`, `too_large`, `bad_hash`, `rate`, `busy`, `io`(폰이 만드는 `no_link`·`no_answer`·`send_failed`는 로컬 상태).
- `vault_big`을 광고하지 않는 구버전 노트북은 버전을 쌓지 않는다(폰 앱이 보관). `vault_big` 노트북은 아래 확장대로 로컬 보관소를 둔다. 파일 내용·이름은 로그에 남기지 않는다. 위의 40 KiB 한도는 `vault_big`이 없을 때의 값이다.

### 2.9 화면 나누기 (폰 -> 노트북, 같은 Wi-Fi만; 창 배치)

폰에서 사각형 여러 개를 그리면 노트북에 열린 **창**을 그 칸에 맞춰 옮긴다. 칸 번호는 그린 순서(0부터 `slot`). **Windows 노트북만** 지원하며, 지원하면 DEVICE_INFO `features`에 `layout`을 넣는다(맥·그 외 OS는 넣지 않고 모든 요청에 `unsupported`). 브라우저 **탭**을 따로 빼 창으로 나누는 일은 이 버전에 없다(창만 나눈다). 모두 제어 채널·직접 연결(`lb/1`)만이며 중계에서는 처리하지 않는다. 본문은 JSON 객체, 응답 비트·`in_reply_to`는 쓰지 않고 폰이 정한 `request_id`(문자열, 64자까지)로 짝을 맞춘다. 모르는 필드는 무시(1.6).

| 메시지 | 본문 |
|---|---|
| LAYOUT_LIST_REQUEST (0x0603) | `request_id` |
| LAYOUT_LIST (0x0604) | `request_id`, `ok`. 성공이면 `monitors`(`[{index, primary, w, h}]`: 작업 영역 크기 픽셀, 주 모니터가 0번), `windows`(`[{id, title, exe, minimized}]`: `id`는 **10진수 문자열**, `title` 120자까지, `exe` 소문자 파일 이름, 위에 있는 창부터, 최대 60개), `truncated`(60개를 넘어 잘렸는가). 창 항목의 **선택 필드**(옛 폰은 무시): `elevated`(불리언, 프로세스 토큰을 읽어 알아낸 창에만 싣는다 — 모르면 생략하며 거짓으로 채우지 않는다), `closable:false`(작업 관리자·프로세스 도구·보안 도구는 닫기에서 제외; 일반 창은 생략). 실패면 `error` |
| LAYOUT_APPLY (0x0605) | `request_id`, `monitor`(모니터 `index`), `slots`(1~12개, `[{x, y, w, h, window_id}]`: `x,y,w,h`는 작업 영역 기준 **0~10000 정규화**, `window_id`는 목록의 `id` 또는 `null` = 칸 비움), `minimize_rest`(불리언: 칸에 넣지 않은 나머지 창을 최소화) |
| LAYOUT_RESULT (0x0606) | `request_id`, `ok`. `kind`=`apply`면 `placed`(옮긴 창 수), `items`(`[{slot, window_id, status, reason, adjusted}]`: `status` = `ok`·`failed`·`empty`; `reason`은 `unknown_window`(직전 목록에 없던 번호)·`closed`(그사이 닫힘)·`denied`(관리자 권한 창·응답 없는 창 등 OS가 거절)), `adjusted`(최소 크기로 키운 칸 번호들), `minimized`(최소화한 창 id들), `minimize_failed`, `undo_id`(되돌릴 것이 없으면 `null`). `kind`=`undo`면 `restored`, `failed`. 실패면 `error` |
| LAYOUT_UNDO (0x0607) | `request_id`, `undo_id` |

**창 닫기(`action:"close"`)**: 응답 `placed:1`·`requested:true`는 닫아 달라는 **요청(WM_CLOSE)을 보냈다**는 뜻일 뿐이다(저장 확인 등으로 안 닫힐 수 있다). 폰은 잠시(약 1초) 뒤 `LAYOUT_LIST_REQUEST`로 목록을 다시 받아 그 `id`가 사라졌는지로 닫혔는지 확인한다. 보호 창을 닫으려 하면 `items[0].status:"failed"`, `reason:"protected"`(OS에 보내지 않음).

**오류 코드(`error`)**: `unsupported`(이 OS 미지원), `disabled`(노트북의 "폰이 화면 보기·조작 허용" 스위치가 꺼짐), `rate_limited`(분당 30회 초과), `invalid`(형식 오류), `too_many_slots`(12개 초과), `out_of_range`(좌표가 0~10000 밖·크기 0), `duplicate_window`(같은 창을 두 칸에), `overlap`(칸이 서로 겹침: 0.3% 오차까지 허용), `bad_monitor`, `list_first`(10분 안에 받은 목록이 없음), `busy`(앞선 배치가 진행 중), `no_undo`(되돌릴 정보가 없거나 이미 씀).

**규칙**
- 보안: 내 등록 기기에서만 처리하고, 허용 스위치가 꺼져 있으면 거절한다. `window_id`는 **그 기기에 마지막으로 보낸 목록(10분 안)에 있던 창**만 움직인다(임의 창 번호 조작 방지). 적용 직전에 창이 아직 있는지 다시 확인한다. 창 제목·내용은 로그에 남기지 않는다.
- 칸 -> 픽셀: 모니터 작업 영역(작업 표시줄 제외)에 정규화 좌표를 곱해 반올림한다. 이웃 칸의 경계는 같은 픽셀이라 빈틈이 없다. Windows 10·11의 보이지 않는 그림자 테두리는 보정해 눈에 보이는 면이 칸에 맞는다. **최소 크기 240x160 픽셀**보다 작은 칸은 작업 영역 안에서 키우고 `adjusted`로 알린다.
- 최소화·최대화된 창은 먼저 복원한 뒤 옮긴다. `minimize_rest`는 **직전 목록에 있던 창만** 최소화한다(그 뒤에 새로 열린 창은 건드리지 않는다).
- 되돌리기: 적용 전 창 상태(위치·최소화·최대화)를 **최근 5번 분량만 메모리에** 보관한다(앱을 끄면 사라짐). 창 앞뒤 순서는 되돌리지 않는다. 배치는 별도 스레드에서 하며 동시에 하나만 한다.
- 폰 화면 보기·마우스 세션과 **독립**이다(화면 세션이 필요 없고 서로 막지 않는다).
- 요청 속도: LIST·APPLY·UNDO를 합쳐 분당 30회.
- 메시지 번호: 0x0601·0x0602는 설정 동기화가 이미 쓰므로 이 기능은 0x0603~0x0607을 쓴다(0x0608~0x060F 예약, 화면 나누기 상태 알림용).

### 2.20 노트북 지킴이·상태 (제작팀 B; 번호 0x0A01~0x0A53, 같은 Wi-Fi 직접 연결만)
지킴이, 끝나면 알림, 느린 노트북 진단, 배터리 구조대·조건 예약, 뒤집기 집중 모드, 지문 열쇠. 번호 대역 **0x0A00~0x0AFF**(제작팀 B). 모든 메시지는 제어 채널, 인증된 `lb/1` 연결에서만이며 **중계로 보내지 않는다**(클립보드·주소·프로그램 이름이 오가므로. `ERR_ROUTE_NOT_ALLOWED`). 응답 비트·`in_reply_to`는 쓰지 않고 `req` 문자열(64자까지)로 짝을 맞춘다(노트북이 먼저 보내는 알림은 `req`가 `null`). 본문은 JSON 객체, 모르는 필드는 무시(1.6). **기능마다 노트북 앱의 허용 스위치(기본 꺼짐)가 있고, 꺼져 있으면 `{"req":…, "ok":false, "error":"disabled"}`로 답한다.** 스위치가 꺼져 있어도 `features`에는 넣는다(폰이 이유를 알려 줄 수 있게). 공통 오류 `error`: `disabled`·`unsupported`(이 OS 미지원)·`rate_limited`(분당 120개)·`invalid`.

`features`: `guard`·`perf`·`power`(Windows 노트북만), `watch`(다운로드 감시는 어느 OS나, 프로그램 감시는 Windows만)·`focus`·`approve`·`sched`(어느 OS나; 조건 중 배터리·CPU는 Windows만, 폰은 `caps`로 확인).

| 유형 | 방향 | 본문 |
|---|---|---|
| GUARD_CMD (0x0A01) | 폰 -> 노트북 | `req`, `cmd`(`arm`·`disarm`·`cancel`·`status`). `arm`이면 `mouse`·`power`·`lock`(불리언, 기본 참; 마우스·전원 중 하나는 참), `sens`(1 둔함~3 예민, 기본 2) |
| GUARD_STATE (0x0A02) | 노트북 -> 폰 | `req`(알림이면 `null`), `ok`, 실패면 `error`. 성공이면 `armed`, `mouse`, `power`, `lock`, `sens`, `power_watch`(충전선 감지가 실제로 동작하는가: 켤 때 충전 중이었을 때만), `alarms`(켠 뒤 경보 수), `alarm`(`null` 또는 `{kind: "mouse"\|"power", locked, lock_in_ms}`) |
| WATCH_CMD (0x0A11) | 폰 -> 노트북 | `req`, `cmd`: `list`(실행 중 프로그램 목록)·`add_proc`(`name`)·`add_downloads`·`remove`(`id`)·`status` |
| WATCH_STATE (0x0A12) | 노트북 -> 폰 | `req`, `ok`, `watches`(`[{id, kind: "proc"\|"downloads", name?, secs}]`), `list`이면 `procs`(`[{name, count, mem_mb}]` 최대 40개, 메모리 큰 순, 시스템 프로그램 제외). 알림: `req`=`null`, `event`(`{id, kind, name, secs}` 프로그램 끝남 / `{id, kind:"downloads", name, size}` 새 파일 완성) |
| PERF_CMD (0x0A21) | 폰 -> 노트북 | `req`, `cmd`: `list` 또는 `kill`(`name`, `force`: 거짓=창에 닫기 요청, 참=강제 종료) |
| PERF_STATE (0x0A22) | 노트북 -> 폰 | `list`: `ok`, `load`(전체 CPU %), `mem_total_mb`, `can_kill`, `procs`(`[{name, count, cpu, mem_mb, protected}]` 최대 16개, CPU 큰 순). `kill`: `ok`, `cmd:"kill"`, `name`, `mode`(`close`·`force`), `requested`, `no_window`(닫을 창이 없던 수), `failed`. 실패 `error`: `kill_disabled`·`protected`·`list_first`·`not_running`·`rate_limited` |
| POWER_CMD (0x0A31) | 폰 -> 노트북 | `req`, `cmd`: `get`·`sub`(`push`: 변화 알림 받기, `rescue`: 구조대 신청)·`unsub`. `sub`는 150초 동안 유효하므로 폰이 60초마다 다시 보낸다 |
| POWER_STATE (0x0A32) | 노트북 -> 폰 | `req`, `ok`, `percent`(0~100 또는 `null`), `ac`(전원선 연결 또는 `null`), `charging`, `battery`(배터리가 있는가), `rescue_allowed`, `rescue`(이 기기의 구조대 신청이 받아들여졌는가). 구독 중이면 바뀔 때와 60초마다 `req=null`로 보낸다 |
| RESCUE_DATA (0x0A33) | 노트북 -> 폰 | `id`(영문·숫자·`-_`, 40자까지), `at_ms`, `percent`, `clipboard`(20,000자까지 또는 `null`), `tabs`(`[{title, url}]` 30개까지; `url`은 도메인+경로로 `?` 뒤는 없다), `windows`(열린 브라우저 창 제목 20개까지) |
| FOCUS_STATE (0x0A41) | 폰 -> 노트북 | `active`(불리언), `elapsed_s`. 켜져 있는 동안 10초마다 다시 보낸다(하트비트) |
| FOCUS_CTL (0x0A42) | 노트북 -> 폰 | `cmd:"ack"`(`ok`, 실패면 `error`) 또는 `cmd:"end"`(노트북 사용자가 끝냄) |
| APPROVAL_REQUEST (0x0A51) | 노트북 -> 폰 | `id`(추측하기 어려운 번호, 40자까지), `kind`(`linkbridge`), `action`(선택: `test`·`kill`·`vault_restore`·`uni_start`·`quick_receive`·`guard_off`), `title`(60자, 동작 이름), `detail`(200자, 내용 제외), `at_ms`(선택: 요청 시각), `expires_s`(30) |
| APPROVAL_DECISION (0x0A52) | 폰 -> 노트북 | `id`, `decision`(`approve`·`deny`). 승인은 폰이 지문 확인에 성공한 뒤에만 보낸다 |
| APPROVAL_CANCEL (0x0A53) | 노트북 -> 폰 | `id`, `reason`(`cancelled`·`expired`) |
| SCHED_CMD (0x0A61) | 폰 -> 노트북 | `req`, `cmd`: `list`·`remove`(`id`)·`add`(`conds`: 1~3개 `{k, ...}`, `join`: `and`(기본)·`or`, `repeat`: `once`(기본)·`every`). 조건 `k`: `pct_ge`·`pct_le`(`v` 1~100), `plugged`·`unplugged`, `cpu`(`v` 10~100 %, `mins` 1~30: 그 % 이상이 이어진 분), `time`(`h` 0~23, `m` 0~59: 오늘 그 시각 이후). 같은 조건 두 번·4개 이상은 `invalid` |
| SCHED_STATE (0x0A62) | 노트북 -> 폰 | `req`(알림이면 `null`), `ok`, 실패면 `error`(`disabled`·`invalid`·`too_many`(8개)·`unsupported`·`time_passed`). 성공: `cmd`, `max`(8), `caps`(`{power, cpu, time}`: 이 노트북이 잴 수 있는 것), `rules`(`[{id, label, conds, join, repeat, fired}]`), `missed`(`[{label, at_ms}]` 최대 20: 폰이 끊겨 있는 동안 맞았던 것, `list`/`add`/`remove` 응답에 **한 번만** 실려 나가고 비워진다). 발동 알림: `req=null`, `cmd:"event"`, `event`(`{id, label, at_ms, removed}`) |

**규칙**
- 보안: 등록 기기만, 허용 스위치(기본 꺼짐), 연결 안 된 폰에는 아무것도 보내지 않는다. 내용(클립보드·파일 이름·창 제목)은 노트북 로그·화면 기록에 남기지 않는다.
- 지킴이: 켠 뒤 2초는 기준 위치를 잡는 시간(감지 안 함). 마우스는 기준에서 한계(둔함 80·보통 30·예민 10 픽셀)보다 멀어지면, 전원은 켤 때 `ac=true`였다가 `false`가 되면 경보 한 번(경보 뒤 10초는 다시 울리지 않음). `lock`이 참이면 경보 3초 뒤 노트북을 잠그고, 폰이 그 안에 `cancel`을 보내면 잠그지 않는다. **경보를 폰에 보내지 못하면(연결 끊김) 바로 잠근다.** 끄기는 폰(`disarm`)이며 노트북 허용 스위치를 끄면 지킴이도 꺼진다.
- 끝나면 알림: 프로그램은 이름(대소문자 무시)이 같은 프로세스가 모두 사라지면 한 번 알리고 목록에서 지운다(최대 5개). 목록에 없는 이름·시스템 핵심 프로그램은 거절. 다운로드 폴더(사용자 폴더의 `Downloads`)는 지정할 때 있던 파일을 알리지 않고, 임시 확장자(`.crdownload`·`.part`·`.tmp`·`.download` 등)와 점으로 시작하는 파일을 무시하며, 크기·수정 시각이 2초 간격으로 두 번 같아야 "완성"으로 한 번만 알린다. 종료 코드(오류로 끝났는지)는 알 수 없다.
- 진단·종료: CPU%는 1초 간격 두 표본의 CPU 시간 차이를 논리 코어 수로 나눈 값이다. `kill`은 **직전 `list`(10분 안)에 있던 이름만** 받고, 시스템 핵심 목록(`lsass.exe`·`csrss.exe`·`svchost.exe`·`explorer.exe` 등)과 LinkBridge 자신은 거절(`protected`). 허용 스위치는 진단(`perf`)과 종료(`kill`)가 따로이고 종료는 분당 10회까지. 노트북 화면에 "폰에서 'X' 종료를 요청했어요"가 남고 창이 앞으로 나온다.
- 배터리: `percent < 5`이고 전원선이 없고 충전 중이 아닐 때 구조대를 신청한 기기에 `RESCUE_DATA`를 **한 번** 보낸다. 폰에 닿지 않으면 10초마다 최대 10분 다시 시도한다(노트북 디스크에는 저장하지 않는다). 10% 이상이 되거나 충전하면 다시 무장한다.
- 조건 예약(`sched` 허용 스위치, 기본 꺼짐): **노트북이** 2초마다 조건을 재고 판정한다(폰이 끊겨 있어도 맞은 것을 놓치지 않으려고). 예약은 최대 8개이고 만든 기기만 지울 수 있으며 노트북 앱 데이터에 저장된다(조건 값뿐, 비밀 없음). 발동은 **거짓에서 참으로 바뀌는 순간**뿐이다: 만들 때 이미 참이면 알리지 않고, 값을 모르면 이전 상태를 유지한다. `once`는 발동하면 삭제, `every`는 거짓이 된 뒤 다시 참일 때마다. 조건이 여러 개면 `and`는 모두 참일 때, `or`는 하나라도 참일 때. `cpu`는 시스템 전체 사용률이 `v` 이상인 상태가 `mins`분 끊김 없이 이어져야 참. `time`은 지역 시각이 그 시각 이후면 참(자정에 거짓으로 돌아가므로 `every`는 매일). 시각 하나뿐인 `once`가 이미 지났으면 `time_passed`. 폰에 알림을 보내지 못하면 최대 20개를 쌓아 두었다가 폰이 `list`로 다시 물을 때 `missed`로 한 번에 알린다(노트북을 끄면 사라진다). 스위치를 끄면 예약이 모두 지워진다.
- 집중 모드: 노트북은 `FOCUS_STATE.active`를 받으면 노트북 앱 안의 폰 알림 보여 주기를 멈추고, `false`거나 **30초 동안 신호가 없으면** 되살린다(연결 끊김 포함). 노트북 앱의 별도 허용 스위치 `focus_os`(기본 꺼짐, Windows만)가 켜져 있으면 집중 동안 사용자(HKCU) 토스트 설정 `HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\PushNotifications\\ToastEnabled`를 **원래 값을 앱 데이터에 먼저 기록한 뒤** 0으로 바꾸고, 집중이 끝나거나 30초 신호 끊김·허용 스위치 끄기·앱 종료 때 원래 값(없던 값은 삭제)으로 되돌린다. 비정상 종료로 기록이 남아 있으면 다음 시작 때 되돌린다. 값이 바로 반영되지 않을 수 있다.
- 지문 열쇠: 요청은 30초 뒤 만료되고(노트북이 `APPROVAL_CANCEL(expired)`), 요청을 받은 기기의 답만 **한 번** 받는다(상태가 바뀐 번호의 답·옛 번호의 답은 무시). 승인된 경우에만 노트북이 등록해 둔 동작을 실행한다(거절·만료·취소·폰 연결 없음·지문 열쇠 허용 꺼짐이면 실행하지 않는다). 동시 대기는 1개(폰이 한 번에 하나만 보여 줌). 노트북 앱에서 **동작마다** 고르는 "폰 지문 승인 필요"(기본 꺼짐): 폰의 프로그램 종료 요청(`kill`)·안전 금고 복원(`vault_restore`)·통합 입력 시작(`uni_start`)·폰이 보낸 글/서명 받기(`quick_receive`, QUICK_SEND 전체)·지킴이 해제(`guard_off`, `disarm`). 승인 때문에 실행하지 못했으면 폰의 해당 요청(`PERF_STATE`·`GUARD_STATE`의 `error`, `QUICK_RESULT`·`VAULT_RESTORE_RESULT`의 `status`)에 `denied`·`approval_expired`·`approval_cancelled`·`approval_no_phone`·`approval_off`·`approval_busy`로 이유를 답한다. 승인을 기다리는 동안 노트북은 `QUICK_RESULT`/`VAULT_RESTORE_RESULT`에 `status:"approval_wait"`를 한 번 보내고, 폰은 대기 시간을 늘린다. 노트북은 승인 기록(시각·동작·결과, 내용 제외) 최근 50개를 화면에 보이고, 폰도 자기 기록 50개를 보인다.


### 2.21 글과 명령 실행: 폰이 친 명령을 노트북이 실행 (직접 연결만; 번호 0x0D01~0x0D02)
폰에서 친 한 줄 명령(또는 안전한 내장 동작·미리 등록한 명령)을 노트북이 실행하고 결과를 돌려준다. **가장 위험한 기능**이라 `LAN_ONLY`(중계 금지; 노트북은 중계 엔진 처리기에 연결하지 않는다)이고, mTLS로 인증된 등록 기기만 보낼 수 있으며, `features`에 `cmd`(스위치가 꺼져 있어도 광고; 꺼져 있으면 모든 요청에 `disabled`).

| 유형 | 방향 | 본문 |
|---|---|---|
| CMD_REQ (0x0D01) | 폰 -> 노트북 | `req`(요청마다 새 번호, 8~64자 영문·숫자·`_-`), `kind`: `run`(`text`: 자유 명령 한 줄), `safe`(`action`: `open_url`(`arg`=주소)·`lock`·`volume_up`·`volume_down`·`volume_mute`·`registered`(`arg`=등록 번호)), `list`(방식·등록 목록 확인), `cancel`(`target`=멈출 요청 번호). `safe`의 `action`에 **`quick`**(`arg`=빠른 실행 번호: `list` 답의 `quick`에 있는 번호만, 노트북이 고정한 프로그램·사이트를 승인 없이 실행) |
| CMD_STATE (0x0D02) | 노트북 -> 폰 | `req`(번호가 잘못된 요청의 오류는 `null`), `status`: `approval_wait`(`secs`, `danger`), `running`, `done`(`exit`(시간 초과·취소·`launched`면 `null`), `out`(앞 8 KiB, UTF-8로 바꿔 보냄), `truncated`, `timed_out`, `cancelled`, `launched`(2초 넘게 출력 없이 도는 프로그램은 창을 띄운 것으로 보고 끝을 기다리지 않음, 윈도), `hint`(실패·시간 초과 이유를 쉬운 말로), `ms`), `list`(`mode`: `free`·`safe`, `via`, `max_chars`, `timeout_s`, `shell`, `busy`, `registered`: `[{id, name}]`, `quick`: `[{id, name}]`(윈도 노트북만)), `cancel_ok`, `error`(`error` 코드, `message`) |

오류 코드: `disabled`·`bad_request`·`empty`·`too_long`·`multi_line`·`bad_chars`·`replay`·`rate_limited`·`busy`·`mode_denied`·`unsupported`·`not_found`·`bad_url`·`unknown_action`·`denied`·`approval_expired`·`approval_cancelled`·`approval_off`·`approval_busy`·`phone_too_long`·`elevated`·`spawn_failed`·`cancelled`.

**규칙**
- 허용 스위치(노트북 앱, 기본 꺼짐, 켤 때 위험 설명 확인 창). 끄면 대기 중인 승인은 거절하고 실행 중인 명령은 멈춘다.
- 방식 두 가지(노트북 설정): **자유 명령 + 승인(기본)**은 `run`을 플랫폼 셸(Windows `cmd /d /s /c` 또는 `powershell -NoProfile -NonInteractive`, 그 밖 `/bin/sh -c`)로 실행하되 매번 승인이 있어야 한다. **안전형**은 `run`을 `mode_denied`로 거절하고, 내장 동작과 노트북에 미리 등록한 프로그램(프로그램+인자를 **셸 없이** 그대로 실행; 폰은 번호만 보내며 인자를 바꿀 수 없다)만 실행하며 승인은 묻지 않는다(등록이 승인). 내장·등록 동작은 두 방식 모두에서 쓸 수 있다.
- 승인 방법(자유 명령): 노트북 확인 창(명령 전체가 보임, 60초 뒤 거절)·폰 지문 열쇠(0x0A51 `APPROVAL_REQUEST`, `action:"cmd"`, 상세에 명령 앞 150자와 총 글자 수)·둘 중 먼저. 150자를 넘는 명령은 폰 승인으로 받지 않는다(`phone_too_long`/노트북 확인 창만). 위험 패턴(포맷·`rm -r`·`del /s`·`shutdown`·`reg delete`·`sudo`·내려받아 바로 실행 등)은 **노트북 확인 창에서 위험 확인 칸을 한 번 더 체크**해야 하고 폰 승인만으로는 통과하지 않는다. 이 목록은 과속방지턱일 뿐 샌드박스가 아니다(스크립트 파일·변수·인코딩된 명령은 못 막는다).
- 검사: `req`는 기기마다 한 번만(중복은 `replay`, 1시간·2048개 기억), 요청 분당 30회·실행 시작(`run`·`safe`) 분당 6회(기기마다), 한 번에 하나(`busy`), 명령 한 줄 2000자 이하·줄바꿈 금지·제어문자와 방향 조작 문자(U+202A~202E, 2066~2069, 200B~200F, FEFF) 금지, 주소는 `http(s)`·공백/따옴표/사용자정보 없음.
- 실행: 표준입력 없음, 시간 제한(기본 30초, 설정 3~120; 넘거나 취소하면 하위 프로세스까지 종료), 표준출력·표준오류를 합쳐 앞 8 KiB만(`truncated`), 제어문자는 공백으로, 관리자(root) 권한으로 돌고 있으면 실행하지 않는다(`elevated`).
- 노트북 화면: 실행 중 표시와 [멈추기], 감사 기록(시각·기기 이름·종류·명령 SHA-256 앞 8바이트·명령 앞 80자·결과; 노트북 앱 데이터에 저장, 최근 200개). 폰은 명령 글과 한 줄 결과를 최근 20개만 저장하고 출력은 저장하지 않는다.
- 승인 중 요청 번호로 `cancel`하면 승인 대기가 거절되고, 실행 중이면 멈춘다(요청한 기기만).

---

### 2.22 필요할 때만 켜기: 대기 모드와 깨우기 (제작팀 N; 0x0E01~0x0E02, 같은 Wi-Fi 직접 연결만, `features`에 `standby`)

- **대기 모드**(노트북 설정 `대기 모드`, 기본 꺼짐)는 프로토콜 메시지가 아니라 **노트북 쪽 동작**이다: 켜면 노트북은 mDNS 탐색·먼저 걸기·재연결 재시도를 멈추고(포트를 열어 두고 mDNS 광고는 유지), 폰이 걸어 오면 평소처럼 받는다. 연결 중에는 4.6의 PING 규칙을 그대로 쓴다. 인터넷 중계는 별도 기능이라 영향이 없다.
- **STANDBY_CMD** (폰 -> 노트북): `{"cmd":"query"}`만 있다(모르는 `cmd`는 무시). 분당 20건까지.
- **STANDBY_STATE** (노트북 -> 폰): `standby`(bool, 설정 켜짐 여부), `mode`(`off`·`standby`·`awake`), `wol_note`(문구), 선택 `wol_mac`(`AA:BB:CC:DD:EE:FF`, 이 노트북의 네트워크 어댑터 MAC). 폰은 형식을 통과한 MAC만 **그 기기에 한해** 저장한다. MAC은 사설망 직접 연결로만 가고 중계로는 가지 않는다(6.6의 LAN 전용).
- **깨우기(폰 쪽 절차, 비규격)**: 사용자가 [연결]을 눌렀을 때만 ① 직접 연결 즉시 재시도(8초, 4초 간격) ② MAC을 알면 Wake-on-LAN 마법 패킷(0xFF x6 + MAC x16, 102바이트)을 같은 Wi-Fi의 255.255.255.255와 방향 브로드캐스트의 UDP 9·7번으로 보내고 최대 60초 기다림(5초·15초에 한 번씩 다시). 실패하면 이유를 보인다(와이파이 아님·MAC 모름·응답 없음). WOL이 실제로 깨우는지는 하드웨어·BIOS·Windows 설정·무선 여부에 달려 있고 **보장되지 않는다**.

### 2.23 화면 영상 수신확인과 정지 화면 생략 (제작팀 N; 0x0E11, 직접 연결만, `features`에 `screen_ack`)

- 협상: 시작 요청(SCREEN_START_REQUEST)에 `screen_ack: true`를 실은 쪽이 지원을 알리고, 보내는 쪽(source)이 SCREEN_START_ACCEPT에 `screen_ack: true`를 실어 받아들이면 그 세션에서만 켠다. 한쪽이라도 없으면(옛 상대) 2.7의 기존 동작 그대로다.
- **SCREEN_ACK** (영상 받는 쪽 -> 보내는 쪽): `session_id`, `seq`(방금 화면에 넘긴 SCREEN_DATA의 `frame_seq`). 누적 확인이다(그 번호 이하는 모두 받은 것). 받는 쪽은 해독해 화면에 넘긴 뒤 보낸다.
- 보내는 쪽 규칙: 확인받지 못한 장을 최대 2장까지만 둔다(확인 왕복 250ms 초과면 1장, 120ms 미만이거나 250ms 이하 확인이 세 번 연달아면 2장으로 복귀). 2초 넘게 확인이 없으면 잃은 것으로 보고 풀고 1장 모드로 간다. 한도에서는 새 장을 **버리고** 가장 최신 장을 쓴다. 줄인 화면의 64비트 해시가 직전에 보낸 장과 같으면 보내지 않되 1초마다 한 장은 보낸다.
### 2.24 작업 바통·타임캡슐·동작 녹화 (제작팀 D; 번호 대역 0x1101~0x11FF, 같은 Wi-Fi 직접 연결만)
`features`: **`capsule`**(Windows 노트북만; 창 목록·창 위치 맞추기가 Windows 전용이라 다른 OS는 광고하지 않고 요청에는 `unsupported`). 두 메시지 모두 제어 채널, 인증된 `lb/1`에서만이며 **중계 금지**(창 제목·사이트 주소가 오가므로; 폰 `RelayRoutes.LAN_ONLY`·`LinkFrames` OUT/IN에 등록, 노트북 중계 허용 목록에는 넣지 않음). 응답 비트는 쓰지 않고 `req`(64자까지)로 짝을 맞춘다. 본문은 JSON 객체, 모르는 필드는 무시. **노트북 앱 허용 스위치 `capsule.enabled`는 기본 꺼짐**(켤 때 설명 확인창)이고 꺼져 있으면 `{"req","ok":false,"error":"disabled"}`. 제외 앱 목록(실행 파일 이름)에 있는 앱의 창은 읽은 결과에서 뺀다(브라우저를 제외하면 그 주소들도 뺌). 분당 60개 초과는 `rate`.

저장 구조(타임캡슐과 동작 녹화가 공유; 노트북 앱 데이터 `capsules.json`): `{id, name, kind: capsule|macro, created_ms, mons:[{l,t,r,b}], steps:[단계…]}`. 단계: `{t:"url", url}`(http/https, `?`·`#` 뒤는 저장 안 함) · `{t:"place", exe, title, rect}`(이미 열려 있는 창의 위치만 맞춤; 프로그램을 새로 실행하는 단계는 없다) · `{t:"confirm", text}`(복원 중 폰에 묻는다). 최대 20개·묶음당 40단계.

| 유형 | 방향 | 본문 |
|---|---|---|
| CAPSULE_CMD (0x1101) | 폰 -> 노트북 | `req`, `cmd`: `list` · `baton`(지금 창·사이트 목록만, 저장 안 함) · `snapshot`(저장할 초안 찍기) · `save`(`draft`, `name`, `kind`, `drop`:[뺄 단계 번호]) · `edit`(`id`, 선택 `name`·`remove`:[번호]·`add_url`·`add_confirm`) · `delete`(`id`) · `restore`(`id`) · `answer`(`go`:bool, 노트북이 물었을 때) · `stop` |
| CAPSULE_STATE (0x1102) | 노트북 -> 폰 | 응답: `req`, `cmd`, `ok`, 실패면 `error`(`disabled`·`unsupported`·`rate`·`invalid`·`not_found`·`draft_gone`·`too_many`·`empty`·`bad_url`·`busy`·`store_failed`·`nothing_to_answer`). 성공 필드: `capsules`(`[{id,name,kind,created_ms,steps:[한 줄 설명]}]`), `baton`/`snapshot`은 `draft`·`items`(`[{kind: site|window, text, exe, restore}]`)·`coverage`(앱별 복원 범위 문구). 복원 진행 알림(`req` 없음): `ev:"run"`, `state`(`running`·`asking`·`done`·`stopped`), `name`, `msg`, `idx`, `total` |

복원 규칙: 사이트는 기본 브라우저 새 탭으로 열고(이미 열린 같은 주소는 건너뜀), 창은 실행 파일 이름(+제목)으로 찾아 위치만 맞춘다. 모니터 구성이 저장 때와 다르거나, 창을 찾지 못하거나(약 3초 재시도 후), 저장된 위치가 화면 밖이거나, 확인받기 단계를 만나면 **멈추고 `asking`을 보낸다**; `answer`가 120초 안에 없으면 멈춘다. 복원은 한 번에 하나(`busy`), `stop`·스위치 끄기·앱 종료로 즉시 멈춘다. 새 번호는 0x1101~0x11FF 안에서만 쓴다.
### 2.25 내 자료 찾기·질문·화면 조준 (배치 C; 번호 0x1301~0x1306, 같은 Wi-Fi 직접 연결만)
아이디어 10(그거 어디 갔지)·30(내 자료에게 질문)·25(화면 조준해서 가져오기). 번호 대역 **0x1300~0x13FF**(배치 C). 제어 채널, 인증된 `lb/1` 연결에서만이며 **중계로 보내지 않는다**(파일 이름·글 조각·화면 사진이 오가므로. `ERR_ROUTE_NOT_ALLOWED`; 폰 `RelayRoutes.LAN_ONLY`에 6개 모두 포함). 요청마다 `req`(영문·숫자·`-`·`_` 64자까지)로 짝을 맞추고 응답 비트·`in_reply_to`는 쓰지 않는다. 모르는 필드는 무시(1.6).
**노트북 앱의 허용 스위치는 모두 기본 꺼짐**(내 자료 찾기·질문 / 화면 가져가기)이고 꺼져 있으면 `status:"disabled"`로 답한다(스위치가 꺼져 있어도 `features`에는 넣어 폰이 이유를 알려 줄 수 있게 한다; `snap`은 Windows 노트북만 광고). 공통 `status`: `ok`·`disabled`·`no_index`·`rate_limited`(분당 FIND 90·SNAP 12)·`invalid`·`gone`·`blocked`·`too_large`·`failed`·`busy`·`unsupported`.

`features`: **`find`**(파일 찾기·열기·폰으로 받기)·**`ask_docs`**(자료에게 질문)·**`snap`**(Windows 노트북만).

| 유형 | 방향 | 본문 |
|---|---|---|
| FIND_REQ (0x1301) | 폰 -> 노트북 | `req`, `op`: `status`(색인 상태) · `search`(`q` 200자까지, `kind`(`text`·`code`·`doc`·`sheet`·`slide`·`image`·`other`, 선택), `days`(0~3650), `tz`(폰의 UTC 차이 분)) · `ask`(`q`, `limit`) · `open`(`id`: 노트북에서 열기) · `stage`(`id`: 폰으로 받으려고 덩어리 창고에 올리기). **폰은 경로를 보내지 않고 결과 번호 `id`만 보낸다**(노트북이 자기 색인에서만 찾고 실제 파일·폴더 안인지 다시 확인한다) |
| FIND_RES (0x1302) | 노트북 -> 폰 | `req`, `status`, `message`(쉬운 말). `search`: `items`[`id`·`name`·`rel`·`kind`·`size`·`mtime_ms`·`reason`(찾은 이유)·`line`], `when`(알아들은 날짜 말), `note`(수정한 날짜 기준 안내). `ask`: `answer`(`passages`·`unknown`), `passages`[`id`·`name`·`rel`·`line`·`text`(원문 발췌 320자까지)·`score`]. `stage`: 덩어리 설명 `blob`·`name`·`size`·`sha256`·`mime`·`chunk` |
| SNAP_REQ (0x1303) | 폰 -> 노트북 | `req`, `op`: `list`(창 목록) · `shot`(`target`: `screen`·`window`, `window`이면 `id`(목록에 있는 창 번호만), `region`: `x`·`y`·`w`·`h` 1000분율(선택, 전체가 기본, 한 변 10 미만·범위 밖은 `invalid`)) |
| SNAP_RES (0x1304) | 노트북 -> 폰 | `req`, `status`, `message`. `list`: `windows`[`id`·`title`·`exe`·`w`·`h`](최소화·관리자 권한 창 제외, 60개까지). `shot`: 덩어리 설명(PNG, `w`·`h`) |
| BLOB_REQ (0x1305) | 폰 -> 노트북 | `req`, `blob`, `off`(32768의 배수, 순서대로) 또는 `drop:true`(창고에서 지우기). 덩어리는 만든 요청의 기기만 가져가고 10분 뒤·4개·48 MiB 넘으면 오래된 것부터 사라진다 |
| BLOB_RES (0x1306) | 노트북 -> 폰 | `req`, `status`(`ok`·`gone`), `blob`, `off`, `data`(base64), `done`, `size`. 폰은 조각 순서·크기를 확인하고 끝에서 전체 크기·SHA-256을 확인해 어긋나면 버린다(노트북은 같은 조각을 다시 보내 줄 수 있다) |

- **검색 규칙(AI 아님)**: 색인은 노트북 메모리에만 두고 스위치를 끄면 지운다. 파일 이름·날짜·종류는 모든 파일, **내용은 글 파일(txt·md·csv·json·코드 등, 1 MiB 이하 UTF-8)만**. 워드·한글·PDF·그림은 이름·날짜만. 날짜는 **마지막 수정일** 기준. `ask`는 BM25 키워드 점수로 문단을 고르되, 질문 낱말(뜻 없는 말 제외)의 중요도 60% 이상이 한 문단에 있고 낱말이 둘 이상이면 서로 다른 둘 이상이 맞아야 근거로 친다. 근거가 없으면 `answer:"unknown"`(모른다). 답을 풀어 쓰지 않고 **원문 그대로**와 출처만 준다.
- **열기·받기 안전**: 열기는 문서·표·발표·그림·글만(코드·실행 형식·기타는 `blocked`), 폰으로 받기는 16 MiB 이하·실행 파일 확장자(이중 확장자 포함)와 실행 파일 머리말(`MZ`·ELF·Mach-O·`#!`)이 아닐 때만. 링크·폴더 밖·사라진 파일은 `gone`.
- **화면 조준**: 창을 고르면 그 창만 그려 담고(Windows `PrintWindow`), 전체 화면·영역은 화면에 보이는 그대로(겹친 창 포함). 원본 픽셀을 PNG(무손실)로 보내며 16 MiB 넘으면 `failed`(영역을 줄이라고 안내). macOS·Linux 노트북은 `snap`을 광고하지 않고 요청에는 `unsupported`.
- **임시 웹 서버(우편함·모둠판)는 이 규격의 메시지를 쓰지 않는다.** 노트북 앱 화면에서만 열고 관리하며 친구 브라우저는 HTTP로 접속한다(암호화 없음, 같은 Wi-Fi, 8글자 방 코드, 10분 만료, 방장 승인 후 저장). 자세한 한계는 `docs/제작-배치C.md`.
- **18(잊은 파일 소환)은 규격에 넣지 않았다**(보안상 미구현, `docs/제작-배치C.md`). 0x1311~0x13FF는 예약. (뒤늦게 2.35에서 지문 서명을 붙여 안전한 부분만 구현했다.)

### 2.30~2.35 완성 라운드 (제작팀 R; 번호 대역 **0x1401~0x14FF**)
미완성이던 기능을 채운 묶음. 이 대역의 번호는 모두 `kind`·`op` 필드로 갈리는 JSON 제어 프레임(`Message::Other`)이고, 요청 번호 `req`(영문·숫자·`-`·`_` 64자까지)로 답을 맞춘다. **2.35(SUMMON)만 인터넷 중계 허용 유형**(`relay_route_allowed`에 SUMMON_REQ/RES 두 개만 추가, 폰 쪽 `RelayRoutes.LAN_ONLY`에서도 이 둘만 뺌)이고 나머지는 모두 같은 Wi-Fi 직접 연결만이다. 폰이 `features`로 노트북이 광고하는 기능을 확인하고, 광고하지 않으면(옛 앱) 옛 한도·동작을 그대로 쓴다.

| 번호 | 이름 | 방향 | 절 |
|---|---|---|---|
| 0x1401 | BIG_REQ | 폰 -> 노트북 | 2.30 |
| 0x1402 | BIG_RES | 노트북 -> 폰 | 2.30 |
| 0x1403 | BIG_PUSH | 노트북 -> 폰 | 2.30 |
| 0x1411 | VAULT_ADMIN | 폰 -> 노트북 | 2.31 |
| 0x1412 | VAULT_ADMIN_RES | 노트북 -> 폰 | 2.31 |
| 0x1421 | MACRO_CMD | 폰 -> 노트북 | 2.33 |
| 0x1422 | MACRO_STATE | 노트북 -> 폰 | 2.33 |
| 0x1431 | SUMMON_REQ | 폰 -> 노트북 (직접·중계) | 2.35 |
| 0x1432 | SUMMON_RES | 노트북 -> 폰 (직접·중계) | 2.35 |

**2.30 큰 파일 전송과 노트북 -> 폰 밀어 보내기** (`features`: `quick_big`). 빠른 전달(2.11)의 20 MiB 한도를 넘는 파일을 **2 GiB까지** 청크로 보낸다. 폰이 `quick_big`을 못 보면 폰은 옛 한도(20 MiB)를 지킨다. 노트북 스위치(‘폰이 보낸 글·그림 받기’)와 지문 승인(도구 허용) 규칙은 그대로다: **`big_begin`에서 한 번 승인**하고 이어지는 청크는 승인된 `xfer`만 통과, `big_cancel`·`pull`·`push_reply`는 승인 없이 통과(받는 쪽이 아니라 주는 쪽을 돕는 동작).
- 폰 -> 노트북 `BIG_REQ.kind`: `big_begin`{`xfer`(폰이 이름·크기·표식으로 정한 번호, 같은 번호면 이어받기), `name`, `size`≤2 GiB} · `big_chunk`{`xfer`, `off`(바이트 위치, 32768의 배수), `data`(base64, 32 KiB 이하; 조각 자체 해시 불일치는 `bad_hash`)} · `big_end`{`xfer`, `sha`(전체 SHA-256)} · `big_cancel`{`xfer`}. `BIG_RES`: `status`와 `next`(노트북이 지금까지 받은 **바이트 수**). `big_begin`의 `ok`는 `next`·`chunk`(32768)·`name`을 준다. `status`: `ok` · `offset`(위치가 어긋남: `next`부터 다시 보냄) · `bad_hash` · `no_space` · `too_large` · `blocked` · `rate` · `busy` · `gone`(끝났거나 취소됨) · `missing` · `invalid` · `failed` · `disabled`. 노트북은 `.partial/<해시>.part`에 쓰고 **끝에 전체 해시를 확인한 뒤에만 이름을 바꿔 확정**(원자적 rename; 같은 이름이 있으면 번호를 붙임). 시작할 때 **남은 디스크 + 256 MiB 여유**를 확인하고, 전송은 **한 번에 하나**(60초 무응답이면 만료), 분당 시작 10회, 실행 파일·스크립트 확장자·머리말 거절, 임시 파일은 24시간 보관.
- 노트북 -> 폰: 노트북이 화면에서 끌어다 놓은 파일의 해시를 구해 `BIG_PUSH`{`push`(번호), `name`, `size`, `sha256`, `chunk`}로 **제안**만 한다(최대 4개, 30분 유효). 폰 사용자가 [받기]를 눌러야 시작하고 `BIG_REQ.kind=pull`{`push`, `off`}로 조각을 가져오며(`BIG_RES`: `push`, `off`, `data`, `done`, `size`, `sha256`) `push_reply`{`push`, `accept`}로 수락·거절을 알린다. 폰은 다운로드\LinkBridge에 MediaStore로 저장(받는 폰의 빈 공간 2배+64 MiB 확인)하고 해시를 확인한다. **마우스를 올려 보내기(hover)는 터치 화면에서 불가능**하므로 만들지 않았고, 대신 끌어다 놓기와 파일 경로 입력을 쓴다.

**2.31 금고 관리** (`features`: `vault_admin`, 2.12의 확장). 노트북 보관소는 파일 내용을 **AES-256-GCM(1 MiB 조각마다 별도 nonce, 평문 해시를 AAD로 묶음)** 으로 암호화해 저장하고 키는 OS 보안 저장소(`vault-store-key`)에 둔다. 키를 못 얻으면 보관소를 열지 않는다(암호화 없이 쓰지 않음). `VAULT_ADMIN.op`: `list`(파일별 버전·고정·catch-up 수와 용량, `limits`{`per_file`·`versions`·`bytes`·`pinned`·`one`}) · `versions`{`rel`} · `delete_version`{`rel`,`sha`,`mtime_ms`}(고정한 버전은 `pinned`로 거절) · `delete_rel`{`rel`}(끝이 `/`면 폴더) · `verify`(보관한 모든 버전을 복호화해 해시 확인; 끝나면 따로 답). 삭제는 지문 승인 문(GatedHandler)을 거치고 분당 30회 제한, `..`·역슬래시 경로는 거절. 시작할 때 **catch-up 훑기**: 앱이 꺼져 있던 동안 바뀐 파일은 크기·수정 시각이 최신 버전과 다르면 현재 내용을 `origin:"catchup"`(새 파일이면 `baseline`)으로 보관한다. **앱이 꺼진 동안 만들어진 중간 버전은 존재할 수 없다**(그 사이 내용을 본 프로그램이 없다). 20 MiB를 넘는 파일은 노트북 보관소에만 두고(폰에 제안하지 않음) 복원은 노트북에서 폰으로 스트리밍한다. 한 파일 최대 2 GiB, 보관소 전체 4 GiB.

**2.32 서명 자동 위치** (`features`: `quick_place`, Windows 노트북만; 빠른 전달 2.11의 확장이라 새 번호 없이 `QUICK_SEND`/`QUICK_RESULT` 안의 새 `kind`). `image_place`{`req`, `png`(2.11과 같은 한도), `of`(1~20)} · `place_cancel`{`req`}. 노트북은 **기존 ‘붙여넣기 허용’ 스위치(기본 꺼짐)** 가 켜져 있을 때만 동작한다: 그림을 클립보드에 넣고 마우스 커서를 십자로 바꿔 **사용자의 다음 클릭**(ESC 취소, 60초 대기)을 기다리고, 클릭이 대상 창에 닿은 뒤 **기존 3초 카운트다운(화면 표시·취소 가능)** 을 거쳐 Ctrl+V를 보내며, 이를 `of`번 되풀이한다. 진행은 `QUICK_RESULT`의 `status:"place_click"`·`"place_count"`(`next`=지금 몇 번째, `of`)로 알리고 끝은 `ok`·`cancelled`(`message`에 붙인 개수). 상태 기계는 `lb-net/src/place.rs`(순수, 시험 있음).

**2.33 안전한 동작 묶음** (`features`: `macro_safe`, Windows 노트북만). 키 입력 기록이 아니다. 묶음 = 최대 30개의 정해진 단계: `url`(http/https) · `program`{`name`}(**노트북 화면에서 미리 등록한 이름**만, 경로는 폰이 정할 수 없음) · `layout`{`exe`,`title`,`rect`} · `hotkey`{`keys`}(허용 목록 20개: Ctrl+C/V/X/Z/Y/A/F/S/T/N, Ctrl+Tab, Ctrl+Shift+Tab, Win+D/←/→/↑/↓, Alt+Tab, F5, Esc; 엔터·Delete·Alt+F4·Win+R·Ctrl+W 등은 없음) · `wait`{`secs` 1~60}. `MACRO_CMD.op`: `list` · `put`{`macro`} · `delete`{`id`} · `run`{`id`,`ask`(단계마다 폰 확인)} · `answer`{`go`} · `stop`(**스위치와 상관없이 항상 먹는 비상 정지**). 노트북 스위치 **기본 꺼짐**(저장하지 않아 앱을 다시 켜면 꺼짐), 동시 실행 1개, 분당 6회, 한 번 최대 5분. `MACRO_STATE`: 목록 답, 실행 진행 `{op:"state", state: started·asking·running·done·stopped·failed, idx, total, message, final}`. 열려 있던 문서의 파일 위치를 묶음에 저장하는 기능은 만들지 않았다(창 제목에는 파일 이름만 있고 전체 경로는 프로그램마다 달라 안전하게 읽을 방법이 없다).

**2.34 발표 코치**: 폰 안에서만 동작하는 기능이라 새 메시지가 없다(슬라이드 넘김은 기존 발표 리모컨 메시지를 쓴다).

**2.35 잊은 파일 소환** (`features`: `summon`, 노트북 스위치 **기본 꺼짐**). `SUMMON_REQ.op`: `status` · `enroll`{`pub`(Keystore 공개 키 X.509 SPKI, base64), `name`} · `begin`{`action`: `search`|`fetch`, `target`(검색어 또는 검색 결과 `id`), 300자까지} · `finish`{`sig`(base64 DER)} · `chunk`{`xfer`,`i`}. `SUMMON_RES.status`: `challenge`(`nonce` 32바이트 base64, `ttl_s` 60) · `ok` · `disabled` · `not_enrolled` · `enroll_closed` · `denied` · `expired` · `locked` · `rate` · `too_big` · `blocked` · `invalid` 등.
- **서명 대상**(폰·노트북이 한 글자도 다르면 안 됨): `"LB-SUMMON-v1" 0x00 req 0x00 action 0x00 SHA-256(target) 0x00 nonce`. 알고리즘은 ECDSA P-256 / SHA-256, 서명은 DER(안드로이드 `SHA256withECDSA` 출력 = ring `ECDSA_P256_SHA256_ASN1`). 노트북이 도전값·동작·대상을 **자기 쪽 기억**에서 꺼내 검증하므로 서명 요청에 실린 값은 쓰지 않는다. 도전값은 한 번 쓰면(성공·실패 무관) 사라지고 60초 뒤 만료된다.
- **등록**: 노트북 화면의 [폰 등록 시작]을 누르면 **2분** 동안만 `enroll`을 받고, 한 번 등록하면 창이 닫힌다. 키는 `setUserAuthenticationRequired(true)`·`BIOMETRIC_STRONG`·`setInvalidatedByBiometricEnrollment(true)`로 만들어 서명마다 BiometricPrompt(CryptoObject)가 필요하다. 지문 등록이 바뀌면 키가 무효가 되어 다시 등록해야 한다.
- **범위**: 노트북 화면에서 정한 **허용 폴더**(드라이브 뿌리·시스템·`.ssh`·AppData 등 거절, 최대 8개) 안에서만 파일 이름으로 찾는다(깊이 6, 2만 항목, 2초; 숨김·바로가기(심볼릭 링크)·실행/스크립트 종류 제외). `fetch`는 검색 결과 `id`(`루트번호:상대경로`)만 받고 `..`·절대 경로·역슬래시·링크·허용 폴더 밖은 거절한다. **2 MiB 초과는 `too_big`**(‘같은 Wi-Fi에서’), 이하면 24 KiB 조각 base64로 보낸다(중계 구간은 기기 쌍 키로 종단 암호화되고, 폰이 크기·SHA-256을 확인한 뒤에만 저장).
- **제한**: 기기별 `begin` 분당 6회·시간당 30회(전체 시간당 60회), 서명 실패 10분 안에 3회면 15분 잠금, 감사 기록(시각·기기·동작·결과·파일 이름; 내용은 기록하지 않음, 256 KB 순환). 스위치를 끄면 대기 중인 도전값·전송을 모두 버린다.

### 2.40 화면 지연 줄이기: 커서 따로 보내기·지연 측정 (최적화팀; 0x1501~0x1504, 직접 연결만, `features`에 `screen_cursor`)
번호 대역 **0x1501~0x15FF**(최적화팀). 제어 채널, 인증된 `lb/1`에서만이며 **중계 금지**(폰 `RelayRoutes.LAN_ONLY`·`LinkFrames` SCREEN 집합에 등록, 노트북 중계 허용 목록에는 넣지 않음). 모르는 필드는 무시(1.6). 영상(SCREEN_DATA)의 25바이트 앞머리는 바뀌지 않는다.
- 협상: 폰이 SCREEN_START_REQUEST에 `cursor: true`(커서를 따로 받아 그림)와 선택 `perf: true`(장별 시간도 받음)를 싣고, 노트북이 DEVICE_INFO `features`에 `screen_cursor`를 알리면서 SCREEN_START_ACCEPT에 `cursor: true`(요청에 `perf`가 있었으면 `perf: true`도)를 실어 받아들이면 그 세션에서만 켠다. 한쪽이라도 없으면(옛 상대) 2.7의 기존 동작 그대로다. 영상 안에는 원래도 마우스 커서가 없다(캡처가 커서를 포함하지 않음); 폰이 이 기능이 없으면 커서가 안 보이는 것은 그대로다.
- **SCREEN_CURSOR** (노트북 -> 폰, 최대 초당 120회, 위치·모양이 바뀔 때만): `session_id`, `n`(번호, 오래된 것 무시), `x`·`y`(0~65535, 캡처 중인 모니터 안의 위치; 모니터 밖이면 가장자리로 자름), `sh`(모양 번호: 0 화살표 · 1 글자 입력 I빔 · 2 손 · 3 기다림 · 4 십자 · 5 위아래 크기 · 6 좌우 크기 · 7 대각선\ 크기 · 8 대각선/ 크기 · 9 이동 · 10 금지 · 11 화살표+기다림 · 255 알 수 없음=화살표), `v`(1 보임, 0 숨김), `t`(노트북 시계 마이크로초). 모양 그림은 폰이 번호로 직접 그린다(비트맵을 보내지 않는다).
- **SCREEN_CLOCK_PING** (폰 -> 노트북): `session_id`, `c0`(폰 시계 마이크로초). **SCREEN_CLOCK_PONG** (노트북 -> 폰): `session_id`, `c0`(그대로), `s1`(받은 때)·`s2`(보내는 때)(노트북 시계 마이크로초). 폰이 NTP 방식으로 `offset = ((s1-c0)+(s2-c3))/2`를 구하고 왕복이 가장 짧은 표본을 쓴다. 시작 직후 0.2초 간격으로 8번, 이후 5초마다.
- **SCREEN_FRAME_TIMING** (노트북 -> 폰, `perf`일 때 영상 한 장당 하나): `session_id`, `seq`(그 장의 `frame_seq`), `cap_us`(화면을 읽어 줄이는 시간), `enc_us`(JPEG 압축 시간), `tx_us`(노트북이 그 장을 보내기 대기열에 넣은 시각, 노트북 시계), `bytes`, `w`·`h`, `q`(화질). 폰이 `수신 시각 - (tx_us + offset)`로 "전송"(대기열+네트워크) 시간을 어림한다. 같은 노트북 시계는 세션 안에서만 의미가 있다.
- **영상 코덱**: H.264는 `features` 없이 2.7의 `codecs`/`codec` 협상으로 쓴다(2.7 "영상 코덱 협상"). `screen_tiles`(바뀐 조각만 보내기)는 **이름만 예약**했다(알리지도 쓰지도 않는다).
- 폰의 부분 구현 한계: 커서 위치 예측은 폰 쪽 로컬 계산이며 프로토콜에 영향이 없다.

#### 2.40.3 화질 단계 (2차, 새 메시지 없음 — 기존 필드 추가)
- SCREEN_START_REQUEST에 선택 필드 `quality`: `"fast"`(빠르게) · `"balanced"`(균형, 기본) · `"sharp"`(선명하게). 없거나 모르는 값이면 노트북은 `balanced`로 본다. SCREEN_START_ACCEPT에 노트북이 적용한 값을 `quality`로 되돌려 준다(옛 노트북은 필드가 없다 -> 폰은 무시). 폰은 단계에 맞춰 `max_width`·`max_height`를 요청한다(`fast`·`balanced` 1920x1080, `sharp` 2560x1440; 노트북은 자기 화면보다 크게 늘리지 않는다).
- 단계별 노트북 압축 값(JPEG, `lb-net/src/screen_quality.rs`): 움직이는 중 화질 상한 80/84/88 · 한 장 목표 크기 90/120/180 KB · 드문 변화 장 화질 82/88/92 · 멎은 뒤 선명한 한 장 화질 86/92/95(한도 250/450/700 KB). 움직이는 장과 드문 변화 장은 4:2:0 색 표본, 멎은 뒤 선명한 한 장은 4:4:4(글자 가장자리 색 번짐 없음, 줄일 때는 쌍선형 축소).
- 적응(모든 단계 공통, 기존 규칙 유지): 목표 크기를 크게 넘으면 화질을 낮추고 계속 크면 해상도 75% -> 50%로 강등, 보내는 길이가 밀리면(backlog) 화질을 더 낮춘다. 화면이 [`STILL_MS`=120ms] 동안 안 바뀌면 100% 해상도의 선명한 한 장을 **한 번** 보낸다. 앞 변화에서 90ms 이상 떨어져 온 장(타자·클릭 결과)은 '드문 변화'로 보고 조금 더 높은 화질로 보낸다. 정지 화면의 1초 되보내기는 앞서 보낸 선명한 장의 JPEG를 **그대로**(압축 없이, 새 `frame_seq`로) 다시 보낸다.

#### 2.40.4 입력 왕복 어림 (2차, 기존 SCREEN_CURSOR에 선택 필드)
- 노트북은 INPUT_EVENT 묶음(`seq`가 있는 것)을 노트북에 넣어 끝낸 뒤 그 묶음 번호 + 1을 기억하고, 다음 SCREEN_CURSOR(커서가 안 변했어도 한 번 새 `n`으로, 120Hz 상한 안에서)에 선택 필드 `ia`로 싣는다. 폰은 번호 `ia-1` 묶음을 보낸 시각과 이 메시지를 받은 시각의 차를 '입력 왕복'으로 어림해 지연 표시줄에 보인다(이동 평균). 폰 단조 시계만 쓰므로 시계 맞춤이 필요 없다. **영상(캡처·압축·전송·해독) 시간은 들어 있지 않다**: 터치 -> (와이파이) -> 노트북 입력 반영 -> 커서 메시지 -> 폰까지의 왕복이다. `ia`가 없으면(옛 노트북) 표시하지 않는다.

#### 2.40.5 영상 쓰기 중 조작 읽기 (2차, 노트북 연결 스레드, 와이어 변경 없음)
- 노트북은 큰 데이터 프레임(SCREEN_DATA 16 KiB 초과)을 16 KiB 조각으로 나눠 쓰고, 조각 사이마다 소켓에 이미 도착해 있는 **INPUT_EVENT·SCREEN_ACK·SCREEN_CLOCK_PING**만(맨 앞부터 순서대로) 꺼내 바로 처리한다. 그 밖의 종류(PING 등 답장을 쓰는 프레임)가 맨 앞에 있으면 멈추고 영상이 끝난 뒤 본 루프가 처리한다(프레임이 영상 한가운데에 끼어들지 않는다). 이미 쓴 request_id는 조용히 버린다. 이로써 큰 영상 한 장을 쓰는 동안 터치가 그 장이 끝나기를 기다리지 않는다. 와이어 형식은 그대로(TLS 스트림 위에서 같은 바이트 순서).
- 폰은 끌기 중 절대 위치 이동(`ptr` `move`)을 상대 이동(`rel`)처럼 보내는 스레드가 바쁠 때 최신 위치 하나로 합쳐 보낸다(와이어 형식 그대로, 중간 위치만 생략).

#### 2.40.6 입력 막힘 알림 (3차, 기존 SCREEN_CURSOR에 선택 필드)
- 노트북은 폰이 넣은 입력이 먹지 않는 상황을 모아 SCREEN_CURSOR에 선택 필드 `blocked`(문자열)를 싣는다: `"elevated"`(앞 창이 관리자 권한 프로그램이라 UIPI가 입력을 막음) · `"failed"`(입력 주입이 계속 실패: 잠금 화면·보안 화면 등). 앞 창 상승이 3번 연속 확인되거나 입력 주입이 3번 연속 실패했을 때만 싣고, 정상으로 돌아오거나 마지막 확인에서 5초가 지나면 싣지 않는다. 정상이면 필드가 없다. 커서가 안 가고 앞 창이 금융 보안 프로그램이면 `"ahnlab"`(AhnLab Safe Transaction)·`"security"`(그 밖)를 싣는다. 커서가 안 가고 앞 창이 입력을 받지 않는 일이 2번 이어져도 `"elevated"` 를 싣는다.
- 폰은 모르는 값·필드 없음을 무시한다(옛 폰은 이 필드를 몰라 그냥 무시: 와이어 호환). 폰은 이유별로 30초에 한 번만 한 줄 안내(토스트)를 띄운다. 'LinkBridge를 관리자로 실행' 안내는 하지 않는다(보안).
- 같은 변경으로 노트북의 `rel`(폰 마우스 상대 이동)은 기본적으로 **화면을 보내는 모니터 안**으로 잘린다(노트북 설정 `screen_confine`, 와이어 변화 없음). 그래서 SCREEN_CURSOR의 `x`·`y`(그 모니터 안 0~65535)가 실제 커서 위치와 가장자리 잘림 없이 일치한다.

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
| 4 (0x0010) | call | 9 (0x0200) | folder |
| 10 (0x0400) | settings_sync | 11 (0x0800) | device_status |
| 12~15 | 예약(0) | | |

`f`는 힌트일 뿐이며 실제 기능은 DEVICE_INFO.features가 기준이다.

- TXT 값 한 개 최대 255바이트, 전체 권장 400바이트 이내(DNS-SD 규칙 **[검증 필요]**).
- `fp`로 지문이 일치하면 이미 페어링된 기기로 보고 바로 인증을 시도한다. 일치하지 않는 기기를 목록에 보여도 되지만 인증 전에는 아무것도 보내지 않는다.

### 3.3 검색 동작
- 앱이 켜져 있는 동안 광고와 탐색을 둘 다 한다. 백그라운드 상시 연결(STATE 확정)을 쓰는 안드로이드 앱은 포그라운드 서비스로 유지한다(끌 수 있음). **연결이 성립하면 mDNS 탐색은 멈추고**, 연결이 끊긴 뒤 다시 시작한다(11.5).
- 같은 Wi-Fi여도 공유기의 기기 간 격리(AP isolation)나 게스트망이면 검색이 안 될 수 있다. 이때 "공유기 격리 의심"으로 표시(11.1)하고 중계 경로를 쓸 수 있게 한다 **[검증 필요: 실제 환경 확인]**.
- IP가 바뀌면 서비스 정보를 다시 읽어 재연결한다. 저장된 마지막 IP로의 직접 시도는 보조 수단이다.
- **누가 먼저 거는가(확정, 2026-12)**: 서로 상대를 찾았을 때 **`device_id`(UUID 원시 16바이트를 사전식으로 비교)가 더 작은 기기가 상대를 발견하는 즉시 TCP로 연결을 건다.** 더 큰 기기는 상대를 발견해도 **10초(`dial_grace`) 동안 연결이 성립하지 않을 때만** 자기도 건다(예비). 작은 쪽이 광고를 못 보는 단방향 mDNS 환경과, 한쪽이 방화벽으로 들어오는 연결을 막은 환경에서도 연결이 되게 하기 위한 예비 규칙이다. 두 기기가 거의 동시에 걸어 연결이 둘 생기면 4.6의 5번 규칙으로 하나만 남긴다. 연결 시도가 실패하면 지수 백오프(1초부터 두 배씩, 최대 60초, ±20% 무작위, 연결이 30초 이상 유지되면 0으로 되돌림)로 다시 시도하고, mDNS가 새 주소를 알려 주면 대기 중인 시도를 즉시 앞당긴다.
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
                                          PAIR_REQUEST (SPKI 공개키)   [공개키 == TLS 인증서 공개키 검사]
  PAIR_ACCEPT (공개키, commit_b = H(nonce_b, 공개키))
                                          PAIR_REVEAL (nonce_a, pair_code_proof)
  코드 증거 확인(여기서 코드 1회용 소진) -> PAIR_REVEAL (nonce_b)
                                          commit_b와 대조
  양쪽이 각자 SAS 6자리를 계산해 화면에 표시(TLS exporter 포함) -> 사람이 같은지 확인 (네트워크로 보내지 않음)
  PAIR_CONFIRM(sas_ok, 서명) <------------> PAIR_CONFIRM(sas_ok, 서명)   [서명은 한 곳에서 검증 -> Verified]
  (양쪽 PAIR_CONFIRM 검증 완료 = '대기' 상태. 아직 아무것도 저장하지 않는다)
  (같은 연결 안에서) RELAY_KEY (4.8) -------->  저장 후 응답(ok:true)
  응답(ok:true)을 받은 뒤에야 기기 확정 저장  공개키 고정 저장
  이후부터는 ALPN `lb/1` 연결에서 상대 지문을 반드시 검증
```

- **저장 시점(확정, 방식 a)**: 양쪽 PAIR_CONFIRM 검증이 끝나도 기기는 '대기' 상태일 뿐이다. **기존 기기는 RELAY_KEY에 대한 `ok:true` 응답(in_reply_to 일치)을 받은 뒤에만** 새 기기를 확정 저장하고(중계 키 포함), **새 기기는 RELAY_KEY를 저장한 뒤 `ok:true`로 응답**한다. 응답이 없거나(시간 초과 10초), `ok:false`이거나, 연결이 끊기면 기존 기기는 **아무것도 남기지 않고(중계 키 포함) 등록 실패로 처리하고 이유를 화면에 보인다**. 이때 응답이 유실됐을 뿐 새 기기는 이미 저장했을 수 있으므로 사용자에게 "폰에 남은 항목은 폰에서 지우고 다시 등록"을 안내한다. 따라서 "한쪽만 등록된" 상태에서 노트북이 폰의 RELAY_KEY 재전송을 기다리는 일은 없다.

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
- **동시 페어링 연결은 1개**: 이미 **PAIR_REQUEST를 보낸 진행 중** 페어링 연결이 있으면 다른 `lb-pair/1` 연결은 `ERR_PAIR_BUSY`(2009)로 즉시 끊는다. TLS 핸드셰이크만 마치고 아직 PAIR_REQUEST를 보내지 않은 연결(첫 프레임 제한 5초, 1.4)은 '진행 중'이 아니므로 새 연결이 슬롯을 가져가고 먼저 있던 연결은 닫힌다. 슬롯의 소유 연결만 모드에 "연결 끊김"을 알릴 수 있다(밀려난 연결이 새 연결의 상태를 바꾸지 못한다). 기존 기기 화면은 BUSY·밀어냄으로 다른 기기가 접속을 시도했음을 사용자에게 알려야 한다.
- **코드 시도 5회 제한은 페어링 모드 전체의 전역 카운트**다(값은 규격 고정. 같은 Wi-Fi의 낯선 기기가 5번 틀리면 정상 사용자의 모드도 끝나는 한계가 있다: IP별 집계 등은 `OPEN_QUESTIONS`)(연결 하나당이 아님). 틀린 코드(pair_code_proof 불일치)가 모드 시작 후 누적 5번이 되면 페어링 모드 즉시 종료·코드 폐기. 연결을 새로 열어도 카운트는 초기화되지 않으며, **모드가 살아 있는 동안 '폰 연결'을 다시 눌러도 카운트·타이머는 초기화되지 않는다**(새 모드는 이전 모드가 끝난 뒤에만 시작할 수 있고 이때 새 코드가 만들어진다).
- **코드 1개당 SAS 확인 시도는 1회**: 코드 증거가 한 번 통과하면 그 코드는 폐기된다(1회용). 그 뒤 "달라요"·서명 오류·시간 초과·연결 끊김 등 어떤 실패든 **페어링 모드가 끝나고** 새로 시작하려면 새 코드가 필요하다.
- QR에 들어가는 내용(페어링 정보 JSON, **Base64url(RFC 4648 5절) 패딩 없음**(끝의 `=` 없이)으로 인코딩. 읽는 쪽은 패딩이 있어도 받아도 되지만 만드는 쪽은 패딩을 붙이지 않는다):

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
- 양쪽의 `sas_ok:true`와 서명 검증이 모두 끝나면 '대기' 상태가 된다. **저장은 4.1·4.8의 RELAY_KEY 응답(`ok:true`) 뒤에** 한다. 그 전에는 양쪽 모두 아무것도 저장하지 않는다(새 기기는 RELAY_KEY를 받아 저장한 뒤 응답하므로 그 시점에 저장).

### 4.5 TLS 1.3 사용 방식
- 직접 연결은 **TLS 1.3만** 허용(1.2 이하 거부). 암호 스위트는 TLS 1.3 기본(AES-GCM, ChaCha20-Poly1305) 중 라이브러리 기본. 서명 알고리즘은 `ecdsa_secp256r1_sha256`.
- **상호 인증(mutual TLS)**: 양쪽이 모두 인증서를 제시한다(자체서명, 기기 장기 키 기반).
- **ALPN으로 연결 종류를 구분**한다: 페어링 연결 = `lb-pair/1`, 평상시 연결 = `lb/1`. ALPN이 맞지 않거나 협상되지 않으면 연결을 닫는다. `lb/1`에서는 상대 지문이 고정 목록에 있어야 하고, `lb-pair/1`에서는 지문 고정이 없는 대신(QR 경로는 QR의 `fp`로 고정) 4.3·4.4로 확인한다. `lb-pair/1`은 **페어링 모드가 켜져 있을 때만** 받는다(아니면 `ERR_PAIR_NOT_IN_MODE` 2007 후 종료).
- 인증서 검증은 CA 체인이 아니라 **고정**: 연결 후 상대 인증서의 SPKI 지문이 저장된 페어링 기기 지문과 일치해야 한다. 불일치하면 연결 종료(`ERR_AUTH_FAILED`).
- 페어링 연결로는 PAIR_*와 완료 후의 RELAY_KEY 외 어떤 메시지도 처리하지 않는다(1.4 화이트리스트).
- Android 기본 TLS 스택이 자체서명 클라이언트 인증서와 TLS 1.3 상호 인증을 지원하는지, Keystore 키로 클라이언트 인증이 되는지, Tauri(Rust) 쪽 라이브러리(예: rustls) 사용 가능성은 구현 단계에서 확인 **[검증 필요]**(실기기 mTLS 양방향 실험).

### 4.6 재연결 시 인증
1. 검색(3장) 또는 저장된 주소로 TCP 연결 -> TLS 1.3 상호 인증, ALPN `lb/1`.
2. 지문 고정 확인. 통과하면 `DEVICE_INFO` 교환. `DEVICE_INFO.device_id`가 인증서 지문에 매핑된 기기 ID와 같아야 한다. **다르면(위조·오설정) `ERR_AUTH_FAILED`(2001)로 거절하고 닫는다**(헤더 `sender_id`와 본문 `device_id`가 서로 다른 경우도 같다). 버전 협상은 8장.
3. 이미 페어링 해제된 기기이면 4.7의 UNPAIR 재전달 후 종료(또는 `ERR_NOT_PAIRED`).
4. `session_nonce`(DEVICE_INFO 필수 필드)는 연결 세션 식별용이다. 직접 경로에서 오래된 프레임 재생은 TLS가 막는다. `request_id`는 보내는 쪽의 영속 단조 카운터이고, 받는 쪽은 **연결 단위**로 검사한다(1.2: 연결 안에서는 엄격 증가, 연결 사이는 기기별 영속 하한과 연결 시작 때만 비교). 구현은 받은 `session_nonce`를 그 연결 기록에 저장해 중복 연결 구분과 로그 상관에만 쓴다. 중계 경로에서는 6.7의 별도 처리.
5. 같은 기기에서 연결이 두 개 열리면 **새 연결을 우선하고 이전 연결은 BYE(`reason: "duplicate"`)로 닫는다.** 단 두 기기가 동시에 걸어 생긴 교차 연결을 양쪽이 서로 다른 연결로 닫는 일(둘 다 끊김)을 막기 위해 다음 예외를 둔다: 이전 연결이 **10초(`duplicate_window`) 이내에 성립했고 두 연결을 건 쪽이 서로 다르면**, **`device_id`가 작은 기기가 건 연결**을 남긴다. 양쪽이 같은 입력(연결이 성립한 시각 차, 누가 걸었는지)으로 같은 결과를 계산한다. **다만 판정 경계(10초 근처)에서는 양쪽이 연결 성립 시각을 몇 ms 다르게 재므로 한 번은 서로 다른 연결을 남길 수 있다.** 이 일시적 불일치는 정상으로 본다: 남기지 않은 쪽의 연결이 닫히면 양쪽이 곧 다시 연결하고, 그때는 이전 연결이 이미 10초를 넘었으므로 "새 연결 우선"으로 같은 결과가 나와 수렴한다.
6. **하트비트**: 연결이 성립하면 양쪽이 15초 간격으로 `PING`을 보내고 `PONG`으로 응답한다(첫 `PING`은 DEVICE_INFO 교환 직후). 어떤 프레임도 **45초** 동안 받지 못하거나 **보낸 `PING`이 45초 동안 응답 없이 남아 있으면**(가장 오래된 미응답 PING 기준) 끊긴 것으로 보고 연결을 닫는다. 두 기기가 같은 규칙을 쓴다(노트북 구현이 기준). 화면이 꺼진 폰이 `PING` 간격을 늘리면(상대 `PING`의 간격이 30초 이상) 그 간격(최대 120초)을 따르고 끊김 판단은 간격의 3배(최소 45초, 최대 360초)로 늘린다. 잘못된 `PONG`(`nonce`·`in_reply_to` 불일치)은 응답으로 치지 않는다.
7. **끝낼 때**: 앱을 끄거나 상시 연결 스위치를 끌 때는 `BYE`(`reason`: `shutdown` / `bg_off` / `unpair` / `duplicate`)를 보내고 닫는다. 상대가 BYE로 끝내면 "상대가 앱을 껐어요"로 표시하고 계속 재연결을 시도한다.

### 4.7 페어링 관리와 해제
- 페어링 목록에서 기기별 해제(UNPAIR). **기기 수 상한 8대**: 이미 8대 페어링되어 있어도 페어링 모드는 시작할 수 있으며, PAIR_REQUEST의 `device_id`가 **이미 등록된 기기가 아니면** `ERR_DEVICE_LIMIT`(2008)로 거절한다. **같은 `device_id`의 다시 등록(교체)은 8대여도 허용**한다(기획서의 "확정 기기 3대"와 별개로 앱 상한). `device_id`는 소문자 UUID 문자열로 정규화해 비교·저장한다.
- **삭제 후 다시 등록(epoch 하한)**: 로컬 삭제 때 그 기기의 `key_epoch`를 하한으로 남긴다(revoked 기록과 비슷하지만 비밀은 없고, UNPAIR 보류와 달리 30일 만료 없이 작은 크기로 유지). 같은 `device_id`가 다시 등록되면 새 `key_epoch = max(하한, 이전 기록) + 1`로 단조 증가를 유지한다(4.8). 삭제를 상대에게 알리지 못한 동안 상대가 옛 epoch를 기억해도 새 등록이 거부되지 않게 하기 위함이다.
- **UNPAIR 절차**:
  1. 해제하는 기기는 즉시 **로컬에서** 상대 지문을 "폐기 목록(revoked)"으로 옮기고 중계 키(RELAY_KEY)를 폐기한다(아래 4번). 중계 보안 규칙에는 기기별 허용 목록이 없다(6.2). 이후 이 기기는 상대의 어떤 요청도 처리하지 않는다.
  2. 상대가 온라인(직접 연결 중이거나 중계 presence 온라인)이면 `UNPAIR`(`unpair_id`, `key_epoch` 포함)를 보낸다. 상대는 받으면 자기 쪽에서도 지문·중계 키를 폐기하고 **ACK**한다.
  3. **상대가 오프라인이면 UNPAIR를 "보류" 상태로 저장**하고, 상대가 다시 연결하려 할 때(폐기 목록 지문의 TLS 연결이 들어오면 **핸드셰이크는 받아주되** `lb/1` **첫 프레임으로** UNPAIR를 보내고 종료) 재전달한다. 이 첫 프레임 UNPAIR는 1.4의 인증 전 화이트리스트에 있는 **유일한 UNPAIR 예외**다(DEVICE_INFO 교환 전, 첫 프레임에 한함). 보류와 폐기 기록은 상대가 확인할 때까지, 최대 30일 보관 후 삭제.
  4. **중계 차단 절차**: 모든 기기가 같은 Firebase 계정으로 로그인하므로(6.2) **DB 규칙으로 특정 기기만 막을 수 없다**(`peers` 삭제는 차단 수단이 아니다). 차단은 **암호 키**로 한다. 해제하는 기기는 ① 남은 기기들과 사이의 **RELAY_KEY를 새 값으로 교체**하고 `key_epoch`(`ke`)를 올린다(4.8 "전체 재설정"). 해제된 기기는 새 키가 없어 `ke`가 맞지 않는 중계 항목을 읽지도 쓰지도 못하고(복호화 실패, 6.7), 옛 `ke`의 항목은 받는 쪽이 폐기한다. ② 분실·도난이면 Firebase 콘솔에서 **계정 비밀번호를 변경**한다(`docs/FIREBASE-SETUP.md`). 이미 발급된 로그인 토큰은 최대 약 1시간 유효하므로 ①을 함께 한다. 비밀번호를 바꾸면 **나머지 모든 기기에 "비밀번호가 바뀌었어요. 다시 로그인해 주세요"를 안내**하고 새 비밀번호로 재로그인하게 한다. ③ 이어서 해제된 기기 앞으로 남은 inbox·관련 transfers를 정리한다.
  5. 상대가 UNPAIR를 받지 못한 채 남아 있어도(보류 중) 해제한 쪽의 차단(직접 연결 거부, 키 교체)은 이미 유효하다. 상대 앱은 다음에 연결 시도가 거부되거나 UNPAIR를 받을 때 "상대가 연결을 해제했어요"로 표시한다.
  6. **ACK 형식**: UNPAIR를 받은 쪽은 **응답 비트가 켜진 UNPAIR 프레임**(msg_type 0x0105, 새 request_id)을 보낸다. 본문은 `{ "unpair_id": "<받은 값>", "ok": true, "in_reply_to": "<UNPAIR 프레임의 request_id>" }`. 해제한 쪽은 ACK를 받으면(또는 30일이 지나면) 보류 기록을 지운다. `ok:false`는 정의하지 않는다(받은 쪽은 항상 폐기하고 ok:true).
  7. **`unpair_id` 중복 제거**: 받는 쪽은 처리한 `unpair_id`를 30일 동안 기억한다. 같은 `unpair_id`가 다시 오면(보류 재전달, 재전송) 폐기 동작은 다시 하지 않고 **ACK만 다시 보낸다**.
  8. **`key_epoch` 바인딩**: UNPAIR의 `key_epoch`는 해제하는 쪽이 그 시점에 쓰던 RELAY_KEY epoch다(RELAY_KEY가 없었으면 0). 받는 쪽은 자기가 상대에 대해 가진 **현재 key_epoch보다 작은 값**의 UNPAIR는 **오래된 해제**이므로 무시한다(ACK는 보낸다). 재페어링으로 새 epoch가 만들어진 뒤에 옛 UNPAIR가 늦게 도착해 새 페어링을 지우는 것을 막는다. 현재 epoch 이상이면 처리한다.
  9. **이미 해제를 받은 기기가 ACK만 하러 오는 경우(구현 확정)**: 상대의 UNPAIR를 받아 지운 쪽도 그 상대의 지문을 30일 동안 "ACK 전용"으로 기억한다. 상대가 ACK를 못 받아 같은 UNPAIR를 다시 보내려고 연결하면(핸드셰이크는 받아 준다) 첫 프레임 UNPAIR만 받아 `unpair_id` 중복 제거(7번)로 **ACK만 보내고** 닫는다. 그 연결에서 UNPAIR 외의 프레임은 `ERR_NOT_PAIRED`(2002)로 닫는다.
  10. **보류 전달은 양방향이고 즉시 시도한다**: 해제를 보류한 쪽은 (a) 상대가 먼저 접속하면 그 연결의 첫 프레임으로, (b) 상대 주소를 알고 있으면(mDNS 또는 **보류 기록에 남겨 둔 마지막 주소**) 자기가 걸어서 같은 방식으로 UNPAIR를 보낸다. 3.3의 "누가 먼저 거는가"(작은 쪽 즉시, 큰 쪽 10초 유예)는 보류 전달에는 **적용하지 않고 양쪽 모두 즉시 건다**(해제당한 기기는 이쪽을 이미 모르므로 기다릴 이유가 없다). 해제하는 순간 마지막으로 연결됐던 주소를 보류 기록(`PendingUnpair.last_addr`)에 저장해 앱이 다시 켜져도 그 주소로 바로 건다. **ACK는 10초** 기다리고(양쪽 구현 통일), 없으면 연결을 닫고 보류는 유지하며 백오프로 다시 시도한다. 해제 직후 이미 열려 있던 연결이 있으면 그 연결로 UNPAIR를 보낸다(연결 준비 중에 해제된 경우도 같은 연결에서 전달하고, 준비가 끝난 연결이 "그 사이 지워졌음"을 알아차려 보류가 있으면 UNPAIR, 없으면 `BYE`로 닫는다).
- 분실·교체: 새 기기를 다시 페어링하고 분실 기기를 해제한다. 해제를 못 한 기기에서 쓰이지 않도록 장기 키를 폐기하고 새 키로 모든 기기를 다시 페어링하는 "전체 재설정" 기능을 제공한다. 분실 기기는 다른 기기가 UNPAIR(위 1~4)하면 직접 연결이 거부되고, 중계는 키 교체(`ke`)와 비밀번호 변경으로 막힌다(중계 내용은 키가 없으면 읽을 수 없다).

### 4.8 중계 키 전달: RELAY_KEY (확정)
- 페어링이 끝나 **양쪽 PAIR_CONFIRM 검증이 완료된 직후**, 같은 mTLS 연결 안에서 **기존 기기(페어링 모드를 켠 쪽)가 무작위 32바이트 `relay_key`(마스터 키)를 만들어 `RELAY_KEY`로 전달**한다. **RELAY_KEY는 기존 기기만 보낼 수 있다**: 새 기기가 보낸 RELAY_KEY, 그리고 `PAIR_CONFIRM` 검증 전에 도착한 RELAY_KEY는 `ERR_AUTH_FAILED`로 거부하고 연결을 닫는다. 받은 쪽은 저장 후 응답(`ok:true`, `in_reply_to`). **기존 기기는 이 `ok:true`를 받은 뒤에만 새 기기를 확정 저장한다(4.1 저장 시점). 응답이 없거나 `ok:false`이거나 연결이 끊기면 아무것도 남기지 않고 등록 실패로 처리한다(중계 키 포함).** 같은 문장으로 정리하면: RELAY_KEY가 PAIR_CONFIRM 검증 전에 오면 2001(1.4 표의 1009 대신), 검증 후 새 기기가 보내도 2001, 정상 방향의 응답이 없으면 저장하지 않는다. (**RELAY_KEY 재전송은 필요 없음(확정, `lb/1` 구현 후 판단)**: "응답을 못 받았으면 다음 `lb/1` 연결에서 다시 보낸다"는 재전송은 만들지 않는다. 이유: ① 기존 기기는 `ok:true` 응답을 받은 뒤에만 새 기기를 저장하므로, 응답이 없으면 기존 기기에는 그 등록 자체가 남지 않는다. 다시 보낼 대상이 없다. ② 새 기기 쪽은 키를 받고 저장해도 기존 기기에 등록되지 않았으므로 `lb/1`에서 거부된다. 남은 중계 키는 다시 등록할 때 같은 `device_id`의 `key_epoch`가 더 크게 새 키로 교체된다(위 `key_epoch` 규칙). ③ 재전송을 넣으면 응답 없는 등록이 나중에 저장되어 "저장 전에는 아무것도 남기지 않는다"는 4.1 규칙이 약해진다. 그래서 `lb/1`에서 `RELAY_KEY`·`PAIR_*`가 오면 치명적이지 않은 `ERR_MALFORMED`(1004)로 답하고 연결은 유지한다.)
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

### 5.8 폴더 전송 (초안 4 추가, 기능 이름 `folder`)

- **협상**: `DEVICE_INFO.features`에 `folder`가 양쪽에 있을 때만 폴더를 보낸다. 상대에게 없으면 `ERR_FEATURE_UNSUPPORTED`(5003, "상대 앱을 업데이트해 주세요"). 새 메시지 유형은 없고 **FILE_OFFER의 확장 필드**로 처리한다(8장 4항: 필드 추가 허용).
- **폴더 1개 = 여러 FILE_OFFER("파트")의 묶음**이다. 한 FILE_OFFER는 파일 1~200개와 제어 64 KiB 제한(1.3)이 있으므로, 보내는 쪽이 폴더를 미리 훑어(전송 시작 전에 전체 개수·크기를 확정) 파트로 나눈다. 각 파트는 **자기 `transfer_id`를 가진 독립 전송**이며(재개·취소·진행 5.5~5.6 그대로) `folder.folder_id`로 묶인다. 파트 본문은 **56 KiB 이하**(초기값)로 만들어 64 KiB에 여유를 둔다.

**FILE_OFFER 추가 필드** (`folder`가 있으면 폴더 전송)
| 필드 | 형식 | 설명 |
|---|---|---|
| folder | 객체 | 폴더 정보(아래). 없으면 기존 파일 전송 |
| files[].rel_path | 문자열 | 폴더 안 상대 경로. **구분자는 `/`만**, NFC. 맨 마지막 구성요소는 `name`과 같아야 함(다르면 3011). 루트 폴더 이름은 넣지 않는다(`folder.root`) |
| dirs | 문자열 배열(선택) | **빈 폴더**(안에 파일도 하위 폴더도 없는 폴더)의 상대 경로 목록. 한 폴더는 전체 파트 중 **한 곳에만** 나열 |

`folder` 객체: `folder_id`(UUID), `root`(최상위 폴더 이름. **5.7 파일명 규칙 그대로** 검증: `/` 등 금지), `part`(0부터, **`part < part_count`**), `part_count`(1 이상, **`total_files` 이하**: 파트마다 파일이 1개 이상), `total_files`(폴더 전체 파일 수), `total_size`(문자열 uint64, 폴더 전체 바이트 합), `skipped`(선택, `part=0`만: `{symlinks, special, hidden, unreadable}` 건너뛴 개수. UI 안내용).

**검증 (받는 쪽이 FILE_ACCEPT 전에 수행, 5.7의 연장)**
| 검사 | 규칙 | 결과 |
|---|---|---|
| 구성요소 검사 | `files[].rel_path`와 **`dirs[]` 항목**을 `/`로 쪼갠 **모든 구성요소**와 `root`에 5.7 파일명 규칙(길이 1~255바이트, 제어·서식 문자, Windows 금지 문자 치환, 끝의 공백·마침표 제거, 예약 이름 `_` 접두, NFC)을 **그대로** 적용 | 5.7과 같음 |
| 경로 탈출 | (`rel_path`·`dirs[]` 모두) 구성요소가 `..` 또는 `.`, **빈 구성요소**(`a//b`, 앞뒤 `/`), `\`(5.7 구분자 금지), NUL | **3008, offer 전체 거절** |
| 절대 경로 | (`rel_path`·`dirs[]` 모두) 맨 앞 `/`, 드라이브 표기 `^[A-Za-z]:`(5.7), UNC(`\\`, `//` 시작) | 3008 |
| 심볼릭 링크 | **프로토콜에는 링크 항목이 없다**(`files`는 일반 파일만, `dirs`는 빈 폴더만). 링크는 보내는 쪽이 건너뛰고(아래), 받는 쪽은 만들지 않는다(아래) | |
| 윈도우 예약 이름 | 폴더 이름에도 5.7을 적용(`CON`, `NUL`, `COM1`~`COM9`, `LPT1`~`LPT9`, `COM¹` 등, `CONIN$` `CONOUT$`). 맥에서 받아도 **같이** 적용(두 OS 사이에서 옮길 수 있게) | `_` 접두 |
| 깊이 | 파일의 부모 폴더 단계 수 최대 **16**(초기값). `dirs[]` 항목은 그 경로의 구성요소 수가 16 이하. `root`는 세지 않음 | 3012 |
| 경로 길이 | `rel_path`(와 `dirs[]` 항목) 전체 최대 **512바이트**(UTF-8, 초기값). 구성요소는 5.7의 255바이트. **검사는 두 번**: ① 받은 원문, ② **NFC 변환·금지 문자 치환·예약 이름 `_` 접두·`(2)` 접미 등을 모두 적용한 최종 상대 경로**(변환으로 512를 넘으면 **3012**로 거절하고 경로를 자르지 않는다. 구성요소 255바이트 자르기는 5.7 그대로). 받는 쪽은 **실제 저장 경로**(저장 폴더 + `root` + 최종 `rel_path`)가 그 OS의 한계를 넘지 않는지도 확인한다: Windows 기본 약 260 UTF-16 코드 단위(긴 경로 설정 여부는 앱이 확인 **[검증 필요]**), macOS 경로 1,024바이트 **[검증 필요]** | 3012 |
| 파일 수 | 폴더 전체 최대 **5,000개**(초기값, `folder.total_files`). 중계 경로는 최대 **1,000개**(초기값, 작은 파일이 많으면 중계 노드·쓰기가 늘어 비효율 **[검증 필요]**). 중계는 **파트 수도 최대 20개**(초기값: 파트 본문 56 KiB 한도라 긴 경로 파일 1,000개도 보통 20개 안쪽. 넘으면 보내는 쪽이 중계 폴더 전송을 시작하지 않고 직접 경로를 안내) | 3012 |
| 빈 폴더 수 | `dirs` 합계 최대 **1,000개**(초기값) | 3012 |
| 합계 | 각 파트의 `total_size` = 그 파트 `files` 합(기존 일관성 규칙, 3011). `folder.total_size`는 전체 합. **중계 경로는 `folder.total_size`가 2 GB를 넘으면** 4003(1회 전송 한도를 폴더 단위로 본다) | 3011 / 4003 |
| 파트 일관성 | **3011을 재사용**한다("offer 안의 수치가 서로 안 맞음"이라는 같은 뜻이고, 전송 거절·안내 문구가 같아 새 코드를 만들 필요가 없다). ① `part >= part_count` 또는 `part_count > total_files` ② 같은 `folder_id`인데 `root`·`part_count`·`total_files`·`folder.total_size`가 파트마다 다름 ③ 같은 `folder_id`·같은 `part` 번호가 다른 `transfer_id`로 두 번 옴 ④ 도착한 파트의 파일 수 합이 `total_files`를 넘음(즉시), 또는 `part_count`개가 다 도착했는데 합이 `total_files`와 다름(마지막 파트 도착 시) — 파트는 순서 없이 도착할 수 있어 ④는 "다 모인 뒤"에 판정한다 | 3011 |
| 같은 경로 | 같은 폴더 안에서 **5.7의 정규화·치환(NFC, 금지 문자 `_`, 끝 공백·마침표 제거, 예약 이름 `_` 접두) 을 먼저 적용한 뒤** 전체 대소문자 접기(5.7) 했을 때 이름이 같은 항목: **같은 부모 폴더 안**에서 뒤의 것 이름을 `이름 (2)`로 자동 변경(파일은 확장자 앞, 폴더는 이름 끝). 파트가 달라도 `folder_id` 단위로 같은 규칙. 폴더 이름이 바뀌면 그 아래 경로도 같이 바뀐다. 파일과 빈 폴더의 이름이 같으면 **`files`가 먼저, `dirs`가 나중**으로 보고 `dirs` 쪽을 바꾼다(순서를 고정해 두 기기가 같은 결과를 낸다) | 자동, `saved_path`로 알림 |
| `dirs`와 `files` 겹침 | `dirs[]`는 "안에 파일도 하위 폴더도 없는 폴더"만이다. 그래서 `dirs[]` 항목이 (모든 파트의) `files[].rel_path`의 **부모·조상**이거나 다른 `dirs[]` 항목의 **조상**이면 빈 폴더 정의 위반이다(보내는 쪽 오류). 같은 항목이 `dirs[]`에 두 번 나오거나 파트 두 곳에 나열돼도 위반 | 3011 |
| `name`과 `rel_path` | 마지막 구성요소가 같지 않으면 거부 | 3011 |

- **오류 코드**: 경로 탈출·절대 경로·위험한 이름은 기존 **3008**(`ERR_INVALID_FILENAME`)을 쓴다. 구조 한도(깊이·경로 길이·파일 수·빈 폴더 수)는 신설 **3012 `ERR_FOLDER_LIMIT`**(7장, 부록 D).
- **심볼릭 링크·특수 파일 (보내는 쪽)**: 폴더를 훑을 때 **링크를 따라가지 않고 건너뛴다**(심볼릭 링크, Windows의 정션·재분석 지점(reparse point) **[검증 필요: 판별 API]**, 소켓·FIFO·장치 파일). 건너뛴 개수를 `folder.skipped`에 담고 사용자에게 "바로가기 N개는 보내지 않았어요"로 알린다(화면에는 "링크" 대신 "바로가기", 기획서 A.2). **링크로 연결된 폴더 순환은 링크를 따라가지 않으므로 생기지 않는다.** 하드 링크는 일반 파일로 본다. 맥의 별칭(Alias) 파일과 Windows `.lnk` 바로가기는 **일반 파일**이므로 그대로 보낸다.
- **심볼릭 링크 (받는 쪽)**: 어떤 경우에도 링크·하드 링크·특수 파일을 **만들지 않는다**. 저장 직전에 대상 경로를 정규화(`realpath`)해 **저장 폴더 안에 있는지** 확인하고(경로 탈출 이중 방어), 이미 있는 경로 구성요소가 링크이거나 재분석 지점이면 거부한다(3008). 폴더를 만들 때도 같다.
- **권한·속성**: 실행 권한 비트, 소유자, ACL, 확장 속성(맥의 격리 속성 포함)은 **전송하지 않는다**(스크립트는 실행 권한이 사라짐). 파일 `mtime`은 `files[].mtime`으로 받은 뒤 적용해도 되나 폴더 `mtime`은 적용하지 않는다. 받은 파일은 자동 실행하지 않는다(10.1).
- **기본 제외 목록(보내는 쪽, 설정으로 끌 수 있음 `folder.skip_system_files`, 기본 켜짐)**: `.DS_Store`, `._*`(AppleDouble), `Thumbs.db`, `desktop.ini`, `.Spotlight-V100`, `.Trashes`, `.fseventsd`. 그 밖의 `.`으로 시작하는 파일·폴더(`.git` 포함)는 **보낸다**(개수가 한도를 넘으면 3012로 알림).
- **빈 폴더**: `dirs`에 나열해 받는 쪽이 만든다. **파일이 하나도 없는 폴더**(빈 폴더만 있는 폴더 포함)는 `files` 1~200 규칙(2.4, 5.7) 때문에 v1에서는 보낼 수 없고 "보낼 파일이 없어요"로 안내한다(완화 여부는 `docs/OPEN_QUESTIONS_SPEC.md` 4번). 모든 파일이 건너뛰기 대상이어서 보낼 파일이 0개일 때도 같다.
- **저장 위치와 충돌**: 최종 위치는 `저장 폴더/(root)/(rel_path)`다. `root`와 같은 이름의 폴더가 이미 있으면 **합치지 않고** `root (2)`처럼 새 폴더를 만든다(초기값; 합치기 옵션은 미확정). 받는 쪽은 첫 파트 수락 때 최종 루트 이름을 정해 `FILE_ACCEPT.saved_root`로 알리고, 같은 `folder_id`의 다른 파트도 같은 값을 쓴다(저장 DB `folder_transfers`, 15장). 파일 단위 충돌은 5.4(`save_conflict`)를 따른다.
- **FILE_ACCEPT / TRANSFER_COMPLETE 추가 필드**: `FILE_ACCEPT.saved_root`(문자열, 폴더 전송 수락 때), `TRANSFER_COMPLETE.saved_path`(문자열, 선택, 자동 이름 변경이 일어난 경우 루트 기준 최종 상대 경로).
- **디스크 여유**: 파트 0을 수락할 때 `folder.total_size + 여유분(5.7, 256 MiB)`을 기준으로 확인하고, 나머지 파트는 그 파트의 `total_size`만 다시 확인한다.
- **진행·완료·실패·취소**
  - 파트는 `max_parallel_transfers`(2.2) 안에서 동시에 진행하고, 한도에 걸린 파트는 **보내는 쪽이 다음 offer를 슬롯이 빌 때까지 미룬다**(3007로 거절되기 전에 조절).
  - 화면은 폴더 하나로 합산해 보인다. 모든 파트가 `TRANSFER_COMPLETE`(`all_done`)이면 폴더 완료.
  - 파트 하나가 실패해도 다른 파트는 계속하고, 끝에 "일부 실패 N개"와 **실패 파트만 다시 보내기**를 보인다.
  - 폴더 취소 = 모든 파트에 `TRANSFER_CANCEL`. 받은 파일을 지울지 사용자에게 한 번 묻는다(`delete_partial`).
- **중계**: 파트마다 `transfers/{id}`(meta 노드)가 생기지만 **파트는 슬롯이 빌 때 하나씩 시작**하므로(위 "진행" 항목, 중계 동시 전송 2개, 5.2) 같은 폴더의 meta 노드는 **한 번에 최대 2개**만 존재하고 끝난 파트는 6.4대로 즉시 삭제된다. 폴더 하나가 만드는 meta 노드는 합계로도 파트 수(최대 20개) 이하다. 한도(월 9 GB, 소형 상한)는 6.5 그대로이며 폴더 전송은 **파일 중계**로 센다.

### 5.9 폴더 선택과 드래그 앤 드롭 (UI 규칙, 초안 4 추가)

**노트북 (맥·Windows)**
- **드래그 앤 드롭**: 앱 창에 파일·폴더를 끌어다 놓는다(여러 개, 파일과 폴더를 섞어도 됨). Tauri 창의 드롭 이벤트가 경로 목록을 준다고 가정한다 **[검증 필요: Tauri 2 드래그 앤 드롭 이벤트, 맥/Windows(WebView2) 동작, 웹 페이지 안 드래그와의 충돌]**.
- **놓은 위치와 대상**: 기기 카드 위에 놓으면 그 기기로 보낸다. 창의 다른 곳에 놓으면 연결된(직접·중계) 기기가 1대일 때 그 기기로, 2대 이상이면 "어느 기기로 보낼까요?"를 묻는다. **연결된 기기가 없으면 보내지 않고** "연결된 기기가 없어요. 폰 앱을 켜고 같은 Wi-Fi에 연결해 주세요"로 다음 행동까지 안내한다(v1은 대기열 없음).
- **끄는 동안의 표시**: 파일·폴더를 끌고 창 위에 오면 **창 전체가 하이라이트**되고 대상 기기를 보인다(기기 1대면 "○○로 보내요", 2대 이상이면 기기 카드가 큰 놓는 칸으로 바뀌고 올린 카드가 강조됨).
- **확인 창은 폴더가 포함될 때만 한 번**: "폴더 1개·파일 N개·합계 X → (기기)"를 보여 주고 **[보내기]**를 눌러야 시작한다(파일 수·합계·경로와 상관없이 이 한 번뿐). **폴더가 없는 전송(파일만)은 놓는 즉시 시작**하고 **5초 동안 [취소]**가 눈에 띄게 보인다(5초 뒤에도 전송 줄의 [취소]로 언제든 취소 가능). 인터넷으로 보내는 경우 전송 줄에 "인터넷으로 보내는 중 · 이번 달 x/9GB"를 함께 보인다(6.5). 이전 초안의 "중계·200개 초과·100 MB 초과 확인 창"은 폐지했다(`docs/OPEN_QUESTIONS_SPEC.md` 18번). 화면 문구 전체는 기획서 A.5.
- **사전 검사**(전송 전, 이 검사에서 걸리면 안내만 하고 보내지 않음): 깊이·파일 수·경로 길이(5.8), 5.7 파일명 검사(보내는 쪽에서 먼저 같은 규칙으로 걸러 3008 왕복을 줄임), 읽기 권한, 같은 경로를 두 번 놓은 경우 한 번으로 합침.
- **링크·별칭**: 심볼릭 링크(화면 문구는 "바로가기")를 직접 놓으면 건너뛰고 "바로가기는 보내지 않아요"로 안내한다(5.8). 맥 앱 번들(`.app`처럼 폴더로 보이는 것)은 폴더로 처리하되 번들 안 링크가 빠져 **실행이 안 될 수 있다**는 안내를 한 번 보인다 **[검증 필요]**.
- **권한**: 맥은 Desktop·Documents·Downloads 등의 폴더에 처음 접근할 때 OS의 '파일 접근 허용' 창이 뜰 수 있다 **[검증 필요]**.
- **대체 경로**: '파일 선택'·'폴더 선택' 버튼(터치패드·접근성 대비). 같은 사전 검사를 거친다.
- v1 제외: 앱에서 파인더/탐색기로 끌어내기(드래그 아웃), 폴더 양방향 미러링(동기화).

**갤럭시 (Android 폴더 선택, SAF)**
- **폴더 보내기**: `ACTION_OPEN_DOCUMENT_TREE`로 폴더를 고른다. 다중 파일은 기존 `ACTION_OPEN_DOCUMENT`(+`EXTRA_ALLOW_MULTIPLE`)나 공유 메뉴(`ACTION_SEND_MULTIPLE`)를 쓴다(폴더는 공유 메뉴로 오지 않는다).
- **접근 권한 유지**: 전송이 일시정지·재개될 수 있으므로(5.5 7일) `takePersistableUriPermission`으로 유지하고, **전송이 끝나거나 취소·만료되면 `releasePersistableUriPermission`으로 반납**한다.
- **제약**: Android 11 이상에서는 저장소 최상위, `Download` 폴더 자체, `Android/data` 등은 폴더로 고를 수 없다 **[검증 필요: 기기·One UI 버전별]**. 이때 "이 폴더는 선택할 수 없어요. 안의 폴더나 파일을 선택해 주세요"로 안내한다.
- **순회**: `DocumentsContract.buildChildDocumentsUriUsingTree`와 `ContentResolver.query`(`COLUMN_DOCUMENT_ID`, `COLUMN_DISPLAY_NAME`, `COLUMN_MIME_TYPE`, `COLUMN_SIZE`, `COLUMN_LAST_MODIFIED`)로 한 번에 읽는다(`DocumentFile.listFiles()`는 느릴 수 있다 **[검증 필요: 성능 비교, 실험 X11]**). 폴더 판별은 MIME `vnd.android.document/directory`. **SAF는 심볼릭 링크를 구분해 주지 않을 수 있다** **[검증 필요]**. 그래서 깊이 16·파일 5,000개 한도와 **방문한 문서 ID 집합**으로 순환·폭주를 막는다.
- **받기(갤럭시에 폴더 받기)**: 기기별 저장 위치(설정, 동기화 제외) 아래에 `DocumentsContract.createDocument`로 폴더·파일을 만든다 **[검증 필요: 이름 충돌 시 SAF가 자동으로 이름을 바꾸는 동작과 5.8의 이름 규칙 불일치 가능 → 앱이 만들기 전에 존재를 확인]**. 갤럭시의 기본 저장 위치(앱 전용 폴더 또는 사용자가 고른 폴더)는 미확정이다(기획서 8.3).
- 백그라운드 전송은 포그라운드 서비스 안에서 한다(기획서 4장 7항).

---

## 6. 두 경로: 같은 Wi-Fi 직접 vs Firebase Realtime DB 중계

### 6.1 원칙
- **메시지는 같다.** 헤더와 JSON 본문 규칙, 메시지 유형은 경로와 상관없이 동일하다. 달라지는 것은 "프레임을 실어 나르는 방법"뿐이다.
- 경로 선택(기본): 상대 기기가 같은 Wi-Fi에서 검색되고 TLS 인증이 되면 **직접**, 아니면 **중계**. 사용자가 중계 끄기(항상 직접만)를 선택할 수 있다.
- 직접 경로가 되면 항상 직접을 우선한다. 중계 중에 직접 경로가 생기면 다음 청크부터 직접으로 전환할 수 있다(5.6).
- 중계 대상 Firebase: 프로젝트 `linkbridge-233ce`, DB URL `https://linkbridge-233ce-default-rtdb.asia-southeast1.firebasedatabase.app`(STATE 확정). 프로젝트는 1개이며 목록 확장 여지를 구조에 남긴다(6.8).
- Firebase 보안 규칙 파일은 저장소의 **`firebase/` 폴더**에 둔다. `firebase/database.rules.json`과 설명 `firebase/README.md`가 있고, 규칙은 **Firebase 에뮬레이터에서 시험 13개를 통과**했다(`firebase/tests/README.md`). **실제 콘솔(운영 DB)에서는 아직 시험하지 않았다**. 콘솔에서 사용자가 할 일은 `docs/FIREBASE-SETUP.md`.

### 6.2 인증과 기기 식별 (고정 계정 1개, 사용자 확정 2026-12)
- **Firebase 로그인은 이메일/비밀번호 계정 1개**를 쓴다(익명 로그인은 끈다). 사용자가 콘솔에서 계정을 만들고 **모든 기기(폰, 노트북)가 같은 계정으로 로그인**한다. 비밀번호는 각 기기에서 앱이 한 번 물어본다.
- 보안 규칙은 **그 계정의 UID만** 허용한다(`auth.uid`가 콘솔에서 복사한 값과 같을 때만 읽기·쓰기, `firebase/README.md` 1장). 다른 UID나 로그인 안 한 사용자는 모든 경로가 거부된다. 앱을 재설치해도 같은 계정으로 다시 로그인하면 UID가 같으므로 **UID 변경에 따른 재연결 절차는 필요 없다**.
- **기기 구분은 앱의 기기 ID(`device_id`)와 종단 암호화(6.7)로 한다.** 같은 계정이므로 규칙은 "어느 기기가 썼는지"를 검사하지 않는다. 신원은 페어링으로 나눈 키와 AAD의 `sender_id`로 확인한다. 직접 페어링 때 중계용 UID를 교환하지 않는다(`relay_uid` 필드는 호환용, 2.3).
- **분실 기기 차단은 DB 규칙이 아니라 키와 비밀번호로 한다**: ① 해제·분실 때 RELAY_KEY를 새 값으로 교체하고 `key_epoch`(`ke`)를 올린다(4.7·4.8). ② 필요하면 콘솔에서 계정 비밀번호를 변경한다. 이미 발급된 로그인 토큰은 최대 약 1시간 유효하다 **[검증 필요]**. 비밀번호를 바꾸면 나머지 기기는 "비밀번호가 바뀌었어요. 다시 로그인해 주세요"를 안내하고 새 비밀번호로 재로그인한다. 비밀번호가 유출되면 DB 안의 데이터는 노출·조작될 수 있으나 내용은 종단 암호화돼 있어 키 없이는 읽을 수 없다(용량 소모·삭제는 막지 못한다, `firebase/README.md` 3장).
- 로그인 토큰이 만료되거나 비밀번호가 바뀌어 로그인이 거부되면 중계만 멈추고 화면에 "인터넷으로 보내기에 다시 로그인해 주세요"를 표시한다(직접 연결은 영향 없음).

### 6.3 경로(Path) 구조
기기 ID 기반의 "받는 기기 우편함" 구조. 모든 값은 JSON이며 키는 `/` 구분. 보내는 기기는 **`transfers/` 상위 노드를 listen하지 않는다**(아래 6.4). **Firebase에 평문으로 남는 정보는 기기 ID(UUID), UID, 크기, 시각, 청크 번호뿐이며 파일 이름·메시지 종류·청크 해시 등은 모두 암호문 안에 있다.**

```
/v1/
  devices/{device_id}/
    presence            { online: true, last_seen: <서버시각>, relay_uid: "..."(선택, 호환 필드) }
    peers/{peer_uid}    true        ← **호환용 경로**(v1 앱은 쓰지 않음, 규칙은 허용만 하고 판정에 쓰지 않음, 6.2)
    inbox/{msg_key}/    { from: <device_id>, exp: <ms>, ke: <key_epoch>, n: "<Base64: 12바이트 무작위 nonce>", ct: "<Base64: 암호화된 프레임>" }
  transfers/{transfer_id}/
    meta/               { from, to, total_size, chunk_size, chunk_count, created }   ← created: Unix epoch 밀리초
    avail/{file_index}  { last: <올린 마지막 chunk_index>, up: <서버시각> }   ← 받는 쪽이 `avail` 노드를 listen(작은 노드)
    chunks/{file_index}_{chunk_index}/  { salt: "<Base64: 16바이트, 전송 시도마다 새 값>", ct: "<Base64: 암호화된 FILE_DATA 본문>" }
    ack/{file_index}    { through: <누적 ACK chunk_index> }   ← 보내는 쪽이 `ack` 노드를 listen(작은 노드)
  index/{to_device_id}/{transfer_id}   { created: <meta.created와 같은 값> }   ← 받는 기기용 정리 색인(청크 없음, 가벼움)
  usage/{yyyy-mm}/                  ← 월은 한국 시간(KST) 기준(6.5)
    file/                { reserved_bytes: N, down_bytes: N, up_bytes: N(기록용) }                 ← 파일 중계(월 9 GB 한도)
    small/               { msg_count: N, bytes: N }                            ← 소형 메시지(별도 상한)
    devices/{device_id}/ { reserved_bytes, down_bytes, msg_count }             ← 기기별 참고용
  projects/               (확장 여지: 6.8)
```
- 위 `{device_id}`는 전체 UUID. 목록 조회를 막기 위해 보안 규칙으로 다른 사람의 inbox 읽기를 금지한다.
- **표기 규칙(초안 4, `firebase/database.rules.json`과 일치)**: 경로의 `device_id`·`transfer_id`는 **소문자 표준 UUID 문자열**이다. `meta`의 `total_size`·`chunk_size`·`chunk_count`·`created`, `avail`·`ack`의 숫자, `usage`의 바이트 값은 **JSON 숫자**(2^53 미만)로 저장한다. 1.6의 "uint64는 십진 문자열" 규칙은 **프레임 JSON**에만 적용하고 DB 노드에는 적용하지 않는다(규칙이 문자열을 숫자로 비교할 수 없어 한도를 검증할 수 없기 때문). `ke`는 1~4,294,967,295(u32 최대), `meta.created`·`index.created`는 **Unix epoch 밀리초**이며 서버 시각 기준 **현재 -48시간 ~ +10분**만 허용된다(범위 밖이면 거부, 앱은 `.info/serverTimeOffset`으로 보정한 값을 쓴다). `from`·`exp`·`n`·`ct`는 위 형식 그대로, `presence.relay_uid`는 **선택 호환 필드**(없어도 허용, 있으면 1~128자 문자열만 검사)다. **기기 주인 판정에는 쓰지 않는다**(같은 계정 안에서는 기기를 구분하지 못한다, 6.2). `peers`는 6.3 호환 필드로 남아 있을 뿐 앱이 쓰지 않고 규칙도 판정에 쓰지 않는다. **청크 키 `{file_index}_{chunk_index}`의 `chunk_index` 자릿수는 `chunk_count`의 자릿수 이하**여야 한다(규칙이 문자열을 숫자로 비교하지 못해 자릿수까지만 강제, 번호 < `chunk_count`는 앱이 검사한다, `firebase/README.md` 3장 4번).
- `inbox/{msg_key}`: 푸시 키(시간순). `ke`(RELAY_KEY epoch, 평문)와 `n`(제어 프레임용 12바이트 무작위 nonce, 평문)을 함께 쓰고, `ct`는 4~6.7의 방식으로 암호화한 **프레임 전체(헤더 34바이트 + 본문)**를 Base64로 쓴 값이다. `exp`는 만료 시각(에포크 ms): 알림 5분, 클립보드 10분, **`PAGE_HANDOFF` 5분(`PAGE_HANDOFF_ACK`는 2분)**, 그 외 소형 메시지 1시간, `FILE_OFFER`/`FILE_ACCEPT` 24시간(초기값). 받는 기기는 처리 후 **즉시 삭제**한다. 만료된 것은 처리하지 않고 삭제만 한다.
- `index/{to_device_id}/{transfer_id}`: **meta와 같은 update(멀티 경로)로 함께 만든다**(규칙이 `meta.to`가 그 `to_device_id`와 같을 때만 허용). 삭제는 `transfers/{id}` 삭제와 함께 한다(고아가 남으면 받는 기기가 정리 때 지움). 색인은 `created`만 갖고 청크를 포함하지 않아 **받는 기기가 `index/{자기 device_id}`를 listen·조회해도 청크 데이터가 내려오지 않는다**. 읽기는 `index/{device_id}` 노드부터 가능하고 `index` 전체는 거부된다.
- 제어 메시지의 최대 크기 64 KiB(1.3)는 중계에서도 같다.

### 6.4 조각 올림 -> 수신 저장 -> 즉시 삭제
**삭제 주체는 "받는 기기"로 확정**한다. 보내는 기기는 올리고 `ack`만 본다.

1. 보내는 쪽: `transfers/{id}/meta` 기록 + 받는 쪽 `inbox`에 `FILE_OFFER` 프레임 올림. **보내는 쪽은 `transfers/` 전체나 `transfers/{id}` 상위를 listen하지 않고, `transfers/{id}/ack`(노드 전체 listen 가능)와 자기 `inbox`만 listen한다**. 받는 쪽도 meta를 만들 때 `index/{받는 기기}/{id}`를 같은 update로 올린다(상위를 listen하면 청크 데이터가 보내는 쪽으로 다시 내려와 다운로드 대역폭이 낭비된다). **상위 listen 금지는 보안 규칙이 강제한다**: `/v1`, `transfers`, `transfers/{id}`, `chunks` 상위의 읽기는 거부되고(`ack`·`avail` 상위 노드는 읽기 허용) `chunks/{키}` 노드 하나씩만 읽을 수 있다(`firebase/README.md` 2장).
2. 받는 쪽: 수락 -> `FILE_ACCEPT`를 보내는 쪽 inbox에 올림. 받는 쪽은 `transfers/{id}/avail`(작은 노드)을 listen하고, 새 청크가 올라왔다고 알리면 해당 `chunks/{file_index}_{chunk_index}` 노드만 **개별 조회**한다(`chunks/` 전체를 listen하지 않는다. 다시 listen하면 남은 청크를 중복으로 내려받을 수 있으므로).
3. 보내는 쪽: **사용량 예약**(6.5)을 통과한 뒤 청크를 `chunks/{...}`에 올리고(노드마다 이 **전송 시도**의 `salt`를 함께 쓴다) `avail`을 갱신한다. 올려두고 아직 받는 쪽이 지우지 않은 청크는 **최대 8개**(= **중계 윈도우**).
4. 받는 쪽: 청크를 내려받아 AES-GCM 태그와 SHA-256 확인 -> 로컬 임시 파일에 저장 -> **재개 비트맵을 디스크에 기록** -> 그 청크 노드를 **삭제** -> **누적 ACK**: 연속으로 받은 청크가 4개 늘어날 때마다(그리고 파일의 마지막 청크 때) `ack/{file_index}.through`를 갱신. 처리 순서는 반드시 "저장 -> 비트맵 기록 -> 노드 삭제 -> ACK"이다.
5. 보내는 쪽: `ack`를 보고 윈도우를 앞으로 민다(`through`까지는 다 받은 것으로 본다).
6. 파일 완료 후 받는 쪽이 전체 SHA-256 검증 -> `TRANSFER_COMPLETE`를 보내는 쪽 inbox로 -> **받는 쪽이 `transfers/{id}` 전체를 삭제**한다.
- 취소: 보내는 쪽은 `TRANSFER_CANCEL`을 inbox로 보내고 받는 쪽이 `transfers/{id}`를 삭제한다. **취소·삭제는 소유 UID(= 로그인 계정)면 어느 기기든 규칙상 가능하다**(같은 계정이라 규칙은 보내는 쪽과 받는 쪽을 구분하지 않는다, 6.2). "삭제는 받는 쪽이, 보내는 쪽은 자기 청크만"은 **앱 규칙**이며 DB 규칙이 강제하지 않는다. 한 기기의 버그가 남의 전송을 지우지 않게 앱이 지킨다.
- **멱등성**: 이미 있는 `meta`·`inbox` 항목을 다시 쓰거나 이미 지운 `transfers/{id}`를 다시 지우면 규칙이 `permission_denied`로 거부한다. **앱은 이 거부를 오류로 취급하지 않고 성공으로 본다**(재시도·이중 삭제에 안전). 단 `meta`·`inbox` 재작성 거부는 "이미 같은 내용이 있다"는 확인이 앞서야 하며, 그 외 거부는 오류다.
- **삭제 실패·이중 수신·ACK 후 크래시** 규칙은 11.3.
- **조각 정리 규칙**: 받는 기기는 **앱 시작 때**와 **그 뒤 6시간마다**, **자기 색인 `index/{자기 device_id}`를 읽어** `created`가 **24시간** 지난 transfer(`transfers/{id}` 전체와 그 색인 항목을 함께 삭제)와 만료된 inbox 항목을 삭제한다(`transfers` 목록은 규칙상 읽을 수 없으므로 색인으로만 찾는다)(서버 측 자동 삭제는 쓰지 않는다. Cloud Functions 쓰지 않음, 미확정). 받는 기기가 오래 꺼져 있으면 그 사이 남은 조각은 다음 시작 때 지워지며 그 동안의 저장·다운로드 비용은 없다(저장 용량 기준 비용 **[검증 필요]**).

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
  - 업로드(up) 바이트는 `usage/{yyyy-mm}/file/up_bytes`에 기록하되(참고, 음수 금지) 한도 판정에는 쓰지 않는다.
- **사용량 예약(청크 올리기 전)**: 보내는 기기는 청크를 올리기 **전에** 자기 몫을 예약한다. 예약 단위는 **5 MB(십진) 블록**이며, 현재 블록을 다 쓰면 다음 블록을 트랜잭션으로 예약한다. 트랜잭션은 `used + 블록 x 1.10`(`used`는 위의 보정값)이 한도(9,000,000,000)를 넘으면 실패하고 `ERR_RELAY_QUOTA`로 이어진다. 전송이 끝나거나 취소되면 쓰지 않은 예약분을 **반환**(값 감소, 음수 증가, 배치)한다. 규칙은 **감소를 허용하고 0 미만을 금지하며 1회 증가량에 상한**을 둔다(파일 바이트 2,200,000,000, 소형 바이트 100,000,000, `msg_count` 30,000). 규칙은 **월 합계 상한**도 강제한다: 파일 `reserved_bytes`·`down_bytes`·`up_bytes` 9,900,000,000(= 9,000,000,000 x 1.1), 소형 `bytes` 110,000,000(= 100 MB x 1.1), `msg_count` 33,000(= 30,000 x 1.1). 1.1은 앱의 +10% 가산 계수 여유다. **앱이 이 규칙 상한에 걸려 쓰기가 거부되면 비정상 오류가 아니라 정상 한도 도달로 취급해 `ERR_RELAY_QUOTA`로 처리한다**(상한 쓰기 거부 = 한도 초과). 월 키 `usage/{yyyy-mm}`는 **KST 기준 현재 달 -1 ~ +1**만 쓸 수 있다(6.5 "월 키는 앞으로만"과 함께, 한 번에 5 MB 블록 단위 예약이므로 증가 상한 안이다). **반환은 전송별로 정확해야 한다**: 한 전송이 예약한 가산량(올림 포함)의 합을 넘겨 돌려주지 않으며, 그 전송의 미사용 원본 바이트를 모두 반환하면 반환 합계가 그 전송이 예약한 가산량과 정확히 같다(작게 나눠 여러 번 반환해도 호출마다 올림이 누적되어서는 안 된다).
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
| 작업 이어하기(PAGE_HANDOFF, ACK) | 가능 | **가능**(소형 메시지, `small` 사용량에 포함. 10차 결정 2로 "불가"에서 변경) |
| 사진 모아 보내기 | 가능 | 불가(같은 Wi-Fi만, STATE) |
| 화면 공유 | 가능 | 불가(같은 Wi-Fi만, STATE) |
| 폴더 전송(5.8) | 가능 | 가능(폴더 합계 2 GB 이하·파일 1,000개 이하·파트 20개 이하, 파일 중계 한도로 셈, 초안 4) |
| 설정 동기화(13장) | 가능 | 가능(`delta`만, 소형 메시지, 초안 4) |
| 기기 상태(14.2) | 가능 | 제한적(연결 직후 1회와 중요한 변화만, 15분에 1번 이하, 초안 4) |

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
- DB 규칙 요점(구체 파일은 `firebase/`에서, 에뮬레이터 시험 13개 통과·콘솔 미시험): **로그인한 고정 계정의 UID만** 읽기·쓰기(그 밖은 모두 거부), 상위 경로 목록 읽기 금지, 노드 크기·형식 제한, 청크는 같은 transfer의 `meta`가 있을 때만 쓰기, 사용량 노드는 **감소 허용·0 미만 금지·1회 증가 상한·월 키 현재 달 ±1**(6.5의 예약 반환=값 감소와 일치. `"증가만"`으로 쓰지 않는다, `docs/OPEN_QUESTIONS_SPEC.md` 5번). **규칙은 같은 계정 안의 기기를 구분하지 않으므로** 기기 간 신원·위조 방지는 종단 암호화(AAD `sender_id`)가 맡는다.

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

### 6.9 클라이언트 구현 규칙 (REST + SSE, SDK 없음) (확정, 2026-12 9차)
폰(Kotlin, `HttpURLConnection`)과 노트북(Rust, `ureq`)은 Firebase SDK 없이 **REST와 서버 전송 이벤트(SSE)**만 쓴다. 두 클라이언트가 같은 규칙으로 구현하도록 이 절이 정한다. 이번 단계(3단계)의 중계 범위는 **작은 제어 메시지(소형)**뿐이다: DEVICE_INFO 교환, 상태, 이후 단계에서 얹힐 일반 소형 프레임(페이지 주소 제외 6.6 표의 "중계 가능" 소형 기능). **파일 청크는 구현하지 않는다**(후속). 화면의 "큰 데이터(파일) 허용" 스위치는 비활성이고 "준비 중"으로 표시한다. 이 절에서 **[검증 필요]**는 실제 Firebase에서 확인하지 못한 사실이다(이 규격을 쓴 환경은 외부 접속이 막혀 있어 모의 서버로만 시험했다, 6.9.14).

#### 6.9.1 상수 (초기값)
| 이름 | 값 | 설명 |
|---|---|---|
| `SEARCH_BEFORE_RELAY` | 15초 | 직접 연결이 없는 채로 이만큼 지나야 그 기기에 대한 중계 세션을 시작(11.1 "찾는 중" 시간과 같다) |
| `TOKEN_REFRESH_BEFORE` | 300초 | idToken 만료 5분 전에 갱신 |
| `PRESENCE_WRITE_INTERVAL` | 60초 | 세션이 있는 동안 내 presence 갱신 주기 |
| `PRESENCE_FRESH_MAX` | 150초 | 상대 presence가 "온라인"으로 인정되는 최대 나이(서버 시각 기준). 11.1의 90초 초기값은 이 값으로 대체한다(쓰기 주기 60초의 2.5배, 한 번 놓쳐도 끊김으로 보지 않는다) |
| `PEER_PRESENCE_POLL` | 30초 | 상대 presence를 GET으로 확인하는 주기 |
| `SSE_IDLE_MAX` | 75초 | SSE 스트림에서 이만큼 아무 바이트도 안 오면 끊고 다시 연결(서버 keep-alive는 약 30초 **[검증 필요]**) |
| `BACKOFF` | 1, 2, 4, ... 60초, 흔들림 ±20% | 재연결·재시도 공통(로그인 갱신, presence 쓰기, 사용량 읽기·쓰기, SSE 연결 모두). 성공한 뒤 30초 이상 안정적이면 처음부터(SSE는 6.9.5 "백오프 유지" 규칙). 429·`TOO_MANY_ATTEMPTS_TRY_LATER`는 이 표보다 길게: DB 요청은 시작 30초(최대 5분), **로그인·갱신은 5분 이상**(최대 30분) |
| `INFO_TTL` | 1시간(3,600,000 ms) | DEVICE_INFO inbox 항목의 `exp`(6.3 "그 외 소형 메시지") |
| `INFO_REFRESH` | 30분 | 연결된 동안 DEVICE_INFO 재교환 주기(소형 한도 절약, 아래 6.9.9) |
| `INFO_RECENT` | 5분 | 5분 이내에 DEVICE_INFO를 서로 교환했다고 기억하면 세션이 다시 시작돼도 즉시 재전송하지 않는다(6.9.9). 기억은 세션을 넘어 메모리에 둔다 |
| `USAGE_FLUSH` | 30초 또는 5,000,000바이트 | 소형 사용량 카운터를 DB에 반영하는 주기(6.5) |
| `HTTP_TIMEOUT` | 연결 5초, 요청 전체 10초 | 일반 요청(로그인·DB). SSE 읽기는 `SSE_IDLE_MAX`만 적용. 작업 스레드가 한 번에 오래 막히지 않게(종료도 전체 3~5초 안에 끝낸다, 6.9.6) 값을 이보다 크게 하지 않는다 |
| `SSE_LINE_MAX` | 64 MiB | SSE 한 줄의 최대 길이(바이트). 넘으면 6.9.5 "첫 스냅샷이 너무 클 때" |

#### 6.9.2 로그인과 토큰 (Identity Toolkit REST)
- 입력: 이메일, 비밀번호, **Web API Key**(콘솔 프로젝트 설정 -> 일반 -> "웹 API 키", 공개 값이지만 저장소에 넣지 않고 사용자가 앱 설정에 한 번 입력한다. 형식 `AIza...` 39자, 문자는 영문·숫자·`-`·`_`). 비밀번호는 각 기기에서 처음 한 번 입력해 **기기 보안 저장소**(노트북: 키체인/자격 증명 관리자, 폰: Android Keystore 기반 저장)에 저장한다. API 키와 이메일은 비밀이 아니므로 앱 설정 파일에 둔다.
- 로그인: `POST https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key={API_KEY}`, `Content-Type: application/json`, 본문 `{"email":"...","password":"...","returnSecureToken":true}`. 성공(200) 응답 필드: `idToken`(JWT, 수명 약 1시간), `refreshToken`, `expiresIn`(초, 문자열 `"3600"`), `localId`(UID), `email`. UID는 화면에 보이지 않아도 된다(규칙이 서버에서 판정).
- 갱신: `POST https://securetoken.googleapis.com/v1/token?key={API_KEY}`, `Content-Type: application/x-www-form-urlencoded`, 본문 `grant_type=refresh_token&refresh_token={REFRESH_TOKEN}`. 응답 필드: `id_token`, `refresh_token`(새 값일 수 있으니 항상 교체), `expires_in`(초, 문자열), `user_id`.
- **갱신 시점**: ① 만료 `TOKEN_REFRESH_BEFORE`(5분) 전, ② DB가 401(권한 거부가 아닌 인증 오류, 6.9.4)을 돌려줄 때, ③ SSE에 `auth_revoked`가 올 때. 갱신이 `TOKEN_EXPIRED`·`USER_DISABLED`·`USER_NOT_FOUND`·`INVALID_REFRESH_TOKEN`·`CREDENTIAL_TOO_OLD_LOGIN_AGAIN`이면 저장된 비밀번호로 **한 번** 다시 로그인한다. 다시 로그인이 `INVALID_LOGIN_CREDENTIALS`·`INVALID_PASSWORD`·`EMAIL_NOT_FOUND`·`USER_DISABLED`이면 **"다시 로그인해 주세요" 상태**로 가고 사용자가 새 비밀번호를 입력할 때까지 **로그인을 다시 시도하지 않는다**(잠금 방지). 이 상태에서는 중계 세션만 멈추고 직접 연결은 영향이 없다(6.2). 네트워크 오류·5xx·`TOO_MANY_ATTEMPTS_TRY_LATER`는 `BACKOFF`로 재시도한다(이 경우 비밀번호가 틀렸다고 말하지 않는다).
- **"다시 로그인" 고착 방지(확정, 수정 4차 R2)**: ① **오직 서버가 인증 정보 자체를 거부**한 경우(위 `INVALID_LOGIN_CREDENTIALS`·`INVALID_PASSWORD`·`EMAIL_NOT_FOUND`·`USER_DISABLED`·`OPERATION_NOT_ALLOWED`·`API key not valid` 등, 또는 저장된 비밀번호가 없음)에만 "다시 로그인해 주세요" 상태로 간다. 연결 실패·시간 초과·5xx·429·응답 형식 오류·갱신 응답이 알 수 없는 오류인 경우는 **절대 이 상태로 보내지 않고** `BACKOFF`로 재시도한다. ② 백오프 대기 중에는 **만료됐거나 stale로 표시된 토큰으로 DB 요청을 보내지 않는다**(요청을 보류하고 대기가 끝나면 갱신부터). ③ 토큰 만료 판단은 **잠자기 중에도 흐르는 시계**로 한다: 단조 시계(`Instant` 계열)가 잠자기 동안 멈추는 플랫폼이 있으므로, 벽시계도 함께 보아 둘 중 **더 많이 흐른 쪽**으로 경과를 계산하거나, 한 틱에서 벽시계가 단조 시계보다 30초 넘게 더 흘렀으면(잠자기·시계 점프 복귀) 토큰을 stale로 표시하고 SSE를 닫고 다시 연결한다(6.9.5).
- **입력 검증(양쪽 같은 기준, X4)**: API 키는 앞뒤 공백·따옴표(`"`, `'`)·쉼표·줄바꿈을 제거한 뒤 정규식 `^AIza[0-9A-Za-z_-]{35}$`(39자)와 맞을 때만 받는다(붙여넣기 정리와 검사에 같은 함수 사용; 화면에는 입력하는 즉시 `39/39 · AIza로 시작` 같은 진행을 보인다). 비밀번호는 **글자 수**(유니코드 코드포인트, 바이트 아님) 1~128자이며 제어 문자(줄바꿈 포함)가 있으면 거부하고 "비밀번호에 줄바꿈이나 쓸 수 없는 글자가 들어 있어요(붙여넣을 때 끝에 줄바꿈이 따라온 건 아닌지 확인해 주세요)"처럼 **정확한 사유**를 말한다(자동으로 지우지 않는다). 이메일은 앞뒤 공백만 제거한다.
- 응답 오류 형태(HTTP 400): `{"error":{"code":400,"message":"INVALID_LOGIN_CREDENTIALS",...}}`. `message` 앞부분(첫 단어, `:` 앞)으로 판정한다. 사용자 화면 문구:
  | `message` | 의미 | 화면 문구(쉬운 말) |
  |---|---|---|
  | `INVALID_PASSWORD` | 비밀번호 틀림 | 비밀번호가 맞지 않아요 |
  | `INVALID_LOGIN_CREDENTIALS` | 이메일 또는 비밀번호 틀림(최근 Firebase는 이 값으로 통합 **[검증 필요]**) | 이메일이나 비밀번호가 맞지 않아요 |
  | `EMAIL_NOT_FOUND` | 계정 없음 | 이 이메일의 계정이 없어요 |
  | `USER_DISABLED` | 계정 사용 중지 | 이 계정이 사용 중지돼 있어요 |
  | `TOO_MANY_ATTEMPTS_TRY_LATER` | 시도 과다 | 시도가 너무 많아요. 잠시 뒤에 다시 해 주세요 |
  | `OPERATION_NOT_ALLOWED`, `PASSWORD_LOGIN_DISABLED` | 이메일/비밀번호 로그인이 꺼짐 | 콘솔에서 이메일/비밀번호 로그인이 꺼져 있어요 |
  | `ADMIN_ONLY_OPERATION`, `SIGNUP_NOT_ALLOWED` 등 가입 제한 | 가입 제한 | 가입이 막혀 있어요. 만들어 둔 계정으로만 로그인할 수 있어요 |
  | HTTP 400 + `API key not valid`·`INVALID_API_KEY`·`API_KEY_INVALID`(`error.status`가 `INVALID_ARGUMENT`이고 메시지에 `API key`) | Web API Key 틀림 | 웹 API 키가 맞지 않아요 |
  | 연결 실패·시간 초과·5xx | 네트워크 | 인터넷에 연결되지 않았어요 |
  | 그 밖 | 알 수 없음 | 로그인하지 못했어요(원인 코드는 화면에 쓰지 않는다) |
- **실패 문구에는 다음 행동을 붙인다(양쪽 같은 뜻, 쉬운 말)**: `EMAIL_NOT_FOUND` -> "이 이메일의 계정이 없어요. 콘솔 Authentication > 사용자에 있는 이메일과 같은지 확인해 주세요"; `INVALID_LOGIN_CREDENTIALS` -> "이메일이나 비밀번호가 맞지 않아요"(**이메일 열거 보호가 켜져 있으면 계정이 없어도 이 문구만 나올 수 있다**는 점을 함께 안내: "이메일이 콘솔 Authentication > 사용자에 있는 것과 같은지도 확인해 주세요"); `TOO_MANY_ATTEMPTS_TRY_LATER` -> "시도가 너무 많아요. 몇 분 쉬었다가 다시 해 주세요"(로그인 시도 과다는 `Protocol` 같은 다른 분류로 바꾸지 말고 별도 `TooMany`로 둔다); `OPERATION_NOT_ALLOWED` -> "콘솔 Authentication > 로그인 방법에서 이메일/비밀번호를 켜 주세요"; `API key not valid` -> "웹 API 키가 맞지 않아요. 콘솔 프로젝트 설정 > 일반의 웹 API 키를 다시 복사해 주세요".
- **네트워크 오류 문구 세분(노트북, 폰도 같은 뜻)**: 연결 실패(`Offline`) "인터넷에 닿지 않아요. 다른 사이트가 열린다면 이 Wi-Fi(학교·회사)가 Firebase를 막았을 수 있어요. 휴대폰 핫스팟으로 시도해 보세요. 같은 Wi-Fi 직접 연결에는 영향이 없어요"; 인증서 오류(`Tls`) "안전한 연결을 만들지 못했어요. 학교·회사 Wi-Fi가 연결을 가로채거나 컴퓨터 시계가 틀리면 생겨요. 집이나 핫스팟에서 해 보세요"; 프록시 주소가 잘못됨(`BadProxy`) "프록시 주소가 올바르지 않아요(환경 변수 HTTPS_PROXY 등을 확인해 주세요)"; 시간 초과 "인터넷 응답이 너무 느려요"; 서버가 5xx만 돌려줌 "서버가 응답하지 않아요. 잠시 뒤에 다시 시도해요".
- **비밀(비밀번호·`idToken`·`refreshToken`·API 키)은 로그·상태 이벤트·화면·오류 문자열 어디에도 남기지 않는다.** URL에 API 키·`auth` 토큰이 들어가므로 **요청 URL 전체도 기록하지 않는다**(HTTP 라이브러리의 오류 메시지는 URL을 포함하므로 버리고 분류한 이름만 쓴다).

#### 6.9.3 DB 요청 (Realtime Database REST)
- 기본 주소는 `db_url`(6.1)이며 경로 뒤에 `.json`을 붙인다. 모든 요청은 쿼리 `auth={idToken}`을 붙인다(헤더 `Authorization: Bearer`도 되지만 **쿼리로 통일**한다). 본문은 UTF-8 JSON, `Content-Type: application/json`. 경로의 `device_id`는 소문자 표준 UUID.
- 연산(모두 `/v1/...`):
  | 하는 일 | 요청 | 성공 응답 | 비고 |
  |---|---|---|---|
  | presence 쓰기 | `PUT /v1/devices/{내 id}/presence.json` 본문 `{"online":true,"last_seen":{".sv":"timestamp"}}` | 200 + 본문(쓴 값. `last_seen`이 서버 시각 숫자로 바뀌어 온다 **[검증 필요]**) | 규칙: `online`(불리언)·`last_seen`(숫자) 필수, 다른 자식 금지. `relay_uid`는 쓰지 않는다 |
  | 상대 presence 읽기 | `GET /v1/devices/{상대 id}/presence.json` | 200 + `{"online":..,"last_seen":..}` 또는 `null` | `null`이면 오프라인으로 본다 |
  | inbox 쓰기 | `POST /v1/devices/{수신자 id}/inbox.json` 본문 `{"from","exp","ke","n","ct"}` | 200 + `{"name":"-Nxxxxxxxxxxxxxxxxxxx"}`(푸시 키 20자) | 서버가 푸시 키를 만든다(규칙: `-` + 19자). 응답을 못 받은 재시도는 같은 `request_id`로 **새 nonce**를 써서 다시 POST한다(받는 쪽이 `(ke, request_id)` 비교로 중복을 버린다) |
  | inbox 읽기(첫 조회) | `GET /v1/devices/{내 id}/inbox.json` | 200 + `{키: 항목,...}` 또는 `null` | SSE 연결 직후에도 같은 내용이 온다 |
  | inbox 삭제 | `DELETE /v1/devices/{내 id}/inbox/{키}.json` | 200 + `null` | 이미 없어도 성공(규칙이 `!data.exists()`를 허용) |
  | 사용량 읽기 | `GET /v1/usage/{yyyy-mm}/small.json` 에 요청 헤더 `X-Firebase-ETag: true` | 200 + 응답 헤더 `ETag` + `{"msg_count":N,"bytes":N}` 또는 `null`(ETag `null_etag`) | 6.9.8 |
  | 사용량 쓰기 | `PUT /v1/usage/{yyyy-mm}/small.json` 에 요청 헤더 `if-match: {ETag}` 본문 `{"msg_count":N,"bytes":N}` | 200 / **412**(ETag 불일치) | REST에는 트랜잭션이 없으므로 ETag 조건부 쓰기로 대신한다. 412면 다시 GET부터(최대 5회) |
- **서버 시각**: RTDB REST에는 `.info/serverTimeOffset`이 없다. 클라이언트는 **presence 쓰기 응답의 `last_seen`**(서버 시각, ms)과 요청 시작·응답 시각의 가운데 값의 차이를 `서버 오프셋`으로 기억한다. 응답에 숫자가 없으면 HTTP `Date` 응답 헤더(초 단위)로 대신한다. 이후 모든 서버 시각 필요 값 `server_now = 기기 시계 + 오프셋`. 오프셋을 아직 모르면(첫 presence 쓰기 전) **inbox를 쓰지 않고, 월 키(6.9.8)도 확정하지 않으며 사용량을 DB에 반영하지 않는다**.
- 쓰기 응답이 필요 없으면 `?print=silent`(204)를 붙여도 되지만, 시험의 단순함을 위해 필수는 아니다.

#### 6.9.4 오류와 권한 거부 처리
- HTTP 401 **본문 `{"error":"Permission denied"}`**: 보안 규칙이 거부한 것이다(검증 규칙 위반도 같은 응답 **[검증 필요]**). 토큰 갱신으로 해결되지 않는다.
- HTTP 401 **그 밖의 본문**(`Auth token is expired`, `Could not parse auth token.` 등): 인증 오류다. 6.9.2대로 토큰을 갱신하고 **같은 요청을 한 번 다시** 보낸다. 그래도 인증 오류면 로그인 상태를 "다시 로그인해 주세요"로 한다.
- 400(요청 형식)·404(없음, GET은 `null`을 돌려주므로 거의 없음)·412(ETag)·429·5xx·연결 실패: 5xx·429·연결 실패는 `BACKOFF`로 재시도하고 화면에는 "인터넷 연결 확인 중"을 보인다. **재시도는 요청 종류와 관계없이 모두 `BACKOFF`를 지난다**: presence 쓰기, 상대 presence 읽기, 사용량 GET·PUT, 삭제 재시도가 실패하면 각각 1~60초(±20%) 간격으로 늘리고(429는 6.9.1대로 더 길게), 성공하면 처음부터. 실패 모드에서 시간당 요청 수는 종류별로 대략 `3600 / 최대 대기초` 이상으로 폭주하지 않아야 한다(시험: 1시간 시뮬레이션 상한).
- **본문 구분은 SSE 연결에도 같다**: SSE 연결 응답이 401이면 본문을 읽어 `Permission denied`는 규칙 거부(토큰 갱신으로 해결 안 됨, `cancel`과 같이 취급해 "권한 없음"으로 센다), 그 밖은 토큰 문제이므로 갱신 후 다시 연결한다.
- **연속 네트워크 실패 표시**: 폴링·쓰기가 **연속 3회 이상(약 90초)** 연결 실패/시간 초과이면 기기 카드를 즉시 "연결 안 됨 · 인터넷에 연결되지 않았어요"로 바꾼다(상대 presence 신선도가 오래 남아 "연결됨"이 59분 이어지지 않게). 5xx(또는 503)만 반복되면 "서버가 응답하지 않아요"로 구분한다.
- **`permission_denied` 취급표**
  | 연산 | 거부되면 | 이유 |
  |---|---|---|
  | inbox DELETE | **성공으로 본다** | 이미 지워진 항목·이중 삭제(6.4 멱등성). 규칙상 삭제는 항상 허용이므로 실제로는 거의 오지 않는다 |
  | 사용량 PUT (`usage/.../small`) | **정상 한도 도달**(`ERR_RELAY_QUOTA`, `scope=small`)로 처리 | 규칙의 월 합계·1회 증가 상한에 걸린 것(6.5) |
  | presence PUT가 처음부터 계속 거부 | "이 계정으로는 인터넷 연결이 허용되지 않아요"(규칙의 UID와 로그인한 계정이 다름) 상태. 재시도하지 않는다 | 계정 불일치 |
  | inbox POST | 오류로 처리(`ERR_RELAY_UNAVAILABLE`). 같은 요청을 반복하지 않는다 | 형태가 규칙을 어겼거나 계정 불일치. 구현 버그이므로 로그(민감정보 제외)에 남긴다 |
  | SSE `cancel` | 6.9.5 | 읽기 권한 상실 |

#### 6.9.5 수신: SSE 스트림
- **연결**: `GET /v1/devices/{내 id}/inbox.json?auth={idToken}`, 요청 헤더 `Accept: text/event-stream`. 서버가 `307`로 다른 주소를 알려 줄 수 있으므로 **GET의 리디렉션을 따른다**(주소를 로그에 남기지 않는다). 응답은 줄 단위 텍스트: `event: {이름}` 줄, `data: {JSON}` 줄, 빈 줄로 한 이벤트가 끝난다. `:`로 시작하는 줄은 주석(무시). 줄 끝은 `\n` 또는 `\r\n`.
- **이벤트**:
  | `event` | `data` | 처리 |
  |---|---|---|
  | `put` | `{"path":"/","data":<값 또는 null>}` | 첫 이벤트(연결 직후)는 `path`가 `/`이고 `data`가 inbox 전체 `{키: 항목}` 또는 `null`. 이후 새 항목은 `path`가 `/-Nkey`, `data`가 항목 객체. `data`가 `null`이면 삭제 알림이므로 무시 |
  | `patch` | `{"path":"/","data":{키: 항목,...}}` | `data`의 각 키를 `put`처럼 처리(null 값은 삭제) |
  | `keep-alive` | `null` | 마지막 수신 시각만 갱신 |
  | `cancel` | (보통 `null`) | 서버가 이 구독을 거절(읽기 권한 없음/규칙 변경). 토큰 갱신 후 **한 번** 다시 연결하고, 또 `cancel`이면 "권한 없음" 상태(6.9.4 presence 거부와 같은 문구). 연속 `cancel` 횟수는 **연결이 성공(`Connected`)해도 0으로 지우지 않고**, 데이터 이벤트(`put`/`patch`)를 실제로 받았을 때만 0으로 한다 |
  | `auth_revoked` | 문자열 | idToken이 만료됐다. 스트림을 닫고 토큰을 갱신한 뒤 다시 연결 |
- `path`가 `/-Nkey/하위` 꼴(항목 일부만 바뀜)이면 일부만 온 것이므로 **무시**한다(우리는 항목을 한 번에 POST하므로 정상 흐름에서는 전체 항목으로 온다). 항목은 키로 구분해 같은 키를 두 번 처리하지 않는다(재연결 때 첫 `put`이 남은 항목을 다시 전체로 보낸다. 처리 중이거나 이미 처리한 키는 삭제 알림이 올 때까지 기억해 건너뛴다).
- **재연결**: 스트림이 끝나거나 `SSE_IDLE_MAX` 동안 아무 줄도 안 오면 `BACKOFF`로 다시 연결한다. 재연결 때마다 첫 `put`이 현재 inbox 전체를 주므로 **끊긴 동안 온 항목도 놓치지 않는다**. **연결에 성공했는데 30초 안에 끝나면 백오프를 유지한다(시도 횟수를 0으로 되돌리지 않고 이어서 늘린다)**; 30초 이상 이어진 뒤 끊겼을 때만 처음부터 센다. 노트북·폰 모두 같다. 잠자기 복귀·Wi-Fi 바뀜을 알게 되면(OS 신호 또는 6.9.2 ③의 시계 점프 감지) 기다리지 않고 즉시 스트림을 닫고 백오프를 0으로 하여 다시 연결한다.
- **줄 읽기**: SSE는 **바이트 단위**로 읽어 줄 끝(`\n`)에서 자르고, 줄을 UTF-8로 해석할 때 잘못된 바이트는 대체 문자로 바꾼다(잘못된 UTF-8 한 줄 때문에 영구 재연결 루프에 빠지지 않는다). 한 줄 최대 `SSE_LINE_MAX`(64 MiB).
- **첫 스냅샷이 너무 클 때**(한 줄이 `SSE_LINE_MAX`를 넘거나, 쌓인 항목이 너무 많아 연결 직후 폭주할 때): 스트림을 닫고 다음 절차로 inbox를 비운 뒤 스트림을 다시 연결한다. ① `GET /v1/devices/{내 id}/inbox.json?shallow=true&auth=...` -> `{키: true,...}`(키 목록만, 값 없음). ② 키를 푸시 키 순(시간순)으로 하나씩 `GET /v1/devices/{내 id}/inbox/{키}.json` -> 6.9.7 수신 처리 -> `DELETE`(처리 못 할 항목도 모양·만료 검사로 삭제). ③ 목록이 빌 때까지 반복한 뒤 스트림 연결. 이 절차는 연결 **전**에도 쓸 수 있다(재연결 때마다 항목이 쌓여 있음을 알면 먼저 비운다). 노트북·폰 모두 같은 절차를 구현한다.
- 스트림은 **세션이 있는 동안만** 연다(6.9.10). 세션이 모두 끝나면 닫는다.

#### 6.9.6 presence와 "온라인" 판정 (REST에는 onDisconnect가 없다)
- 세션이 시작되면 즉시 presence를 `online:true`로 쓰고, 이후 `PRESENCE_WRITE_INTERVAL`(60초)마다 갱신한다(`last_seen`은 항상 `{".sv":"timestamp"}`).
- **정상 종료**(앱 끄기, 세션이 모두 끝남, 사용자가 중계를 끔): `online:false`를 쓰고 `last_seen`도 갱신한다(최선 노력, 실패해도 무시). **종료 처리는 전체 3~5초 안에 끝낸다**: 사용량 반영·presence 내리기는 각각 시간 제한(요청 2초 안팎)을 두고 한 번만 시도하며, 못 하면 사용량은 영속 저장해 다음 실행에 올린다.
- **비정상 종료**(강제 종료·정전·네트워크 단절): 쓰지 못하므로 `online:true`가 남는다. 그래서 판정은 `online`만 믿지 않고 **서버 시각 기준 나이**로 한다:
  `상대 온라인 = presence가 있고 online == true 이고 (server_now - last_seen) <= PRESENCE_FRESH_MAX(150초)`. `last_seen`이 서버 시각보다 **미래**로 60초 넘게 앞서면(시계·오프셋 오류) 신뢰하지 않고 오프라인으로 본다. 그 밖이면 "상대 기기가 꺼져 있거나 앱이 닫혀 있어요"(11.1 상대 꺼짐).
- 상대 presence는 세션이 있는 동안 `PEER_PRESENCE_POLL`(30초)마다 GET한다. 온라인으로 바뀌는 순간(오프라인 -> 온라인)에는 6.9.9 DEVICE_INFO 교환을 시작한다.

#### 6.9.7 inbox 항목 쓰기와 수신 처리 (소형 프레임)
- **쓰기**(보내는 쪽): ① 보낼 프레임(34바이트 헤더 + 본문, 본문 64 KiB 이하, 유형은 6.6 중계 허용 소형만)을 만든다. **요청 번호(`request_id`)**는 기기 안에서 단조 증가하며, 재시작을 넘기려고 카운터를 영속 저장(`relay_state.json`)한다. **저장된 상태가 없을 때(최초 또는 파일 소실) 카운터는 `max(저장값 + 1, 서버/기기 시각 unix ms)`로 시작한다**(노트북·폰 모두, X1). 이유: 파일이 사라지면 번호가 1부터 다시 시작해 상대의 `relay_is_fresh`(마지막 `(ke, request_id)`보다 큰 것만 처리)에 모두 버려지는데, 재페어링을 요구하지 않고도 단조성을 이으려면 시각(ms, 약 1.7e12)이 이전에 쓴 어떤 카운터보다 커야 하기 때문이다. 한계: 기기 시계가 크게 뒤로 틀리면(과거 카운터보다 작은 시각) 상대가 계속 버릴 수 있으며 이때는 시계를 맞추거나 다시 페어링해야 한다. 서버 오프셋을 알면 서버 시각을, 모르면 기기 시계를 쓴다. ② `exp` = `server_now + TTL`(TTL: 알림 5분, 클립보드 10분, 그 외 1시간; 규칙 상한 `now + 90,000,000 ms`(25시간) 이하). ③ `ke` = 그 기기와 저장한 `key_epoch`(1 이상 4,294,967,295 이하). ④ `n` = 무작위 12바이트의 **표준 Base64(패딩 포함, 16자)**. ⑤ `ct` = `K_ctl(내 id -> 상대 id)`와 `n`, AAD = `sender_id || receiver_id || exp(8 BE) || ke(4 BE)`로 AES-256-GCM 봉인한 결과(암호문 || 태그 16바이트)의 **표준 Base64(패딩 포함)**, 길이 1~90,000자(규칙). ⑥ `POST`. 항목 JSON에는 `from`(내 device_id, 소문자 UUID), `exp`, `ke`, `n`, `ct` **다섯 개만** 쓴다(다른 키는 규칙이 거부한다). 숫자는 JSON 숫자다(문자열 아님). 쓰기 전에 6.9.8로 소형 사용량을 센다.
- **수신**(받는 쪽, 항목마다 이 순서):
  1. 모양 검사: 항목 값이 JSON 객체가 아니거나(문자열·숫자·배열 등 **비객체 값 포함**) `from`(UUID 문자열)·`exp`(숫자)·`ke`(정수)·`n`(16자)·`ct`(문자열)가 아니면 **삭제하고 끝**(처리·실패 횟수 모두 세지 않음).
  2. `exp < server_now` 이면 **처리 없이 삭제**.
  3. `from`이 내가 등록한 기기가 아니면 삭제하고 끝.
  4. `ke`가 그 기기에 대해 내가 가진 `key_epoch`와 다르면 폐기(삭제, 실패 횟수는 세지 않음, 6.7).
  5. 복호화(`K_ctl(from -> 나)`, AAD `from || 나 || exp || ke`). **실패(태그 불일치)하면 폐기·삭제하고 "연속 실패" 횟수를 1 올린다.** 같은 기기에서 **3회 연속 실패**하면 `ERR_RELAY_KEY_MISSING`(4006)을 그 기기에 대해 알리고(화면: 다시 페어링 안내) 중계 처리는 계속하되 성공하면 횟수를 0으로 되돌린다.
  6. 프레임 파싱: 헤더 `sender_id`가 `from`과 같아야 하고, 본문이 해당 유형으로 해석돼야 한다. 6.6에서 중계 불가인 유형(전화·페이지 이어하기·화면·사진·`PAIR_*`·`RELAY_KEY`)이면 **처리하지 않고 삭제**. `PING`·`PONG`은 중계에서 쓰지 않으므로 받으면 **처리 없이 삭제**한다(답하지도 않는다, 6.9.9). 응답 비트(0b010)가 켜진 소형 프레임은 **허용**한다(중계 허용 유형이면 비트와 관계없이 처리).
  7. **재전송 방지**: 기기별로 영속 저장한 마지막 `(ke, request_id)`보다 사전식으로 **큰 것만** 처리한다(`core/src/relay.rs`의 `relay_is_fresh`). 같거나 작으면 폐기·삭제. 처리하기로 한 순간 **먼저 새 값을 저장한 뒤** 처리한다(처리 중 종료돼도 다시 처리하지 않게).
  8. 유형별 처리(DEVICE_INFO는 6.9.9).
  9. **항목 즉시 삭제**(`DELETE`). 삭제가 네트워크로 실패하면 로컬 삭제 대기 목록에 넣고 5초 시작·최대 5분 백오프로 재시도(11.3). 항목은 키 순서(푸시 키는 시간순)대로 처리한다.
- 같은 계정의 기기가 둘 이상이면 inbox는 **수신 기기 id별로 분리**돼 있어 다른 기기의 항목을 읽지 않는다. 받는 기기만 자기 inbox를 listen한다.

#### 6.9.8 사용량 카운터 (소형)
- 센 단위: 소형 프레임 1건을 **POST한 순간**(성공 응답을 받은 뒤)마다 `msg_count` +1, `bytes` + POST한 JSON 본문의 바이트 길이. 보내는 쪽이 센다(받는 쪽은 세지 않는다. DEVICE_INFO·ERROR 응답 포함, presence·사용량·삭제 요청은 세지 않는다).
- **보내기 전 검사**: `DB 값(마지막으로 읽은 합계) + 아직 반영하지 않은 로컬 증가분 + 이번 1건`이 `msg_count` 30,000 또는 `bytes` 100,000,000을 **넘으면** 보내지 않고 `ERR_RELAY_QUOTA`(`scope=small`, `remaining_bytes`는 6.5 규칙, `reset_at` = 다음 달 1일 00:00 KST)로 처리한다. 월 키 `usage/{yyyy-mm}`는 **KST 서버 시각 기준**이며 6.5 "월 키는 앞으로만"을 따른다. **서버 오프셋을 알기 전에는 월을 확정하지 않는다**(사용량 반영 보류). 저장된 월이 서버 시각의 월 + 1보다 크면(기기 시계 오류로 굳은 경우) **서버 월로 되돌리고** 한도 도달 상태(`quota_stopped`)를 해제한다.
- **반영**: 로컬에 쌓은 증가분을 `USAGE_FLUSH`(30초마다 증가분이 있을 때, 또는 5,000,000바이트 쌓이면, 세션이 모두 끝날 때, 앱 종료 때) 한 번의 ETag 조건부 쓰기로 올린다: GET(ETag) -> `새 값 = DB 값 + 증가분` -> `PUT if-match`. 규칙 한도(`msg_count` <= 33,000, `bytes` <= 110,000,000, 1회 증가 `msg_count` <= 30,000, `bytes` <= 100,000,000, 값은 0 이상)를 넘는 증가분은 나눠서 올리고(`lb_core::usage::split_increments`), 새 값이 규칙 상한을 넘으면 쓰지 않고 한도 도달로 본다. 쓰기가 `permission_denied`이면 6.9.4 표대로 한도 도달이다. 사용량 GET·PUT이 연결 실패·5xx·429로 실패하면 `BACKOFF`로 늘려 다시 한다(30초마다 반복하지 않는다). 오프라인에서 센 증가분은 영속 저장하고 다음 접속 때 올린다. 기기별 참고 노드(`usage/{월}/devices/{id}/msg_count`)는 이번 단계에서 쓰지 않는다(참고용, 규칙은 허용).
- **한도 도달 동작**: 소형 한도에 닿으면 해당 월 동안 **중계 세션을 모두 멈춘다**(presence `online:false` 1회, 스트림 닫기, 새 전송 거부). 화면에는 "월 사용량 한도로 인터넷 연결이 멈췄어요(다음 달 1일 한국 시간 초기화)"를 보이고 이번 달 사용량 `N/30,000건, X/100 MB`를 함께 보인다. **다음 달이 되면(서버 시각, 월 키가 앞으로 감) 자동으로 다시 시작한다.** 직접 연결은 영향이 없다.
- Firebase 콘솔의 값이 최종 기준이다(6.5). 앱 카운트는 근사다.

#### 6.9.9 DEVICE_INFO 교환과 "중계 연결됨"
- **중계 "연결됨"** = 그 기기의 presence가 신선하고(6.9.6) **상대의 DEVICE_INFO를 이 세션에서 유효하게 받았다**(내 DEVICE_INFO도 보냈다). 협상(8장)은 직접 연결과 같다(proto 범위가 겹치지 않으면 `ERR_VERSION_UNSUPPORTED` 안내).
- DEVICE_INFO는 **일반 프레임과 같은 inbox 경로**로 보낸다(제어 프레임, 응답 비트 없음, `relay_enabled:true`, `features`는 지금은 빈 배열, `session_nonce` 새 16바이트). 내용 검증: `DeviceInfo::validate(sender_id)`(device_id = 헤더 sender_id = inbox `from`).
- **언제 보내나**: ① 세션이 시작되고 상대 presence가 신선하다고 확인된 직후, ② 상대 presence가 오프라인 -> 온라인으로 바뀔 때, ③ 연결된 동안 `INFO_REFRESH`(30분)마다, ④ 상대 DEVICE_INFO를 아직 못 받았는데 마지막 전송 후 **30초 -> 60초 -> 2분 -> 5분(상한)** 순서로 지났을 때 재전송(받으면 처음부터; 첫 재전송은 30초이며 60초로 건너뛰지 않는다). **세션을 넘는 기억(X3)**: 5분(`INFO_RECENT`) 이내에 이 기기와 DEVICE_INFO를 교환했다(서로 주고받음)고 메모리에 기억하면, 직접 연결이 짧게 끊겼다 이어져 세션이 다시 시작되는 경우에도 ①의 즉시 전송을 하지 않는다(기억 시각부터 `INFO_REFRESH`/재전송 간격을 이어서 센다). 상대 presence의 오프라인 -> 온라인 전환 감지(`reset_episode`)는 **이미 받은 상대 DEVICE_INFO 시각(`info_rx_at`)을 지우지 않는다**(오프라인이었던 동안에만 `연결됨`을 해제하고, 온라인으로 돌아오면 아직 유효한 INFO를 근거로 곧바로 연결됨을 유지하되 내 INFO는 재전송 규칙을 따른다).
- **답하는 규칙**(루프 방지): DEVICE_INFO를 받으면 **내가 마지막으로 보낸 DEVICE_INFO가 20초보다 오래됐을 때만** 내 DEVICE_INFO를 한 번 보낸다(답장 최소 간격 20초). 동시에 보낸 쌍은 서로 한 번씩만 오가고 끝난다. 받은 DEVICE_INFO가 호환(proto 범위가 겹침)이면 이전의 "버전 안 맞음" 표시를 해제한다.
- **keepalive**: 중계 중에는 **PING도 PONG도 보내지 않고 답하지도 않는다**(X2; 소형 건수·바이트가 곧 비용이다). 살아 있음은 presence(60초, 건수에 안 센다)와 위 DEVICE_INFO 재교환으로만 확인한다. 상대가 보낸 PING·PONG이 inbox에 오면 처리 없이 삭제한다(이전 초안의 "PONG 답장"은 폐지). (건수 어림: 30분마다 양쪽 1건씩 = 한 달 약 2,900건으로 30,000건 한도의 약 10%.)
- **연결됨 해제**: 상대 presence가 신선하지 않게 되면(6.9.6) 즉시 "상대 꺼짐"으로 바꾸고, 다시 신선해지면 DEVICE_INFO를 새로 교환한다. 상대 DEVICE_INFO를 받은 뒤 `INFO_REFRESH`의 2배(60분)가 지나도 새로 못 받으면 "찾는 중"으로 되돌린다.

#### 6.9.10 직접 <-> 중계 전환 규칙
- 기본은 **같은 Wi-Fi 직접 연결(`lb/1`)**이다. 중계를 항상 병행하지 않는다.
- **시작 조건**(기기별): 중계가 설정·로그인돼 있고, 사용자가 중계를 끄지 않았고(설정 스위치, 기본값: 설정 완료 시 켜짐), 그 기기의 RELAY_KEY가 있고, 한도에 안 걸렸고, **직접 연결이 성립하지 않은 채 `SEARCH_BEFORE_RELAY`(15초)가 지났을 때** 그 기기에 대한 중계 세션을 시작한다. 직접이 성립해 있는 동안에는 15초 시계를 0으로 유지한다(직접이 끊긴 순간부터 다시 센다).
- 세션이 있는 동안에도 **직접 연결 시도(mDNS 탐색·재연결)는 계속한다.** 직접이 성립(DEVICE_INFO 교환 완료)하면 그 기기의 중계 세션을 정리하고(그 기기용 상태·재전송 대기 삭제) 화면 상태를 직접으로 바꾼다. 세션이 하나도 남지 않으면 presence를 `online:false`로 쓰고 스트림을 닫는다. 직접이 다시 끊기면 15초 규칙부터 다시 센다.
- 상시 연결 자체를 끈 경우(직접 탐색도 안 함)에는 중계 세션도 시작하지 않는다. 앱 종료 때는 모든 세션을 정리한다.
- **화면 경로 표시**: "같은 Wi-Fi로 연결됨" / "인터넷으로 연결됨(느릴 수 있어요)". 중계 중인데 상대가 안 보이면 "상대 기기가 꺼져 있거나 앱이 닫혀 있어요". 설정에서 중계를 끄면 "항상 직접만" 상태다.

#### 6.9.11 상태 용어 (노트북 화면, 폰도 같은 뜻으로)
`연결됨 · 같은 Wi-Fi로` / `연결됨 · 인터넷으로(느릴 수 있어요)` / `인터넷으로 연결하는 중`(🟡, 폰과 같은 말) / `상대 기기가 꺼져 있거나 앱이 닫혀 있어요` / `인터넷으로 보내기에 다시 로그인해 주세요`(6.2) / `월 사용량 한도로 인터넷 연결이 멈췄어요(다음 달 1일 한국 시간 초기화)` / `다시 폰 연결(페어링)이 필요해요`(`ERR_RELAY_KEY_MISSING`) / `인터넷 연결을 확인해 주세요`(연속 실패가 약 90초 이어지면 `연결 안 됨 · 인터넷에 연결되지 않았어요`, 서버 5xx만이면 `서버가 응답하지 않아요`). 이유는 한 줄로, 영문 코드는 화면에 쓰지 않는다.

#### 6.9.12 오류 코드 대응
| 상황 | 코드 |
|---|---|
| 로그인·Firebase 연결 실패 | `ERR_RELAY_UNAVAILABLE`(4004) |
| 소형 월 한도(보내기 전 검사·규칙 상한 거부) | `ERR_RELAY_QUOTA`(4002, `details.scope="small"`) |
| RELAY_KEY 없음 또는 복호화 3연속 실패 | `ERR_RELAY_KEY_MISSING`(4006) |
| 6.6에서 중계 불가인 기능을 중계로 보내려 함 | `ERR_ROUTE_NOT_ALLOWED`(4001) |
| 상대 presence가 오프라인인데 보내려 함 | `ERR_PEER_OFFLINE`(4005) |
| 중계 접근 거부로 상대가 해제한 것으로 보임 | `ERR_PEER_REVOKED`(4007)는 이번 단계에서 판정 근거가 없어 쓰지 않는다 |

#### 6.9.13 모의 서버(`relay_mock`)와 상호운용 시험
Firebase에 접속할 수 없는 환경에서 클라이언트를 시험하도록 노트북 쪽 저장소가 **모의 서버**를 제공한다. 폰 쪽 상호운용 시험(Kotlin <-> Rust)이 이 바이너리를 띄워서 쓴다.
- **빌드·실행**(저장소 루트에서): `cargo run --manifest-path desktop/Cargo.toml -p lb-net --features relay-mock --example relay_mock -- --email EMAIL --password PASSWORD --api-key KEY --uid UID [--port 0] [--keepalive-ms 30000] [--token-ttl-secs 3600] [--legacy-errors]`. `--email/--password/--api-key/--uid`는 필수(모두 임의 문자열, 모의 서버가 그 값을 정답으로 삼는다). `--port 0`은 빈 포트.
- **출력 계약**: 시작하면 **stdout 첫 줄**이 정확히 `LISTEN <포트>`(10진수)이고 곧바로 flush한다. 그 뒤 stdout에는 아무것도 쓰지 않는다(진단은 stderr, 비밀 값 없음). 프로세스는 stdin이 닫히거나 `POST /__mock/quit`을 받거나 종료 신호를 받으면 끝난다.
- **주소**: 평문 HTTP `http://127.0.0.1:<포트>`. **하나의 주소가 세 서비스를 겸한다**: Identity Toolkit(`POST /v1/accounts:signInWithPassword?key=`), Secure Token(`POST /v1/token?key=`), Realtime Database(`/v1/....json`). 폰 클라이언트는 `identity_base`, `securetoken_base`, `db_url`을 시험 때 이 주소로 바꿀 수 있게(설정 주입) 만들고, **제품 기본값은 6.9.2·6.1의 https 주소**다. 제품 빌드에서는 `http://` 주소를 거부하는 것이 안전하다.
- **모의하는 것**: ① 로그인(맞는 이메일·비밀번호·API 키면 `idToken`·`refreshToken`·`expiresIn` 발급, 비밀번호가 틀리면 `INVALID_LOGIN_CREDENTIALS`(`--legacy-errors`이면 `INVALID_PASSWORD`), 모르는 이메일이면 `EMAIL_NOT_FOUND`, API 키가 틀리면 400 `API key not valid. Please pass a valid API key.`), ② 토큰 갱신, ③ DB 요청의 `?auth=` 검증(형식 오류 401 `Could not parse auth token.`, 만료 401 `Auth token is expired`, UID가 다르면 규칙 거부), ④ PUT/PATCH/POST/DELETE/GET, `?print=silent`, `{".sv":"timestamp"}`(서버 시각 ms), 푸시 키(`-` + 19자, 시간순), `X-Firebase-ETag`/`if-match`(412), ⑤ **규칙 흉내**: UID 일치, `devices/{uuid}/presence`·`inbox/{key}`·`usage/{월}/small` 형태·길이·범위·1회 증가 상한·월 키 ±1(`firebase/database.rules.json`의 값과 같고 시험이 대조한다), 그 밖의 경로는 모두 거부(401 `Permission denied`), ⑥ SSE(`Accept: text/event-stream`): 첫 `put` path `/`, 이후 `put`/`patch`, `keep-alive`(`--keepalive-ms` 주기), 토큰 만료 시 `auth_revoked` 후 종료, 읽기 권한 없으면 `cancel`.
- **시험 제어용 엔드포인트**(`/__mock/*`, 인증 없음, 127.0.0.1에서만): `POST /__mock/advance?ms=N`(서버 시계를 N ms 앞으로), `POST /__mock/revoke`(발급된 모든 토큰·갱신 토큰을 무효화 + 비밀번호를 바꾼 것처럼 로그인도 거부하려면 `?password=NEW`), `POST /__mock/drop_streams`(열린 SSE 연결을 모두 끊음), `GET /__mock/dump`(DB 전체 JSON), `POST /__mock/put?path=/v1/...`(본문 JSON을 규칙 검사 없이 DB에 직접 씀), `POST /__mock/quit`.
- 모의 서버가 실제 Firebase와 **다른 점**(시험이 통과해도 운영에서 확인해야 하는 것): 에러 본문 문구, SSE의 정확한 keep-alive 주기·307 리디렉션·청크 분할, 규칙 평가 전체(검증 규칙은 위 형태만), 대역폭·저장 용량 한도, 동시성 지연.

#### 6.9.14 확인 상태
이 절은 모의 서버 시험으로만 확인했다. **실제 Firebase(운영 DB·실제 Identity Toolkit)와의 동작, 규칙의 에뮬레이터 시험(`firebase/tests`, java·firebase-tools 필요) 결과는 이 단계에서 확인하지 못했다.** 첫 실제 시험 때 확인할 것: ① 로그인 오류 문자열(`INVALID_LOGIN_CREDENTIALS` 등), ② PUT 응답에 서버 시각이 숫자로 오는지, ③ 401 본문 문구, ④ SSE 307·keep-alive 주기, ⑤ ETag 조건부 쓰기의 412, ⑥ 규칙이 `POST inbox.json`을 허용하는지(자식 `.write` 규칙으로 부모 POST가 되는지 규칙 에뮬레이터로 확인 권장).

#### 6.9.15 공통 문구와 화면 규칙 (수정 4차, 노트북·폰 같은 말)
- **이메일 칸 설명**: "Firebase 콘솔에서 직접 만든 계정이에요(구글 계정이 아니에요)."
- **비밀번호를 저장하는 곳**: 노트북 "이 컴퓨터의 보안 저장소(Windows 자격 증명/맥 키체인)", 폰 "이 폰의 보안 저장소".
- **한도 문구**: "이 앱이 정한 이번 달 인터넷 사용 한도예요. 같은 Wi-Fi 직접 연결은 계속 돼요. 다음 달 1일(한국 시간)에 다시 시작해요." 사용량은 건수와 MB를 함께 보인다(예: `1,234 / 30,000건 · 5.2 / 100 MB`).
- **재로그인 안내**(비밀번호가 바뀌어 "다시 로그인" 상태일 때): "바뀐 비밀번호를 넣고 [확인하고 저장]을 눌러 주세요". 이때 비밀번호 칸은 "저장돼 있어요"가 아니라 이 안내를 보이고, 스위치 표시도 "켜짐"이 아니라 "로그인이 필요해요"로 한다. 버튼 이름은 **[확인하고 저장]**(이전 이름 [로그인 확인] 폐지).
- **성공 뒤**: "저장했어요. 이제 {폰/노트북}에서도 같은 이메일·비밀번호·키로 한 번 해 주세요"(반대편 기기 이름을 넣는다).
- **쉬운 말**: 화면에서 `페어링`은 "폰 연결 등록", `UID`는 "Firebase 규칙에 넣은 계정", `Keystore`는 "이 폰의 보안 저장소"로 쓴다. 로그인이 꺼져 있다는 안내는 실제 콘솔 메뉴 이름 `Authentication`을 쓴다. 삭제 버튼 이름은 **[저장된 접속 정보 지우기]**로 통일한다.
- **맥(키체인)**: 보안 저장소 읽기 실패는 "없음"과 구분한다("키체인에서 비밀번호를 읽지 못했어요(팝업이 뜨면 [항상 허용])" + [다시 읽기]). 저장이 3초 넘게 걸리면 "맥에서는 키체인 암호 창이 뜰 수 있어요". 중계로는 연결 중인데 같은 Wi-Fi 직접 연결이 계속(예: 5분) 안 되면 한 줄 힌트: "같은 Wi-Fi 직접 연결이 계속 안 돼요. 맥의 로컬 네트워크 허용/방화벽을 확인해 보세요".
- **프록시**: 노트북(ureq)은 환경 변수 `ALL_PROXY`·`HTTPS_PROXY`·`HTTP_PROXY`(대소문자 모두)와 `NO_PROXY`를 읽는다. 운영체제 시스템 프록시 설정은 읽지 않을 수 있다(실기기 확인 못 함).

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
| 3011 | ERR_INCONSISTENT_OFFER | size/chunk_count/chunk_size/total_size 불일치, chunk_size=0 등 (`rel_path`와 `name` 불일치 포함). **폴더 파트 일관성 위반도 같은 코드를 쓴다**: `part >= part_count`, 같은 `folder_id`의 파트끼리 `folder` 값 불일치, 같은 `part` 번호 중복, 파트 합계가 `total_files`와 다름, `dirs`가 빈 폴더 정의 위반(5.8) | 아니오 | 전송 거절 |
| 3012 | ERR_FOLDER_LIMIT | 폴더 전송 한도 초과: 깊이·`rel_path` 길이(받은 원문, 정규화·치환·`(2)` 접미 뒤 최종 경로, **받는 쪽의 실제 저장 경로가 OS 한계 초과**인 경우 모두)·파일 수·빈 폴더 수·중계 파트 수(5.8) | 아니오 | 전송 거절, 안내 |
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
5. 받은 URL은 http/https만(그 밖의 스킴·4 KiB 초과·제어문자·공백·사용자정보 포함은 거부). **신뢰 목록에 있는 도메인은 바로 열고, 처음 보는 도메인은 사용자 확인 후 연다**(확정, 10차 결정 2, 2.5). 신뢰 목록은 받는 기기 로컬 전용이며 동기화하지 않는다.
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
- 폴더 구조: `rel_path`·`dirs`·폴더 이름(파일 이름과 같은 취급, 초안 4)
- Wi-Fi 이름(SSID)·BSSID·IP·MAC 주소(연결 품질 기록과 DEVICE_STATUS에도 넣지 않음, 12.1, 14.2)
- 설정 동기화의 값 전부(특히 알림 앱 목록·패키지 이름 `notif.packages.*`)와 **앱 패키지명이 들어가는 키 이름**(`notif.rule.<패키지>`): 로그에는 키의 **접두 두 마디**(`notif.rule`)와 개수만 남기고 패키지 부분은 `<앱>`으로 가린다(13장). 고정 키 이름(`feature.file.enabled` 등)은 그대로 남겨도 된다
- 민감 알림 "차단됨"의 내용(개수만 기록)

남겨도 되는 것: 메시지 유형 번호, 오류 코드, 크기, 청크 번호, 전송 ID, 기기 ID 앞 8자, 경로 종류(직접/중계), 시각, **`DEVICE_STATUS`의 배터리 %(5%p 단위로 뭉갠 값)·충전 여부·네트워크 종류·Wi-Fi 신호 단계(14.2, 기기 ID 앞 8자와 함께만)**.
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

- 판별 방법: ① 앱 패키지명 목록(은행·금융·메신저). 기본 목록은 앱에 내장. **인증번호 패턴(②)은 항상 차단이며 끌 수 없다.** **은행 앱 목록은 폰에서 직접만 편집(제거 포함)** 할 수 있고, 노트북에서 보낸 설정 동기화로는 추가만 되며 제거·완화는 거절된다(13.2·13.5). ② 문자열 패턴(예: "인증번호", "verification code", "OTP", 4~8자리 숫자와 인증 단어의 조합 등) ③ 알림 채널/카테고리 정보 **[검증 필요: Android 알림 카테고리로 구분 가능한 범위]**.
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
| 연결됨 - 인터넷 중계 | 직접 연결은 없고 중계로 통신 가능(presence 온라인 + 키 있음 + 한도 안) | 파란 점, "인터넷으로 연결됨". 이번 달 사용량 `x/9GB, N일 뒤 초기화(한국 시간)` 함께 표시 |
| 찾는 중 | 앱이 켜졌고 아직 직접 연결도 없고 중계 presence도 확인되지 않음(최대 약 15초, 초기값) | 회전 아이콘 |
| 상대 꺼짐 | 직접 연결이 없고 중계 presence가 오프라인이거나 최근 `last_seen`이 임계(6.9.1 `PRESENCE_FRESH_MAX`, 150초)를 넘음 | 회색 점, "상대 기기가 꺼져 있거나 앱이 닫혀 있어요" |
| 인증 실패 | TLS 지문 불일치(`ERR_AUTH_FAILED`), 해제됨(`ERR_NOT_PAIRED`/`4007`), **상대가 우리 인증서를 TLS 경고로 거절**(핸드셰이크가 `unknown_ca`·`bad_certificate`·`certificate_required` 경고로 끝남: 상대가 우리를 지운 것으로 본다) | 빨간 점, "다시 폰 연결이 필요해요" / "상대가 연결을 해제했어요. 다시 등록이 필요해요" |
| 공유기 격리 의심 | 같은 Wi-Fi로 보이는데(**같은 서브넷으로 보임** — 내 서브넷과 상대의 `DEVICE_STATUS.lan_hint`(14.2)가 같음. **SSID는 상대에게 보내지 않으므로 판단 근거가 아니다**, 힌트일 뿐 —, 중계로는 상대 online) 30초 동안 mDNS 응답도 없고 저장된 IP로의 직접 연결도 실패 | 노란 점, 안내 문구 **[검증 필요]**(오탐 가능) |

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

## 12. 연결 품질 관리 (초안 4 추가)

### 12.1 목적과 원칙
- 목적: 전송 속도, 연결 안정성(끊김 횟수·재연결 시간), 오류율을 **기기 안에** 기록해 (a) 직접/중계 경로 선택의 보조 판단(12.4)과 (b) 새 전송의 청크 크기 선택(12.5)에 쓴다. 사용자는 기기 상세의 '연결 품질 보기'에서 "최근 연결 상태"를 볼 수 있다(대시보드 첫 화면에는 넣지 않는다, 기획서 A.1·A.3).
- **개인정보 최소(필수 원칙)**
  1. 기록하는 것은 **숫자·열거값·시각·상대 기기 ID**뿐이다.
  2. **기록하지 않는 것**: 파일·폴더 이름과 경로, 확장자·MIME, 파일 내용·해시, 전송 개수에서 유추되는 내용, Wi-Fi 이름(SSID)·BSSID·IP 주소·MAC 주소, 위치, 알림·클립보드·문자·URL·전화번호, 상대 기기 이름(상대는 `device_id`로만 가리킨다), 전송 기록의 `transfer_id`(전송 기록 표와 연결되지 않게 한다).
  3. **외부 전송 없음**: Firebase·분석 도구·크래시 보고·상대 기기 어디에도 보내지 않는다(DEVICE_STATUS에도 넣지 않는다, 14.2). 앱의 '로그 내보내기'(10.2)에는 **기본으로 포함하지 않고**, 사용자가 켜면 집계값(15.2의 `link_daily`)만 포함한다.
  4. **사용자 통제**: 기기 상세 > '연결 품질 보기' 안의 '연결 품질 기록' 켜기/끄기(설정 키 `link_quality.enabled`, 기기별 `scope=local`, 13.2), 설정 > 개인정보 > '기록 지우기'의 삭제(15.3, 기획서 A.7). 끄면 새 기록을 만들지 않고 12.4·12.5는 기본값으로만 동작한다. 자동 보관 기한(12.6)이 지나면 지운다.
  5. 이 기능은 확인 창 없이 기본 켜짐으로 두되(로컬 전용·이름 없음), **첫 실행 화면에는 넣지 않고** 처음 기록이 만들어지는 때(첫 전송이 끝난 직후) 한 줄 안내 카드("연결 품질을 이 기기 안에만 기록해요. 끌 수 있어요", [확인][끄기])로 알린다. 설정은 기기 상세 '연결 품질 보기'에서 바꾼다(기획서 A.4·A.7)(초기값, 미확정 항목).

### 12.2 지표 정의
| 지표 | 정의 | 어디서 | 단위 |
|---|---|---|---|
| 세션 | 한 상대와의 연결 하나(직접 `lb/1` 연결 성립 ~ 종료, 또는 중계 presence 온라인 구간). 경로(직접/중계)별로 센다 | 연결 상태기계(11.1) | 시작·종료 시각 ms |
| 끊김 횟수 | 세션이 **상대·네트워크 문제로** 끝난 횟수. **14.3의 '제외 사유 목록'**(BYE `reason`이 `user_quit`·`bg_off`·`shutdown`·`mode_changed`·`unpair`, 로컬 절전, 내 네트워크 없음, 내 앱 종료)에 해당하면 세지 않는다(`end_reason`으로 구분). 12.4의 '불안정' 판정에도 이 횟수만 쓴다. BYE에 `reason`이 없거나 모르는 값이면 세는 쪽이다 | | 횟수 |
| 종료 이유 `end_reason` | `bye`, `timeout`(PING/읽기 시간 초과), `reset`(TCP/TLS 오류), `auth`(인증 실패), `network_change`(내 쪽 Wi-Fi 변경), `local_sleep`, `app_exit`, `other` | | 열거값 |
| 재연결 시간 | 한 세션이 끝난 시각부터 같은 상대와의 **다음 세션(어느 경로든)**이 성립하기까지. 24시간을 넘으면 기록하지 않음(오프라인으로 간주) | | ms |
| RTT | PING→PONG 왕복의 중앙값(세션당 1개, 직접만) | 2.2 PING | ms |
| 전송 속도 | 한 전송의 `전송된 바이트 / 활성 시간`. 활성 시간은 일시정지·끊김 구간을 뺀 시간. **4 MiB 이상 전송만 속도 통계에 반영**(작은 전송은 시작 지연이 지배) | 5장 | 바이트/초 |
| 오류율 | `(재전송 청크 수 + 무결성 오류 수 + 타임아웃 수) / max(1, 보낸 청크 수)`. 재전송 = `CHUNK_ACK ok:false`, 무결성 오류 = 3003, 타임아웃 = 1010 | 5.3, 7장 | 비율(0~1) |
| 전송 중 끊김 | 한 전송이 진행되는 동안 연결이 끊긴 횟수 | 5.6 | 횟수 |

### 12.3 저장
표 구조는 15.2 `link_sessions`, `link_transfer_stats`, `link_daily`. 원시 행은 30일, 일별 집계는 180일 보관(초기값, 12.6). 보내는 쪽과 받는 쪽이 **각자** 자기 관점에서 기록하며 서로 교환하지 않는다.

### 12.4 경로 선택에 쓰는 방식
6.1의 원칙(**같은 Wi-Fi에서 직접이 되면 항상 직접 우선**)은 바꾸지 않는다. 품질 기록은 다음 두 곳에만 쓴다.
1. **직접으로 되돌아가는 시점(히스테리시스)**: 중계 중에 직접 경로가 다시 생기면(6.1, 5.6) 직접 연결이 **연속 30초(초기값) 이상 유지된 뒤** 다음 청크부터 전환한다(연결이 깜빡이는 경로로 왔다 갔다 하는 것을 막음). 이는 6.1의 "전환할 수 있다"의 범위 안이다.
2. **직접 경로 '불안정' 판정과 중계 폴백(선택 기능, 기본 꺼짐)**: 설정 `route.auto_fallback`(기본 **꺼짐**)을 켠 사용자에 한해, 직접 경로가 **불안정**하면(최근 10분 안에 끊김 3회 이상, 또는 최근 10분 재연결 시간 중앙값 20초 초과, 초기값) **새 파일 전송**을 중계로 시작할 수 있다. 조건: 중계 사용 가능(RELAY_KEY 있음, 한도 80% 미만, 파일 2 GB 이하, 6.6 허용 기능). 사용자에게 "같은 Wi-Fi가 불안정해서 인터넷으로 보낼게요"를 보이고 이번 전송만 취소할 수 있다. 직접이 5분(초기값) 연속 안정되면 직접으로 돌아간다. **이것은 6.1의 "항상 직접 우선"과 충돌하는 부분이라 기본값을 꺼짐으로 두고 `docs/OPEN_QUESTIONS_SPEC.md` 1번에 적었다.** 중계는 월 9 GB를 소모하므로 자동으로 켜지 않는다.
- 품질 기록은 **전화·작업 이어하기·화면 공유·사진**처럼 중계가 불가한 기능(6.6)의 경로를 바꾸지 못한다.

### 12.5 청크 크기 조정
- 5.2의 원칙대로 **전송 중에는 청크 크기를 바꾸지 않는다**(재개 쉬움, 5.6). 조정은 **새 FILE_OFFER를 만들 때 `chunk_size`를 고르는 순간**에만 한다.
- 입력: 같은 상대·같은 경로의 최근 **20개 전송**(4 MiB 이상) 통계. 이전 기록이 없거나 기록이 꺼져 있으면 기본값(직접 262,144, 중계 524,288).

| 조건(최근 전송 평균) | 다음 전송의 청크 크기 |
|---|---|
| 오류율 > 2% 또는 전송 중 끊김이 전송당 평균 1회 이상 | **절반**(한 단계 아래: 최소 65,536) |
| 오류율 < 0.1% 이고 끊김 0이고 속도가 최근 5개에서 계속 상승 또는 정체 | **2배**(한 단계 위) |
| 그 외 | 유지 |

- 단계 목록: 65,536 → 131,072 → 262,144 → 524,288. **직접 경로의 상한은 524,288(초기값)**이다(프로토콜 최대 1,048,520은 실측(기획서 X4·부록 D) 전에 자동 조정에서 쓰지 않는다). 중계는 524,288 이하(5.2).
- 받는 쪽의 `chunk_size_max`(DEVICE_INFO)를 넘기지 않는다. 한 번에 한 단계만 바꾸고, 바꾼 뒤 같은 방향 재조정은 **최소 3개 전송이 쌓인 뒤**에 한다(초기값, 흔들림 방지).
- 전송 도중의 **윈도우**(`direct_window`, `relay_window`, 5.2)는 CHUNK_ACK로 조절할 수 있는 기존 규칙을 따른다. 윈도우 조절에 이 기록은 쓰지 않는다.

### 12.6 초기값 요약
| 항목 | 초기값 |
|---|---|
| 속도 통계 반영 최소 크기 | 4 MiB |
| 청크 크기 판단 표본 | 최근 20개 전송, 같은 상대·경로 |
| 오류율 임계 | 줄임 > 2%, 늘림 < 0.1% |
| 불안정 판정 | 10분 안에 끊김 3회 이상 또는 재연결 중앙값 20초 초과 |
| 직접 복귀 안정 시간 | 30초(복귀), 5분(폴백 후 복귀) |
| 원시 행 보관 | 30일, **그리고 `link_sessions`+`link_transfer_stats` 합계 20,000행**(넘으면 오래된 순으로 삭제, 앱 시작과 하루 1회 정리 때 확인) |
| 일별 집계 보관 | 180일(행 수는 상대 8 x 경로 2 x 180일 = 최대 2,880행으로 자연히 제한) |

실측으로 조정한다(기획서 부록 D, 6단계).

---

## 13. 설정 동기화 (초안 4 추가)

### 13.1 원칙
- 한 사용자의 기기들(갤럭시, 맥, Windows)이 **같은 값을 쓰는 게 편한 설정**만 동기화한다. 기기마다 값이 달라야 하는 것, **보안 비밀**, OS가 관리하는 상태는 동기화하지 않는다.
- 동기화는 **페어링된 기기 사이의 직접 연결 또는 중계로** 하며 서버(Firebase)에 설정을 저장하지 않는다(6.7: 중계는 암호화된 소형 메시지로만 지나감). 기기가 하나뿐이면 아무 일도 하지 않는다.
- **보안 관련 설정은 상대가 보낸 값을 받는 기기의 사용자가 확인한 뒤에만 반영**한다(13.5).
- 기능 협상: DEVICE_INFO `features`에 `settings_sync`가 양쪽에 있을 때만 쓴다.

### 13.2 동기화 대상과 제외
키는 `점.구분` 문자열(**128자 이내**, `[A-Za-z0-9._-]`, **대소문자를 구분**)이다. 고정 키 이름은 소문자이고 대문자는 바깥에서 오는 이름(`notif.rule.<앱 패키지>`의 패키지 부분)에만 들어간다. 키 비교는 글자 그대로 하므로 대소문자만 다른 키는 서로 다른 키다. 아래는 **초기 목록**이며 새 키는 8장 규칙(필드 추가)으로 늘린다. 값은 JSON(최대 **16 KiB**: `notif.packages.*` 목록을 담기 위함).

**동기화 한다 (`scope=shared`)**
| 키 | 값 | 분류 |
|---|---|---|
| `feature.<이름>.enabled` (`file`, `clipboard`, `notification`, `sms`, `call`, `screen_view`, `photo_sync`, `page_handoff`) | 불리언. 기능 스위치의 **원하는 상태**. 실제 동작은 `켜짐 AND 그 기기에서 권한 허용`(10.4) | **보안** |
| `notif.rule.<앱 패키지>` | `all` / `app_only` / `block`(앱별 3택, 10.3) | **보안** |
| `notif.packages.messenger` | 사용자가 편집한 메신저 패키지 목록(10.3) | **보안** |
| `notif.packages.bank` | 은행·금융 앱 패키지 목록(10.3). **동기화로는 항목 추가만** 받을 수 있고 **제거(목록 줄이기·삭제 표시 `del`·빈 값)는 받지 않는다**. 목록 편집(제거)은 **그 폰에서 직접만** 한다. 상세는 13.5 | **보안**(추가만) |
| `clipboard.auto_mac_to_phone` | 불리언(맥→폰 자동 전송) | **보안** |
| `file.auto_accept` | 불리언(페어링된 기기 파일 자동 수락, 기획서 부록 A) | **보안** |
| `file.save_conflict` | `rename` / `overwrite` / `skip`(5.4) | **보안**(`overwrite`는 데이터를 지움) |
| `relay.enabled` | 불리언(중계 사용, 6.1의 "중계 끄기") | **보안** |
| `route.auto_fallback` | 불리언(12.4) | **보안** |
| `photo.only_charging` | 불리언(충전 중에만, 11.6) | 일반 |

**동기화 하지 않는다 (`scope=local`, 항상 기기별)**
| 항목 | 이유 |
|---|---|
| 저장 위치·사진 원본 폴더·SAF 트리 URI 같은 **경로** | 기기마다 폴더 구조가 다르고, 경로에 개인 정보(폴더 이름)가 있다 |
| **권한 상태**(알림 접근, SMS, 접근성, 화면 캡처, `NEARBY_WIFI_DEVICES` 등) | OS가 기기별로 관리하며 원격으로 켤 수 없다. 10.4 "해당 기능을 켤 때 그 권한만 요청" 유지 |
| **키·비밀**: 개인키, RELAY_KEY, 파생 키, request_id 카운터, Firebase 토큰, 일회용 코드 | 절대 전송 금지(4.8, 10.1). 설정 동기화 메시지에 이런 키 이름이 오면 `ERR_MALFORMED` |
| **페어링 목록·기기 지문·UNPAIR 상태** | 페어링은 기기 둘 사이에서 직접 해야 한다(4.3). 목록을 동기화하면 한 기기가 뚫릴 때 전체가 뚫린다 |
| 기기 이름(`device.name`), 앱 모드(`app.mode`, 16장), 창 크기·정렬 등 화면 상태 | 기기별 |
| 연결 품질 기록, 전송 기록, 사진 해시 캐시, 보낸 사진 기록, '차단됨 N건' | 기록은 로컬 전용(12.1, 15장) |
| **`history.store_names`**(전송 기록에 파일 이름 저장, 15.2), **`folder.skip_system_files`**(폴더 보낼 때 시스템 파일 제외, 5.8), **`link_quality.enabled`**(연결 품질 기록 켜기/끄기, 12.1) | 셋 다 **`scope=local`**. 앞의 둘은 그 기기 안의 기록·보내기 동작이고 개인정보 성격이라 다른 기기가 원격으로 바꾸지 못하게 한다. 연결 품질 기록은 로컬 전용 기록 자체의 스위치다(12.1). 이 분류는 `docs/OPEN_QUESTIONS_SPEC.md` 22번에서 승인을 받는다 |
| 로그·디버그 설정(`debug.*`), 끊김 알림 시간(`status.alert.*`, 14.3), 포그라운드 서비스 같은 OS 연동 설정 | 기기마다 의미가 다르다 |
| Firebase 프로젝트 설정(6.8), 앱 버전 | 기기별 |

- **알림 차단 정책(사용자 확정 2026-12)**: ① **인증번호(OTP) 패턴 차단은 항상 켜져 있고** 어떤 설정·동기화·확인 창으로도 해제할 수 없다(설정 키로 존재하지 않는다). ② **은행·금융 앱 목록은 폰에서 직접만 편집(제거 포함)** 할 수 있다. 노트북에서 보낸 `notif.packages.bank`는 **추가분만** 반영 후보가 되고(13.5의 확인을 거침), 목록에서 앱을 **제거하거나 `notif.rule.<은행 앱>`을 `all`/`app_only`로 완화하는 값은 `rejected: protected`** 로 거절한다. 은행 앱의 `notif.rule`은 `block`만 받는다.
- **알려지지 않은 키**(내가 모르는 새 키)는 **거절이 아니다**(13.3과 같은 규칙). 키·값 형식(위 문자 집합·길이, JSON, 16 KiB)만 맞으면 **적용하지 않고 보관**하며, 다른 상대에게 전달할 때는 그대로 전달한다(앱 버전이 섞여도 설정이 깨지지 않게). 보안 분류를 모르므로 동작에는 어떤 경우에도 쓰지 않는다. 결과(13.3)는 `rejected`가 아니라 **`info`의 `unknown_key`**로 알리며 화면에 오류로 보이지 않는다. 형식이 틀린 키·값은 `rejected`의 `invalid`다.
- 한 기기가 가진 설정 항목은 **최대 2,000개**, 키 128자, 값 하나 16 KiB. 넘으면 `ERR_MALFORMED`.

### 13.3 메시지
번호 대역 **0x06xx = 설정·기기 상태**를 새로 쓴다(2.1). 모두 제어 채널, 인증된 `lb/1` 연결(DEVICE_INFO 이후)에서만, `features`에 `settings_sync`가 있을 때만 처리한다. 모르는 필드는 무시(1.6).

**SETTINGS_SYNC (0x0601, 양방향)**
| 필드 | 형식 | 설명 |
|---|---|---|
| sync_id | 문자열(UUID) | 이 메시지의 묶음 ID. 결과(SETTINGS_SYNC_RESULT)가 가리킨다 |
| kind | `digest` / `delta` / `request` | 요약(키·버전만) / 값 포함 변경분 / 값 요청 |
| page, pages | 정수 | 한 메시지에 다 안 들어갈 때 나눠 보냄(0부터, `pages`는 전체 쪽수). 한 쪽에 항목 **최대 100개**이고 본문은 64 KiB 안(1.3). 값이 커서 안 들어가면 쪽당 항목을 줄인다(값 하나는 16 KiB + 키라서 한 쪽에 단독으로 항상 들어간다) |
| entries | 배열 | 항목 목록(아래). `request`에서는 `{k}`만 |

`entries[]` 항목
| 필드 | 형식 | 설명 |
|---|---|---|
| k | 문자열 | 설정 키(13.2) |
| rev | 정수(1 이상) | **버전 번호**. 이 기기가 그 키를 고칠 때마다 `max(내가 아는 그 키의 rev) + 1`로 올린다(Lamport식). 같은 편집자의 연속 편집 순서 판정용 |
| ts | 정수(에포크 ms) | **편집한 기기의 시계**로 찍은 편집 시각. 시계 오차 ±60초 규칙(1.6, 13.4)의 입력 |
| dev | 문자열(UUID) | 편집한 기기 ID |
| v | JSON 값 | `digest`에서는 생략. `delta`에서는 필수(삭제면 생략) |
| del | 불리언(선택) | true면 "기본값으로 되돌림"(삭제 표시). 표시는 30일 보관 |

**SETTINGS_SYNC_RESULT (0x0602, 받은 쪽 -> 보낸 쪽)**: `sync_id`, `applied`(문자열 배열: 바로 반영한 키), `pending`(확인 대기로 둔 키), `rejected`(`[{k, reason}]`: 거절된 것. `reason`은 `user`(사용자가 거절)/`invalid`(키·값 형식 오류)/`protected`(10.3 항상 차단 해제 시도)/`limit`(확인 대기 상한, 13.5)), **`info`**(`[{k, reason}]`: 거절이 아닌 알림. `reason`은 `unknown_key` = 모르는 키라 **보관만 하고 적용하지 않음**, 13.2), `conflicts`(`[{k, resolution}]`: `kept_local`/`took_remote`/`needs_user`). 보낸 쪽은 이 결과로 화면에 "상대 기기에서 확인 대기 중" 등을 표시한다. 응답 비트·`in_reply_to`는 쓰지 않는다(`sync_id`로 상관, 2.1.1).

**기기 간 흐름**
1. 연결 직후(DEVICE_INFO 교환 뒤) 양쪽이 `digest`를 보낸다(키·rev·ts·dev, 값 없음). 공유 키가 적으면 한 쪽이다.
2. 받은 쪽은 자기 것과 비교해 (a) 자기가 더 새로우면 `delta`로 값을 보내고 (b) 상대가 더 새로우면 `request`로 값을 요청하고 (c) 같으면 아무것도 안 한다. `request`를 받은 쪽은 `delta`로 답한다. **내가 `request`해서 받은 `delta`도 일반 `delta`와 똑같이 처리한다**: 보안 키이면 자동 반영이 아니라 13.5의 확인 경로를 거친다(요청했다는 이유로 확인이 면제되지 않는다).
3. 로컬에서 설정을 바꾸면 **첫 변경 후 5초(초기값)** 동안 모아서 연결된 상대 모두에게 `delta`를 한 번에 보낸다. **모으는 시간은 5초 이상**으로 하며(13.6의 "같은 상대에게 `delta` 5초에 1번"과 같은 값이라 서로 부딪히지 않는다), 5초 안에 같은 키를 여러 번 바꾸면 마지막 값만 보낸다.
4. **세 기기 이상**이면 각 쌍이 이 과정을 따로 한다. 어느 기기가 받아서 적용한 항목은 **받은 그대로의 (rev, ts, dev)**를 보관하고 다른 기기에도 전달하므로(상대에게 되돌려 보내지는 않음) 결국 같은 값으로 모인다.
5. 이미 처리한 `sync_id`는 무시한다(중복 제거, 10분 기억).

### 13.4 충돌 해결 (시계 오차 ±60초 고려)
한 키를 두 기기가 따로 고쳤을 때(수신 항목 `I`, 내 항목 `L`):
1. **같은 편집자**(`I.dev == L.dev`): `rev`가 큰 쪽이 새것(같은 기기의 시계 안에서 순서가 보장됨).
2. **다른 편집자이고 `|I.ts - L.ts| > 60,000 ms`**: `ts`가 큰 쪽이 새것. 두 기기의 시계 차이가 ±60초 이내라는 전제(1.6)에서 이보다 크게 벌어진 시각 차이는 순서를 믿어도 된다.
3. **다른 편집자이고 `|I.ts - L.ts| <= 60,000 ms`** ("근접 충돌": 어느 쪽이 먼저인지 시계로 알 수 없음):
   - 일반 설정: `rev`가 큰 쪽, `rev`도 같으면 `dev`(UUID 원시 바이트)가 큰 쪽이 이긴다. 두 기기가 같은 답을 내도록 결정적으로 정한다. 진 값은 7일 동안 `settings_pending`에 남겨 사용자에게 "다른 기기에서 거의 동시에 바뀌었어요. 적용된 값: …. 되돌릴까요?"로 한 번 알린다.
   - **보안 설정**: 자동으로 고르지 않는다. 13.5가 **확인 없이 자동 반영해도 되는 방향을 아직 정하지 않았으므로**("더 안전한 변경은 자동"은 미확정, `docs/OPEN_QUESTIONS_SPEC.md` 3·15번) 근접 충돌에서 확인 없이 정해지는 값은 **내 기기에 이미 있는 값이 더 제한적일 때 그 값을 그대로 두는 것**(= 아무것도 바꾸지 않음)뿐이다. 제한적인 순서: 기능 꺼짐 > 켜짐, `block` > `app_only` > `all`, `rename`·`skip` > `overwrite`. **상대 값은 더 제한적이든 더 허용적이든 13.5의 사용자 확인(`settings_pending`)을 거쳐서만** 들어온다. 확인을 거절하면 `rejected`(13.5)로 기록하고 값이 서로 다른 채로 둔다.
4. **삭제(`del`)도 같은 규칙**을 따른다. 삭제가 이긴 항목은 `del` 표시를 30일 보관한다.
5. **시계 어긋남 감지**: 받은 메시지의 `ts`(공통 필드, **1.6**)와 수신 시각의 차이가 60초를 넘으면(전송 지연이 아니라 시계 문제로 보이는 경우) 그 연결에서는 **모든 충돌을 3번(근접 충돌)으로 취급**하고 사용자에게 `ERR_CLOCK_SKEW`(1011) 안내("두 기기의 시계가 1분 넘게 달라요", 부록 D)를 보인다. 항목 `ts`가 비교하는 시점의 내 시각보다 60초 넘게 **미래**이면 **비교에만** 그 시각(= 지금)으로 보정한 값을 쓴다(미래 시각으로 영원히 이기는 것을 막음). **저장하는 값은 보정하지 않고 받은 원본 그대로**다(아래 6번). 위 2·3번에서 쓰는 `ts`는 이 보정을 거친 비교용 값이다.
6. 승자 항목은 (rev, ts, dev) **원본 그대로** 저장한다(변조하지 않음). 로컬에서 다시 편집하면 rev를 올린다(1번).
- 한계: 세 기기가 같은 키를 60초 안팎 간격으로 연달아 고치면 3번의 `rev` 판정이 쌍마다 다르게 나올 수 있다(대소 관계가 이행적이지 않음). 이때 같은 키에서 근접 충돌이 연속 2번 나면 그 키는 **'사용자 선택 필요'**로 표시하고 자동 반영을 멈춘다(초기값) **[검증 필요: 실제로 어긋나는 사례 시험, TV-20]**.

### 13.5 보안 관련 설정의 사용자 확인
- 13.2에서 **보안**으로 분류한 키는 상대에서 온 `delta`를 **자동으로 반영하지 않는다.** 받은 기기는 값을 `settings_pending`에 두고 **이 기기의 사용자**에게 묻는다: "{기기 이름}에서 바꾼 설정 {N}개를 이 기기에도 적용할까요?"(예: "맥에서 바꾼 설정 3개를 폰에도 적용할까요?") + 항목별 변경 전→후 값 요약(예: "알림 전달: 끔 → 켬", 앱 이름은 패키지명 대신 표시 이름). 화면 구성은 기획서 A.6.
- **분류 기준**: 데이터가 더 많이 나가거나(기능 켜짐, 알림 `all`/`app_only`로 완화, 필터 목록에서 앱 제거), 파괴적 동작(`overwrite`), 신뢰 경계를 넓히는 것(자동 수락, 중계 사용). 방향과 관계없이 보안 키의 **모든 변경**은 확인 대상이다(초기값: 더 안전해지는 방향도 확인. "더 안전한 변경은 자동" 옵션은 미확정, OPEN_QUESTIONS_SPEC 3번).
- **기능 켜짐은 권한이 따로 필요**하다(10.4). 확인 후에도 권한이 없으면 스위치는 "켜짐(권한 필요)"으로 표시하고 그 권한만 사용자 동작으로 요청한다(자동 요청 금지). **인증번호 패턴 차단은 항상 켜짐**이고 **은행 앱 목록의 제거는 동기화로 불가**(`rejected: protected`)다: 받은 `notif.packages.bank`에서 내 목록에 있는 앱이 빠져 있거나 `del`이면 그 제거분은 적용하지 않고 `protected`로 답하며, 새로 추가된 앱만 확인 대기(`settings_pending`)에 넣는다. `notif.rule.<은행 앱>`이 `block`이 아닌 값으로 오면 `protected`다. 은행 목록의 제거·`block` 해제는 **폰 앱의 설정 화면에서 직접**(확인 창 1번, 항상 차단 안내 문구 포함)만 할 수 있다. 분류 기준(위)의 "필터 목록에서 앱 제거"는 이 키에는 적용되지 않는다(제거 자체가 거절되므로).
- 사용자가 **허용**: 받은 항목을 (rev, ts, dev) 그대로 저장하고 `applied`로 알림. **거절**: `settings_rejected`에 (k, rev, dev)를 기록하고 `rejected: user`를 보낸다. 같은 (k, rev, dev)는 다시 묻지 않는다. 이후 더 높은 rev가 오면 다시 묻는다. 값이 기기마다 다를 수 있음을 화면에 표시한다.
- **어떤 경로로 오든 같은 확인 경로**: 보안 키의 값은 (a) 일반 `delta`뿐 아니라 (b) 내가 `request`해서 받은 응답 `delta`(13.3), (c) 중계로 지연되어 한꺼번에 늦게 도착한 `delta`, (d) 같은 키를 두 기기가 동시에 보낸 `delta`(13.4 근접 충돌) 모두 `settings_pending`을 거친다. 자동 반영되는 예외는 없다(OPEN_QUESTIONS_SPEC 3번이 정해지기 전). (c)는 도착 시점의 로컬 `rev`와 비교해 **로컬 이상이면 버리고**, 더 높을 때만 확인 대기에 넣는다(지연된 옛 값이 새 값을 덮지 않게).
- **알림 폭주 상한(초기값)**: 거절한 뒤에도 더 높은 `rev`를 계속 보내는 상대(고장·악의)에 대해 ① 같은 (키, 보낸 기기)의 재질문은 **24시간에 1번**이며 그 사이 온 값은 `settings_pending`에 **최신 값 하나로 덮어쓴다**. ② 같은 (키, 보낸 기기)를 **연속 3번 거절**하면 **7일 동안** 그 항목은 묻지 않고 조용히 `rejected: user`로 답하며 설정 화면에 "자꾸 거절한 항목 N건" 한 줄만 보인다. ③ `settings_pending`은 키 기준 **전체 100건**까지이고, 넘는 새 항목은 대기에 넣지 않고 `rejected: limit`으로 답한다. ④ 확인 화면을 **저절로 띄우는 것은 24시간에 1번**이고 그 사이에는 설정 화면의 건수 배지만 갱신한다.
- 확인 대기는 **7일**(초기값) 뒤 자동 폐기. 확인을 받는 화면은 앱이 켜져 있을 때 한 번에 모아서(건마다 팝업 금지).
- 일반 분류 키는 자동 반영하되 변경 내용을 설정 화면의 "최근 동기화된 변경"에 남긴다(값 요약만, 15.2).

### 13.6 경로와 한도
- 직접 경로: 위 흐름 그대로. 중계 경로: 허용하되 **소형 메시지 카운터**(6.5)를 소모하므로 `digest`는 보내지 않고 **로컬 변경이 있을 때의 `delta`만** 보낸다(상대가 오프라인이면 inbox에 `exp` 1시간, 6.3). 연결 직후 digest 교환은 직접 연결에서만 한다. 중계에서 쓸 수 없는 상태면 직접 연결 때 따라잡는다.
- 최소 간격: **보내는 쪽**은 모으는 시간(13.3의 5초, 초기값)이 곧 최소 간격이라 같은 상대에게 `delta` 묶음을 **5초에 1번**만 보낸다(여러 쪽으로 나뉜 한 묶음, 같은 `sync_id`는 1번으로 센다). **받는 쪽**은 같은 상대에게서 `delta` 묶음이 **10초에 3번을 넘으면**(보내는 쪽 5초 + 중계 지연·시계 어긋남 여유) 넘친 묶음을 처리하지 않고 `ERR_RATE_LIMITED`(1008)로 답한다. 중계로 늦게 한꺼번에 도착한 묶음은 순서대로 처리하되 13.5의 확인 대기 상한은 항상 적용한다.
- 전화·작업 이어하기 같은 직접 전용 기능(6.6)의 **스위치 값 자체**는 동기화 대상이다(설정은 기능이 아니다).

---

## 14. 기기 상태와 연결 끊김 알림 (초안 4 추가)

### 14.1 마지막 동기화 시간(기능별)
- 각 기기는 **상대별·기능별**로 "마지막으로 성공한 시각"을 자기 DB(15.2 `feature_last_sync`)에 기록한다. 상대에게 보내지 않는다(양쪽이 각자 알고 있으므로 중복이고, 기록 중복을 피한다).
- 성공 시점의 정의:
| 기능 | 기록 시점 |
|---|---|
| `file` | `TRANSFER_COMPLETE ok:true`를 보내거나 받았을 때(`all_done`) |
| `clipboard` | `CLIPBOARD_UPDATE`를 보내거나 새로(중복 아닌) 받았을 때 |
| `notification` | `NOTIFICATION`을 표시하거나(받는 쪽) 보냈을 때(폰) |
| `sms` | `SMS_LIST`/`SMS_NEW`/`SMS_SEND_RESULT(sent)` 처리 |
| `photo_sync` | 한 FILE_OFFER(`origin=photo_sync`)가 `all_done`일 때 |
| `page_handoff` | `PAGE_HANDOFF_ACK`를 받거나 표시했을 때 |
| `settings` | `SETTINGS_SYNC`의 `delta`를 처리(적용·보류 포함)했거나 `digest`가 같다고 확인했을 때 |
| `call`, `screen_view` | 마지막 통화 알림 처리 / 마지막 화면 공유 종료 시각 |
- 표시: "알림: 3분 전", "파일: 어제 21:40"처럼 **상대 시간**(60초 미만 "방금"). 값이 없으면 "아직 없음". 전체 시계는 그 기기의 시각(±60초 오차 가능, 1.6)이므로 "N분 전" 이하 정밀도로 보이지 않는다.
- 기록에는 **내용이 없다**(시각, 오류 코드만). 15.3의 '기록 삭제'로 지울 수 있다.

### 14.2 DEVICE_STATUS (0x0610, 양방향)
**DEVICE_INFO(2.2)와의 정리**: `DEVICE_INFO`는 연결할 때 **한 번 교환하는 정적 정보**(기기 ID·이름·platform·os_version·app_version·proto 범위·`features`(지원 기능)·`mode`·`relay_enabled`·`max_parallel_transfers`·`chunk_size_max`)다. `DEVICE_STATUS`는 **자주 바뀌는 동적 상태만** 담고 위 필드를 **반복하지 않는다**. `features`는 "할 수 있는 기능", `enabled`는 "지금 켜 둔 기능"이다. 새 필드 이름이 기존 필드와 겹치지 않는다.

| 필드 | 형식 | 설명 |
|---|---|---|
| battery_pct | 정수 0~100 또는 null | 배터리 잔량. 배터리가 없는 기기(데스크톱)는 null |
| charging | 불리언 또는 null | 충전 중 |
| low_power | 불리언(선택) | 절전 모드/배터리 세이버 켜짐(PING 간격이 늘어나는 이유 표시, 2.2) |
| network | `wifi` / `cellular` / `ethernet` / `none` / `unknown` | 이 기기의 현재 네트워크 종류 |
| wifi_level | 정수 0~4 또는 null | Wi-Fi 신호 세기 단계(`network=wifi`일 때) |
| lan_hint | 문자열(소문자 hex 8자, 선택) | 같은 망인지 짐작하는 값: SHA-256(`"LB-LAN-v1"` ‖ 내 IPv4 서브넷 주소 ‖ 접두 길이)의 앞 4바이트. **Wi-Fi 이름(SSID)·IP는 상대에게 보내지 않는다.** 그래서 11.1의 "공유기 격리 의심" 판단 근거는 **서브넷 힌트(내 서브넷의 같은 해시와 이 값이 같은지)뿐**이고 SSID는 근거가 아니다. `192.168.0.x`처럼 흔한 망에서는 서로 다른 집이 같은 값을 가질 수 있어 **힌트일 뿐이며 오탐 가능**하다 **[검증 필요]**. 중계에서는 "중계 첫 전송"(아래)에 보낸 값이 마지막 값이라 오래됐을 수 있다 |
| bg_connection | 불리언 | 이 기기가 '백그라운드 상시 연결'(F11)을 켜 둠 → 상대가 끊김 알림(14.3)을 낼지 판단 |
| enabled | 문자열 배열 | 지금 켜져 있고 **권한도 있어 실제 동작하는** 기능 이름(`features`의 부분집합) |
| needs_permission | 문자열 배열 | 스위치는 켰지만 **OS 권한이 없어** 동작하지 않는 기능 이름. **권한 상태를 상대에게 알리는 정보 표시용**이며 13.2의 "권한 상태는 동기화하지 않음"과 무관하다(상대가 대신 켜 줄 수 없음) |
| want_reply | 불리언(선택) | true면 받은 쪽이 자기 DEVICE_STATUS를 즉시 한 번 보낸다(화면을 열었을 때 최신값 요청) |

- **값 검사(필드 단위)**: `battery_pct`가 0~100 정수·null이 아니거나(범위 밖, 소수, 문자열 등 잘못된 타입), `charging`·`low_power`·`bg_connection`이 불리언·null이 아니거나, `wifi_level`이 0~4 정수·null이 아니거나, `network`가 위 5개 값이 아니면(모르는 값) **그 필드만 무시**한다(이전 값을 유지하고 모르는 `network`는 화면에 `unknown`으로 표시). 형식이 틀린 `lan_hint`, `enabled`·`needs_permission` 안의 모르는 기능 이름도 **그 항목만 무시**한다. **메시지 전체를 거절하지 않고 `ERROR`도 보내지 않으며 오류 코드를 쓰지 않는다**(표시 보조 정보라서 상대를 방해하지 않기 위함). JSON 파싱 오류·중복 키·64 KiB 초과는 1.3·1.6의 일반 규칙(1004)을 따른다.
- 보내는 시점: (a) **직접 연결**에서는 DEVICE_INFO 교환 직후 1회. **중계 경로에는 DEVICE_INFO 교환이 없으므로**(6.7: 중계는 inbox 프레임뿐) 중계에서는 **"중계 첫 전송 시점"에 1회** 보낸다. 정의: 앱을 켠 뒤(또는 페어링·키가 바뀐 뒤) 그 상대에게 **중계로 처음 소형 메시지를 올리기 직전**이며, 그 상대의 `presence`가 온라인일 때만 보낸다. 상대가 `device_status`를 지원하는지는 **마지막 직접 연결의 `DEVICE_INFO.features`**를 기억해 판단하고(15.2 `peers.last_features`), 기억이 없으면 중계로는 보내지 않는다. (b) 값이 바뀔 때(배터리는 **5%p 이상 변화** 또는 충전 상태 변화, 네트워크·`enabled` 변화는 즉시), 같은 상대에게 **30초에 1번**(초기값) 이하, (c) `want_reply`에 대한 응답. 주기적 heartbeat는 없다(연결 확인은 PING, 2.2).
- **중계 경로**: 소형 메시지 카운터(6.5, 월 30,000건)를 소모하므로 **중계 첫 전송 시점 1회와 배터리 저전력(20% 이하로 내려갈 때) 같은 중요한 변화만**, 같은 상대에게 **15분에 1번** 이하(초기값)로 보낸다. `exp`는 1시간(6.3 "그 외 소형 메시지").
  - **월 건수 재계산(최악)**: 한 방향 상한 = 15분에 1번 = 하루 96건, 31일 달 **2,976건**. 기기 3대가 서로 보내면 **6방향**(맥→폰, 폰→맥, 맥→Windows, Windows→맥, 폰→Windows, Windows→폰)이므로 최악 합계 = 6 x 2,976 = **17,856건 = 소형 월 상한 30,000건의 약 59.5%**, **남는 여유는 12,144건(약 40.5%)**이다(알림·클립보드·문자·설정 등 다른 소형 메시지의 몫). 이 최악은 "15분마다 값이 바뀌고 6방향 모두 온라인"일 때뿐이며 평소는 훨씬 낮다(변화가 있을 때만, 상대 presence가 오프라인이면 보내지 않음). 바이트는 건당 약 1 KiB 이하라 최악도 약 18 MB로 100 MB 상한의 약 18%다.
  - **여유를 지키는 규칙(초기값)**: 이번 달 소형 사용량이 **50%(15,000건)를 넘으면** 상태 보내기 간격을 60분으로 늘리고, **80%(24,000건)를 넘으면** 중요한 변화(저전력 진입)를 빼고 중단한다. 수치는 실측 후 조정하며 승인이 필요하다(`docs/OPEN_QUESTIONS_SPEC.md` 20번).
- 중복 수신(같은 값)은 무시한다. 오래된 상태를 현재처럼 보이지 않도록 화면에는 마지막 갱신 시각("5분 전 기준")을 함께 표시한다.
- 개인정보: 배터리·네트워크 종류만 담고 SSID·BSSID·IP·위치는 담지 않는다. 로그에는 10.2의 "남겨도 되는 것"에 실제로 추가한 범위(배터리 5%p 단위·충전 여부·네트워크 종류·Wi-Fi 단계)만, 기기 ID 앞 8자와 함께 남긴다.

### 14.3 연결 끊김 알림 정책 (초기값)
| 항목 | 초기값 | 설명 |
|---|---|---|
| 노트북 → 폰 끊김 알림 | **켜짐**, **10분** | 폰이 직접 연결도 없고 중계 presence도 오프라인(11.1 "상대 꺼짐")인 상태가 **연속 10분** 이어지면 **노트북 시스템 알림** 1회. 문구: "갤럭시와 연결이 10분 넘게 끊겼어요. 폰 앱이 켜져 있는지 확인해 주세요." |
| 폰 → 노트북 끊김 알림 | **꺼짐** (켜면 30분) | 노트북은 닫혀 있는 일이 흔해서 기본 꺼짐 |
| 반복 | 한 번의 끊김당 **알림 1회**. 복구되면 알림 없이 화면 상태만 갱신. 복구와 재끊김이 반복돼도(flapping) 한 끊김으로 본다(아래) | 소음 방지 |
| 설정 범위 | 1~120분, 기기별(`status.alert.*`는 동기화 제외, 13.2) | |
- **제외 사유 목록(2.2·12.2·16.3과 같은 목록, 여기가 정의)**: 아래 중 하나이면 **알림을 내지 않고**, 연결 품질의 **끊김 횟수와 '불안정' 판정(12.2, 12.4)에도 세지 않는다**.
  ① 마지막 연결에서 받은 `BYE.reason`이 **`user_quit`**(앱을 사용자가 종료), **`bg_off`**(상시 연결 끔), **`shutdown`**(기기 종료), **`mode_changed`**(16.3, 앱이 자동으로 다시 연결), **`unpair`**(4.7) 중 하나이거나, 상대가 `DEVICE_STATUS.bg_connection=false`라고 알려 둔 폰(상시 연결을 직접 끈 폰).
  ② **내 쪽** 사정 — 노트북이 절전 중이었음(깨어난 시각부터 시간을 다시 센다, `local_sleep`), 내 네트워크가 없음(`network=none`), 내 앱이 닫혀 있었음(`app_exit`).
  ③ 페어링이 해제된 기기(4.7).
  ④ 사용자가 그 기기의 끊김 알림을 껐을 때(**알림만** 내지 않고 연결 품질 기록에는 센다).
  `BYE.reason`이 없거나 위 목록에 없는 값이면 제외하지 않는다(끊김으로 센다). `BYE.reason` 권장 값은 ①의 5개다(자유 문자열이지만 이 이름을 써야 제외된다).
- **끊김이 깜빡일 때(flapping)**: 10분은 "끊긴 상태가 **처음 시작된** 시각"부터 센다. 중간에 복구됐다가 **5분(초기값) 안에 다시 끊기면 같은 끊김으로 보고 10분 타이머를 처음부터 다시 시작하지 않는다**(복구된 시간도 지난 시간에 포함). 알림은 "첫 끊김 시각 + 10분"이 지난 뒤 **처음으로 끊긴 상태일 때** 1회 낸다. 복구가 **5분 넘게 이어지면** 끊김이 끝난 것으로 보고 타이머와 "알림 냄" 표시를 지운다. 복구와 재끊김이 있었던 끊김이면 알림 끝에 "연결이 끊겼다 이어지기를 반복해요"를 덧붙인다.
- **여러 기기가 함께 끊긴 경우**: ① 한 노트북 앱 안에서 여러 상대의 알림 시각이 **60초(초기값) 안에 겹치면 알림 1개로 합친다**("갤럭시, Windows 노트북과 연결이 10분 넘게 끊겼어요", 이름은 2개까지 쓰고 3개부터 "외 N대"). ② **노트북 두 대가 같은 폰의 끊김을 각자 알리는 것은 정상**이다(알림 상태는 기기끼리 주고받지 않는다. `DEVICE_STATUS`에도 넣지 않음). ③ 내 쪽 네트워크가 끊겨 상대 전부가 한꺼번에 끊긴 것은 위 ②(내 네트워크 없음)로 제외되어 알림이 나지 않는다.
- **중계를 끈 경우**(내 쪽 `relay.enabled=false`이거나 상대가 `DEVICE_INFO.relay_enabled=false`): "직접도 없고 중계 presence도 오프라인"(11.1 "상대 꺼짐")을 확인할 수 없다(밖에 나간 것과 꺼진 것이 구분되지 않음). 그래서 **끊김 알림을 내지 않는다**(오탐 방지, 초기값). 상태줄과 설정에는 "인터넷으로 보내기를 꺼서 끊김 알림을 쓸 수 없어요"로 보인다. 직접 연결만 보고 알리는 방식은 v1에서 만들지 않는다(`docs/OPEN_QUESTIONS_SPEC.md` 19번). 다시 켜면 그 시각부터 시간을 센다.
- 알림 내용에는 기기 이름과 시간만 넣고 어떤 데이터(알림·문자 등)도 넣지 않는다. **클릭하면 앱이 열리고 그 기기의 '폰에서 해볼 것 3가지' 화면**이 뜬다. 노트북 앱 **하단 상태줄**에는 끊김 알림 상태(켜짐·10분 / 꺼짐 / 쓸 수 없음 / 알림 냄)를 보인다(기획서 A.8). macOS/Windows 알림 권한은 앱이 첫 알림 전에 요청한다 **[검증 필요: Tauri 알림 플러그인, 맥 '알림 허용' 창, Windows 포커스 지원]**.
- 조용한 시간(방해 금지 시간대)은 v1 미정(기획서 미확정).

---

## 15. 로컬 저장소 (SQLite) (초안 4 추가)

### 15.1 원칙
1. 각 기기는 앱 전용 폴더에 SQLite 파일 하나(`linkbridge.db`)를 둔다. 안드로이드(Kotlin)와 데스크톱(Rust/Tauri)은 **같은 논리 스키마와 같은 스키마 버전 번호**를 쓴다. 코어 크레이트 `lb-core`는 DB를 만지지 않고(네트워크·파일 입출력 없음, 기획서 부록 C) **순수 규칙**(설정 병합 13.4, 청크 크기 12.5, 폴더 경로 검증 5.8, 마이그레이션 순서 검사)만 제공한다. 라이브러리 선택(안드로이드 Room 또는 직접 SQLite, 데스크톱 `rusqlite` 등)은 구현 단계 결정이다 **[검증 필요]**.
2. **저장하지 않는 것(민감 내용)**: 알림 제목·본문·**알림에 딸린 앱 이름**(알림 내용 기록. 설정의 앱별 규칙에 들어가는 패키지명은 아래 4번 ④의 예외), 클립보드 내용, 문자 본문·번호·이름, 전화번호·연락처 이름, 열린 페이지 URL, 화면 공유 프레임, 파일 **내용**, `RELAY_KEY`·파생 키·**개인키**·Firebase 토큰·일회용 페어링 코드, TLS exporter·nonce 값, SAS 값. 이 항목은 로그(10.2)에 이어 **DB에도 남기지 않는다.**
3. 키류는 OS 보안 저장소에만 둔다(4.2, 4.8). DB에는 **공개키(SPKI)·지문·`key_epoch`**까지만 둔다(공개 정보).
4. **파일·폴더·앱·기기 이름이 들어갈 수 있는 곳은 아래뿐**이며 모두 **로컬 전용**이다. ① `transfers.display_name`(옵션) ② `folder_transfers.saved_root`(받은 폴더의 최종 이름) ③ `photo_hash_cache.path`(파일 경로) ④ `settings`·`settings_pending`·`settings_rejected`의 **키 이름과 값에 들어가는 앱 패키지명**(`notif.rule.<패키지>` 키, `notif.packages.*` 값) ⑤ `peers.name`(기기 이름). ①②③은 '기록 삭제'로 지워진다(②는 폴더 전송이 끝나면 행 자체가 삭제, 15.2). **④는 설정이라 '모든 기록 삭제'에서도 남고**(15.3) 앱별 알림 규칙을 지우거나 앱 초기화를 해야 지워진다. ⑤는 기기 지우기·앱 초기화로 지워진다. 연결 품질 표(12장)에는 이름이 없다.
5. DB 파일은 OS의 앱 샌드박스/사용자 폴더 권한으로 보호한다. 파일 자체를 암호화할지는 미확정(민감 내용을 저장하지 않으므로 필수는 아니라고 봄) **[검증 필요]**. 클라우드·OS 백업에서는 DB를 **제외**하도록 설정한다(1.2: 비밀 묶음과 같은 수준. 복원되어도 1.2의 재페어링 규칙이 안전망).

### 15.2 표 목록
| 표 | 내용 | 비고 |
|---|---|---|
| `schema_meta` | `schema_version`, `created_app_version`, `last_migrated_at`, `relay_max_month`(6.5 월 키 역행 무시용 최대 월) | key-value |
| `settings` | 설정 키 → 값(JSON), `scope`(shared/local), `rev`, `ts`, `dev`, `deleted` | 13장. 비밀 키 이름 저장 금지 |
| `settings_pending` | 확인 대기 항목(키, 값, rev, ts, dev, 보낸 기기, 받은 시각, 만료) | 13.5. 7일 후 삭제 |
| `settings_rejected` | (키, rev, dev) 거절 기록, 거절 시각, **연속 거절 횟수와 조용히 처리하는 기한**(`muted_until`) | 13.5(알림 폭주 상한). 키 이름에 패키지명이 있을 수 있음(15.1 4번) |
| `peers` | 페어링된 기기: `device_id`, 이름, platform, **SPKI 공개키**, **지문**, `key_epoch`, `paired_at`, `status`(active/revoked), `revoked_at`, 보류 UNPAIR(`unpair_id`, 만료), **`last_features`**(마지막 직접 연결의 DEVICE_INFO.features, 14.2 중계 판단용) | **개인키·RELAY_KEY 없음.** 활성 8대 상한(4.7) |
| `peer_replay` | 상대별 마지막 처리 `request_id`(8바이트 BE BLOB), `key_epoch` | 1.2 재전송 방지. uint64라 INTEGER 대신 BLOB(부호 문제 방지) |
| `transfers` | `transfer_id`, `folder_id`, 방향, 상대, 경로(direct/relay), origin, 상태, 파일 수, 전체 크기, 완료 바이트, 오류 코드, 시작·종료 시각, **`display_name`(NULL 가능)** | 대시보드 '최근 전송'과 11.3 이중 수신 방지. `display_name`은 설정 `history.store_names`(기본 켜짐, 초기값, 미확정)일 때만 첫 파일/폴더 이름 하나를 저장하고, 끄면 NULL(화면에는 "파일 N개") |
| `transfer_files` | (`transfer_id`, `file_index`), 크기, 해시(hex), 상태, **재개 비트맵**(BLOB) | 5.6 비트맵, 11.3 완료 기록. **이름 없음** |
| `folder_transfers` | `folder_id`, 방향, 상대, 파트 수·완료 파트, 전체 파일 수, `saved_root`(받는 쪽 최종 폴더 이름), 이름 충돌 집합(접은 경로 해시) | 5.8. 행은 **모든 파트 완료(`all_done`)·폴더 취소·실패 확정·재개 보관 7일 만료(5.5) 중 가장 먼저 오는 때 즉시 삭제**한다(진행·재개 중에만 존재). 그래서 '기록 삭제'(15.3)의 대상이 아니다 |
| `link_sessions`, `link_transfer_stats`, `link_daily` | 12.2 지표 | 이름·IP·SSID 열 없음. **원시 두 표는 합계 20,000행 상한**(넘으면 오래된 순 삭제, 12.6) |
| `feature_last_sync` | (상대, 기능) → `last_ok_at`, `last_attempt_at`, `last_error`(코드) | 14.1 |
| `photo_hash_cache` | (경로, 크기, mtime) → SHA-256 | 5.4, 11.6. **경로에 파일 이름 포함(로컬 전용)** |
| `photo_sent` | (SHA-256, 상대) → 보낸 시각 | 5.4 "보낸 기록". 이름 없음 |
| `notif_blocked` | **정수 1개**(차단됨 건수) | 11.4. 내용·앱 이름·시각 없음 |
| `relay_usage_pending` | 월별 로컬 누적(`down_bytes`, 반환 대기 예약, 소형 건수·바이트) | 6.5 "로컬 누적 후 5 MB/30초 반영". 오프라인 합산 |
| `relay_delete_queue` | 삭제 대기 경로(`transfers/..`, `inbox/..`), 시도 횟수, 다음 시각 | 11.3. 경로엔 UUID만 있고 이름 없음 |
| `dedupe_ids` (선택) | `clip_id`, `notif_id`, `client_msg_id`, `unpair_id`, `sync_id`와 만료 시각 | **ID만**. 내용 없음. 메모리만 써도 됨 |
- 열 이름·자료형의 정확한 DDL은 구현 때 `core/` 쪽 마이그레이션 파일(`0001_init`)로 확정하며, 이 문서는 표의 의미를 정한다. 시간은 에포크 ms, 64비트 크기는 INTEGER(2^63 미만) 또는 TEXT 십진 문자열.

### 15.3 삭제 기능
설정 > 개인정보 > **'기록 지우기'**(확인 창 1회, "되돌릴 수 없어요"). 화면 배치(3버튼 + 더 보기, 앱 초기화는 '위험 구역'으로 분리)와 확인 문구 예시는 기획서 A.7. 아래 표는 **지우는 표의 정의**이고 화면 버튼과의 대응은 기획서 A.7에 있다.
| 버튼 | 지우는 표 | 영향 |
|---|---|---|
| 전송 기록 삭제 | `transfers`, `transfer_files`(완료분만). `folder_transfers`는 대상이 아니다(진행·재개 중에만 존재하고 끝나면 이미 삭제됨, 15.2) | 진행 중·재개 가능 전송은 남김. 이중 수신 방지 기록이 지워지므로 같은 전송이 다시 오면 중복 판정이 안 될 수 있음을 안내 |
| 연결 품질 기록 삭제 | `link_sessions`, `link_transfer_stats`, `link_daily` | 청크 크기·경로 판단이 기본값으로 돌아감 |
| 마지막 동기화 시간 삭제 | `feature_last_sync` | |
| 사진 기록 삭제 | `photo_hash_cache`, `photo_sent` | **같은 사진이 다시 전송될 수 있다**고 안내(5.4) |
| '차단됨 N건' 초기화 | `notif_blocked`=0 | 기존 기능(11.4) |
| **모든 기록 삭제** | 위 전부 | **페어링 목록(`peers`)·설정(`settings`)·`schema_meta`는 남긴다** |
| 앱 초기화(전체 재설정) | 전부 + 키 폐기 + UNPAIR(4.7) | 새 기기로 취급 |
- **실제로 지운다**: `DELETE` 후 `PRAGMA wal_checkpoint(TRUNCATE)`와 `VACUUM`을 수행한다(파일 안에 내용이 남지 않게). `PRAGMA secure_delete` 사용 여부는 성능과 함께 구현 때 확인 **[검증 필요]**. 삭제 결과는 "N개 지웠어요"로 표시(내용은 표시하지 않음).
- **자동 정리(초기값)**: `transfers`는 **최근 500건 또는 90일**(먼저 닿는 쪽), `link_*` 원시 30일·**원시 두 표 합계 20,000행 초과 시 오래된 순 삭제**·일별 180일(12.6), `settings_pending` 7일, `peers.revoked`와 보류 UNPAIR 30일(4.7), `relay_delete_queue`는 성공하면 즉시 삭제. 앱 시작 때와 하루 1회 정리.

### 15.4 스키마 버전과 마이그레이션
1. **버전 표기**: `PRAGMA user_version` = `schema_meta.schema_version` = 정수 N(v1 = 1). 둘이 다르면 **아래 9번의 순서**(백업 보존 → 복구 → 새 DB)를 따른다. 스키마 버전은 **프로토콜 주 버전(8장)·앱 버전과 별개**다.
2. **한 방향(위로만)** 마이그레이션: `000N_이름` 순번 파일을 순서대로 한 번씩 적용한다. 각 단계는 **한 트랜잭션**이며 `user_version`과 `schema_meta.schema_version`을 **같은 트랜잭션에서** 함께 올리고, 실패하면 그 단계는 롤백된다. **번호는 `0001`부터 빠짐없이 연속**이어야 한다. 현재 버전 N에서 앱 지원 버전 M까지 `N+1..M`이 **하나라도 빠져 있으면 아무것도 적용하지 않는다**: 이는 앱 빌드 결함이므로 `lb-core` 순서 검사(TV-22)가 빌드 시험에서 막고, 그래도 실행 중에 발견되면 **DB를 열지도 백업을 만들지도 않고** "앱을 다시 설치하거나 업데이트해 주세요"(내부 오류 9001)만 표시한다(DB는 그대로 둔다).
3. **적용 전 백업**: 마이그레이션이 필요하면 먼저 `linkbridge.db.bak-v{N}`로 파일을 복사한다(스키마 변경 앱 첫 시작 1회). 성공한 뒤 **7일 후 삭제**(초기값). 실패하면 백업을 두고 "기록을 열지 못했어요. 앱을 업데이트하거나 '기록 초기화'를 눌러 주세요"를 표시하고, 페어링 정보를 읽지 못하면 1.2의 재페어링 안내로 이어진다.
4. **더 새 DB를 옛 앱이 만나면**(앱을 낮춘 경우): **쓰지 않고** 열지도 않는다. "앱을 업데이트해 주세요"만 표시한다. 자동 삭제·다운그레이드 변환은 하지 않는다.
5. **덧붙이기 우선**: 새 열·새 표는 기본값을 주고 추가한다. 열 삭제·이름 변경·의미 변경은 **두 번의 배포**로 한다(1: 읽기 중단, 2: 삭제). 설정 값은 JSON이므로 모르는 키는 보존한다(13.2).
6. **손상 처리**: `PRAGMA integrity_check`가 실패하면 파일을 `.corrupt-{시각}`으로 옮겨 **보존**하고, 9번 ③(b)의 백업 복구를 먼저 시도하며, 복구할 백업이 없으면 새 DB로 시작한다. 키는 보안 저장소에 있으므로 `peers`가 사라지면 "페어링 정보를 읽지 못했어요. 다시 페어링해 주세요"(1.2)로 이어진다.
7. **시험**: 마이그레이션 순서·버전 검사 규칙은 `lb-core`의 순수 함수로 두고 벡터(TV-22)로 검증한다. 실제 SQL 적용은 안드로이드·데스크톱 각자 "빈 DB → 최신"과 "옛 버전 고정 파일 → 최신"을 시험한다(옛 버전 고정 파일 = 테스트 자료).
8. 쓰기는 WAL 모드, 외래 키 켜짐. `settings`·`peers`·`transfer_files`는 즉시 반영(`synchronous=FULL`), 품질·통계는 모아서 쓴다(`NORMAL`) **[검증 필요: 안드로이드 기본 설정과 충돌 여부]**.
9. **여는 순서와 `user_version`≠`schema_version` 처리**: 앱이 DB를 열 때 아래 순서로 검사하고 앞에서 걸리면 뒤는 하지 않는다. ① `PRAGMA integrity_check` 실패 → 6번. ② 두 버전 중 하나라도 앱 지원 버전 M보다 크면 → 4번(쓰지 않음). ③ 두 값이 **서로 다르면**(마이그레이션이 한 트랜잭션이라 정상 동작으로는 생기지 않는 상태 = 손상 또는 외부 변경): (a) **먼저 현재 파일을 `linkbridge.db.mismatch-{시각}`으로 복사해 보존**(백업) → (b) 자동 백업 `linkbridge.db.bak-v*` 중 `integrity_check`를 통과하고 **두 버전이 서로 같은** 가장 최근 것이 있으면 그것으로 **복구**(복구한 DB가 M보다 낮으면 3번대로 마이그레이션을 이어 간다. 백업 뒤의 기록은 잃을 수 있어 "기록 일부를 이전 상태로 되돌렸어요"를 표시) → (c) 맞는 백업이 없으면 6번처럼 새 DB로 시작한다(`peers`가 사라지면 1.2의 재페어링 안내). ④ 두 값이 같고 M보다 작으면(N<M) 3번(백업)과 2번(단계별 적용)으로 마이그레이션하고, 같으면 그대로 연다. 보존한 `.mismatch-*`·`.corrupt-*` 파일은 **7일 뒤 삭제**한다(민감 내용은 없지만 이름이 들어 있을 수 있음, 15.1 4번).

---

## 16. 앱 모드: 맥 전용 / 모든 기기 (초안 4 추가)

### 16.1 정의
노트북 앱은 하나이고 프로토콜은 같다(기획서 1.1, STATE). **모드는 노트북 앱 안에서 어떤 기능 묶음을 보여 주고 켜는지**를 정한다. 모드 이름은 `DEVICE_INFO.mode`의 `mac_only` / `all_devices`다(2.2).

| 모드 | 의미 | 켜지는 것 |
|---|---|---|
| `all_devices` (화면 이름 **"기본"**, 부제 "맥·Windows 공통 기능") | **공통 기능만**. 맥과 Windows가 똑같이 할 수 있는 기능만 쓴다 | F1~F12의 공통 동작 |
| `mac_only` (화면 이름 **"맥 기능도 쓰기"**, 부제 "알림 센터, 브라우저 주소 폰으로 보내기") | 공통 기능 **+ 맥에서만 되는 고유 기능**을 켠다 | 아래 16.2 |

- `all_devices`/`mac_only`는 **프로토콜 안의 이름**이고 화면에는 위 화면 이름을 쓴다("맥 전용"·"모든 기기"는 화면에 쓰지 않는다. 기획서 A.4).

- **Windows 앱은 항상 `all_devices`** 이며 모드 질문·모드 설정 화면·맥 전용 기능을 **보이지 않는다**(숨김).
- 모드는 **기기별 설정**이다(`app.mode`, `scope=local`, 13.2). 맥은 `mac_only`이고 Windows는 `all_devices`인 구성이 정상이다.
- 보안 수준은 모드에 따라 달라지지 않는다: 키 보관(4.2의 OS 보안 저장소), 페어링, 암호화, 파일명 검증은 두 모드에서 같다.

### 16.2 맥 고유 기능 (초기 목록, 모두 구현 전)
| 기능 | 내용 | 프로토콜에 미치는 영향 |
|---|---|---|
| 알림 센터 연동 | 폰 알림을 macOS 알림 센터에 **맥 고유 방식**(알림 센터 표시·동작)으로 보여 준다 **[검증 필요: Tauri 알림 플러그인 지원 범위, 답장 동작 지원]** | 없음(표시만 로컬). `NOTIFICATION` 메시지 동일 |
| 키체인 연동 | macOS 키체인을 쓰는 맥 고유 동작. 정확한 범위 미확정(4.2는 모드와 관계없이 이미 OS 보안 저장소를 쓴다) | 없음. **미확정** (OPEN_QUESTIONS_SPEC 2번) |
| 브라우저 URL 읽기(화면 문구: "브라우저 주소 폰으로 보내기") | **확정(사용자 승인된 "현재 페이지 자동 전송, 맥→갤럭시")**: 맥에서 Safari/Chrome의 **현재 페이지 URL**을 읽어 폰으로 자동으로 보낸다. 갤럭시→맥은 이와 별개로 공유 버튼/타일이 기본이고 접근성 자동 읽기는 선택이다(2.5). 자동 전송은 사용자가 이 기능을 켠 경우에만 동작한다(경로는 직접·중계 모두 가능하나 자동 전송의 중계 사용은 미확정, OPEN_QUESTIONS_SPEC) **[검증 필요: 자동화(AppleScript) 권한, 브라우저별 지원]** | **`PAGE_HANDOFF`를 그대로 쓰되 `source`에 `auto_browser_read`를 추가**(2.5). `features`에 `mac_browser_url` |
- 이 목록에 없는 기능이 생기면 `mac_`로 시작하는 `features` 이름을 쓴다.

### 16.3 첫 실행과 변경
1. **macOS에서 첫 폰 연결이 끝난 직후** 한 번만 묻는다(첫 실행 화면에서는 묻지 않는다. 기획서 A.4). "어떻게 쓰실래요?" ① **기본**("맥·Windows 공통 기능을 써요", **미리 선택된 값**) ② **맥 기능도 쓰기**("알림 센터, 브라우저 주소 폰으로 보내기까지 써요"). 작은 [나중에] 링크와 "나중에 설정에서 바꿀 수 있어요" 한 줄. **건너뛰거나 닫으면 기본(`all_devices`)** 이고 다시 묻지 않는다. 답(또는 건너뜀)은 `app.mode`에 저장하고 `app.mode_asked=true`로 다시 묻지 않는다.
2. 설정 > '사용 방식'에서 언제든 변경한다. Windows에는 이 항목이 없다.
3. **변경 동작**: `mac_only` → `all_devices`: 맥 고유 기능을 **즉시 모두 끄고**(URL 읽기 중단, 알림 센터 연동 해제) 맥 전용 스위치를 숨긴다. 데이터는 지우지 않는다. `all_devices` → `mac_only`: 맥 고유 기능이 목록으로 나타나되 **모두 꺼진 채** 시작하고, 각 기능을 켤 때 그 권한만 요청한다(10.4).
4. **상대에게 반영**: 모드·`features` 변경은 **연결을 한 번 끊었다 다시 맺어 반영**한다(`BYE` reason `mode_changed`, 앱이 자동으로 재연결). `DEVICE_INFO`는 연결당 1회(2.2) 규칙을 그대로 둔다. 한 번의 짧은 끊김이 생기며 끊김 알림(14.3)에서는 제외한다.

### 16.4 협상과 숨김
- 기능은 **`features` 교집합으로만** 쓴다(8장 5항). 맥 고유 기능 중 상대와 주고받는 것은 `mac_browser_url` 하나이며, 다른 기기가 모르면 보내지 않는다.
- `mode`는 **정보 표시용**이다. 상대는 `mode` 값으로 동작을 바꾸지 않고 `features`로만 판단한다. 알 수 없는 `mode` 값은 `all_devices`로 취급한다.
- 맥 앱이 `all_devices`이면 `features`에 `mac_*`를 넣지 않는다. Windows는 처음부터 넣지 않는다.
- UI: `mac_only`가 아니면 맥 전용 기능의 스위치·설명·권한 요청이 **화면에 나타나지 않는다**(Windows는 항상, 맥은 `all_devices`일 때).

---

## 부록 A. 개정 이력
| 날짜 | 변경 |
|---|---|
| 2026-12-07 | 초안 1 작성 |
| 2026-12-07 | 초안 2: 6부서 검토 결과 반영. P-256 고정, ALPN 구분, RELAY_KEY·중계 종단 암호화 확정, 사용량 기준을 받는 기기 다운로드로 변경, 프레임 request_id/데이터 상한/길이 검사/uint64 규칙, SAS 비송신·직렬화 확정, 파일명·오퍼 검증, 양방향 재개, 오류 코드 확장, 상태·UX 규격(11장, 부록 D), 테스트 벡터 목록(부록 C) |
| 2026-12-07 | 초안 3: 테스터·오류·연구개발 3부서 검토 반영. SAS 커밋-공개(PAIR_ACCEPT는 `commit_b`만, PAIR_REVEAL 신설)와 TLS exporter 채널 바인딩, 코드 80비트(16자)·정규화·수동 경로 SAS 필수, PAIR 공개키=TLS 인증서 키·서명 검증 구조(Verified), 중계 nonce(제어 무작위·청크 시도별 salt)·복원 시 재페어링, UNPAIR 인증 전 예외·ACK·중복 제거·key_epoch, RELAY_KEY 권한·단조 epoch, 2003 치명, 응답 `in_reply_to` 대상, have_bitmap 형식·한도·chunk_count 상한, 코드 정규화, 120초=코드 사용 시간, 파일명 규칙 보강(full case folding·위첨자·장치 이름·U+061C/206A~F), uint64 선행 0 금지, flags 마지막 조각 비트 예약화, 인증 전 magic 즉시 거부, 중계 한도 보정(`reserved`/`down`)·월 역행 무시·소형 remaining_bytes, 테스트 벡터 위치 `core/tests/vectors/` |
| 2026-12-08 | 초안 4: 사용자 요구로 빠져 있던 항목 추가(제작 부서). 폴더 전송(5.8)·폴더 선택과 드래그 앤 드롭(5.9), 오류 3012, 연결 품질 관리(12장), 설정 동기화와 `SETTINGS_SYNC`·`SETTINGS_SYNC_RESULT`(13장, 0x0601~0x0602), 기기 상태 `DEVICE_STATUS`·끊김 알림(14장, 0x0610), 로컬 SQLite(15장), 앱 모드(16장), `features` 추가(`folder`·`settings_sync`·`device_status`·`mac_browser_url`), `PAGE_HANDOFF.source` `auto_browser_read`, `BYE.reason` 권장 값, 6.3 DB 표기 규칙, 6.6 경로표, Firebase 규칙 초안(`firebase/`), 테스트 벡터 TV-19~22. 기존 확정과 부딪히는 점은 `docs/OPEN_QUESTIONS_SPEC.md` |
| 2026-12-08 | 초안 4 수정 1차(수정 부서): 6.7 사용량 규칙 문구를 6.5와 일치시킴, 6.2 UID 변경 처리를 "다시 폰 연결"로 정리, TXT `f` 비트 9~11(folder·settings_sync·device_status), 5.7~5.8 폴더 검증 보강(`dirs` 검사, 파트 일관성은 3011, 최종 경로 512바이트 3012, 중계 파트 20개), 11.1·14.2 `lan_hint`는 서브넷 힌트만, 12.2·14.3 끊김 제외 사유 통일·flapping·병합·중계 끈 경우, 13.2~13.6 설정 키 규칙(대문자·128자·16 KiB)·알 수 없는 키는 거절 아님(`info`)·모으는 시간 5초·알림 폭주 상한·모든 경로 확인, 13.4 미래 `ts`는 비교에만 보정, 14.2 값 검사(필드 단위)·중계 첫 전송·월 건수 재계산, 15장 이름 저장 위치 정정·폴더 행 삭제 시점·연결 품질 20,000행 상한·15.4 버전 불일치 순서, 16장 화면 이름(기본 / 맥 기능도 쓰기)과 `auto_browser_read` 확정, 5.9 드래그 앤 드롭 확인 창은 폴더일 때만, 부록 D 화면 용어 치환, 테스트 벡터 TV-19~22 내용 보강 |
| 2026-12 | 초안 4 수정 2차(수정 부서): 인증을 **고정 계정 1개(이메일/비밀번호)**로 확정(6.2·6.3·6.4·6.7, 4.7 해제는 키 교체 `ke`+비밀번호 변경, `peers`·`relay_uid`는 호환 필드, PAIR_REQUEST/ACCEPT의 `relay_uid`는 보내지 않음), 6.1 에뮬레이터 시험 13개 통과 반영, 사용량 규칙(감소 허용·0 미만 금지·1회 증가 상한·월 키 현재 달 ±1), 청크 키 자릿수 ≤ `chunk_count` 자릿수, 13.2·13.5·10.3 알림 차단 정책(인증번호 항상 차단, 은행 목록은 폰에서만 제거, 동기화는 추가만) |
| 2026-12-08 | `lb/1` 상시 연결 구현 반영(노트북 앱): 누가 먼저 거는가(3.3), 중복 연결 예외·하트비트·BYE 사유(4.6 5~7), ACK 전용 연결과 보류 전달 양방향(4.7 9~10), RELAY_KEY 재전송 불필요 확정(4.8) |
| 2026-12-08 | 노트북 앱 수정 2차(수정 부서): request_id 검사를 **연결 단위**로 확정(1.2, 4.6-4), BYE `duplicate` 추가(2.2), ERROR는 응답 비트+`in_reply_to`(2.1.1), 인증 전 유휴 `lb/1` 15초·`lb-pair/1` 30초와 핸드셰이크 한도 전체 6·IP당 2·ClientHello 16 KiB·첫 바이트 3초·인증 전 건너뛰기 4개·인증 후 30초 단일 제한·잘못된 프레임 60초 20개·PING 5초 10개(1.4), ACK 전용 지문 행(1.4), DEVICE_INFO 불일치 2001(4.6-2), 중복 연결 판정 경계의 일시 불일치(4.6-5), 하트비트 미응답 PING 45초(4.6-6), 보류 UNPAIR 즉시 양방향 전달·마지막 주소·ACK 10초(4.7-10), TLS 경고로 거절당함은 "인증 실패"(11.1) |
| 2026-12 | 6.9 클라이언트 구현 규칙 신설(REST + SSE, SDK 없음): Identity Toolkit 로그인·갱신, DB 요청표, 401 구분·`permission_denied` 취급, SSE 이벤트·재연결, presence 60초·150초 판정(REST에는 onDisconnect 없음), inbox 쓰기·수신 순서, 소형 사용량 ETag 조건부 쓰기, DEVICE_INFO 교환·중계 PING 금지, 직접↔중계 전환(15초), 모의 서버 계약. 11.1 "상대 꺼짐" 임계를 90초에서 150초로 |
| 2026-12 | 6.9 수정 4차(수정 부서, 교차 결정): 요청 번호 카운터 소실 시 `max(저장값+1, 시각 ms)`로 시작(6.9.7), 중계에서 PING/PONG 송수신 폐지·응답 비트 소형 프레임 허용(6.9.9, 6.9.7-6), DEVICE_INFO 세션 넘는 기억(5분)·재전송 30초/60초/2분/5분·`info_rx_at` 보존(6.9.9), API 키 `^AIza[0-9A-Za-z_-]{35}$`·비밀번호 글자 수 128(6.9.2), 로그인 고착 방지·백오프 공통(6.9.2·6.9.4), 월 키 확정 규칙(6.9.8), SSE 백오프 유지·cancel 횟수·줄 읽기·첫 스냅샷이 클 때 `shallow=true` 절차(6.9.5), 공통 문구(6.9.15) |
| 2026-12-09 | 4단계-1 수정: `PAGE_HANDOFF_ACK`에 선택 필드 `state`(`opened`·`asked`·`dismissed`·`rejected`·`duplicate`·`disabled`, 2.5 표), 중계 TTL PAGE_HANDOFF 5분·ACK 2분(6.3), 거부 문자 목록 확정(제로폭·방향 제어·역슬래시), DEVICE_INFO `features`에 `page_handoff`(8장) |
| 2026-12-09 | 4단계-1(10차 결정 2): `PAGE_HANDOFF`·`PAGE_HANDOFF_ACK`를 **중계로도 허용**(6.6 경로표, 2.5, 6.9.12; 소형 메시지로 `small` 사용량에 포함, `ERR_ROUTE_NOT_ALLOWED` 대상에서 뺌). 도착한 URL 처리 확정(2.5, 10.1 5번 "미확정" 해소): http/https만, 4 KiB 초과·제어문자·공백·사용자정보 거부(ACK `shown=false`), 신뢰 목록 도메인은 바로 열고 처음 보는 도메인은 사용자 확인 후 열기(신뢰 목록은 받는 기기 로컬 전용·동기화 없음), 같은 `handoff_id` 한 번만·60초 안 같은 URL 한 번으로. 공용 규칙 `core/src/page_handoff.rs` |
| 2026-12-15 | 배치 C 추가: 2.21, 0x1301~0x1306(직접 연결만), `features`에 `find`·`ask_docs`·`snap`(절 번호는 2.25). 우편함·모둠판은 폰 연결 메시지 없이 노트북 임시 웹 서버(HTTP)로 동작 |
| 2026-12-15 | 완성 Y: 빠른 전달에 청크 전송(`image_*`/`file_*`, `quick_image`)·붙여넣기(`image_paste`, `quick_paste`) 추가, 안전 금고에 노트북 로컬 보관소·큰 파일 청크·`VAULT_PIN`(0x0B08, `vault_big`) 추가 |
| 2026-12-14 | 과제 안전 금고 추가(제작 C): 2.11, 0x0B01~0x0B07(직접 연결만), `features`에 `vault` |
| 2026-12-17 | 웹 조작 2.10: 전용 창이 '웹 조작 허용'을 따름 + 확장이 없으면 자동 폴백(`cdp_starting` 이유 코드 추가; 새 필드·메시지 번호 없음, 하위 호환) |
| 2026-12-16 | 웹 조작 2.10 추가 필드: 전용 창(CDP) 길, 탭 번호 이름 공간, `why`·`backends`·`dedicated`, `open_dedicated`, `click.trusted`(모두 추가·하위 호환) |
| 2026-12-17 | 넘기기 이사 규칙(제작팀 S-C): 2.5에 "열린 것으로 확인된 뒤에만 원래 기기의 원본을 정리" 규칙을 추가(새 필드·MsgType 없음, 기존 `PAGE_HANDOFF_ACK` 해석 고정). 노트북 쪽 "처음 보는 사이트도 바로 열기"(기본 꺼짐)는 받는 기기 로컬 설정이며 https 기본 포트·영문 호스트만 해당(2.5의 URL 검사·`rejected` 규칙은 그대로) |
| 2026-12-14 | 웹 조작 추가(제작 부서): 2.10, 0x0701~0x0704(직접 연결만), `features`에 `web` |
| 2026-12-14 | 빠른 전달 추가(제작팀 A): 2.11, 0x0901~0x0902(직접 연결만), `features`에 `quick_file`·`quick_clip` |
| 2026-12-14 | 노트북 지킴이·상태 추가(제작팀 B): 2.20, 0x0A01~0x0A53(직접 연결만), `features`에 `guard`·`watch`·`perf`·`power`·`focus`·`approve` |
| 2026-12-15 | 지킴이·상태 완성(제작팀 Z): 0x0A61~0x0A62(직접 연결만) 조건 예약, `features`에 `sched`, 지문 열쇠를 위험 동작에 연결(APPROVAL_REQUEST에 `action`·`at_ms`), 집중 중 운영체제 알림 끄기 |
| 2026-12-15 | 필요할 때만 켜기(제작팀 N): 2.22 대기 모드·깨우기(0x0E01~0x0E02, `standby`), 2.23 화면 수신확인(0x0E11, `screen_ack`), 알림 닫기·답장 실제 구현(0x0402·0x0403: 폰 `can_reply`, 답장 결과 응답) |
| 2026-12-17 | DEVICE_INFO 연결 중 재전송(2.2): 허용 스위치가 바뀌면 `features`만 고쳐 같은 연결로 다시 보낸다(새 필드·MsgType 없음, 옛 앱은 비치명 오류로 무시하며 하위 호환) |
| 2026-12-17 | 화면 보기 2차(최적화팀): 2.40.3 화질 단계(`quality`)·2.40.4 입력 왕복(`ia`)·2.40.5 영상 쓰기 중 조작 읽기(새 메시지 없음, 선택 필드만) |
| 2026-12-16 | 화면 지연 줄이기(최적화팀): 2.40, 0x1501~0x1504(직접 연결만), `features`에 `screen_cursor`(`screen_h264`·`screen_tiles`는 이름만 예약) |
| 2026-12-14 | 통합 입력 추가(제작 부서): 2.11, 0x0801~0x0807(직접 연결만), `features`에 `unified_input`, `INPUT_EVENT`에 `key` 종류 |

## 부록 B. 이 문서의 미확정 사항 요약
(상세는 `docs/기획서-v1.1.md` 맨 아래 '미확정 항목'과 '1단계 전/중 실험' 표)
- 실기기 mTLS 양방향(Android Keystore P-256 포함), rustls에서 OS 저장소 키 서명
- 화면 공유 코덱·전달 방식(H.264/WebCodecs 가능 여부, MJPEG 대안)
- 중계 단일 노드 최대 크기·청크 크기 최종값, 중계 처리량, 앱 카운트와 콘솔 값 대조 계수(+10% 초기값)
- Firebase 실제 요금제·한도 기준, 소형 메시지 상한 수치
- 접근성 URL 읽기 성공률, 직접 설치 마찰(제한된 설정, Auto Blocker, 개발자 확인 정책)
- 멀티 프로젝트 배포·동기화 방식, 계정 비밀번호 변경 시 재로그인 안내 문구
- 문자(SMS) 길이·MMS/RCS 지원 범위, 민감 필터 목록
- (초안 4) 폴더 한도 수치와 빈 폴더만 있는 폴더의 처리, Windows 긴 경로·재분석 지점 판별, SAF 순회 성능과 링크 노출(실험 X10~X12)
- (초안 4) 경로 자동 폴백과 "항상 직접 우선"의 관계, 청크 자동 조정 임계값, 설정 동기화 충돌 규칙의 이행성 한계, 보안 설정 확인 방식(양방향 확인 vs 완화만)
- (초안 4) 전송 기록에 파일 이름을 저장할지(`history.store_names`), DB 암호화 여부, 키체인 연동 범위, 맥 전용 모드의 기능 목록
- (초안 4) Firebase 규칙은 에뮬레이터 시험 13개 통과·콘솔 미시험, 사용량 카운터는 "감소 허용·0 미만 금지·1회 증가 상한"으로 6.7을 정정함(남은 결정: 반환을 별도 카운터로 바꿀지, `docs/OPEN_QUESTIONS_SPEC.md` 5번)
- (초안 4 수정 1차) 보안 키 근접 충돌과 "더 안전한 방향은 자동" 여부(15번), 중계를 끈 경우의 끊김 알림(19번), 중계 상태 메시지 월 건수 절감 규칙(20번), 인증 방식(고정 계정 1개)과 은행/인증번호 차단 정책은 사용자 확정으로 반영, 24·25번만 미정(`docs/OPEN_QUESTIONS_SPEC.md`)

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
| TV-19 | 폴더 경로 검증(5.8, 초안 4 추가·값 미작성) | `../x`, `a//b`, `/abs`, `C:\x`, `a\b`, `.`, 예약 이름 폴더(`CON/a`), NFD/NFC·대소문자만 다른 폴더 쌍, 깊이 16/17, `rel_path` 512/513바이트, 파일 5,000/5,001개, `name`≠마지막 구성요소, **`dirs[]`의 `..`·절대 경로·깊이 17**, **`part>=part_count`·파트 간 `folder` 값 불일치·`total_files` 합계 불일치·같은 `part` 중복**, **`dirs`가 `files` 부모인 경우**, **치환·`(2)` 접미 뒤 최종 경로 512/513바이트**, 중계 파트 20/21개 | 허용/치환/3008/3011/3012와 최종 저장 경로 |
| TV-20 | 설정 충돌 해결(13.4) | 같은 편집자 rev 비교, `ts` 차이 60,000/60,001 ms 경계, 근접 충돌의 rev·dev 결정, 보안 키 근접 충돌(로컬이 더 제한적이면 유지, 상대 값은 항상 확인 대기), **미래 `ts`는 비교에만 보정·저장은 원본 유지**, 3기기 비이행 사례, 키 128자·대문자 허용·129자 거부, 값 16 KiB/16 KiB+1, 모르는 키는 보관·`info`, 거절 3회 후 7일 조용히 처리 | 승자 항목(rev, ts, dev)·`needs_user` 표시 |
| TV-21 | 청크 크기 조정(12.5) | 최근 20개 전송 통계(오류율·끊김·속도) 시퀀스 | 다음 `chunk_size`(단계 이동·상한 524,288·최소 3개 쌓임 규칙) |
| TV-22 | 스키마 마이그레이션 순서(15.4) | 현재 버전 N, 앱 지원 버전 M(N<M, N=M, N>M, 번호 빠짐, `user_version`≠`schema_version`) | 적용할 단계 목록/"앱 업데이트"/번호 빠짐은 적용 거부(DB 미접촉)/불일치는 보존→백업 복구→새 DB 순서(15.4 9번) |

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
| 2001 | 상대 기기를 확인하지 못했어요. 설정에서 이 기기를 지우고 다시 등록해 주세요. |
| 2002, 4007 | 상대가 연결을 해제했어요. 계속 쓰려면 다시 등록해 주세요. |
| 2003 | 코드가 맞지 않아요. 상대 화면의 코드를 다시 확인해 입력해 주세요. |
| 2004 | 상대가 연결을 거절했어요. 상대 기기에서 '허용'을 누른 뒤 다시 시도해 주세요. |
| 2005 | 숫자가 달라서 연결을 취소했어요. 주변에 낯선 기기가 없는지 보고 처음부터 다시 해 주세요. |
| 2006 | 시간이 지나 폰 등록이 끝났어요. 노트북 앱에서 [폰 등록 시작]을 다시 눌러 주세요. |
| 2007 | 노트북이 아직 폰 등록을 기다리고 있지 않아요. 노트북 앱에서 [폰 등록 시작]을 먼저 눌러 주세요. |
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
| 3012 | 폴더가 너무 크거나 깊어서 보낼 수 없어요. 폴더를 나누거나 압축해서 보내 주세요. |
| 4001 | 이 기능은 같은 Wi-Fi에서만 쓸 수 있어요. 두 기기를 같은 Wi-Fi에 연결해 주세요. |
| 4002 (파일) | 이번 달 인터넷으로 보내기 사용량을 다 썼어요. {N}일 뒤({날짜}, 한국 시간)에 다시 쓸 수 있어요. 급하면 같은 Wi-Fi로 보내 주세요. |
| 4002 (소형) | 이번 달 인터넷으로 보내는 알림·메시지 한도를 다 썼어요. {N}일 뒤 다시 쓸 수 있어요. 지금은 같은 Wi-Fi에서만 동작해요. |
| 4003 | 인터넷으로는 2GB까지만 보낼 수 있어요. 같은 Wi-Fi로 보내거나 파일을 나눠 보내 주세요. |
| 4004 | 인터넷으로 보내는 서버에 연결하지 못했어요. 인터넷 연결을 확인하고 잠시 뒤 다시 시도해 주세요. |
| 4005 | 상대 기기가 꺼져 있어요. 상대 앱을 켜면 이어서 보낼게요. 기다리지 않으려면 '취소'를 눌러 주세요. |
| 4006 | 인터넷으로 보내는 데 쓸 보안 키가 없어요. 두 기기를 같은 Wi-Fi에서 다시 등록해 주세요. |
| 5001 | 필요한 권한이 꺼져 있어요. 설정에서 '{권한 이름}' 권한을 켜 주세요. |
| 5002 | 상대 기기에서 이 기능이 꺼져 있어요. 상대 앱 설정에서 켜 주세요. |
| 5003 | 상대 앱이 이 기능을 지원하지 않아요. 상대 앱을 업데이트해 주세요. |
| 5004 | 상대가 요청을 허용하지 않았어요. 필요하면 상대 화면의 허용 창에서 '허용'을 눌러 주세요. |
| 9001 | 예상치 못한 문제가 생겼어요. 앱을 다시 켜 보고, 계속되면 설정의 '로그 내보내기'로 알려 주세요. |

연결 상태 문구(11.1): 연결됨-직접 "같은 Wi-Fi로 연결됨", 연결됨-인터넷으로 보내기 "인터넷으로 연결됨 · 이번 달 x/9GB, N일 뒤 초기화(한국 시간)", 찾는 중 "기기를 찾고 있어요...", 상대 꺼짐 "상대 기기가 꺼져 있거나 앱이 닫혀 있어요. 앱을 켜 보세요.", 인증 실패 "이 기기를 확인할 수 없어요. 다시 등록해 주세요.", 공유기 격리 의심 "같은 Wi-Fi인데 기기를 못 찾아요. 공유기의 '기기 간 격리'나 게스트 Wi-Fi 설정을 확인하거나, 인터넷으로 보내기를 쓰세요."

**화면 용어 치환 원칙(화면·부록 D 문구에만 적용, 이 문서의 기술 본문은 기존 용어 유지)**: 페어링 → **등록**, 중계 → **인터넷으로 보내기**, 직접 → **같은 Wi-Fi로 보내기**, 링크(심볼릭 링크) → **바로가기**, 청크·해시·SHA-256·transfer 같은 내부 용어는 화면에 쓰지 않는다(상세 보기에서만). 새 기능 문구: 설정 동기화 확인(13.5)과 끊김 알림(14.3)은 본문에 문구를 적었고, 화면 구성은 기획서 A.5~A.8이다.

## 복사한 글 폰으로 (features `clip_push`)
- `CLIP_PUSH`(0x0E25, 노트북 → 폰, 직접 연결만, 중계 금지): `{"text":"..."}`, UTF-8 32 KiB 이하. 답은 없다. 폰이 `clip_push`를 알릴 때만 보낸다.
- `MEDIA_REQ`(0x0E31, 노트북 → 폰) / `MEDIA_RES`(0x0E32, 폰 → 노트북), 직접 연결만, 중계 금지, 폰이 `media_browse`를 알릴 때만. 폰의 사진·영상(MediaStore)만 다룬다.
  - 요청 `{req, op}`: `op="list"`(+`page` 0..999, 한 쪽 24개) · `op="thumb"`(+`id`) · `op="send"`(+`ids` 1..20). `id`는 `i<숫자>`(사진)·`v<숫자>`(영상).
  - 답 `{req, status}`: `status`는 `ok`·`off`(폰 스위치 꺼짐)·`permission`·`busy`·`failed`·`bad`. list는 `items:[{id,name,size,date}]`,`more`,`partial`(고른 사진만 허용). thumb은 `jpeg`(base64, 40,000자 이하). send는 큰 파일 보내기(`quick_big`)로 다 보낸 뒤 `sent`(개수)와 함께 답한다.
- 노트북 스위치 기본 꺼짐. 보호 표시가 있는 복사본·글자가 아닌 것·꺼 둔 동안이나 폰이 없을 때 복사한 것은 보내지 않는다. 폰은 민감 표시를 붙여 클립보드에 넣는다. 양쪽 모두 내용을 기록하지 않는다.

## 영상 조각 보내기 (features `screen_parts`)

- 목적: 같은 TCP 연결에서 큰 영상 장 뒤에 소리 조각이 줄 서지 않게 한다.
- 알림: 폰이 첫 `DEVICE_INFO`의 `features`에 `screen_parts`를 싣는다. 싣지 않은 옛 앱에게는 예전처럼 `SCREEN_DATA` 한 프레임으로 보낸다.
- `SCREEN_PART`(0x0507, 데이터 채널, 노트북 -> 폰, 직접 연결만). 본문 = 앞머리 1바이트(1 = 첫 조각, 2 = 마지막 조각) + `SCREEN_DATA` 본문의 16 KiB 조각.
- 노트북은 소리를 보내는 동안만 나눠 보내며, 조각 사이에 `AUDIO_DATA` 프레임을 끼울 수 있다. 다른 프레임은 끼우지 않는다.
- 폰은 조각을 순서대로 이어 `SCREEN_DATA`로 처리한다. 첫 조각 없이 온 것과 1 MiB를 넘는 것은 버린다.
- 연결·인증은 그대로다(새 연결·새 받는 문 없음).

`SCREEN_FRAME_TIMING`의 선택 필드 `hw`(참/거짓): 이 장을 하드웨어 H.264 인코더가 만들었는지. 없으면 모름(JPEG·옛 노트북).
