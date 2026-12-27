# LinkBridge 전체 확인표

**실제 폰·노트북에서 눌러 본 항목은 하나도 없습니다.** 아래 결과는 빌드 환경에서 확인한 것입니다.

- 자동시험 통과: 시험 코드를 실행해 통과 (화면·실기기 동작 확인은 아님)
- 코드 확인: 코드를 읽어 연결만 확인
- 결함 → 고침: 찾아서 고침 (실기기 확인 전)
- 확인 불가: 실제 기기가 있어야 함

## 합계

| 영역 | 자동시험 통과 | 코드 확인 | 결함 → 고침 | 결함 → 못 고침 | 확인 불가 |
|---|---|---|---|---|---|
| 마우스·화면·입력 | 33 | 59 | 7 | 1 | 4 |
| 폰 도구 탭 | 30 | 9 | 11 | 2 | 2 |
| 미래 기능 | 19 | 10 | 7 | 0 | 5 |
| 연결·노트북 앱·보안 | 22 | 4 | 5 | 2 | 0 |
| 합계 | 104 | 82 | 30 | 5 | 11 |

## 못 고친 항목

- (마우스·화면·입력) 손가락 핀치 확대 / 보기 화면에 핀치 확대 없음 / 결함 → 못 고침 / 기능 자체가 없음(새 기능이라 이번에 넣지 않음). 창 카드의 벌리기 확대와 Ctrl+휠만 있음
- (폰 도구 탭) 예약 / 추가에 실패해도 입력칸이 비워짐 / 결함 → **고침(12/27)** / 노트북이 받았다고 답한 뒤에만 비움. 실기기 미확인
- (폰 도구 탭) 캡슐(바통) / "저장했어요"가 빨간 글씨 / 결함 → **고침(12/27)** / 잘 된 말은 기본색, 실패만 빨강
- (연결·노트북 앱·보안) 관리자 실행 · 원격 입력 / 폰이 관리자 창(관리자 명령창 포함)을 조작 / 결함 → 못 고침 / 관리자 재시작의 목적 자체. 버튼 아래 경고 문구 있음(문구 보강함). 필요 없으면 앱을 다시 켜기
- (연결·노트북 앱·보안) 관리자 실행 · 설치 위치 / 사용자 폴더에 설치된 실행 파일을 바꿔치기하면 다음 [예] 때 관리자 획득 / 결함 → 못 고침 / 설치 방식 지정이 없어 NSIS 기본(사용자 설치)일 수 있음. 모두를 위한 설치(Program Files)로 바꾸는 것은 설치 방식 결정 필요

## 확인표 A: 마우스·화면·입력

'코드 확인'은 코드를 읽었거나 연결만 확인한 것으로, 기기에서 실행하지 않았다. 윈도 전용 코드(입력 주입·막힘 풀기)는 윈도 대상 clippy(컴파일)만 했고 실행하지 않았다.


## 끊김·터치 신고

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 커서 끊김 | 막는 창을 푼 뒤 다시 막히면 2초 동안 못 풂 | 결함 → 고침 | 0.3초(거듭되면 2초). 간격 계산: held::tests::backoff_grows_while_refused_or_ping_ponging_and_resets_when_quiet. 윈도 동작은 실기기 |
| 화면 깜빡임·앞 창 왔다갔다 | 넘기기가 거절돼도 0.3초마다 작은 창을 만들었다 내림 | 결함 → 고침 | 1~8초로 늘림. 사용자 증상의 원인인지는 실기기 확인 필요 |
| 터치패드 탭 | 300~380ms 에 떼면 클릭도 끌기도 안 됨 | 결함 → 고침 | TouchRulesTest |
| 터치패드 미세 이동 | 탭 판정 안 흔들림이 같은 거리를 두 번 보냄 | 결함 → 고침 | 앱 빌드만 확인 |
| 화면 보기 탭 | 손이 조금 미끄러지면 끌기가 됨 | 결함 → 고침 | TouchRulesTest(규칙). 손맛은 실기기 |
| 화면 보기 커서 | 손 뗀 직후 옛 자리로 되돌아갔다 옴 | 결함 → 고침 | TouchRulesTest.handoverAfterLiftingTheFingerNeverJumpsBackToAnOldSample |
| 와이파이 지연 때 끊김 | 150ms 넘게 늦은 이동 묶음은 버림 | 코드 확인 | input_gate(시험 late_batches_are_stale_after_the_burst_threshold 통과). 튐을 막는 설계라 바꾸지 않음. 영향 정도는 실기기 |
| 보안 프로그램(TouchEn/AhnLab) | 앞 창을 가져가 입력을 막음 | 확인 불가(실기기 필요) | 푸는 시도만 함. 프로그램이 거듭 가져가면 끊김이 남을 수 있음 |

