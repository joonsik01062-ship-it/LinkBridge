# 맥 선점검 체크리스트 (갤럭시↔Windows 노트북에서 실제로 겪은 문제 → 맥에서 같거나 비슷한 문제가 없는지 확인)

사용자 지시(2026-12-08): 단계가 끝날 때마다 오류팀·테스터팀이 자동 확인하고 수정팀이 고친다. 맥은 이 목록의 문제와 같거나 비슷한 것이 없는지 **미리** 점검한다(맥 실행은 이 환경에서 불가하므로 코드·설정·문서 점검 + CI 빌드).

| # | 실제로 겪은 문제 (Windows/갤럭시) | 맥에서 비슷한 위험 | 점검 방법 |
|---|---|---|---|
| 1 | 방화벽/네트워크 프로필(공용 Wi-Fi)이 수신 연결·mDNS(UDP 5353)를 막음 | 맥 방화벽(앱 수신 허용 창), **로컬 네트워크 권한**(Info.plist NSLocalNetworkUsageDescription·NSBonjourServices; 미허용 시 mDNS·LAN 연결이 조용히 실패) | Tauri 번들 Info.plist에 키 존재 확인, 거부 시 화면 안내 문구 |
| 2 | 폰 쪽 TLS 라이브러리가 ALPN을 무시(Conscrypt) | rustls는 ALPN 지원하나 ALPN 불일치·미협상 처리 경로 확인 | 핸드셰이크 후 ALPN 게이트가 맥 빌드에도 적용되는지 |
| 3 | Windows 소켓 오류 코드·문구가 다름(10053/10054) → 문자열 비교 재시도 실패 | 맥/리눅스는 errno 문구가 또 다름(ECONNRESET, "Connection reset by peer", EPIPE) | 오류를 **문자열이 아니라 ErrorKind/errno**로 판별하는지, 시험이 문구에 의존하지 않는지 |
| 4 | 개인키·비밀 저장: 자격 증명 관리자 | **키체인 접근 팝업/거부, 서명 없는 앱의 접근 제어 목록(ACL)이 업데이트마다 바뀌어 팝업 재발**, 잠금된 키체인 | keyring 사용 경로의 실패 시 안내, 읽기 실패와 '없음' 구분(1.2) |
| 5 | 앱 서명 불일치로 업데이트 설치 실패(폰) | 서명 없는 맥 앱: Gatekeeper 차단("손상됨"/확인 안 된 개발자), 격리 속성(xattr), Apple Silicon에서 ad-hoc 서명 필요 | 번들에 ad-hoc 서명(codesign -s -) 적용 여부, 첫 실행 안내문(우클릭 열기/xattr -cr) 문서화 |
| 6 | 권한 콜백 버그(폰, 재구성 후 콜백 소실)·권한 거부 UX | 맥: **화면 기록·손쉬운 사용·알림** 권한은 거부/재요청 흐름이 OS 설정 앱으로 가야 함, 업데이트마다 재요청 | 권한 없을 때 기능 비활성+안내(동작 안 하는 버튼 금지) |
| 7 | 키가 없어 생기는 예외(폰: 재설치 후 키 사라짐) | 맥: 키체인 항목은 남고 파일만 지워진 반쪽 상태(반대 경우도) | identity_state/reset 경로가 맥에서도 동작, 반쪽 복구 시험 |
| 8 | 창 닫기=종료로 오해, 트레이 상주 | 맥은 **메뉴 막대 앱**, Dock·Cmd+Q·창 닫기 규칙이 다름, 로그인 항목(자동 시작)은 SMAppService/LaunchAgent | 닫기 동작·자동 시작 방식이 OS별 분기인지 |
| 9 | 포트 고정/랜덤(폰 포트 매번 변경) 혼동 | 맥도 같은 포트 사용 시 충돌·이전 인스턴스 | 단일 인스턴스, 포트 안내를 화면에 표시 |
| 10 | 디스크·빌드 환경(Linux만 가능) | 맥 빌드는 CI(macos-latest)에서만 확인 가능 | CI의 mac 빌드·시험 성공 확인, 맥 전용 코드는 `cfg(target_os)`로 분리하고 Linux에서 컴파일 검사 |
| 11 | 파일 경로·줄바꿈·대소문자(Windows 예약어, 대소문자 무시) | 맥은 대소문자 구분 안 하는 APFS 기본, **NFD 유니코드 정규화**(한글 파일명이 분해형으로 저장) | 파일 이름 검사(Filename)와 전송에서 NFC/NFD 처리 |
| 12 | 시계·시간대, 절전/잠자기 후 연결 끊김 | 맥 잠자기(덮개 닫음) 후 소켓 죽음, 깨어날 때 네트워크 변경 | 재연결 로직이 잠자기 복귀를 처리, PING 판정이 시계 점프에 안전(단조 시계) |
| 13 | mDNS 라이브러리 동작(Windows) | 맥은 시스템 mDNSResponder와 **충돌/중복 광고**, 다중 인터페이스(Wi-Fi+이더넷+VPN) | 인터페이스 선택·광고 이름 충돌 처리 |
| 14 | 시험 전용 기능(open-pin-test)이 제품에 켜짐 | 동일 | 제품 빌드 feature 점검 |

