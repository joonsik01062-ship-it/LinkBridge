fn main() {
    // Media Foundation(mfplat.dll)은 미디어 기능이 없는 Windows(N 판)에는 없다. 늦게 불러와 앱이 켜지지 못하는 일을 막는다
    // (H.264를 쓰기 전에 있는지 확인하고, 없으면 JPEG로 보낸다).
    if std::env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("msvc") {
        println!("cargo:rustc-link-arg-bins=/DELAYLOAD:mfplat.dll");
        println!("cargo:rustc-link-arg-bins=delayimp.lib");
    }
    tauri_build::build()
}
