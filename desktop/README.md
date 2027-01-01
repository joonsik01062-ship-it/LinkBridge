# LinkBridge 노트북 앱 (맥·Windows 공용, Tauri 2)

## 구조
- `ui/` 바닐라 HTML/CSS/JS(빌드 단계 없음). 좌측 목록(기기/전송/설정) + 우측 상세, 다크/라이트, 한국어. 동작하지 않는 기능은 "준비 중"으로 비활성 표시.
- `lb-net/` Tauri 무관 Rust 크레이트: 자체서명 P-256 인증서(rcgen)와 지문(SPKI DER SHA-256, lb-core 사용), keyring 저장 시도, rustls 1.3 지문 고정 mTLS(ALPN `lb/1`), mdns-sd 광고·탐색. `cargo test -p lb-net`로 검증(`--features open-pin-test`도 통과). `open-pin-test`는 **시험 전용**(상대 지문을 확인하지 않는 연결을 허용)이라 제품 앱은 켜지 않는다.
- `src-tauri/` Tauri 앱: 트레이 상주·자동 시작·단일 실행·상시 연결 시작과 화면 명령, **개발자 전용** 실험 화면·명령은 cargo feature `dev-tools`(기본 꺼짐)를 켠 빌드에만 들어간다. 릴리스에는 `open-pin-test`도 `dev-tools`도 없다(CI가 `cargo tree -e features`로 확인). `../core`(lb-core)와 `lb-net`에 의존.

## 기기 등록(페어링, 기존 기기 역할)
노트북이 페어링 모드를 켜고 코드·QR을 보여 주면, 폰(새 기기)이 연결해 숫자 6자리(SAS)를 맞춰 보고 등록한다(규격 4장).
- 화면: `기기` 탭의 **폰 등록하기** 카드 -> [폰 등록 시작] -> QR + 코드(4-4-4-4) + 주소 + 남은 시간 + 단계 표시 -> 숫자 6자리(123 456처럼 3자리씩)와 [같아요][달라요](누를 수 있을 때만 켜짐) -> 결과. 접이식 '폰이 연결을 못 할 때' 도움말(같은 Wi-Fi, 공용 Wi-Fi·기기 간 통신 차단, VPN, Windows 방화벽). 아래 **등록된 기기** 목록과 "이 노트북에서 삭제"(두 번 눌러 확인).
- 코드: `lb-net/src/pair.rs`(ALPN `lb-pair/1` 서버, 규칙은 전부 `lb_core::pair_state::PairingMode`가 강제), `lb-net/src/appstore.rs`(저장), `src-tauri/src/lib.rs`(`pair_start/pair_status/pair_decide/pair_cancel/devices_list/device_remove`), `ui/`.
- 모드는 사용자가 켠 동안만 포트를 연다(47810 우선, 안 되면 임의). 120초가 지나거나, 코드가 모드 전체에서 5번 틀리거나, 완료·실패·취소(그만하기, 다른 탭으로 이동, 창 닫기, 앱 종료)하면 바로 포트와 mDNS 광고(`m=pairing`)를 닫고 코드를 버린다. 연결은 PAIR_REQUEST를 보낸 진행 중 1개(나머지는 ERR_PAIR_BUSY, 요청 전 연결은 새 연결이 밀어냄, PAIR_REQUEST 전 유휴 5초, 핸드셰이크 중 연결 2개·같은 IP 1개), 8대여도 이미 등록한 폰의 다시 등록은 허용, 사설 주소(10/8, 172.16/12, 192.168/16, 169.254/16, IPv6 ULA·링크로컬)에서 온 연결만 받는다. **IPv6 수신은 아직 하지 않는다**(IPv4 `0.0.0.0`만 연다, 판정 함수만 IPv6 주소를 안다).
- 보안: 상대 공개키가 TLS 인증서 키와 다르면 거부, 코드 증거에 TLS exporter가 묶여 있어 다른 연결로 옮겨 쓸 수 없음, 서명은 `verify_peer_confirm` 한 곳에서만 검증, 양쪽 확인이 끝나도 '대기'이고 **RELAY_KEY(32바이트 난수)에 대한 폰의 `ok:true` 응답을 받은 뒤에만** 저장한다(응답 없음·거절·끊김이면 아무것도 저장하지 않고 실패로 알림). 페어링 연결은 PAIR_*/RELAY_KEY/ERROR/BYE 외에는 처리하지 않는다(그 밖의 유형은 ERR_PRE_AUTH_TYPE).
- 저장 위치: 목록(이름·종류·공개키·지문·key_epoch·등록 시각·삭제 기록)은 앱 데이터 폴더의 `devices.json`, 이 기기의 키·기기별 `relay_key`는 OS 보안 저장소(맥 키체인/Windows 자격 증명 관리자). 삭제는 목록에서 지우고 key_epoch 하한(`revoked`)을 남기며, 상대 폰에 해제(UNPAIR)를 알린다(꺼져 있으면 30일 보류, 아래 '상시 연결'). 신원이 반쪽이면 화면에서 [초기화하고 다시 시작](2단계 확인, 등록 기기도 지워짐).
- 지금 안 되는 것: 백업 복원 감지(규격 1.2), IPv6 수신. RELAY_KEY 재전송은 불필요로 확정(규격 4.8). `desktop/OPEN_QUESTIONS.md` 참고.

