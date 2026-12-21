# CI 윈도 점검 (clippy)

## 무엇을 하나
`.github/workflows/core-test.yml` 의 `desktop-windows-clippy` 작업이 **windows-latest** 러너에서 아래를 돌린다.

```
cargo clippy -p lb-os -p linkbridge-desktop --all-targets -- -D warnings
```

(작업 폴더 `desktop/`.) 경고가 하나라도 있으면 실패한다.

## 왜 필요한가
- `lb-os` 의 창 나누기·입력 가로채기·화면 잡기 같은 **윈도 전용 코드**(`#[cfg(windows)]`)와 노트북 앱(`linkbridge-desktop`)의 윈도 쪽은 리눅스 러너(`desktop-net` 작업)가 컴파일하지 않는다.
- 개발 서버에서는 `cargo clippy -p lb-os --target x86_64-pc-windows-gnu` 로 `lb-os` 만 교차 검사할 수 있지만, 노트북 앱(Tauri)은 윈도 러너에서만 끝까지 검사된다.

## 상태 — 첫 CI 실행에서 확인
이 작업은 **서버에서 실제로 돌려 보지 못했다**. 이 환경에서 확인한 것은 yaml 문법뿐이다
(`python3 -c "import yaml;yaml.safe_load(open('.github/workflows/core-test.yml'))"`).
**첫 CI 실행 결과를 보고** 다음을 확인한다.
1. 작업이 시작되는가(러너·캐시 경로·`working-directory`).
2. `linkbridge-desktop` 이 윈도에서 clippy 를 통과하는가(실패하면 윈도 전용 경고를 고친다).
3. 걸리는 시간(캐시가 데워진 뒤). 너무 길면 `--all-targets` 를 줄이거나 캐시 키를 조정한다.

## 로컬에서 같은 검사를 하려면 (윈도)
```
cd desktop
cargo clippy -p lb-os -p linkbridge-desktop --all-targets -- -D warnings
```