## 수정 반영(2026-12-08, 노트북 수정 부서) — 위 항목의 처리 상태
| # | 처리 | 근거 |
|---|---|---|
| 1 | 코드·문서 반영, **실기기 미확인**: Info.plist 키는 CI가 `plutil -p`로 확인, 화면에 맥 전용 "로컬 네트워크" 안내와 방화벽 안내 | `.github/workflows/build-desktop.yml`, `local_network_hint_rules` |
| 3 | 반영: 재시도는 `ErrorKind`로 판별(`is_transient_kind`), TLS 거절은 오류 종류로 판별 | `pair_tests.rs connect_alpn`, `cert_rejection_is_recognized_by_error_type_not_text` |
| 4 | 반영: 엔진 시작(신원 읽기 포함)을 별도 스레드에서, 화면·트레이에 "시작하는 중"과 [다시 시도], 맥 문구 "키체인 팝업에서 '항상 허용'" | `src-tauri/src/lib.rs`, `appstore::ERR_SECRETS` |
| 5 | 반영: `tauri.conf.json`의 `signingIdentity: "-"`, CI가 `codesign -dv --verbose=4`와 `codesign --verify --deep --strict` 실행, README "맥에서 처음 실행" | 맥 CI 실행 결과 확인 필요 |
| 7 | 기존 `identity_status/identity_reset` 유지, 초기화는 폰에 UNPAIR를 보낼 수 없다는 안내를 화면에 표시 | `ui/index.html` |
| 8 | 반영: Cmd+Q 통과, 숨김 직후 종료 요청만 차단, `RunEvent::Reopen`으로 창 열기, 템플릿 트레이 아이콘, 처음 닫을 때 안내 1회, 맥 "로그인 항목" 문구. 활성화 정책(Accessory)은 그대로 둠(득실은 `OPEN_QUESTIONS.md` D-12). 자동 시작은 `/Applications`·`~/Applications`에서만 | `should_block_exit`, `mac_autostart_only_under_applications_folders` |
| 11 | **미처리(기록만)**: 파일 이름 NFC/NFD(파일 전송을 만들 때), `truncate_txt_name`의 NFC 고려 | `OPEN_QUESTIONS.md` D-13 |
| 12 | 반영: 벽시계 5초 건너뜀을 절전 복귀로 보고 연결을 닫고 재시도 0으로 | `resume_detector_flags_a_wall_clock_gap_over_five_seconds`, `resuming_closes_all_connections_and_resets_the_retry_counter` |
| 13 | 반영: IPv6 끔, 맥 가상 인터페이스 제외, 주소 집합 비교·순위, 광고 이름 중복 거절 | `netsel.rs` 시험, `address_order_change_alone_does_not_bypass_the_backoff_but_a_new_address_does` |
| 14 | 반영: `src-tauri`는 `open-pin-test`를 더 이상 켜지 않고 `dev-tools`(기본 꺼짐)만 켠다. CI가 `cargo tree -e features`로 릴리스 그래프를 검사 | `build-desktop.yml` |

## 맥 첫 실행 점검표 (실기기에서 사람이 하나씩 확인, 총 13단계)
맥북을 처음 받았을 때 아래 순서대로 눌러 보고, 되면 [ ]에 표시합니다. 안 되면 그 줄의 번호와 화면을 알려 주세요.
- [ ] 1. GitHub Actions의 `build-desktop`에서 맥 결과물(`LinkBridge-macos-app.zip` 또는 `.dmg`)을 내려받습니다.
- [ ] 2. 앱을 **응용 프로그램** 폴더로 끌어다 놓습니다.
- [ ] 3. 앱을 **Control 키를 누른 채 클릭 > 열기**로 엽니다. "확인되지 않은 개발자" 창에서 [열기]. (막히면 시스템 설정 > 개인정보 보호 및 보안 > [그래도 열기])
- [ ] 4. **키체인 팝업**이 뜨면 맥 로그인 암호를 넣고 **[항상 허용]**을 누릅니다. 그동안 화면 맨 위에 "시작하는 중"이 보이는지 확인합니다.
- [ ] 5. "로컬 네트워크" 허용 창이 뜨면 **허용**합니다. (안 떴으면 시스템 설정 > 개인정보 보호 및 보안 > 로컬 네트워크에서 LinkBridge가 켜져 있는지 확인)
- [ ] 6. 방화벽 팝업("들어오는 연결을 허용할까요?")이 뜨면 **허용**합니다.
- [ ] 7. 화면 위쪽 **메뉴 막대**에 LinkBridge 아이콘이 보이고, 밝은 막대·어두운 막대 모두에서 잘 보이는지 확인합니다.
- [ ] 8. 창을 닫으면(빨간 점) "창을 닫아도 앱은 꺼지지 않아요" 안내가 **한 번** 나오고, 아이콘이 메뉴 막대에 남는지 확인합니다. 독(Dock)의 앱 아이콘을 누르면 창이 다시 열리는지도 봅니다.
- [ ] 9. [폰 등록하기]로 폰을 등록합니다(QR 또는 코드). 등록 뒤 화면 맨 위 한 줄이 "🟢 폰 1대 모두 연결됨"으로 바뀌는지 봅니다.
- [ ] 10. 맥북 덮개를 닫았다가 열어 봅니다. 잠시 뒤 다시 🟢가 되는지 확인합니다(절전 복귀).
- [ ] 11. 폰에서 이 맥북을 지워 봅니다. 맥북 화면에 "상대가 연결을 해제했어요. 다시 등록이 필요해요"가 뜨는지 확인합니다.
- [ ] 12. 설정에서 **자동 시작**을 켜고 시스템 설정 > 일반 > **로그인 항목**에 LinkBridge가 들어갔는지 봅니다. 다운로드 폴더에서 실행한 상태라면 "응용 프로그램 폴더로 옮긴 뒤 켜 주세요"가 보이는지도 확인합니다. 로그아웃 후 다시 로그인하면 창 없이 메뉴 막대에만 뜨는지 봅니다.
- [ ] 13. 메뉴 막대 아이콘 > **끝내기**(또는 Cmd+Q)로 끝냅니다. 폰 앱이 "상대가 앱을 껐어요"를 보여 주는지, 다시 켜면 다시 연결되는지 확인합니다.
