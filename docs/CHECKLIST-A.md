# 확인표 A: 마우스·화면·입력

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
