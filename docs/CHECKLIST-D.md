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