## 핸드폰 마우스(터치패드)

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 커서 이동 | 가속 곡선·소수점 이월 | 자동시험 통과(PadMotionTest) |  |
| 이동 합치기(폰) | 전송이 밀리면 합치고 오래된 것 버림 | 자동시험 통과(RelCoalescerTest) |  |
| 이동 주입(노트북) | 전용 스레드·순서·합치기 | 자동시험 통과(input_queue::tests::slow_injection_keeps_only_the_latest_pointer_position, a_hung_injection_does_not_block_the_caller_and_order_is_kept) |  |
| 한 손가락 탭 = 왼쪽 클릭 |  | 자동시험 통과(TouchRulesTest) | 실제 클릭은 실기기 |
| 두 손가락 탭 = 오른쪽 클릭 | 0.3초 안, 거의 안 움직임 | 코드 확인 |  |
| 길게 누르고 끌기 | 380ms 뒤 버튼 누름, 떼면 놓음 | 코드 확인 |  |
| 두 손가락 스크롤 | 30dp 마다 한 칸 | 코드 확인 |  |
| 세 손가락 이상·손바닥 | 무시 | 코드 확인 | 18mm 넘는 접촉 무시. 엄지가 크게 잡히는지는 실기기 |
| 끊기면 버튼 놓기 | 세션 종료·12초 조용함 | 자동시험 통과(screen_source::tests::every_session_end_path_releases_held_input) |  |
| 스크롤 모드 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 커서 속도 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 커서 가운데로 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 클릭 진동 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 화면 돌리기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 버튼 위치(왼손) | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 사용법 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |

## 화면 보기

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 시작·수락·거절 이유 |  | 자동시험 통과(screen_source::tests::start_accepts_with_720p_and_streams_jpeg_frames_then_stops, busy_disabled_unsupported_codec_and_no_capture_are_rejected_with_reasons) |  |
| 정지 화면 건너뛰기 | CI 에서 한 번 3장으로 실패 | 결함 → 고침 | 시험의 시간 의존 제거(제품 코드 변경 없음) |
| 터치 = 그 자리 클릭·두 번 탭 더블클릭 |  | 코드 확인 |  |
| 길게 누르기 = 오른쪽 클릭 | 500ms | 코드 확인 |  |
| 끌기·검은 띠에서 놓기 |  | 자동시험 통과(ScreenMessagesTest) | 좌표·메시지만. 손가락 동작은 실기기 |
| 두 손가락 스크롤 |  | 코드 확인 |  |
| 손가락 핀치 확대 | 보기 화면에 핀치 확대 없음 | 결함 → 못 고침 | 기능 자체가 없음(새 기능이라 이번에 넣지 않음). 창 카드의 벌리기 확대와 Ctrl+휠만 있음 |
| Ctrl+휠 확대 | 노트북에서 Ctrl 만 붙임 | 자동시험 통과(key_tests::only_ctrl_is_attached_to_a_scroll, screen_source::tests::ctrl_scroll_keeps_its_mods_with_and_without_a_position) |  |
| 화질 단계(빠르게·균형·선명) | 협상·기본값 | 자동시험 통과(screen_source::tests::quality_step_is_negotiated_and_defaults_to_balanced) |  |
| H.264 / JPEG 코덱 | 인코더 전달·되돌아가기 | 자동시험 통과(input_queue::tests::video_encoder_is_forwarded_to_the_real_backend) | 실제 인코딩·해독은 실기기 |
| 수신확인·흐름·화질 자동 |  | 자동시험 통과(ScreenFlowTest, screen_ack·screen_quality 모듈 시험) |  |
| 따로 그리는 커서 | 보간·예측·새 세션 초기화 | 자동시험 통과(ScreenPerfTest) |  |
| 지연 표시줄 |  | 코드 확인 |  |
| 화면 고정·뒤로 두 번·앱 떠나면 유예 |  | 자동시험 통과(ScreenGraceTest) | 앱 고정은 실기기 |
| 화면 끊김(영상 지직거림) | 압축 화질·해독 깨짐 | 확인 불가(실기기 필요) | 코드로 원인을 확정하지 못함 |
| 화면 보기 종료 / 화질 순환 / 도구 탭 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 핸드폰 마우스로 이동 / 노트북 화면 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |

## S펜

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 호버 이동·펜 누름·떼기·버튼 우클릭 |  | 자동시험 통과(PenHoverTest) | 실제 S펜은 실기기 |
| 손바닥 무시·펜 id 추적 |  | 자동시험 통과(PenTouchTrackerTest) | 실제는 실기기 |

## 키보드·단축키·글자

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 키보드 패널(Esc·Tab·Enter·⌫·Del·방향키·Ctrl+C/V/A/Z) |  | 코드 확인 |  |
| 키보드 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 복사 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 붙여넣기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 잘라내기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 실행 취소 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 전체 선택 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| Esc | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 위험 조합 차단 | Win·Ctrl+Alt·Alt+F4·Alt+Tab·Ctrl+Esc | 자동시험 통과(key_tests::dangerous_combos_are_blocked) |  |
| 글자 입력(한글 포함) | 한 번에 256자 | 코드 확인 | 256자 넘으면 잘림. 실제 입력은 실기기 |

## 창·화면 나누기·웹·글

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 화면 나누기 |  | 자동시험 통과(LayoutTest, layout_tests) | 실제 창 이동은 실기기 |
| 창 목록(앞으로·최소화) | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 웹 조작 |  | 자동시험 통과(WebMessagesTest) | web_control 시험 포함. 브라우저는 실기기 |
| 글과 명령 |  | 자동시험 통과(CmdMessagesTest, cmd_tests) | 담당 밖 세부는 다루지 않음 |
| 링 안내 |  | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 링 구성(묶음·항목 누락) |  | 자동시험 통과(RingRegistryTest, RingKindsTest, DialModelTest, RingNavTest) |  |

