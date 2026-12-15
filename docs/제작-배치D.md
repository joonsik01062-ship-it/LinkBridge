# 제작 노트: 배치 D (규칙·자동화·도우미)

규격은 `protocol/LB-PROTOCOL-v1.md` 2.21. **모든 항목은 코드·단위 시험까지만 했고 실제 폰·노트북에서는 확인하지 못했다(미확인).** 도구 탭 구역 F(`BatchDSection`)에 카드가 모여 있다.

## 기능별 상태
| 번호 | 기능 | 상태 | 한계 |
|---|---|---|---|
| 28 | 오류 해결사 | **완료(코드·시험만)** | 파이썬 오류 규칙 34개. 폰 안에서만 풀고 어디로도 안 보냄(AI 없음). 힌트→설명→정답을 한 단계씩 열고, 규칙에 없으면 "해결 안 됨"+확인 목록. 비밀번호·키·토큰·이메일·URL 비번을 가린 글 전체를 화면에 보여 줌(가림은 완전하지 않음). 자주 만나는 오류 횟수는 폰에 저장 |
| 29 | 말로 규칙 만들기 | **완료(코드·시험만)** | 정해진 문형만(충전 N%·배터리 이상/이하·충전선 빠짐/연결·CPU N% M분·시각, "그리고/이고"·"또는/거나", "매번"). **알림만** 만들고 삭제·전송·종료 말은 거절. 음성은 17번과 같은 폰 `SpeechRecognizer`. 한글 숫자("팔십")·자유 문장은 못 읽고 목록 선택을 안내. 만든 규칙은 기존 조건 예약(㊸)으로 가며 끄기=예약 삭제 |
| 31 | 복습 퀴즈 | **완료(코드·시험만)** | 글 속 단어 빈도로 빈칸·OX 규칙 생성(시드 고정 시 재현), 근거 문장 표시, 틀린 문제 최대 2번 재출제, 이상한 문제 신고(빼기), 묶음 저장(최대 10), 1·3·7일 복습 알림(`AlarmManager.setAndAllowWhileIdle`, 몇 분~수십 분 늦을 수 있고 재부팅하면 도구 탭을 열 때 다시 걸림). **미구현**: 친구와 묶음 공유. 문제 품질은 규칙 수준(어색한 문제 가능) |
| 33 | 작업 바통 | **완료(코드·시험만, Windows 노트북)** | 창 제목·사이트 주소(브라우저 확장 연결 시) 목록 + 한 줄 메모 + 다음 할 일, 인수인계 글 복사(AI 요약 아님). 제외 앱은 노트북에서 읽을 때부터 뺌. 폰에만 저장(최대 10) |
| 42 | 나만의 동작 녹화 | **일부(코드·시험만)** | "녹화"=차려 둔 화면 찍기(사이트·창 위치) → 단계 삭제·사이트 주소 추가·확인받기 단계 추가 → 반복 복원. **마우스·키보드 조작 기록은 하지 않음**, 프로그램 새로 실행 단계 없음(이미 열린 창 위치만). 중간 정지 가능 |
| 타임캡슐 | 작업 타임캡슐 | **일부(코드·시험만, Windows)** | 42와 같은 저장 구조·같은 복원. 사이트·창 배치 저장/복원. **파일 위치는 저장하지 않음**, 프로그램 자동 실행 없음, 로그인 상태·`?` 뒤 주소 미복원 |
| 상황 알아채기 | 상황 알아채기 | **완료(코드·시험만)** | 시계(공부 시간대·평일)·노트북 직접 연결·폰 엎음(20초)으로 "집중 모드 켤까요?"를 **묻기만**(켜기 눌러야 켜짐, 나중에=2시간·오늘은 그만, 하루 3번·30분 간격 한도). 스위치 기본 꺼짐+설명창. **도구 탭이 열려 있는 동안만** 판단(백그라운드 센서 안 읽음) |

## 앱별 복원 범위(정직한 표)
- 브라우저 사이트: 확장 프로그램이 연결돼 있을 때만 주소를 알 수 있음 → `host/path`를 `https://`로 새 탭에 엶(http 전용 사이트는 열리지 않을 수 있음). 연결이 없으면 주소는 저장·복원 안 됨(화면에 문구).
- 일반 프로그램 창: 실행 중일 때만 위치 맞춤(제목 일부+실행 파일 이름으로 찾음). 안 열려 있으면 멈추고 폰에 물음.
- 관리자 권한 창·최소화된 창·빈 제목·LinkBridge 자신: 건드리지 않고 뺌.
- 맥·리눅스: 창 열거/배치 없음 → `capsule` 기능 미광고, 요청은 `unsupported`(스텁).

## 새 MsgType·기능 이름·스위치
- `0x1101 CAPSULE_CMD`(폰→노트북), `0x1102 CAPSULE_STATE`(노트북→폰). 범위 0x1101~0x11FF 안, **LAN_ONLY**(폰 `RelayRoutes.LAN_ONLY`·`LinkFrames.CAPSULE_OUT/IN`·`OUT/IN` 합집합, 노트북 중계 엔진 허용 목록에는 안 넣음, 직접 연결 `Multi`에만). 나머지 28·29·31·상황은 네트워크 메시지 없음(29는 기존 `SCHED_CMD`).
- features: `capsule`(Windows 노트북만).
- 노트북 스위치(설정 `capsule.enabled`, **기본 꺼짐**, 켤 때 설명 확인창, 카드 `capsule.js`): "폰이 창 제목·사이트 주소를 읽고 저장하도록 허용". 제외 앱 목록(기본: keepass·keepassxc·1password·bitwarden). 노트북에서 [복원 정지] 버튼. 폰 새 권한 없음(알림은 기존 권한, 마이크는 29번 [말하기]에서만).
- 개인정보: 창 제목·주소는 같은 Wi-Fi 직접 연결로만 가고 인터넷으로 안 나감. 저장 파일은 노트북 앱 데이터 `capsules.json`(암호화 안 함, 창 제목 포함 가능), 바통은 폰 SharedPreferences.
- `unsafe` 추가 없음(기존 `lb-os` wins.rs 재사용: `list_windows`·`monitors`·`place_window`).