### 시험용 명령줄 `pair_cli` (안드로이드 상호운용 시험)
```
cargo build -p lb-net --example pair_cli --features open-pin-test
pair_cli serve [--store-dir DIR] [--host IP] [--port N] [--mdns] [--timeout-secs N]
```
페어링 모드를 켜고 stdout에 한 줄씩 출력한다: `CODE <16자>`, `ADDR <ip:포트>`, `FP <hex64>`, (SAS가 나오면) `SAS <6자리>` — SAS는 자동으로 "같아요" 처리 — 성공하면 `PAIRED <device_id>` 후 종료 코드 0, 실패는 `FAILED <사유>`(종료 1), 시간 초과 `FAILED 시간 초과`(종료 2, 기본 300초). 기본 주소는 127.0.0.1이고 루프백 연결을 받는다(시험 전용이라 feature `open-pin-test` 필요, 제품 앱은 이 옵션을 쓰지 않는다). 저장소는 `--store-dir`(없으면 임시 폴더)이며 비밀도 그 폴더의 파일에 둔다(OS 보안 저장소 아님).

## 상시 연결(ALPN `lb/1`)과 앱 상주
앱을 켜면 사용자가 버튼을 누르지 않아도 등록된 폰을 같은 Wi-Fi에서 찾아 연결하고, 끊기면 알아서 다시 연결한다(규격 3·4.6·4.7·8·11장).
- 코드: `lb-net/src/link.rs`(엔진 `LinkEngine`), `lb-net/src/link_tests.rs`(47개), `appstore.rs`(보류 UNPAIR·ACK 전용·마지막 연결 기록 `links.json`), `src-tauri/src/lib.rs`(트레이·자동 시작·단일 실행·명령), `ui/`.
- **한 포트, ALPN 분기(규격 3.1)**: 엔진이 포트(47810 우선, 안 되면 임의)를 평상시 계속 열어 두고 TLS ClientHello의 ALPN을 보고 `lb/1`은 엔진이, `lb-pair/1`은 등록 모드(`PairSession::start_attached`+`LinkEngine::attach_pairing`)로 넘긴다. 등록 모드가 아닐 때의 `lb-pair/1`은 ERR_PAIR_NOT_IN_MODE(2007). 엔진이 꺼져 있으면(스위치 끔) 등록은 예전처럼 자기 포트를 연다. 통합이냐 최소 변경이냐는 규격이 우선이라 통합으로 갔다(이유는 `OPEN_QUESTIONS.md` D-1).
- **지문 고정**: `lb/1` 핸드셰이크에서 클라이언트 지문이 등록 목록에 없으면 프레임을 읽지 않고 끊는다. 예외는 UNPAIR를 보류 중인 기기와 "ACK 전용"으로 30일 기억하는 기기(첫 프레임 UNPAIR만 처리, 4.7). DEVICE_INFO의 device_id는 지문에 매핑된 기기와 같아야 한다(다르면 `ERR_AUTH_FAILED` 2001로 닫고 상시 연결 상태에는 "인증 실패"로 표시). 상대가 우리 인증서를 TLS 경고(`unknown_ca`·`bad_certificate`·`certificate_required`)로 거절하면 "상대가 연결을 해제했어요. 다시 등록이 필요해요"로 보여 준다.
- **누가 먼저 거는가(규격 3.3 확정)**: `device_id`가 더 작은 기기가 상대를 발견하는 즉시 건다. 큰 기기는 10초 동안 연결이 안 생길 때만 예비로 건다. 폰 쪽 구현도 같아야 한다.
- **하트비트**: DEVICE_INFO 교환 직후 첫 PING, 이후 15초마다. 45초 동안 아무 프레임도 없거나 보낸 PING이 45초 넘게 응답 없이 남아 있으면 끊김. 폰이 화면 꺼짐으로 PING 간격을 늘리면(30초 이상) 따른다(최대 120초, 끊김 판단은 3배).
- **재연결**: 1초부터 2배씩 최대 60초, ±20% 무작위, 30초 넘게 유지된 연결 뒤에는 처음부터. mDNS가 바뀐 주소를 알려 주면 바로 시도. 노트북의 IP가 바뀌면 연결을 닫고 mDNS를 다시 시작. 마지막으로 성공한 주소로의 직접 시도가 보조.
- **중복 연결**: 새 연결이 이긴다. 10초 안에 서로 건 교차 연결이면 작은 `device_id`가 건 연결을 남긴다.
- **상태**: 기기마다 찾는 중/연결 중/연결됨/끊김/인증 실패(상대가 해제). 화면에는 🟢 연결됨, 🟡 연결 중, ⚪ 연결 안 됨 + 이유 한 줄(처음 15초는 연결 중으로 보인다).
- **mDNS**: 평상시 `m=ready`로 광고, 등록 모드면 `m=pairing`. 등록된 기기가 하나라도 연결돼 있지 않을 때만 탐색한다.
- **한도(pair.rs 이상으로 엄격)**: 연결 스레드 24, 핸드셰이크 중 6개·같은 IP 2개(자리는 접속 번호로 관리), 아웃바운드 8개, 사설 주소만 받음. ClientHello는 첫 바이트 3초·최대 16 KiB. 인증 전: 프레임 16 KiB 한도·유휴 15초·넘길 수 있는 비치명 프레임 4개. 인증 후: 프레임 하나에 30초만 적용(느린 폰 허용), 잘못된 프레임 60초에 20개·PING 5초에 10개를 넘으면 종료. 스레드와 슬롯은 RAII 보호자로 연결 스레드가 패닉해도 정리된다(시험 `a_panic_in_a_connection_thread_releases_counters_and_state`).
- **절전 복귀·네트워크 변경**: 벽시계가 5초 넘게 건너뛰면(절전 복귀) 모든 연결을 닫고 재시도 횟수를 0으로 되돌려 바로 다시 찾는다. 같은 IP 집합이 순서만 바뀐 것은 새 주소로 보지 않는다. mDNS는 IPv6를 끄고, 맥의 가상 인터페이스(utun·bridge·awdl·llw 등)와 VPN/docker 주소는 광고·탐색에서 뺀다(`lb-net/src/netsel.rs`).
- **request_id**: 연결 단위로 엄격 증가를 검사하고, 기기별 영속 하한은 연결을 시작할 때만 비교한다(규격 1.2). 상대가 1007을 돌려주면 카운터를 올려 한 번만 다시 연결한다.
- **UNPAIR(4.7)**: [이 노트북에서 삭제]는 목록에서 지우고, 폰이 연결돼 있으면 UNPAIR를 보내 ACK를 받으면 끝, 꺼져 있으면 30일 동안 보류했다가 폰이 다시 접속하거나(핸드셰이크는 받고 첫 프레임으로 UNPAIR만 보냄) **주소를 알면 노트북이 바로 걸어서 전달한다**(누가 먼저 거는가 규칙은 적용하지 않고 양쪽 모두 즉시; 해제 때 마지막 주소를 보류 기록에 저장해 앱을 다시 켜도 그 주소로 건다). 이 "걸어서 전달"은 구현되어 있고 시험(`pending_unpair_is_dialed_immediately_even_by_the_bigger_device_id`, `pending_unpair_keeps_the_last_address_and_a_restarted_engine_dials_it`)이 확인한다. ACK는 10초 기다린다. 받은 UNPAIR는 `unpair_id` 중복 제거·`key_epoch` 바인딩(오래된 것은 ACK만)으로 처리하고 화면에 "해제했어요" 알림을 띄운다.
- **RELAY_KEY 재전송은 만들지 않았다(불필요)**: 저장이 `ok:true` 응답 뒤에만 일어나므로 다시 보낼 대상이 없다. 근거는 규격 4.8.
- **상주(src-tauri)**: 트레이 아이콘(열기 / 연결 상태 한 줄 / 끝내기). 창 닫기(X)는 설정 `quit_on_close`를 따른다: **기본(꺼짐)은 창만 숨기고 트레이에 남아 폰 조종이 계속된다**(2026-12 변경, 옛 설정 파일은 한 번만 이 기본으로 옮김: `close_default_migrated`), 켜면 닫을 때 앱도 완전히 종료(엔진을 멈춰 폰에 BYE 후 종료)한다(열려 있던 등록 모드는 어느 쪽이든 끝냄). 최소화는 항상 창만 내리고 연결 유지. 트레이 [끝내기]·맥 Cmd+Q는 항상 완전 종료. 트레이 아이콘은 종료 모드에서도 앱이 켜져 있는 동안 상태 표시용으로 남는다. 자동 시작(`--hidden`)은 창 없이 트레이로 시작하니 이 설정과 부딪히지 않는다(창을 열었다 닫을 때부터 설정을 따름). 두 번째 실행은 기존 창을 보여 준다(`tauri-plugin-single-instance`). 로그인 자동 시작은 처음 실행 때 기본 켬이고 설정에서 끌 수 있다(`tauri-plugin-autostart`, 자동 시작은 `--hidden`으로 창 없이 트레이에서 시작). **맥은 앱이 `/Applications` 또는 `~/Applications`에 있을 때만** 기본으로 켜고, 그 밖이면 "응용 프로그램 폴더로 옮긴 뒤 켜 주세요"를 보여 준다. 켜는 데 실패하면 "처음 한 번 처리함" 표시를 올리지 않아 다음 실행 때 다시 시도한다. 트레이를 못 만든 환경(리눅스에서 인디케이터 라이브러리 없음 등)에서는 창을 숨기지 않고 닫으면 작업 표시줄로 최소화한다(연결 유지, 종료 모드는 종료). 처음 숨길 때 한 번 "계속 켜져 있어요" 알림 창을 띄운다(`hide_hint_shown`). 자세한 판정표는 docs/제작-숨김상태.md. 설정은 앱 데이터 폴더 `settings.json`(`link_enabled`, `autostart_initialized`, `quit_on_close`; 예전 `close_hint_seen`은 무시). 설정 화면에서 유지 모드를 켜면 "창을 닫아도 트레이/메뉴 막대에서 계속 켜져 있어요. 완전히 끄려면 아이콘의 [끝내기]" 안내를 보여 준다. **맥**: 메뉴 막대에는 단색 템플릿 아이콘(`icons/tray-template.png`)을 쓰고, Cmd+Q·시스템 종료는 막지 않으며(유지 모드에서 창을 숨긴 직후의 "창 없음" 종료 요청만 막음; 종료 모드에서는 막지 않음), 독/Finder에서 다시 열면(`RunEvent::Reopen`) 유지 모드에서만 창이 뜬다. 판단은 순수 함수 `decide`/`should_block_exit`(단위 시험). 종료 때는 엔진을 멈춰 폰에 BYE를 보낸다. 엔진 켜기(신원 읽기: 맥은 키체인 팝업을 기다릴 수 있음)는 별도 스레드에서 해서 화면이 멈추지 않고, 트레이 상태 줄과 화면에 "시작하는 중"/"켜지 못했어요 [다시 시도]"가 보인다.
- **화면**: 기기 탭 맨 위 [상시 연결] 스위치(끄면 연결·탐색·광고를 모두 멈추고 연결 중인 폰에 BYE `bg_off`), 기기마다 상태·마지막 연결·폰 앱 버전·설명, 해제 알림 대기 중인 폰 목록, 알림 카드(상대가 해제함·버전 불일치). 설정 탭에 자동 시작 스위치(맥은 "로그인 항목" 문구). 맨 위에 큰 한 줄 상태 요약, ⚪ 기기가 있으면 [확인할 것] 펼침. 맥에서만 보이는 [맥에서 처음 실행할 때] 도움말과 "로컬 네트워크" 안내(한참 찾았는데 폰이 하나도 안 보일 때). 아직 안 되는 기능은 "준비 중"으로 비활성. **신원 초기화는 폰에 해제(UNPAIR)를 보낼 수 없다**(키를 지우므로): 화면에도 "폰에서도 이 노트북을 지워 주세요"라고 안내한다.

