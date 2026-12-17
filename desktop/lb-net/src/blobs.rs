//! 노트북 → 폰 작은 덩어리 전달 창고(0x1305 BLOB_REQ / 0x1306 BLOB_RES). "폰으로 받기"(아이디어 10)와 화면 조준 사진(아이디어 25)이 같이 쓴다.
//! 폰이 한 번에 한 조각(32 KiB)씩 달라고 하는 방식이라 프레임 한도(64 KiB)와 순서 걱정이 없다. 받은 폰이 전체 해시로 확인한다.
//!
//! 안전: 덩어리는 만든 요청의 기기만 가져갈 수 있고, 10분 뒤 사라지며, 총 4개·48 MiB까지만 쌓는다. 파일 이름은 노트북이 평탄화해서 알려 준다.
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const CHUNK: usize = 32 * 1024;
pub const MAX_BLOB: usize = 16 * 1024 * 1024;
pub const MAX_TOTAL: usize = 48 * 1024 * 1024;
pub const MAX_COUNT: usize = 4;
pub const TTL: Duration = Duration::from_secs(600);

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

pub fn sha_hex(data: &[u8]) -> String {
    let d = Sha256::digest(data);
    let mut s = String::with_capacity(64);
    for b in d {
        s.push_str(&format!("{b:02x}"));
    }
    s
}

/// 폰으로 보내거나 노트북에서 열면 위험한 실행 파일·스크립트·바로 가기 확장자인가(이름의 마지막 확장자 기준, 대소문자 무시).
pub fn blocked_ext(name: &str) -> bool {
    blocked_ext_found(name).is_some()
}

/// [`blocked_ext`]와 같되 걸린 확장자(점 없이 소문자)를 돌려준다(거절 문구에 실제 확장자를 넣기 위해).
pub fn blocked_ext_found(name: &str) -> Option<String> {
    const BAD: [&str; 66] = [
        "exe",
        "dll",
        "bat",
        "cmd",
        "com",
        "msi",
        "scr",
        "ps1",
        "psm1",
        "vbs",
        "vbe",
        "js",
        "jse",
        "wsf",
        "wsh",
        "hta",
        "lnk",
        "reg",
        "jar",
        "sh",
        "app",
        "apk",
        "dmg",
        "pkg",
        "cpl",
        "msc",
        "pif",
        "appx",
        "msix",
        "gadget",
        "inf",
        "sys",
        "drv",
        "ocx",
        "url",
        "scf",
        "py",
        "pyw",
        "command",
        "run",
        "docm",
        "xlsm",
        "pptm",
        "chm",
        "iso",
        "vhd",
        "vhdx",
        "ws",
        "wsc",
        "jnlp",
        "xll",
        "iqy",
        "slk",
        "settingcontent-ms",
        "library-ms",
        "application",
        "diagcab",
        "msp",
        "mst",
        "bash",
        "pl",
        "rb",
        "php",
        "dotm",
        "xlam",
        "ppam",
    ];
    let l = name.to_lowercase();
    // 점으로 이어진 모든 조각을 본다("보고서.pdf.exe", "a.exe.txt"도 걸러낸다: 중간 확장자가 실행 형식이면 거절).
    l.split('.')
        .skip(1)
        .map(str::trim)
        .find(|p| BAD.contains(p))
        .map(str::to_string)
}

/// 차단된 확장자일 때 사용자에게 보일 거절 문구(실제 확장자와 압축 안내 포함). 차단이 아니면 `None`.
/// 실행 파일뿐 아니라 `.py`·`.js`·`.sh` 같은 스크립트도 막는 이유: 받는 쪽이 더블클릭 한 번으로 실행할 수 있어서다(자동 실행하지 않는다는 보장은 받는 쪽 환경마다 다르다).
pub fn blocked_ext_message(name: &str, to_laptop: bool) -> Option<String> {
    blocked_ext_found(name).map(|e| {
        let who = if to_laptop { "받지" } else { "폰으로 보내지" };
        format!("'.{e}' 파일은 실행되거나 위험할 수 있어 {who} 않아요. 꼭 필요하면 zip으로 압축해서 보내 주세요.")
    })
}

/// 노트북에서 **대신 열면 안 되는** 형식(스크립트·외부 요청을 담을 수 있는 웹 문서·그림). 폰으로 보내거나 저장하는 것은 허용한다.
pub fn open_blocked_ext(name: &str) -> bool {
    const ACTIVE: [&str; 8] = [
        "html", "htm", "xhtml", "shtml", "mht", "mhtml", "svg", "svgz",
    ];
    let l = name.to_lowercase();
    l.split('.').skip(1).any(|p| ACTIVE.contains(&p.trim()))
}

