//! 탐색기 오른쪽 메뉴 "폰으로 보내기"(이 사용자의 레지스트리만, 관리자 권한 불필요). 앱의 스위치로 만들고 지운다.

/// 설치 훅(`hooks.nsh`)의 제거 구문과 같은 키.
#[cfg(any(windows, test))]
const KEY: &str = r"Software\Classes\*\shell\LinkBridgeSend";

/// 메뉴를 누르면 실행할 명령.
#[cfg(any(windows, test))]
fn command_line(exe: &str) -> String {
    format!("\"{exe}\" --hidden --send \"%1\"")
}

/// `on`이면 지금 실행 파일을 가리키게 만들고, 아니면 지운다(없어도 성공).
#[cfg(windows)]
pub fn set(on: bool) -> Result<(), String> {
    use windows::core::HSTRING;
    use windows::Win32::Foundation::{ERROR_FILE_NOT_FOUND, ERROR_SUCCESS};
    use windows::Win32::System::Registry::{
        RegDeleteTreeW, RegSetKeyValueW, HKEY_CURRENT_USER, REG_SZ,
    };

    let fail = |what: &str, code: u32| format!("오른쪽 메뉴를 {what} 못 했어요(오류 {code}).");
    if !on {
        // SAFETY: 널로 끝나는 문자열은 호출 동안 살아 있다.
        let r = unsafe { RegDeleteTreeW(HKEY_CURRENT_USER, &HSTRING::from(KEY)) };
        return if r == ERROR_SUCCESS || r == ERROR_FILE_NOT_FOUND {
            Ok(())
        } else {
            Err(fail("지우지", r.0))
        };
    }
    let exe = std::env::current_exe().map_err(|e| e.to_string())?;
    let exe = exe.to_string_lossy();
    let command = format!(r"{KEY}\command");
    for (key, name, value) in [
        (KEY, "MUIVerb", "폰으로 보내기".to_string()),
        (KEY, "Icon", exe.to_string()),
        (command.as_str(), "", command_line(&exe)),
    ] {
        let data: Vec<u16> = value.encode_utf16().chain([0]).collect();
        // SAFETY: 데이터 길이는 버퍼의 바이트 수이고 버퍼와 이름은 호출 동안 살아 있다.
        let r = unsafe {
            RegSetKeyValueW(
                HKEY_CURRENT_USER,
                &HSTRING::from(key),
                &HSTRING::from(name),
                REG_SZ.0,
                Some(data.as_ptr().cast::<std::ffi::c_void>()),
                (data.len() * 2) as u32,
            )
        };
        if r != ERROR_SUCCESS {
            return Err(fail("만들지", r.0));
        }
    }
    Ok(())
}

#[cfg(not(windows))]
pub fn set(_on: bool) -> Result<(), String> {
    Err("Windows에서만 쓸 수 있어요.".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn menu_command_quotes_the_program_and_the_file() {
        assert_eq!(
            command_line(r"C:\a b\x.exe"),
            r#""C:\a b\x.exe" --hidden --send "%1""#
        );
        assert!(KEY.ends_with("LinkBridgeSend"));
    }
}