## 소리

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 소리 받기 시작/끄기/다시 재생 |  | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 음량 +/− |  | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 지연 한도 |  | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 밤 음량 제한 |  | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 세부 설정 |  | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 소리 메시지·정책 |  | 자동시험 통과(AudioCastTest, audio_cast_tests) |  |
| 소리 들림·영상과 동기·끊김 |  | 확인 불가(실기기 필요) | 영상·소리 시각 맞추기(립싱크)는 별도 장치 없음, 지연 한도로만 조절 |

## 통합 입력(노트북→폰)·내 폰 보여 주기

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 통합 입력 순수 로직 |  | 자동시험 통과(UniInputTest, UniHelpersTest, lb-net uni 모듈 시험, edge_drag) |  |
| 통합 입력 허용 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 넘기기 허용/거절 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 조작 중단 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 내 폰 보여주기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 보여주기 끝내기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 허용 세부 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 접근성 설정 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 접근성 주입·화면 경계 넘기 |  | 확인 불가(실기기 필요) |  |

## 미래 조종(링)

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 미래 터치 제스처·기울기·흔들기 | 판정 로직 | 자동시험 통과(FutureTouchTest) | 센서는 실기기 |
| 공중 마우스·지휘봉 좌표 |  | 자동시험 통과(AirPointerTest, LatestPointerTest) | 센서는 실기기 |
| 상대 이동 중 절대 이동 양보 | 커서 되돌아감 방지(0.7초) | 코드 확인 | screen_source yield_abs |
| 카메라 손짓 | 판정 로직 | 자동시험 통과(HandAirTest) | 카메라는 실기기 |
| 말로 창 조작 | 명령 해석 | 자동시험 통과(JarvisCommandTest) | 음성 인식은 실기기 |
| 창 카드 보기 | 모델 | 자동시험 통과(HoloModelTest) | 실기기 |
| 미래 터치 켜기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 미래 민감도 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 기울기 모드 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 기울기 맞추기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 흔들기 동작 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 세 손가락 동작 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 제스처 도움말 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 미래 세부 설정 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 공중 마우스 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 공중 감도 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 공중 상하 반전 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 발표 시작 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 폰으로 가리키기 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 지휘봉 모드 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 가리킴 가운데 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 가리키는 쪽 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 허공 포인터 설정 | 링 항목 | 코드 확인 | 링 연결: RingHostWiringTest. 동작은 실행 안 함 |
| 노트북 상태판 | 링 항목(미래 도구) | 자동시험 통과(FxTest) | 순수 판정만. 센서·카메라·마이크는 실기기 |
| 눕히면 마우스 | 링 항목(미래 도구) | 자동시험 통과(FxTest) | 순수 판정만. 센서·카메라·마이크는 실기기 |
| 던져서 보내기 | 링 항목(미래 도구) | 자동시험 통과(FxTest) | 순수 판정만. 센서·카메라·마이크는 실기기 |
| 허공에 그려 명령 | 링 항목(미래 도구) | 자동시험 통과(FxTest) | 순수 판정만. 센서·카메라·마이크는 실기기 |
| 박수 명령 | 링 항목(미래 도구) | 자동시험 통과(FxTest) | 순수 판정만. 센서·카메라·마이크는 실기기 |
| 자리 비우면 잠금 | 링 항목(미래 도구) | 자동시험 통과(FxTest) | 순수 판정만. 센서·카메라·마이크는 실기기 |

## 확인표 B: 폰 '도구' 탭

- 확인한 것: 폰 화면 버튼 → 메시지 → 노트북 처리 → 답 → 화면 표시를 코드로 따라감. 실제 폰·노트북에서는 아무것도 눌러 보지 않았음.
- 자동시험: `./gradlew :app:compileDebugKotlin :lbcore:test :app:testDebugUnitTest` 1125개 중 실패 0(건너뜀 11). `cargo test -p lb-net` 실패 0(제외 4). Rust 코드는 바꾸지 않음.
- "자동시험 통과"는 적힌 시험이 보는 규칙·메시지까지만 뜻함. 버튼·화면은 자동시험이 없음.
- 스위치는 노트북 앱 [도구 허용] 탭. "없음"은 노트북 스위치가 필요 없음.