## 시험(이 환경에서 한 것)
- Rust: `lb-net` `capsule_tests.rs` 22개(스위치 꺼짐·미지원 OS 거절, 제외 앱 목록에서 빠짐, 확장 없음 안내, 최소화·관리자·`?` 제거, 저장·재시작 복원·삭제·한도, 단계 고치기, 복원 정상·이미 열린 탭 건너뜀·창 없음/모니터 다름/화면 밖/확인받기/열기 실패에서 멈춤, 정지·스위치 끄기, 동시 복원 거절, 속도 제한). clippy `--workspace --all-targets -D warnings`, `lb-os` Windows 대상 clippy.
- Kotlin: `BatchDTest.kt`(ErrorHelper 7·VoiceRule 6·ReviewQuiz 8·Situation 6·CapsuleMessages 4 등) 및 `:app:compileDebugKotlin`.
- **못 한 것**: 실제 Windows에서의 창 열거·위치 맞추기·브라우저 열기, `src-tauri`(Windows 분기 포함) 링크, Compose 화면 모양, 실제 음성 인식, 알람 알림, 센서(엎음).

## 실기기에서 해 볼 순서
1. 노트북 앱 [전송·조작] 맨 아래 "작업 바통·타임캡슐·동작 녹화" 스위치가 꺼져 있는지 → 폰 도구 탭 구역 F에서 [지금 상태 모으기]가 "스위치를 켜야 해요"라고 말하는지 → 켜기(확인창) 후 재시도.
2. 제외 앱: 메모장을 제외 목록에 넣고 바통을 모았을 때 메모장이 없는지, 브라우저를 넣으면 사이트도 없는지.
3. 타임캡슐: 브라우저 2탭+메모장·계산기를 모니터에 배치 → [지금 화면 찍기] → 이름 저장 → 창을 흩뜨리고 탭 닫기 → [복원]이 탭을 열고 창을 제자리로 옮기는지. 메모장을 닫고 복원하면 멈추고 묻는지. 외부 모니터를 뽑고 복원하면 "모니터 구성이 달라요"로 묻는지. 복원 중 [정지]·노트북 [복원 정지].
4. 동작 녹화: 단계 삭제·주소 추가·확인받기 추가 후 복원, 확인받기에서 멈추는지.
5. 오류 해결사: `NameError`·`IndexError` 글 붙이기, 모르는 오류가 "해결 안 됨"인지, 비밀번호가 ●●●●인지. 말로 규칙: "충전 80%면 알려 줘"(음성/글) → 해석 → 예약 → 조건 예약 카드에 보이는지, "파일 삭제"가 거절되는지.
6. 복습 퀴즈: 글 붙여 문제 풀기·틀린 문제 재출제·저장 → 알림(날짜를 바꾸거나 1일 기다림; 알림 권한 확인).
7. 상황 알아채기: 켜기 설명창 → 공부 시간대에 노트북 연결 중 도구 탭에서 질문이 뜨는지, 나중에/오늘은 그만 동작, 폰을 엎어 20초.

## 병합 시 충돌 가능 지점
- `core/src/frame.rs`(MsgType 2줄+매핑 2줄), 폰 `Frame.kt`(MsgType 한 줄)·`LinkSession.kt`(`CAPSULE_OUT/IN` 두 줄+OUT/IN 합집합 끝)·`RelayTypes.kt`(LAN_ONLY 한 줄)·`LinkRuntime.kt`(onFrame 분기 한 줄)·`AndroidManifest.xml`(receiver 한 개)·`ToolsScreen.kt`(구역 F 한 줄)·`DictationCard.kt`(`speechError` private→internal 한 단어).
- `desktop/src-tauri/src/lib.rs`: `mod capsule;`, `PairApp.capsule`, `Settings.capsule`(+Default), setup의 `capsule` 생성·`Multi` 목록·`app.manage` 필드, `shutdown_all`의 `p.capsule.stop()`, `invoke_handler` 두 곳(`capsule::capsule_*` 4개). 다른 팀과 같은 자리에 줄을 추가하므로 줄 단위 충돌(양쪽 모두 남기면 됨).
- `desktop/lb-net/src/lib.rs`(`pub mod capsule;`), `desktop/ui/index.html`(스크립트 태그 한 줄; div 균형 49/49 유지), 새 파일 `capsule.js`·`lb-net/src/capsule*.rs`·`src-tauri/src/capsule.rs`·`CapsuleMessages.kt`·`ErrorHelper.kt`·`VoiceRule.kt`·`ReviewQuiz.kt`·`Situation.kt`·`CapsuleClient.kt`·`QuizReminderReceiver.kt`·`CapsuleCards.kt`·`BatchDCards.kt`·`BatchDTest.kt`.
- `protocol/LB-PROTOCOL-v1.md`: 2.1 표 두 줄, 2.21 절(번호가 다른 팀과 겹칠 수 있음).
