//! 앱에 함께 들어 있는 브라우저 확장 파일을 폴더로 풀어 준다("확장 설치 도우미").
//! 사용자는 `edge://extensions` → 압축해제된 확장 프로그램을 로드 → 이 폴더를 고르기만 하면 된다.
//! 폴더에는 연결 암호가 든 `app_token.json`도 함께 써 두므로 암호를 붙여 넣을 필요가 없다(암호를 새로 만들면 다시 풀어 주면 된다).
//! 원본은 저장소의 `extension/chromium`(컴파일할 때 그대로 끼워 넣는다).
use std::path::Path;

/// (파일 이름, 내용)
pub const FILES: [(&str, &str); 9] = [
    (
        "manifest.json",
        include_str!("../../../extension/chromium/manifest.json"),
    ),
    (
        "background.js",
        include_str!("../../../extension/chromium/background.js"),
    ),
    (
        "core.js",
        include_str!("../../../extension/chromium/core.js"),
    ),
    (
        "page.js",
        include_str!("../../../extension/chromium/page.js"),
    ),
    (
        "state.js",
        include_str!("../../../extension/chromium/state.js"),
    ),
    (
        "popup.html",
        include_str!("../../../extension/chromium/popup.html"),
    ),
    (
        "popup.js",
        include_str!("../../../extension/chromium/popup.js"),
    ),
    (
        "options.html",
        include_str!("../../../extension/chromium/options.html"),
    ),
    (
        "options.js",
        include_str!("../../../extension/chromium/options.js"),
    ),
];

/// `dir`에 확장 파일과 `app_token.json`을 쓴다(있으면 덮어쓴다). 암호는 영문·숫자만 허용한다.
pub fn write_extension(dir: &Path, token: &str) -> std::io::Result<()> {
    if !token.is_empty() && !token.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "token must be alphanumeric",
        ));
    }
    std::fs::create_dir_all(dir)?;
    for (name, body) in FILES {
        std::fs::write(dir.join(name), body)?;
    }
    if token.is_empty() {
        let _ = std::fs::remove_file(dir.join("app_token.json"));
    } else {
        std::fs::write(
            dir.join("app_token.json"),
            format!("{{\"token\":\"{token}\"}}\n"),
        )?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn writes_every_file_and_the_token() {
        let d = std::env::temp_dir().join(format!("lb-ext-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        write_extension(&d, "abcdefghjkmnpqrstuvwxyz234567899").unwrap();
        for (n, _) in FILES {
            assert!(d.join(n).is_file(), "{n}");
        }
        let t = std::fs::read_to_string(d.join("app_token.json")).unwrap();
        let v: serde_json::Value = serde_json::from_str(&t).unwrap();
        assert_eq!(v["token"], "abcdefghjkmnpqrstuvwxyz234567899");
        let m: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(d.join("manifest.json")).unwrap())
                .unwrap();
        assert_eq!(m["manifest_version"], 3);
        // 암호가 비면 낡은 암호 파일을 지운다
        write_extension(&d, "").unwrap();
        assert!(!d.join("app_token.json").exists());
        // 따옴표 등 이상한 글자는 거절
        assert!(write_extension(&d, "a\"b").is_err());
        let _ = std::fs::remove_dir_all(&d);
    }

    #[test]
    fn embedded_files_match_the_manifest_entries() {
        let m: serde_json::Value = serde_json::from_str(FILES[0].1).unwrap();
        let sw = m["background"]["service_worker"].as_str().unwrap();
        assert!(FILES.iter().any(|(n, _)| *n == sw));
        for k in ["action", "options_ui"] {
            assert!(m.get(k).is_some());
        }
    }
}
