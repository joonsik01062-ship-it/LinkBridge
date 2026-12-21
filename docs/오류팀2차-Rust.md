# 오류팀 2차 지적 — Rust 쪽 처리 결과

모두 Linux 에서 시험만 했다. **Windows 실기기 미검증**(윈도 전용 코드는 `x86_64-pc-windows-gnu` clippy 로 lb-os 만 컴파일 확인; `src-tauri/src/screen.rs` 의 윈도 분기는 이 환경에서 컴파일하지 못해 눈으로만 확인).

| # | 항목 | 결과 |
|---|---|---|
| 1 | `OsBackend.mon` 세션 간 낡음 | 고침. 영상 없는 세션 `begin_input` 에서 비우고 새로 probe(`lb_os::held::refresh_mon`). 시험: `refresh_mon_drops_stale_area_between_sessions`. |
| 2 | `process_elevated` ACCESS_DENIED | 고침. 프로세스는 열렸는데 토큰 열기가 5(ACCESS_DENIED)면 `Some(true)`, 그 밖은 `None`(`elevation_from_open_error`; 시험 포함). |
| 3 | GDI 재확인 장이 DXGI 장과 달라 깜빡임·비용 | 단순화. 첫 장 이전에만 GDI 강제, 받은 뒤 2초 GDI 재확인 삭제(`capwatch`, `last_forced` 복제 제거). DXGI 끊김은 기존 `Failed` 재생성 경로. 시험 갱신: `once_a_frame_arrived_gdi_is_never_forced_again`. 부작용: DXGI 가 에러 없이 조용히 멈추는 드문 경우의 보험이 없어졌다(실기기 확인 필요). |
| 4 | `start_async` 가 stop 직후 재요청을 무시 | 고침. 취소 뒤 들어온 요청을 `restart_wanted` 로 기억해 띄우던 쪽이 끝나면 이어서 띄움. 시험 `restart_right_after_cancel…` 를 `start_async` 경로로 교체. |
| 5 | 시작 느린 ack·둘째 장 rtt 가 예산 오염 | 고침. 시작 구간 느린 확인은 표본 제외(bytes=0), 표본 rtt 는 보낸 시각을 직전 확인 시각 이후로 보정. 시험 2개 추가(예산 오염 단언 포함). |
| 6 | 트레이 "폰 조종 중" 이 보기 전용에도 | 고침. `phone_controlling = active && control`. 시험 추가. |
| 8 | `mouse_move_rel_in` 가속 가장자리 넘침 | 보류(문서만). 코드로 넘침을 확인하지 못했고 Windows 포인터 가속은 실기기에서만 재현된다. 이동 후 `area` 로 한 번 더 고정하는 안을 실기기에서 확인할 것. |
| 9 | 취소가 `last_err` 안 지움 | 고침(Cancelled 두 분기에서 지움). |
| 10 | `SingletonLock` 낡은 링크 영구 보호 | 고침(Linux 한정). 링크 대상 "호스트-PID" 의 PID 가 `/proc` 에 없으면 안 쓰는 중으로 봄. PID 를 못 읽거나 다른 OS 면 계속 보호. 시험 추가. |
| 12 | `close_protected` | 고침. `sechealthui.exe` 추가, 브라우저 exe 는 제목 규칙 제외. 시험 추가. |
| 13 | `FIRST_PCT` | 고침: `pct.min(FIRST_PCT)`(시험은 따로 추가하지 않음). |
| 14 | `release_all` 과 `inject` 경합 | 고침. 세션 종료(stop 표시) 뒤에는 남은 입력을 넣지 않고, 넣는 도중 끝났으면 `release_all` 을 한 번 더. 시험 `input_arriving_while_the_session_ends_is_not_left_pressed`. |