## 보내기

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 큰 파일 보내기 | 이어 보내기·취소·해시 규칙 | 자동시험 통과 (BigTransferTest, bigxfer_tests) | 스위치: 폰이 보낸 글·그림 받기 |
| 큰 파일 보내기 | 읽다가 파일이 사라지거나 되감기 안 되는 저장소 | 결함 → 고침 | 예외로 앱이 꺼질 수 있었음. 실기기 확인 필요 |
| 받은 파일 | 제안·받기·이어받기 규칙 | 자동시험 통과 (BigTransferTest, bigxfer_tests) | 노트북에서 [보내기]를 눌러야 옴 |
| 받은 파일 | 임시 파일을 못 만들 때 | 결함 → 고침 | 앱이 꺼질 수 있었음 |
| 페이지·검색 보내기 | 주소 검사·확인 카드·응답 | 자동시험 통과 (PageHandoffTest, page_handoff_tests) | 스위치: 폰에서 넘긴 페이지 받기. 폰 설정 '페이지 넘기기' |
| 포켓 | 담기·한도·저장 | 자동시험 통과 (PocketTest) | 노트북으로 보낼 때: 폰이 보낸 글·그림 받기 |
| 글자 인식 | 촬영 → 인식 → 보내기 연결 | 코드 확인 | 인식 정확도는 확인 불가(실기기 필요) |
| 받아쓰기 | 버튼·권한·노트북 없을 때 안내 | 코드 확인 | 음성 인식은 실기기 필요. 보낼 때: 폰이 보낸 글·그림 받기 |
| 클립 보내기 | 스위치 꺼짐 안내·10초 제한 | 코드 확인 | 스위치: 폰이 보낸 글·그림 받기 |
| 클립 보내기 | 노트북이 없어 버튼이 꺼졌을 때 이유 | 결함 → 고침 | 전에는 설명 없이 회색 버튼 |
| 서명 | 그리기 → 그림 보내기·붙여넣기 | 코드 확인 | 스위치: 폰이 붙여넣기(Ctrl+V)까지 누르도록 허용 |
| 발표 전 점검 | 검사 규칙 | 자동시험 통과 (PreflightTest) | 노트북 없이 동작 |
| 발표 전 점검 | Android 10~12에서 글 파일 읽기 | 결함 → 고침 | `readNBytes`는 Android 13부터라 "파일을 읽지 못했어요"가 났음 (PreflightTest.readUpTo…) |
| 던지기 | 던지기 동작 판정 | 자동시험 통과 (BatchBTest) | 센서는 실기기 필요. 보낼 때: 폰이 보낸 글·그림 받기 |
| 카메라: 오려내기 | 윤곽·자르기 규칙 | 자동시험 통과 (BatchATest) | 카메라는 실기기 필요 |
| 카메라: 색 | 색 이름·평균 | 자동시험 통과 (BatchATest) | 실시간 모드 분석 중 예외는 따로 잡지 않음 |
| 카메라: 물건 바로가기(QR·사진) | 등록·찾기 규칙 | 자동시험 통과 (BatchATest, CameraCoreTest) | 카메라는 실기기 필요 |

## 내 파일

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 파일 찾기 | 꺼짐·검색·열기·받기 | 자동시험 통과 (FindMessagesTest, find.rs 시험) | 스위치: 폰이 이 폴더들을 검색·질문하도록 허용 |
| 잊은 파일 소환 | 등록·서명·꺼짐 안내 | 자동시험 통과 (SummonTest, summon_tests) | 스위치: 잊은 파일 소환 허용 + [폰 등록 시작] |
| 스냅 | 창 목록·찍기·꺼짐 | 자동시험 통과 (snap.rs 시험) | 스위치: 폰이 창·화면 사진을 가져가도록 허용. 실제 캡처는 Windows 필요 |
| 금고 | 보관·복원·관리 메시지 | 자동시험 통과 (VaultTest, VaultAdminTest, vault_tests) | 스위치: 폰이 이 폴더의 버전을 보관·복원하도록 허용 |
| 금고 관리 | [버전 보기]가 실패하면 | 결함 → 고침 | 전에는 빈 목록만 |
| 금고 | 꺼짐일 때 켜는 곳 안내 | 결함 → 고침 | 스위치 이름이 문구에 없었음 |

## 지키기

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 지킴이 | 경보·잠금·해제 규칙 | 자동시험 통과 (tools_b_tests guard_*) | 스위치: 노트북 지킴이. 잠금은 Windows 필요 |
| 지킴이 | 끄기에 지문 승인이 필요할 때 | 결함 → 고침 | 승인 대기 중 8초에 "응답하지 않아요"가 뜨고 남았음. 실기기 확인 필요 |
| 끝나면 알림 | 프로세스·다운로드 감시 | 자동시험 통과 (tools_b_tests watch_*) | 스위치: 끝나면 알림 |
| 느린 노트북 진단 | 목록·닫기·보호 목록 | 자동시험 통과 (tools_b_tests perf_*, kill_*) | 스위치: 느린 노트북 진단, 진단 목록에서 폰이 프로그램 닫기·종료 허용 |
| 느린 노트북 진단 | 닫기에 지문 승인이 필요할 때 | 결함 → 고침 | 지킴이와 같은 8초 문제 |
| 배터리 상태·구조대 | 구독·5% 미만 구조 | 자동시험 통과 (tools_b_tests power_*, rescue_*) | 스위치: 배터리 상태 알려 주기, 배터리 구조대 |
| 집중 | 엎기 판정·알림 끄기·복구 | 자동시험 통과 (ToolsBTest, tools_b_tests focus_*) | 스위치: 집중 모드, 집중 중 노트북 알림 끄기 |
| 자세 | 자세 판정 | 자동시험 통과 (CameraCoreTest) | 노트북 없이 동작. 카메라는 실기기 필요 |
| 소음 | 크기 판정 | 자동시험 통과 (BatchBTest) | 노트북 없이 동작 |
| 소음 | 마이크 시작 실패 | 결함 → 고침 | 앱이 꺼질 수 있었음 |
| 지문 승인 | 만료·거절·취소·기록 | 자동시험 통과 (ToolsBTest, tools_b_tests approval_*) | 스위치: 지문으로 승인. 지문 창은 실기기 필요 |
| 의사(연결 점검) | 화면 흐름 | 코드 확인 | 결과는 실기기 필요 |