/// 파일 앞부분이 실행 파일(Windows PE `MZ`, ELF, Mach-O, 스크립트 `#!`)이면 true. 앞 몇 바이트만이 아니라 건네받은 머리 전체를 본다.
pub fn looks_executable(head: &[u8]) -> bool {
    const NEEDLE: &[u8] = b"This program cannot be run";
    let h = &head[..head.len().min(1024)];
    // 글자 앞의 BOM·공백을 건너뛰고도 `#!`면 스크립트
    let trimmed = {
        let t = h.strip_prefix(&[0xEF, 0xBB, 0xBF][..]).unwrap_or(h);
        let i = t
            .iter()
            .position(|b| !b.is_ascii_whitespace())
            .unwrap_or(t.len());
        &t[i..]
    };
    h.starts_with(b"MZ")
        || h.starts_with(b"ZM")
        || h.starts_with(b"\x7fELF")
        || trimmed.starts_with(b"#!")
        || h.starts_with(&[0xCF, 0xFA, 0xED, 0xFE])
        || h.starts_with(&[0xCE, 0xFA, 0xED, 0xFE])
        || h.starts_with(&[0xFE, 0xED, 0xFA, 0xCE])
        || h.starts_with(&[0xFE, 0xED, 0xFA, 0xCF])
        || h.starts_with(&[0xCA, 0xFE, 0xBA, 0xBE])
        || h.windows(NEEDLE.len()).any(|w| w == NEEDLE)
}

/// 파일 이름을 안전하게: 폴더 구분·제어 문자·Windows 금지 글자 제거, 앞 점·공백 제거, 80자 제한, 예약 이름 피함.
pub fn safe_name(raw: &str, fallback: &str) -> String {
    let base = raw.rsplit(['/', '\\']).next().unwrap_or("");
    let cleaned: String = base
        .chars()
        .filter(|c| !c.is_control() && !matches!(c, '<' | '>' | ':' | '"' | '|' | '?' | '*'))
        .collect();
    let mut s = cleaned
        .trim()
        .trim_start_matches('.')
        .trim_end_matches(['.', ' '])
        .to_string();
    if s.chars().count() > 80 {
        let (stem, ext) = match s.rfind('.') {
            Some(i) if s.len() - i <= 12 => (s[..i].to_string(), s[i..].to_string()),
            _ => (s.clone(), String::new()),
        };
        let keep = 80usize.saturating_sub(ext.chars().count());
        s = format!("{}{}", stem.chars().take(keep).collect::<String>(), ext);
    }
    let stem = s.split('.').next().unwrap_or("").to_lowercase();
    let device = matches!(
        stem.as_str(),
        "con" | "prn" | "aux" | "nul" | "conin$" | "conout$"
    ) || ((stem.starts_with("com") || stem.starts_with("lpt"))
        && stem.len() == 4
        && matches!(stem.as_bytes()[3], b'1'..=b'9'));
    if s.is_empty() || device {
        return fallback.to_string();
    }
    s
}

struct Blob {
    id: String,
    device: String,
    name: String,
    mime: String,
    data: Vec<u8>,
    sha: String,
    born: Instant,
}

#[derive(Default)]
pub struct BlobStore {
    items: Mutex<Vec<Blob>>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct BlobInfo {
    pub id: String,
    pub name: String,
    pub size: usize,
    pub sha: String,
    pub mime: String,
}

impl BlobInfo {
    pub fn to_json(&self) -> Value {
        json!({"blob": self.id, "name": self.name, "size": self.size, "sha256": self.sha,
               "mime": self.mime, "chunk": CHUNK})
    }
}

fn new_id() -> String {
    let mut b = [0u8; 8];
    let _ = getrandom::getrandom(&mut b);
    b.iter().map(|x| format!("{x:02x}")).collect()
}

impl BlobStore {
    pub fn new() -> BlobStore {
        BlobStore::default()
    }

    fn purge(items: &mut Vec<Blob>, now: Instant) {
        items.retain(|b| now.duration_since(b.born) < TTL);
    }

    pub fn put(
        &self,
        device: &str,
        name: &str,
        mime: &str,
        data: Vec<u8>,
    ) -> Result<BlobInfo, &'static str> {
        self.put_at(device, name, mime, data, Instant::now())
    }