### 시험용 명령줄 `link_cli` (안드로이드 상시 연결 상호운용 시험)
```
cargo build -p lb-net --example link_cli --features open-pin-test
link_cli serve --store-dir DIR [--host IP] [--port N] [--mdns] [--timeout-secs N]
```
`--store-dir`은 `pair_cli`와 같은 형식이다(`pair_cli`로 등록한 폴더를 그대로 쓴다. `pair_cli`는 등록 뒤에도 그 폴더를 지우지 않는다). 상시 연결 서버를 켜고 stdout에 한 줄씩 출력한다: `LISTEN <ip:포트>`, `FP <hex64>`, `ID <device_id>`, 연결이 성립하면 `CONNECTED <device_id>`와 `INFO <상대 DEVICE_INFO 요약>`, 우리가 보낸 PING에 PONG이 오면 `PONG_OK`, 상대가 해제하면 `UNPAIRED <id>`, 연결이 끝나면 `CLOSED <사유>`. **상대가 BYE로 끝냈으면 종료 코드 0**, 그 밖의 끊김은 1, 시작 실패 `FAILED <사유>`는 1, 시간 초과 `FAILED 시간 초과`는 2(기본 300초). 루프백 접속을 허용하는 시험 전용(`open-pin-test`)이며 mDNS는 `--mdns`를 줄 때만 켠다. **`--host`는 LISTEN 줄에 찍는 주소일 뿐**이다(서버는 항상 `0.0.0.0`에서 받는다): 폰이 접속할 이 컴퓨터의 LAN 주소를 넣어 두면 폰 쪽에서 복사하기 쉽다.