## 자동화

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 예약 | 추가·목록·발동·꺼짐 | 자동시험 통과 (ToolsBTest sched*, tools_b_tests sched_*) | 스위치: 조건 예약, 배터리 상태 알려 주기 |
| 예약 | 말로 만든 규칙의 결과 표시 | 결함 → 고침 | 실패해도 "보냈어요"만 나왔음 |
| 예약 | 추가에 실패해도 입력칸이 비워짐 | 결함 → 못 고침 | 가벼움. 실패 이유는 표시됨 |
| 캡슐(바통 포함) | 저장·복원·꺼짐 | 자동시험 통과 (capsule_tests) | 스위치: 폰이 창 제목·사이트 주소를 읽고 저장하도록 허용 |
| 캡슐(바통) | "저장했어요"가 빨간 글씨 | 결함 → 못 고침 | 모양 문제 |
| 매크로 | 저장·실행·정지 규칙 | 자동시험 통과 (MacroSafeTest, macro_safe_tests) | 스위치: 폰이 동작 묶음을 실행하도록 허용. Windows만 |
| 매크로 | 정지·답하기·지우기에 답이 없을 때 | 결함 → 고침 | 아무 표시가 없고, 지우기는 실패해도 화면에서 사라졌음 |
| 스티커 | QR 읽기·타이머·예약 결과 표시 | 코드 확인 | QR은 실기기 필요. 예약 동작은 '조건 예약' 스위치 |
| 상황 | 규칙 화면 흐름 | 코드 확인 | 센서는 실기기 필요 |
| 노크 | 두드림 판정 | 자동시험 통과 (BatchBTest) | 센서는 실기기 필요 |

## 공부

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 발표 코치 | 대본 따라가기·기록 | 자동시험 통과 (PresentationCoachTest) | 음성 인식은 실기기 필요. 없음 |
| 퀴즈 | 문제 만들기·복습 화면 | 코드 확인 | 복습 알림은 실기기 필요. 없음 |
| 공지 | 날짜·준비물 읽기 | 자동시험 통과 (NoticeParserTest) | 달력 앱 넘기기는 실기기 필요 |
| 오류 도우미 | 화면 흐름 | 코드 확인 | 없음 |

## 조종

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 원격 손 | 손 모양 판정·안전 정지 | 자동시험 통과 (CameraCoreTest, HandAirTest) | 카메라는 실기기 필요. [조종 허용]의 화면 보기·조작 |
| 조종 줄(ctl:*) | 줄 목록·화면 열기와 겹칠 때 안내 | 자동시험 통과 (ControlToolsTest) | [조종 허용] 탭 |
| 조종 줄(ctl:*) | 실제 조작(마우스·키·화면) | 확인 불가(실기기 필요) | 입력·화면 경로는 이 확인표 범위 밖 |

## 공통

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 노트북 스위치 | 처음엔 꺼짐, 꺼짐이면 "disabled" 답, 끄면 하던 일 멈춤 | 자동시험 통과 (tools_b_tests everything_is_off…, turning_a_switch_off…) | 다른 기능은 각 행의 시험 |
| 모든 기능 | 실제 폰 + Windows 노트북에서 눌러 보기 | 확인 불가(실기기 필요) | |

# 점검표 C — 미래 기능

