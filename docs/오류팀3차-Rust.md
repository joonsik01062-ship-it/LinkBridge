# 오류팀 3차 — Rust 쪽 지적 처리 (수정팀 U-Z)

모든 항목은 코드로 확인 후 수정. **실기기(Windows·맥) 미검증** — 리눅스 시험·clippy(`x86_64-pc-windows-gnu` lb-os)만 통과. `src-tauri` 의 Windows 전용 코드는 이 환경(mingw gcc 없음)에서 컴파일 확인을 못 했다.

| # | 결과 | 내용 |
|---|---|---|
| 1 | 고침 | `OsBackend.video` 플래그(`open`=켬, `begin_input`=끔). 영상 없는 세션(핸드폰 마우스)의 상대 이동은 `confine()&&video` 일 때만 모니터에 가두고, 아니면 가상 데스크톱 전체. 절대 좌표용 `mon` 은 유지. `index.html` 문구에 '화면 보기 때만' 명시. |
| 5 | 고침 | `capwatch::CaptureWatch::should_recover`(순수): 한 장 받은 뒤 8초 넘게 새 장 없음 + 그 뒤 15초 안에 입력 있음 → 복제 1회 재생성(`failures` 를 올려 기존 Failed 경로). 최소 간격 30초, 안 통하면 두 배씩(상한 5분). 입력 시각은 `capwatch::mark_input`(screen.rs inject). 시험 3개. GDI 강제는 부활시키지 않음. |
| 7 | 고침 | `grab::foreground_elevation()`(`Option<bool>`, 읽지 못함=None) 추가, `foreground_is_elevated` 는 그 위에서 None→true(가로채기 시작 거부용 안전한 쪽 유지). `InputTracker::note_foreground(Option<bool>)`: None 은 연속을 끊어 알림 오탐 방지. `wins.rs`: 토큰 ACCESS_DENIED 는 `elevated=true, elevated_known=false`(`Elev::Denied`). `batchc.rs:46`·`finround.rs:152` 의 `!w.elevated` 필터는 이런 창도 **제외**(건드리지 않는 안전한 쪽으로 유지), 폰 목록(`layout.rs`)은 known 일 때만 elevated 를 싣고, 캡슐 안내문은 '접근할 수 없는 보호 창 포함'으로 정정. |
| 8 | 고침(부분) | 입력 스레드의 '끝난 뒤 한 번 더 놓기'는 그 사이 새 세션이 열렸으면 건너뜀(새 세션 눌림 보호). 한계: 그 경우 옛 세션이 남긴 눌림은 새 세션 종료/[가운데] 때 놓인다. 시험 추가. 백엔드 `release_all` 시그니처(세대 번호)는 바꾸지 않음. |
| 9 | 고침 | `app.js`: `setCdpErr/clearCdpErr` — 12초 뒤·스위치 변경·전용 창 열기 성공/닫기 때 `dataset.err` 해제. |
| 10 | 고침 | `pid_maybe_alive`: 리눅스 `/proc`, 그 밖 유닉스는 `kill -0`(stderr 'No such process' 일 때만 죽음, 실행 실패·권한 거부는 살아 있다고 봄), 윈도는 참. 시험(`kill_says_dead`). |
| 시험 | 고침 | `restart_right_after_cancel`: 가짜 브라우저가 hang 파일로 매달린 동안 재요청 → `starting()`·`restart_wanted` 를 단언한 뒤에 풀어 두 경로 구분. 실시간 상한 40→120초. `first_frame` 시험: 두 번째 장은 '첫 장보다 크고 요청 한도 이내'로 완화. |