## 웹 페이지 넘기기(폰 -> 노트북, 4단계-1)
폰이 보낸 PAGE_HANDOFF(0x0302)를 받아 **기본 브라우저로 연다**. 직접(`lb/1`)과 인터넷 중계(규격 6.6, 10차 결정 2: 중계 허용) 양쪽이 같은 서비스(`lb-net/src/page_handoff.rs`의 `PageHandoffService`, `FrameHandler`)로 들어온다. 중계 경로표(`relay_route_allowed`)에 `PAGE_HANDOFF`·`PAGE_HANDOFF_ACK`를 넣었고 응답 비트는 쓰지 않는다(`handoff_id`로 짝을 맞춘다). 사용량은 일반 소형 프레임과 같은 `small` 계산이다.
- 본문: JSON `handoff_id`(UUID), `url`, `title?`(300자), `source`, `app?`(100자). `handoff_id`가 UUID가 아니면 답할 번호가 없어 조용히 버린다. 연결은 끊지 않는다.
- 검증: http/https만, 4096바이트 이하, 공백·제어·방향 제어·제로폭 문자·역슬래시 없음, `user:pass@` 없음, 호스트 형식. 실패하면 ACK `shown=false`만 보내고 열지 않는다. 검증은 공용 규칙 `lb_core::page_handoff::validate_url`을 그대로 쓴다. `SystemOpener`도 열기 직전에 한 번 더 검증한다.
- 정책: 같은 `handoff_id`는 한 번만(다시 오면 같은 ACK만 되풀이), 같은 URL은 처음 도착한 뒤 60초 동안 한 번으로 친다. 신뢰 목록(호스트 소문자·끝 점·`www.` 제거 키)에 있으면 바로 열고 ACK true, 없으면 **확인 대기**(최대 10개, 넘치면 오래된 것부터 ACK false로 버림, 앱을 끄면 사라짐)로 두고 창 위쪽에 카드 [이번만 열기] [이 사이트는 항상 열기] [열지 않기]를 띄운다(창이 트레이에 숨어 있으면 보여 준다). 기능을 끄면 대기 카드를 모두 닫고 ACK false. 폭주 방지로 60초에 60건까지만 처리한다.
- 열기(`std::process::Command`, 셸 없음, URL은 인자 하나): Windows `rundll32 url.dll,FileProtocolHandler <url>`(`cmd /c start`는 `&`·`^` 때문에 쓰지 않음), macOS `open <url>`, Linux `xdg-open <url>`. 인자 구성은 문자열 시험(`open_command_is_built_without_a_shell`)으로 확인하고, 시험은 `Opener` 가짜를 쓴다. **실제 브라우저가 열리는지는 이 환경(리눅스, 화면 없음)에서 확인하지 못했다.**
- 저장: 앱 데이터 폴더 `page_handoff.json`(`enabled`, `trusted`). 없거나 손상되면 기본값(켜짐, 신뢰 없음). 전체 URL은 저장하지 않는다(받은 주소 5개는 메모리에만).
- 화면: 설정 탭 "페이지 넘기기" 카드(스위치, 신뢰 사이트 보기·삭제, 마지막 받은 주소 5개는 도메인만 보이고 [전체 주소 보기]로 펼침). 폰이 보낸 값은 모두 `textContent`로만 넣는다. 노트북 -> 폰 방향은 "준비 중" 문구만 있다.
- 명령(Tauri): `handoff_state`, `handoff_set_enabled`, `handoff_decide`(`open_once`/`open_always`/`dismiss`), `handoff_untrust`.
- 상호운용: `link_cli`가 이 서비스를 켠다. 열기 대신 `HANDOFF_OPEN <url>`을 찍고(실제로 열지 않음), 처음 보는 사이트는 `HANDOFF_PENDING <id> <url>`, ACK를 보내면 `HANDOFF_ACK <handoff_id> <true|false> <state>`를 찍는다(state는 `opened`·`asked`·`dismissed`·`rejected`·`duplicate`·`disabled`. 처음 보는 사이트는 `... false asked` 다음에 결정 뒤 `... true opened` 또는 `... false dismissed`). `--handoff-trust 호스트`(반복 가능)로 신뢰를 미리 넣고 `--handoff-decide open_once|open_always|dismiss`로 대기 항목을 자동 처리한다. 기존 출력 계약(`LISTEN` 첫 줄 등)은 그대로다.
- ACK는 PAGE_HANDOFF_ACK `{handoff_id, shown, state}`(응답 비트 없음). 확인 카드를 만들 때 즉시 `asked`, 고르면 `opened`/`dismissed`. 중계 TTL은 PAGE_HANDOFF 5분·ACK 2분. 기능이 켜져 있으면 DEVICE_INFO `features`에 `page_handoff`(연결 맺을 때 읽음). 직접 연결돼 있으면 직접으로, 아니면 중계로 보낸다.