- 자동시험: `:app:compileDebugKotlin :app:compileDebugAndroidTestKotlin :lbcore:test :app:testDebugUnitTest` 실행. 전체 1041개 중 1개 실패(`RelayFixTest` A2, 시간 초과, 이 점검표 범위 밖). 그 시험 묶음만 따로 돌리면 25개 모두 통과.
- 자동시험은 판단 논리(lbcore)만 확인한다. 센서·카메라·마이크·화면 모양·노트북 반응은 실기기에서 확인해야 한다. 화면 시험(androidTest)은 컴파일만 했다.

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 커서 겹침 | 기울기 커서가 터치패드와 동시에 커서를 움직임 | 결함 → 고침 | 손가락이 닿은 동안과 뗀 뒤 0.35초는 멈추고, 뗀 때의 자세가 새 기준. 자동시험 `FingerYieldTest` |
| 커서 겹침 | 카메라 손짓이 터치 중에도 커서·클릭·스크롤을 보냄 | 결함 → 고침 | 손가락이 닿으면 카메라가 누른 버튼을 놓고 '놓기'만 통과. 코드 확인(화면 코드라 자동시험 없음) |
| 커서 겹침 | 가리키기(절대 좌표)가 손가락을 가만히 댄 지 1초 뒤 커서를 끌어감 | 결함 → 고침 | 닿아 있는 동안 위치를 안 보냄. 코드 확인 |
| 커서 겹침 | 공중 마우스를 누른 채 터치패드 사용 | 결함 → 고침 | 코드 확인 |
| 커서 겹침 | 링(기능 메뉴)이 열린 동안 센서가 커서를 움직임 | 결함 → 고침 | 코드 확인 |
| 커서 겹침 | 커서 기능끼리 동시에 켜짐 | 자동시험 통과 | `FixUOTest` 전이표 시험 |
| 커서 겹침 | 기울기를 끈 뒤에도 커서 소유자로 남음 | 결함 → 고침 | 다음에 다른 기능을 켤 때 틀린 안내가 뜨던 것. 코드 확인 |
| 커서 겹침 | 화면 밖(홈·다른 화면·화면 꺼짐)에서 센서·카메라 커서가 계속 돎 | 코드 확인 | onPause·초점 잃음에서 센서 해제, onStop 에서 세션 종료. 앱 전역 `FxRuntime` 에는 커서를 움직이는 코드가 없음 |
| 커서 표시 | 켜진 커서 기능 크게 표시 + [모두 끄기] | 결함 → 고침 | 핸드폰 마우스 화면 위 주황색 줄. 표시 글은 `FingerYieldTest`, 화면 배치는 확인 불가(실기기 필요) |
| 커서 겹침 | "지직거림"이 실제 폰에서 사라졌는지 | 확인 불가(실기기 필요) | 노트북 입력 경로·전송 합치기 쪽 원인은 다른 팀 범위라 안 봄 |
| 미래 터치 | 켜기·잠금·1분 무조작·화면 이탈 | 자동시험 통과 | `FutureTouchTest` |
| 미래 터치 | 켜 둔 기울기·카메라가 마우스 화면에 다시 들어오면 잠금 풀린 채 되살아남 | 코드 확인 | 의도된 동작. 이제 위쪽 줄에 표시됨 |
| 여러 손가락 | 두 손가락 확대·축소, 네 손가락 | 자동시험 통과 | `FutureTouchTest` |
| 방사형 메뉴 | 길게 눌러 열기·칸 고르기·취소 | 자동시험 통과 | `FutureTouchTest` |
| 세 손가락 | 좌우 밀기 뒤로/앞으로·탭 전환 | 자동시험 통과 | `FutureTouchTest` |
| 기울기 스크롤 | 방향·기준 맞추기 | 자동시험 통과 | `FutureTouchTest`. 터치 중에는 스크롤도 멈춤 |
| 기울기 커서 | 방향·가로 회전 | 자동시험 통과 | `FutureTouchTest` |
| 흔들기 | 실행 취소/잠금, 오작동 억제 | 자동시험 통과 | `FutureTouchTest` |
| 폰 가리기 | 근접 센서 잠금 | 자동시험 통과 | `FutureTouchTest` |
| 가리키기·발표 | 각도→좌표, 휘두르기, 모드별 동작 | 자동시험 통과 | `AirPointerTest` |
| 가리키기·발표 | 실제 조준 정확도·속도 | 확인 불가(실기기 필요) | |
| 말로 창 조작 | 허용 명령만, 닫기 확인, 잠김 때 실행 안 함 | 자동시험 통과 | `JarvisCommandTest`, `FixUOTest` |
| 말로 창 조작 | 음성 인식·마이크 양보 | 확인 불가(실기기 필요) | 마이크 양보 코드는 확인함 |
| 카메라 손짓 | 떨림·점프 방지, 집기·끌기, 손 사라지면 놓기 | 자동시험 통과 | `HandAirTest` |
| 카메라 손짓 | 실제 손 인식, 터치하는 손이 앞 카메라에 잡히는 경우 | 확인 불가(실기기 필요) | |
| 손짓 리모컨 시험창 | 노트북에 아무것도 안 보냄 | 코드 확인 | |
| 홀로그램 창 카드 | 창 고르기·부채꼴·던지기 판정·확대 자르기 | 자동시험 통과 | `HoloModelTest` |
| 홀로그램 창 카드 | 확대 영상 세션을 화면 이탈 때 종료 | 코드 확인 | |
| 상태판 | 5초마다 요청, 못 받는 이유 표시, 가로 전체 화면 | 코드 확인 | 실제 값은 확인 불가(실기기 필요) |
| 던져서 보내기 | 밀기/당기기 판정, 쿨다운, 보내기 계획 | 자동시험 통과 | `FxTest`, `FxFixTest` |
| 던져서 보내기 | 3초 되돌리기, 앱이 화면에 없으면 클립보드 안 읽음 | 코드 확인 | |
| 허공에 그려 명령 | 모양 인식·허용 목록 | 자동시험 통과 | `FxTest` |
| 허공에 그려 명령 | 입력 세션 열고 10초 뒤 닫기 | 코드 확인 | |
| 눕히면 마우스 | 눕힘→열기, 세움→돌아가기 | 자동시험 통과 | `FxFixTest` |
| 눕히면 마우스 | 위쪽 끄기 줄이 새 표시 줄과 겹치지 않게 아래로 | 코드 확인 | 화면 모양은 확인 불가(실기기 필요) |
| 박수 명령 | 두 번 판정, 말소리·연속 박수 무시, 마이크 오류 | 자동시험 통과 | `FxTest`, `FxFixTest`, `FixUOTest` |
| 자리 지킴이 | 20초 비움 제안, 인식 실패 땐 잠그지 않음 | 자동시험 통과 | `FxTest`, `FixUOTest` |
| 자리 지킴이 | 실제 얼굴 인식 | 확인 불가(실기기 필요) | |
| FxRuntime | 켜진 기능에 필요한 센서만 켬 | 자동시험 통과 | `FixUOTest` |
| FxRuntime | 화면 밖 유지, 화면 꺼지면 쉼, 마이크·카메라는 화면에서만 | 코드 확인 | 제조사 절전의 영향은 확인 불가(실기기 필요) |
| 상시 알림 | [폰 동작 끄기] → 앱 전역 기능 모두 끔, 알림 다시 그림 | 코드 확인 | 마우스 화면 전용 커서 기능은 화면을 나가면 꺼지며, 화면 안 [모두 끄기]로 끔 |

# 점검표 D: 연결 · 노트북 앱 · 보안

이번 점검에서 돌린 것(별도 빌드 폴더): `cargo test --workspace`(lb-net 866 통과·4 제외, mtls 11, peer_server 10, lb-os 91, 데스크톱 12), `core`의 `cargo test`, 확장 `node --test`(20), `ui/*.js` `node --check`, `cargo fmt --check`, `clippy`(리눅스 전체, 윈도 대상 `lb-os`·`linkbridge-desktop`).
Android는 바꾸지 않아 빌드·시험하지 않았어요. 윈도 실기기와 Firebase 에뮬레이터에서는 아무것도 실행하지 않았어요.

