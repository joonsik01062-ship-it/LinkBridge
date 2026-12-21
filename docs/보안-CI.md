# 보안 점검 CI

**중요: 이 서버에서는 GitHub Actions를 돌릴 수 없어, 아래 워크플로의 yaml 문법만 `python3 yaml.safe_load`로 확인했습니다. 실제 동작은 CI 첫 실행에서 확인해야 합니다**(특히 `cargo install cargo-audit`의 소요 시간·캐시, 윈도·맥의 체크섬 명령). 비밀(토큰·키)은 어떤 파일에도 쓰지 않았습니다.

## 1. Rust 의존성 취약점 — `.github/workflows/security.yml` (`cargo-audit` 작업)
- 실행 시점: 매주 월요일 03:17 UTC, 모든 PR, 수동 실행(`workflow_dispatch`).
- 내용: `cargo audit`로 `core/Cargo.lock`, `desktop/Cargo.lock`을 RustSec 데이터베이스와 대조. **취약점이 발견되면 작업이 실패**한다(경고 수준인 '관리 중단'·'yanked'는 실패시키지 않는다).
- 알려진 무시 목록: `.github/audit-ignore.txt` — 한 줄에 `RUSTSEC-YYYY-NNNN`, `#` 뒤는 설명. 무시할 때는 이유와 재검토 날짜를 꼭 적는다. 지금은 비어 있다.
- 한계: 데이터베이스는 실행 때마다 내려받는다(네트워크 필요). 새로 공개된 취약점은 다음 주간 실행이나 PR에서 걸린다.

## 2. Gradle(안드로이드) 의존성 — 자동 취약점 점검은 **하지 않는다**
- OWASP dependency-check 같은 도구는 NVD 데이터베이스 내려받기(느림, API 키 권장)와 오탐 관리 설정이 커서 이번에는 넣지 않았다.
- 대신 같은 워크플로의 `gradle-dependency-list` 작업이 매주 `:app:dependencies`, `:lbcore:dependencies` 결과를 `gradle-dependencies` 아티팩트로 남긴다. **이것만으로는 취약점이 자동으로 걸러지지 않는다**: 사람이 목록을 공개된 취약점 정보(예: OSV, GitHub Advisory)와 대조해야 한다.
- 나중에 자동화하려면 OSV-Scanner나 dependency-check를 이 작업에 추가하면 된다.

## 3. 산출물 SHA-256 체크섬
- `build-desktop.yml`: 윈도·맥 산출물과 같은 아티팩트에 `SHA256SUMS.txt`(윈도는 `sha256sum`, 맥은 `shasum -a 256`).
- `build-android.yml`: `app-debug.apk.sha256`을 APK와 같은 아티팩트에 올린다.
- 용도: 내려받은 파일이 올린 그대로인지 확인(`sha256sum -c`). **코드 서명이 아니다**: 아티팩트를 올린 CI 계정이 뚫리면 체크섬도 함께 바뀔 수 있다.

## 첫 실행 때 확인할 것
1. `cargo-audit` 설치 단계가 제한 시간 안에 끝나는지, 캐시가 다음 실행에서 쓰이는지.
2. 기존 의존성에서 취약점이 이미 나오는지(나오면 업데이트하거나 사유와 함께 무시 목록에 적는다).
3. 맥·윈도 체크섬 파일이 아티팩트에 들어 있는지.
4. `gradle-dependencies` 아티팩트가 생기는지.