## 개발
```
cd desktop
cargo test --workspace                    # 어디서나(리눅스는 webkit2gtk 필요: Tauri 크레이트까지 빌드)
cargo test -p lb-net --features open-pin-test   # 시험 전용 경로까지
cargo test --workspace --all-features     # dev-tools(개발자 실험 화면 명령)까지
npx @tauri-apps/cli@2.13.0 dev --features dev-tools   # 개발자 실험 화면이 보이는 실행
npx @tauri-apps/cli@2.13.0 dev            # 맥/Windows에서 앱 실행
```
리눅스에서 Tauri를 빌드하려면 libwebkit2gtk-4.1-dev, libgtk-3-dev 등이 필요합니다.
개인키는 로그와 화면에 출력하지 않으며, 지문과 저장 성공/실패 문구만 표시합니다.

## 인터넷으로 연결(Firebase 중계, 선택)
같은 Wi-Fi에서 15초 안에 폰이 연결되지 않을 때만, 인터넷(Firebase)을 거쳐 **작은 메시지**(기기 정보·상태)를 주고받아요. 같은 Wi-Fi에서 연결되면 바로 직접 연결로 돌아가고, 둘을 동시에 쓰지 않아요. 파일 같은 큰 데이터는 아직 보내지 않아요(스위치는 "준비 중").