| 기능 | 점검 항목 | 결과 | 비고 |
|---|---|---|---|
| 등록(페어링) | QR·수동 코드 전체 흐름, 숫자 비교 거절 | 자동시험 통과 (`pair::full_flow_qr_path_with_full_fingerprint_pin`, `full_flow_manual_path_without_pin`, `local_user_says_numbers_differ_…`) | 실제 폰 QR 촬영은 실기기 필요 |
| 등록 | 코드 추측·느린 연결·취소·시간 만료 | 자동시험 통과 (`pair::five_wrong_codes_end_the_mode_even_across_connections`, `slowloris_header_drip_is_cut_by_header_limit`, `mode_expires_after_120_seconds_by_fake_clock`) | |
| 등록 해제·초기화 | 꺼진 폰에 해제 보류·재전달, 반쪽 신원 복구 | 자동시험 통과 (`link::unpair_for_an_offline_phone_is_pending_and_redelivered_as_the_first_frame`, `appstore::half_identity_states_are_all_reported_as_broken_and_reset_recovers`) | |
| mTLS | 지문이 다르거나 ALPN·TLS 1.2인 상대 거절 | 자동시험 통과 (`server_rejects_wrong_client_fingerprint`, `client_rejects_wrong_server_fingerprint`, `tls12_client_rejected`) | |
| 재연결 | 끊긴 뒤 다시 연결, 백오프 | 자동시험 통과 (`link::lower_device_id_dials_immediately_and_reconnects_after_a_drop`, `reconnect_backoff_grows_and_resets_when_the_peer_reappears`) | |
| 절전 복귀 | 시간 공백 감지 → 연결 다시 맺기 | 자동시험 통과 (`link::resume_detector_flags_a_wall_clock_gap_over_five_seconds`, `resuming_closes_all_connections_and_resets_the_retry_counter`, `relay::r2_sleep_gap_marks_token_stale_and_reconnects`) | 실제 절전은 실기기 필요 |
| 와이파이 변화 | 주소 선택, 중계 즉시 재연결 | 자동시험 통과 (`netsel::virtual_names_are_skipped_and_wifi_wins`, `relay::b5_network_change_closes_stream_and_reconnects_at_once`) | 실제 망 전환은 실기기 필요 |
| 클립보드·글 받기 | 기본 꺼짐, 붙여넣기 별도 스위치, 크기·횟수 제한 | 자동시험 통과 (`quick::off_by_default_touches_nothing`, `paste_needs_its_own_switch_and_can_cancel`, `rate_limit_per_minute`) | 윈도 클립보드 동작은 실기기 필요 |
| 알림 미러 | 표시·답장 규칙·지우기·횟수 제한 | 자동시험 통과 (`notify_mirror::shows_valid_notification_once`, `reply_rules`, `dismiss_both_ways`, `rate_limited`) | 알림 창 모양은 실기기 필요 |
| 파일 전송 | 이어받기, 용량·실행 파일·속도 제한, 이름 평탄화 | 자동시험 통과 (`bigxfer::resume_after_reconnect_continues_from_acked_offset`, `gates_switch_size_blocked_free_space_busy_rate`, `quick::file_transfer_flattens_name_and_limits_extension`) | |
| 파일 저장 | 받는 폴더·임시 폴더가 바로 가기(정션)면 거절 | 결함 → 고침 | 임시 폴더(`.partial`)와 임시 웹 공유의 `다운로드\LinkBridge` 자체가 정션이면 통과됐음. 관리자 실행 때 시스템 폴더에 쓸 수 있었음. 정션 거절은 윈도 실기기 확인 필요 |
| 페이지 넘기기 | 주소 검사, 신뢰 사이트, 확인 카드 | 자동시험 통과 (`page_handoff::invalid_urls_get_ack_false_and_are_never_opened_even_for_trusted_hosts`, `untrusted_site_waits_for_the_user_and_open_once_opens_and_acks`, `open_command_is_built_without_a_shell`) | |
| 브라우저 조작(확장) | 토큰·Origin·Host 검사, 기본 꺼짐 | 자동시험 통과 (`tab_bridge::web_pages_and_wrong_hosts_are_rejected`, `cmd_and_result_need_the_token`, `web_control::disabled_refuses_everything_and_never_reaches_the_browser`, 확장 `node --test`) | 같은 계정의 다른 프로그램은 토큰을 읽을 수 있음(기존에 문서화된 한계) |
| 브라우저 조작(전용 창) | 끄면 거절, 사용자가 닫으면 다시 안 엶 | 자동시험 통과 (`cdp::backend_refuses_when_not_allowed_and_reports_state`, `child_exit_on_its_own_blocks_auto_reopen`) | 실제 브라우저 시험 4건은 제외(ignored) 상태 |
| 명령·글 실행 | 기본 꺼짐, 자유 명령은 승인, 잠금·음량은 승인 없음 | 자동시험 통과 (`cmd::off_by_default_refuses_everything`, `free_mode_runs_lock_and_volume_at_once_but_still_asks_for_the_rest`) | |
| 승인 규칙 | 폰 지문만 방식 유지, 위험 명령은 노트북 추가 확인, 만료 | 자동시험 통과 (`cmd::phone_only_runs_after_phone_approval_and_shows_command`, `dangerous_command_cannot_be_approved_by_phone_alone`, `approval_expires_after_a_minute`) | |
| 관리자 실행 · 명령 | 관리자면 셸·프로그램 실행 거절 | 자동시험 통과 (`cmdrun::elevated_app_refuses_to_run`, 리눅스) | 윈도 토큰 확인은 코드 확인 |
| 관리자 실행 · 열기 | 주소(페이지 넘기기·빠른 사이트·캡슐·동작 묶음), 검색 결과 파일, 확장 폴더가 관리자 권한으로 열림 | 결함 → 고침 | `lb-os::userproc`: 바탕화면(explorer) 토큰으로 낮춰 띄움. 실패하면 열지 않음. 명령줄 따옴표는 `userproc` 시험 통과, 윈도 동작은 실기기 필요 |
| 관리자 실행 · 등록 프로그램 | 동작 묶음의 프로그램이 관리자 권한으로 실행(목록 파일은 보통 권한으로 고칠 수 있음) | 결함 → 고침 | 위와 같음. 관리자 권한을 요구하는 프로그램은 실행 실패. 실기기 필요 |
| 관리자 실행 · 전용 브라우저 | 폰이 조작하는 전용 창·확장 안내 창이 관리자 권한 | 결함 → 고침 | 위와 같음. 실기기 필요 |
| 관리자 실행 · 종료/닫기 | 폰의 [닫기]·[강제 종료]가 관리자·시스템 프로세스까지 가능 | 결함 → 고침 | 앱이 관리자면 높은 권한(또는 못 읽는) 대상은 거절. 윈도 전용이라 자동시험 없음, 실기기 필요 |
| 관리자 실행 · 원격 입력 | 폰이 관리자 창(관리자 명령창 포함)을 조작 | 결함 → 못 고침 | 관리자 재시작의 목적 자체. 버튼 아래 경고 문구 있음(문구 보강함). 필요 없으면 앱을 다시 켜기 |
| 관리자 실행 · 설치 위치 | 사용자 폴더에 설치된 실행 파일을 바꿔치기하면 다음 [예] 때 관리자 획득 | 결함 → 못 고침 | 설치 방식 지정이 없어 NSIS 기본(사용자 설치)일 수 있음. 모두를 위한 설치(Program Files)로 바꾸는 것은 설치 방식 결정 필요 |
| 입력 검증 | 잘못된 JSON·큰 본문·허용 목록 밖 단축키 | 자동시험 통과 (`pair::malformed_json_and_duplicate_keys_are_refused`, `tab_bridge::oversized_body_is_refused`, `macro_safe::hotkeys_are_allowlisted_and_normalized`) | 화면 입력 경로(`screen.rs`)는 다른 팀 담당 |
| 안전 금고·내 자료 | 폴더 밖·링크 차단, 코드 파일 열기 차단 | 자동시험 통과 (`vault::symlinks_are_not_followed`, `vault::validate_root_rejects_bad_places`, `find::open_and_stage_guards`) | |
| 창 배치·캡슐 | 보호 창 닫기 거절, 복원은 노트북 확인 | 자동시험 통과 (`layout::protected_windows_are_marked_unclosable_and_close_is_refused`, `capsule::restore_needs_one_laptop_confirmation_listing_the_urls`) | |
| Firebase 릴레이 | 재연결·토큰 갱신·한도·끄기 | 자동시험 통과 (`relay::stream_drop_reconnects_and_nothing_is_missed`, `token_is_refreshed_before_expiry_and_stream_survives_auth_revoked`, `relay_off_switch_means_direct_only_and_does_not_touch_the_internet`, 모의 서버) | 실제 Firebase는 확인 불가 |
| Firebase 규칙 | 주인 계정만 읽기·쓰기 | 코드 확인 | 기본 거부 + `auth.uid` 조건. 규칙 시험은 에뮬레이터가 없어 안 돌림 |
| 트레이·창 닫기 | 닫으면 숨김, 트레이 없으면 최소화, 끝내기 | 자동시험 통과 (`tests::decide_by_mode_and_event`, `exit_is_blocked_only_in_keep_mode_right_after_hiding`, `quit_on_close_defaults_to_keep_running_and_persists`) | 트레이 아이콘 자체는 실기기 필요 |
| 자동 시작 | 로그인 때 `--hidden`, 처음 한 번 켜기 | 코드 확인 | 관리자 재시작 뒤에도 로그인 자동 시작은 보통 권한. 실제 로그인은 실기기 필요 |
| 단일 인스턴스 | 두 번째 실행은 기존 창 표시 | 코드 확인 | 관리자로 켜진 상태에서는 두 번째 실행이 창을 못 띄울 수 있음(트레이 사용 안내 있음). 실기기 필요 |
| 관리자 재시작 | 이전 앱 종료를 기다린 뒤 시작 | 자동시험 통과 (`tests::wait_pid_is_read_only_after_its_flag`, 인자 해석만) | UAC 흐름은 실기기 필요 |
| 노트북 UI | `invoke` 이름이 등록된 Tauri 명령인지, HTML 버튼·스위치가 JS에서 쓰이는지 | 코드 확인 | 스크립트 대조: 미등록 호출 0, 안 쓰이는 컨트롤 0, 없는 id 0. 화면에서 안 부르는 명령 2개(`quit_on_close_get`, `relay_login_check`)는 무해. 눌러 보는 시험은 안 함 |