    pub fn put_at(
        &self,
        device: &str,
        name: &str,
        mime: &str,
        data: Vec<u8>,
        now: Instant,
    ) -> Result<BlobInfo, &'static str> {
        if data.is_empty() {
            return Err("empty");
        }
        if data.len() > MAX_BLOB {
            return Err("too_large");
        }
        let mut g = lock(&self.items);
        Self::purge(&mut g, now);
        while g.len() >= MAX_COUNT
            || g.iter().map(|b| b.data.len()).sum::<usize>() + data.len() > MAX_TOTAL
        {
            if g.is_empty() {
                return Err("too_large");
            }
            g.remove(0); // 가장 오래된 것부터 버린다
        }
        let info = BlobInfo {
            id: new_id(),
            name: name.to_string(),
            size: data.len(),
            sha: sha_hex(&data),
            mime: mime.to_string(),
        };
        g.push(Blob {
            id: info.id.clone(),
            device: device.to_string(),
            name: info.name.clone(),
            mime: info.mime.clone(),
            sha: info.sha.clone(),
            data,
            born: now,
        });
        Ok(info)
    }

    /// 한 조각. 같은 기기가 만든 덩어리만. 반환: (조각 base64, 마지막이면 true). 범위 밖이면 `None`.
    pub fn chunk(&self, device: &str, id: &str, off: usize) -> Option<(String, bool, usize)> {
        self.chunk_at(device, id, off, Instant::now())
    }

    pub fn chunk_at(
        &self,
        device: &str,
        id: &str,
        off: usize,
        now: Instant,
    ) -> Option<(String, bool, usize)> {
        let mut g = lock(&self.items);
        Self::purge(&mut g, now);
        let b = g.iter().find(|b| b.id == id && b.device == device)?;
        if off >= b.data.len() || !off.is_multiple_of(CHUNK) {
            return None;
        }
        let end = (off + CHUNK).min(b.data.len());
        Some((
            STANDARD.encode(&b.data[off..end]),
            end == b.data.len(),
            b.data.len(),
        ))
    }

    pub fn info(&self, device: &str, id: &str) -> Option<BlobInfo> {
        let g = lock(&self.items);
        g.iter()
            .find(|b| b.id == id && b.device == device)
            .map(|b| BlobInfo {
                id: b.id.clone(),
                name: b.name.clone(),
                size: b.data.len(),
                sha: b.sha.clone(),
                mime: b.mime.clone(),
            })
    }

    pub fn drop_blob(&self, device: &str, id: &str) -> bool {
        let mut g = lock(&self.items);
        let n = g.len();
        g.retain(|b| !(b.id == id && b.device == device));
        g.len() != n
    }

    pub fn clear(&self) {
        lock(&self.items).clear();
    }

    pub fn len(&self) -> usize {
        lock(&self.items).len()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// BLOB_REQ 처리: `{req, blob, off}` 또는 `{req, blob, drop:true}`.
    pub fn handle(&self, device: &str, v: &Value) -> Value {
        let req = v.get("req").cloned().unwrap_or(Value::Null);
        let id = v.get("blob").and_then(Value::as_str).unwrap_or("");
        if v.get("drop").and_then(Value::as_bool) == Some(true) {
            self.drop_blob(device, id);
            return json!({"req": req, "status": "ok", "blob": id});
        }
        let off = v.get("off").and_then(Value::as_u64).unwrap_or(u64::MAX);
        let Ok(off) = usize::try_from(off) else {
            return json!({"req": req, "status": "invalid", "blob": id});
        };
        match self.chunk(device, id, off) {
            Some((data, done, size)) => {
                json!({"req": req, "status": "ok", "blob": id, "off": off, "data": data,
                       "done": done, "size": size})
            }
            None => json!({"req": req, "status": "gone", "blob": id,
                           "message": "이미 사라졌거나 잘못된 요청이에요. 다시 받아 주세요."}),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn refusal_message_names_the_real_extension_and_suggests_zip() {
        assert_eq!(blocked_ext_found("보고서.pdf.exe").as_deref(), Some("exe"));
        assert_eq!(blocked_ext_found("a.PY").as_deref(), Some("py"));
        assert_eq!(blocked_ext_found("a.pdf"), None);
        let m = blocked_ext_message("숙제.py", false).unwrap();
        assert!(m.contains(".py") && m.contains("zip"), "{m}");
        assert!(blocked_ext_message("숙제.zip", true).is_none());
    }

    #[test]
    fn blocks_executables_and_double_extensions() {
        for n in [
            "a.exe",
            "A.EXE",
            "보고서.pdf.exe",
            "x.bat",
            "run.ps1",
            "a.exe.txt",
            "s.lnk",
            "m.py",
            "x.jar",
        ] {
            assert!(blocked_ext(n), "{n}");
        }
        for n in [
            "보고서.pdf",
            "메모.txt",
            "사진.png",
            "표.xlsx",
            "exe",
            "readme",
        ] {
            assert!(!blocked_ext(n), "{n}");
        }
        assert!(
            looks_executable(b"MZ\x90\0")
                && looks_executable(b"#!/bin/sh")
                && looks_executable(b"\x7fELF")
        );
        assert!(!looks_executable(b"%PDF-1.4"));
        // 8바이트 뒤에 실행 표식이 있거나, 앞에 BOM·공백이 붙은 스크립트
        let mut dos = vec![b'x'; 100];
        dos.extend_from_slice(b"This program cannot be run in DOS mode");
        assert!(looks_executable(&dos));
        assert!(looks_executable(b"\xEF\xBB\xBF  \n#!/usr/bin/env python"));
        assert!(!looks_executable(b"hello # not a shebang"));
        // 새로 막는 형식
        for n in [
            "a.docm",
            "a.xlsm",
            "a.pptm",
            "a.chm",
            "a.iso",
            "a.vhd",
            "a.vhdx",
            "a.ws",
            "a.wsc",
            "a.jnlp",
            "a.xll",
            "a.iqy",
            "a.slk",
            "a.settingcontent-ms",
            "a.library-ms",
            "a.application",
            "a.diagcab",
            "a.msp",
            "a.mst",
            "a.bash",
            "a.pl",
            "a.rb",
            "a.php",
        ] {
            assert!(blocked_ext(n), "{n}");
        }
        assert!(!blocked_ext("a.docx") && !blocked_ext("a.html"));
        // html·svg는 보내고 저장은 되지만 노트북에서 대신 열지 않는다
        assert!(
            open_blocked_ext("p.HTML") && open_blocked_ext("a.svg") && open_blocked_ext("b.htm")
        );
        assert!(!open_blocked_ext("a.pdf"));
    }

    #[test]
    fn safe_name_flattens() {
        for n in ["com3.txt", "COM9", "lpt3.log", "lpt9", "nul.txt", "CONOUT$"] {
            assert_eq!(safe_name(n, "f"), "f", "{n}");
        }
        assert_eq!(safe_name("com10.txt", "f"), "com10.txt");
        assert_eq!(safe_name("../../etc/passwd", "f"), "passwd");
        assert_eq!(safe_name("C:\\x\\보고서?.docx", "f"), "보고서.docx");
        assert_eq!(safe_name("...", "f"), "f");
        assert_eq!(safe_name("CON.txt", "f"), "f");
        assert_eq!(safe_name("  .hidden ", "f"), "hidden");
        assert!(safe_name(&"가".repeat(200), "f").chars().count() <= 80);
        let n = safe_name(&format!("{}.pdf", "나".repeat(200)), "f");
        assert!(n.ends_with(".pdf") && n.chars().count() <= 80);
    }

    #[test]
    fn pull_in_order_with_hash_and_device_binding() {
        let s = BlobStore::new();
        let data: Vec<u8> = (0..(CHUNK * 2 + 5)).map(|i| (i % 251) as u8).collect();
        let info = s.put("dev", "a.png", "image/png", data.clone()).unwrap();
        assert_eq!(info.sha, sha_hex(&data));
        let mut got = Vec::new();
        let mut off = 0;
        loop {
            let r = s.handle("dev", &json!({"req":"r","blob":info.id,"off":off}));
            assert_eq!(r["status"], "ok");
            got.extend(STANDARD.decode(r["data"].as_str().unwrap()).unwrap());
            off += CHUNK;
            if r["done"] == true {
                break;
            }
        }
        assert_eq!(got, data);
        // 다른 기기·엉뚱한 위치·없는 번호는 거절
        assert_eq!(
            s.handle("other", &json!({"req":"r","blob":info.id,"off":0}))["status"],
            "gone"
        );
        assert_eq!(
            s.handle("dev", &json!({"req":"r","blob":info.id,"off":7}))["status"],
            "gone"
        );
        assert_eq!(
            s.handle("dev", &json!({"req":"r","blob":info.id,"off":CHUNK * 9}))["status"],
            "gone"
        );
        assert_eq!(
            s.handle("dev", &json!({"req":"r","blob":"nope","off":0}))["status"],
            "gone"
        );
        assert_eq!(
            s.handle("dev", &json!({"req":"r","blob":info.id,"off":-1}))["status"],
            "gone"
        );
        s.handle("dev", &json!({"req":"r","blob":info.id,"drop":true}));
        assert!(s.is_empty());
    }

    #[test]
    fn limits_and_expiry() {
        let s = BlobStore::new();
        assert_eq!(s.put("d", "e", "x", vec![]).unwrap_err(), "empty");
        assert_eq!(
            s.put("d", "e", "x", vec![1; MAX_BLOB + 1]).unwrap_err(),
            "too_large"
        );
        let t0 = Instant::now();
        for i in 0..6 {
            s.put_at("d", &format!("{i}"), "x", vec![i as u8 + 1; 10], t0)
                .unwrap();
        }
        assert_eq!(s.len(), MAX_COUNT);
        let a = s.put_at("d", "z", "x", vec![9; 10], t0).unwrap();
        assert!(s
            .chunk_at("d", &a.id, 0, t0 + Duration::from_secs(10))
            .is_some());
        assert!(s
            .chunk_at("d", &a.id, 0, t0 + TTL + Duration::from_secs(1))
            .is_none());
    }
}