설정 방법(한 번만)
1. `docs/FIREBASE-SETUP.md` 1~4번을 끝내요(계정 1개, 규칙 게시). 계정을 만들었으면 **9번(새 가입 막기)** 도 해 두세요.
2. 같은 문서 **8번**대로 **웹 API 키**를 찾아요(프로젝트 설정 → 일반 → "웹 API 키"). 안 보이면 8-3번(웹 앱 `</>` 등록)을 따라 해요.
3. 앱 [설정] → "인터넷으로 연결"에 이메일, 비밀번호, 웹 API 키를 넣고 **[확인하고 저장]**을 눌러요. 성공하면 저장되고, 비밀번호는 이 컴퓨터의 보안 저장소(Windows 자격 증명/맥 키체인)에만 남아요. 이어서 폰에서도 같은 이메일·비밀번호·키로 한 번 해 주세요.
4. 틀리면 이유와 다음 행동이 쉬운 말로 나와요. 이후 비밀번호가 바뀌면 "바뀐 비밀번호를 넣고 [확인하고 저장]을 눌러 주세요"가 보여요. 직접 연결은 그동안에도 그대로 돼요.

막힌 네트워크·프록시
- 학교·회사 Wi-Fi가 Firebase를 막으면 "인터넷에 닿지 않아요…"가 나와요. 휴대폰 핫스팟에서 해 보세요(같은 Wi-Fi 직접 연결에는 영향이 없어요).
- 프록시: 중계는 HTTP 클라이언트(`ureq`)의 환경 변수 규칙을 따라 `ALL_PROXY`, `HTTPS_PROXY`, `HTTP_PROXY`(소문자도)와 `NO_PROXY`를 읽어요. **운영체제의 시스템 프록시 설정(Windows 설정·맥 네트워크 설정)은 읽지 않을 수 있어요**(실기기에서 확인하지 못했어요). 주소가 잘못되면 "프록시 주소가 올바르지 않아요"가 나와요.

