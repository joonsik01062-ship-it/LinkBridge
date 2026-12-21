# 오류팀 2차 지적(Android) 처리 결과

모두 실기기(펜·손바닥·센서·전화·이어폰·Wi-Fi)에서는 확인하지 못했다. 순수 부분은 lbcore 시험으로만 확인했다.

| # | 내용 | 결과 |
|---|---|---|
| 1 | 펜 획 중 손바닥이 닿고 펜이 먼저 떨어지면 `ptr up` 이 안 감 | **고침.** 순수 `PenTouchTracker`(펜 pointerId 추적) 신설. `ScreenViewerActivity.penTouch` 가 DOWN·POINTER_DOWN 모두에서 `getToolType(actionIndex)==STYLUS` 검사, MOVE 는 `findPointerIndex(penId)`, POINTER_UP 에서 펜 id 면 `pen.up()` 으로 마감. 손바닥이 먼저 닿은 뒤 펜이 와도 펜 경로(손가락 경로의 길게누름·끌기는 마감). 펜이 끝난 뒤 남은 손바닥 이벤트는 새 DOWN 까지 삼켜 가짜 클릭을 막음. 시험: `PenTouchTrackerTest`(펜 먼저 뗌, 손바닥 먼저, 손바닥 먼저 닿고 펜, 취소). |
| 2 | HOVER_EXIT 에서 로컬 커서 예측 해제 | **고침.** `penEnd()`(= `cursor.onLocalEnd`, `cursorOn` 일 때만). |
| 3 | 설정 PadValuesCard 값 갱신 안 됨, 가속도 센서 없는 기기 | **고침.** ON_RESUME 마다 다시 읽음. 가속도 센서 없으면 기울기 라벨 "지원 안 함". |
| 4 | ImmersiveBars REHIDE_MS 1200 | **고침.** 2800ms, 터치 중(윈도 콜백 dispatchTouchEvent 로 추적)에는 500ms 씩 미룸. |
| 5 | PcmQueue.trim 이 한도 초과 허용 | **고침.** 한도가 100~120 이면 목표+20 이 한도를 넘을 수 있었음 → 남길 양을 `min(목표+20, 한도)` 로. 시험 `어떤 한도에서도 쌓인 양이 한도를 넘지 않는다`. 슬라이더 문구는 이미 "대기 소리 한도, 전체 지연은 더 큼"이라 그대로. |
| 6 | JarvisVoice.giveUp 문구 | **고침.** 확인 대기가 없으면 "아래 버튼" 안내 제외. |
| 7 | AudioCastPlayer 이전 writer 가 새 세션 필드를 읽는 경합 | **고침.** 세션마다 새 `AtomicBoolean`·큐를 만들어 writer 스레드에 직접 넘김(`running` 전역 제거). `gate` 는 여전히 공유지만 alive 확인 뒤에만 쓴다. |
| 8 | SeqTracker 스레드 공유 | **고침.** 메서드 `@Synchronized`, `missing` `@Volatile`. |
| 9 | PointerOwner 문구 | **고침(문구만).** 조사 없는 문장 `reasonText`. |
| 10 | AirWand onUse(keepAlive) 가 센서 주기로 불림 | **고침.** 순수 `WandUseGate`(이동량 150/10000 이상일 때만), 휘두르기는 항상. 시험 있음. |
| 11 | ScreenViewer onStop 의 wifiLock/RefreshRequest 해제 | **보류(의도 기록).** keepOnStop 이어도 풀고 onStart 에서 다시 잡음. 가는 화면이 자기 잠금을 잡고, 도구 탭 등에서 최대 10분 배터리 소모를 피하려는 것. 전환 직후 지연 튐은 실기기 미확인. 주석으로 남김. |
| 12 | LinkWifiLock 생성 runCatching | **고침.** 생성·acquire·release 모두 runCatching. |
| 13 | confirmAnswer '응 닫아주세요' | **고침.** YES 정규식에 `닫아주세요/해주세요/실행해주세요/확인해(줘/주세요)` 추가, 부정어 우선 유지. 시험 추가. |
| 14 | BlockThrottle 문서 | **고침.** 존재하지 않는 `[clear]` 언급을 실제 동작(`reset`: 새 세션 때)으로 정정. |
| 15 | FxSupport 주석 | **고침.** 재등록 시 근접·조도 값 유지/지움 규칙을 실제 코드대로. |
| 16 | HandIdleLock @Volatile | **고침.** |
| 17 | 문구 | **고침.** ScreenLockCard 문장·앱 고정 안내("화면 보기를 끝내면 앱 고정도 풀려요"; 기기별 해제 제스처는 확인 못 해 쓰지 않음), ScreenPenCard 에 "화면 보기를 새로 열 때부터 적용", PointerHub 토스트(조사 없음), 기울기가 소유권 상실로 꺼져 설정에 저장되는 경우 토스트에 "설정에도 꺼짐으로 저장돼요", 데스크톱 `tools_b.js` "노트북 지킴이가 켜져 있어요"(이 문구를 보는 시험 없음). |