기기 목록에서 "🟢 연결됨 · 인터넷으로(느릴 수 있어요)"는 중계로 연결된 상태예요. 이번 달 사용량이 한도(소형 30,000건·100 MB)에 닿으면 인터넷 연결이 멈추고 이유와 초기화 날짜가 보이며, 다음 달 1일(한국 시간)에 저절로 다시 시작해요. 스위치로 언제든 끌 수 있고, 끄면 인터넷에는 아무것도 보내지 않아요.

개발자용
- 규격: `protocol/LB-PROTOCOL-v1.md` 6.9. 코드: `lb-net/src/relay/`.
- 의존성 `ureq`(블로킹 HTTP, rustls ring)를 추가한 이유: 기존 rustls 0.23 + ring 설정을 그대로 쓰고(aws-lc-rs 없음), 비동기 런타임 없이 REST·SSE(스트림)를 쓰기 위해서예요.
- 수정 4차 요약: 요청 번호는 상태 파일이 없으면 서버 시각(ms)에서 시작, 중계에서 PING/PONG 없음, 일시 실패는 백오프로 재시도("다시 로그인"은 서버가 인증을 거부했을 때만), SSE 한 줄 상한 64 MiB(넘으면 `shallow` 키 목록으로 하나씩 비움), 종료는 3~5초 안에 끝. 규격 6.9 참고.
- 실제 Firebase 없이 시험: `cargo test -p lb-net relay`. 모의 서버 단독 실행: `cargo run -p lb-net --features relay-mock --example relay_mock -- --email E --password P --api-key K --uid U` (첫 줄에 `LISTEN <포트>`).

## 맥에서 처음 실행 (서명·공증 없는 빌드)
빌드는 ad-hoc 서명(`signingIdentity: "-"`)만 하고 Apple 공증은 없습니다(실기기 미확인).
1. **"확인되지 않은 개발자" 경고**: 앱을 Control+클릭 > 열기로 처음 한 번 엽니다. 막히면 시스템 설정 > 개인정보 보호 및 보안 > 아래쪽 "그래도 열기". 그래도 안 되면 터미널에서 `xattr -dr com.apple.quarantine /Applications/LinkBridge.app`.
2. **응용 프로그램 폴더로 옮기기**: 다운로드 폴더에서 바로 쓰지 말고 `/Applications`(또는 `~/Applications`)에 둡니다. 로그인 때 자동 시작은 그 위치에서만 켤 수 있습니다.
3. **키체인 팝업**: 처음 켤 때 개인키를 키체인에 넣고 읽습니다. 암호를 묻는 팝업이 뜨면 맥 로그인 암호를 넣고 **[항상 허용]**을 누르세요([허용]만 누르면 켤 때마다 묻습니다). 기다리는 동안 메뉴 막대·화면에 "시작하는 중"이 보입니다. 실패하면 화면의 [다시 시도].
4. **로컬 네트워크 허용**: 앱 번들에 `NSLocalNetworkUsageDescription`과 `NSBonjourServices`(`_linkbridge._tcp`)가 들어 있습니다(`src-tauri/Info.plist`, CI가 `plutil -p`로 확인). 처음 폰을 찾을 때 뜨는 허용 창에서 허용하세요. 거부했다면 시스템 설정 > 개인정보 보호 및 보안 > 로컬 네트워크에서 켭니다. 한참 찾아도 폰이 하나도 안 보이면 앱이 이 안내를 띄웁니다.
5. **방화벽 팝업**: "들어오는 연결을 허용할까요?"가 뜨면 [허용]. 놓쳤다면 시스템 설정 > 네트워크 > 방화벽 > 옵션에서 LinkBridge를 "들어오는 연결 허용"으로.
6. **메뉴 막대와 종료**: 기본은 창을 닫아도(빨간 버튼) 앱이 메뉴 막대에 남고 독 아이콘을 누르면 창이 다시 열립니다. [설정]에서 "창을 닫아도 계속 켜 두기"를 끄면 닫을 때 앱도 끝납니다. Cmd+Q와 아이콘 메뉴의 [끝내기]는 언제나 완전 종료입니다.
7. **자동 시작**: 설정에서 켜면 시스템 설정 > 일반 > 로그인 항목에 들어갑니다(지금은 LaunchAgent 방식, `OPEN_QUESTIONS.md` 참고). 앱 위치를 옮기면 항목이 남을 수 있으니 거기서 지우세요.

## Windows
- 설치·업데이트·문제 해결: `docs/설치-안내.md`. CI는 NSIS(`-setup.exe`)만 낸다(MSI와 섞으면 앱이 두 벌 깔림).
- SmartScreen 경고: "추가 정보" > "실행".
- 방화벽: 앱 첫 실행 때 뜨는 팝업에서 "개인 네트워크"를 허용하되, **팝업만으로는 폰→노트북 접속이 안 될 수 있습니다**(실기기에서 시간 초과 확인). 그럴 때 관리자 권한 명령 프롬프트(cmd)에서 규칙을 직접 추가하세요.
  ```
  netsh advfirewall firewall add rule name="LinkBridge test" dir=in action=allow protocol=TCP localport=47810 profile=private remoteip=localsubnet
  netsh advfirewall firewall add rule name="LinkBridge mDNS" dir=in action=allow protocol=UDP localport=5353 profile=private remoteip=localsubnet
  ```
  되돌리기:
  ```
  netsh advfirewall firewall delete rule name="LinkBridge test"
  netsh advfirewall firewall delete rule name="LinkBridge mDNS"
  ```
- 네트워크 프로필이 "공용"이면 위 규칙(`profile=private`)이 적용되지 않습니다. 설정 > 네트워크 및 인터넷 > Wi-Fi > (연결된 네트워크) 에서 네트워크 프로필을 "개인"으로 바꾸세요. 집·개인 공유기에서만 바꾸고, 카페·학교 같은 공용 Wi-Fi는 바꾸지 마세요.
- 설치기(`windows/hooks.nsh`)가 설치 때 "LinkBridge" 규칙(이 앱, 개인 네트워크, 같은 서브넷)을 물어보고 만듭니다(관리자 허락 1번, 무인 설치는 건너뜀). 앱을 지워도 이 규칙은 남습니다(지우려면 `netsh advfirewall firewall delete rule name="LinkBridge"`). 실제 Windows에서는 아직 확인하지 못했습니다.

## 실기기 검증 상태
기준은 `docs/STATE.md`의 '실기기 시험 결과'입니다.
- Windows 확인됨: 자격 증명 관리자 저장·재읽기, 로컬 mTLS, 갤럭시↔Windows 같은 Wi-Fi 양방향 mTLS(exporter 일치), mDNS 상호 발견(방화벽 규칙 적용 후).
- 맥 미확인: 키체인 저장, 로컬 네트워크 권한 창, mDNS, 설치파일 실행(맥 기기 없음).
- Windows에서도 미확인: 설치파일(NSIS `-setup.exe`) 실행, 방화벽 규칙을 설치기가 만드는 흐름.
