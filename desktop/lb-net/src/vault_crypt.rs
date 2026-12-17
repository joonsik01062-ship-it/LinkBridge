//! 안전 금고 노트북 보관소의 저장 시 암호화(규격 2.31). AES-256-GCM, 키는 OS 보안 저장소(`appstore::SecretBackend`)에 둔다.
//!
//! 형식(`blobs/<평문 SHA-256>` 파일): `"LBV1"` + 파일마다 무작위 8바이트 nonce 접두 + 조각 크기(4바이트 BE) + 암호문 조각들.
//! 조각 i의 nonce = 접두(8) || i(4바이트 BE) — 파일마다 접두가 달라 같은 키로 nonce가 겹치지 않는다(파일당 조각 2^32개 미만).
//! AAD = 평문 해시(hex 64바이트) || i(BE) || 마지막 조각이면 1 아니면 0 — 다른 파일 내용과의 바꿔치기·조각 순서 바꾸기·끝 자르기를 모두 태그 검증이 잡는다.
//! 조각 단위라 2 GiB 파일도 메모리에 통째로 올리지 않고 처리한다. 키를 얻지 못하면 보관소를 켜지 않는다(평문으로 몰래 내려가지 않는다).
use crate::appstore::SecretBackend;
use base64::{engine::general_purpose::STANDARD, Engine};
use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM, NONCE_LEN};
use std::io::{self, Read, Write};

pub const MAGIC: &[u8; 4] = b"LBV1";
pub const SEG: usize = 1024 * 1024;
const TAG: usize = 16;
pub const KEY_NAME: &str = "vault-store-key";
pub const HEADER_LEN: usize = 4 + 8 + 4;

#[derive(Debug, PartialEq, Eq)]
pub enum CryptError {
    /// 암호문이 깨졌거나 키가 다르다(태그 불일치).
    Corrupt,
    /// 짧거나 형식이 아니다.
    Format,
    Io,
}

pub struct VaultCrypt {
    key: LessSafeKey,
}

fn read_full(r: &mut dyn Read, buf: &mut [u8]) -> io::Result<usize> {
    let mut n = 0;
    while n < buf.len() {
        let k = r.read(&mut buf[n..])?;
        if k == 0 {
            break;
        }
        n += k;
    }
    Ok(n)
}

fn nonce(prefix: &[u8; 8], i: u32) -> Nonce {
    let mut n = [0u8; NONCE_LEN];
    n[..8].copy_from_slice(prefix);
    n[8..].copy_from_slice(&i.to_be_bytes());
    Nonce::assume_unique_for_key(n)
}

fn aad(sha: &str, i: u32, last: bool) -> Vec<u8> {
    let mut a = sha.as_bytes().to_vec();
    a.extend_from_slice(&i.to_be_bytes());
    a.push(u8::from(last));
    a
}

/// 평문 `size` 바이트의 조각 수.
pub fn seg_count(size: u64) -> u64 {
    size.div_ceil(SEG as u64).max(1)
}

pub fn is_encrypted(head: &[u8]) -> bool {
    head.starts_with(MAGIC)
}

impl VaultCrypt {
    pub fn from_key(k: &[u8; 32]) -> VaultCrypt {
        VaultCrypt {
            key: LessSafeKey::new(UnboundKey::new(&AES_256_GCM, k).expect("32바이트 키")),
        }
    }

    /// OS 보안 저장소에서 키를 읽고, 없으면 새로 만들어 저장한다. 읽기·쓰기에 실패하면 Err(보관소를 켜지 않는다).
    pub fn load_or_create(secrets: &dyn SecretBackend) -> Result<VaultCrypt, String> {
        if let Some(s) = secrets.get(KEY_NAME)? {
            let b = STANDARD
                .decode(s.trim())
                .map_err(|_| "보관소 키가 손상됐어요.")?;
            let k: [u8; 32] = b.try_into().map_err(|_| "보관소 키가 손상됐어요.")?;
            return Ok(Self::from_key(&k));
        }
        let mut k = [0u8; 32];
        getrandom::getrandom(&mut k).map_err(|_| "난수를 만들지 못했어요.")?;
        secrets.set(KEY_NAME, &STANDARD.encode(k))?;
        // 저장이 실제로 읽히는지 확인한다(저장은 됐다고 하고 못 읽으면 다음에 복호화를 못 한다).
        match secrets.get(KEY_NAME)? {
            Some(s) if STANDARD.decode(s.trim()).ok().as_deref() == Some(&k[..]) => {}
            _ => return Err("보안 저장소에 키를 남기지 못했어요.".into()),
        }
        Ok(Self::from_key(&k))
    }

    /// `r`에서 정확히 `size` 바이트를 읽어 암호화해 `w`에 쓴다. `sha`는 그 평문의 SHA-256(hex).
    pub fn encrypt_stream(
        &self,
        sha: &str,
        size: u64,
        r: &mut dyn Read,
        w: &mut dyn Write,
    ) -> io::Result<()> {
        let mut prefix = [0u8; 8];
        getrandom::getrandom(&mut prefix).map_err(|_| io::Error::other("rng"))?;
        w.write_all(MAGIC)?;
        w.write_all(&prefix)?;
        w.write_all(&(SEG as u32).to_be_bytes())?;
        let n = seg_count(size);
        let mut left = size;
        let mut buf = vec![0u8; SEG + TAG];
        for i in 0..n {
            let want = left.min(SEG as u64) as usize;
            let got = read_full(r, &mut buf[..want])?;
            if got != want {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "짧은 입력"));
            }
            let tag = self
                .key
                .seal_in_place_separate_tag(
                    nonce(&prefix, i as u32),
                    Aad::from(aad(sha, i as u32, i + 1 == n)),
                    &mut buf[..want],
                )
                .map_err(|_| io::Error::other("seal"))?;
            buf[want..want + TAG].copy_from_slice(tag.as_ref());
            w.write_all(&buf[..want + TAG])?;
            left -= want as u64;
        }
        Ok(())
    }

    /// 암호문을 풀어 평문을 `w`에 쓴다. 조각마다 태그를 확인하고, 평문이 정확히 `size`가 아니면 `Format`.
    pub fn decrypt_stream(
        &self,
        sha: &str,
        size: u64,
        r: &mut dyn Read,
        w: &mut dyn Write,
    ) -> Result<(), CryptError> {
        let mut head = [0u8; HEADER_LEN];
        if read_full(r, &mut head).map_err(|_| CryptError::Io)? != HEADER_LEN
            || !is_encrypted(&head)
        {
            return Err(CryptError::Format);
        }
        let prefix: [u8; 8] = head[4..12].try_into().map_err(|_| CryptError::Format)?;
        if u32::from_be_bytes(head[12..16].try_into().map_err(|_| CryptError::Format)?) as usize
            != SEG
        {
            return Err(CryptError::Format);
        }
        let n = seg_count(size);
        let mut left = size;
        let mut buf = vec![0u8; SEG + TAG];
        for i in 0..n {
            let want = left.min(SEG as u64) as usize;
            let got = read_full(r, &mut buf[..want + TAG]).map_err(|_| CryptError::Io)?;
            if got != want + TAG {
                return Err(CryptError::Format);
            }
            let plain = self
                .key
                .open_in_place(
                    nonce(&prefix, i as u32),
                    Aad::from(aad(sha, i as u32, i + 1 == n)),
                    &mut buf[..want + TAG],
                )
                .map_err(|_| CryptError::Corrupt)?;
            w.write_all(plain).map_err(|_| CryptError::Io)?;
            left -= want as u64;
        }
        // 끝에 남은 바이트가 있으면 잘못된 파일이다.
        let mut extra = [0u8; 1];
        if read_full(r, &mut extra).map_err(|_| CryptError::Io)? != 0 {
            return Err(CryptError::Format);
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::vault::sha_hex;

    fn crypt(b: u8) -> VaultCrypt {
        VaultCrypt::from_key(&[b; 32])
    }
    fn data(n: usize) -> Vec<u8> {
        (0..n).map(|i| (i * 7 % 253) as u8).collect()
    }
    fn enc(c: &VaultCrypt, d: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        c.encrypt_stream(&sha_hex(d), d.len() as u64, &mut &d[..], &mut out)
            .unwrap();
        out
    }
    fn dec(c: &VaultCrypt, sha: &str, size: u64, e: &[u8]) -> Result<Vec<u8>, CryptError> {
        let mut out = Vec::new();
        c.decrypt_stream(sha, size, &mut &e[..], &mut out)?;
        Ok(out)
    }

    #[test]
    fn round_trips_across_segment_boundaries() {
        let c = crypt(1);
        for n in [1usize, 100, SEG - 1, SEG, SEG + 1, SEG * 2 + 17] {
            let d = data(n);
            let e = enc(&c, &d);
            assert!(is_encrypted(&e));
            assert!(
                !e.windows(64).any(|w| n >= 64 && w == &d[..64]),
                "평문이 보이면 안 된다"
            );
            assert_eq!(dec(&c, &sha_hex(&d), n as u64, &e).unwrap(), d, "{n}");
        }
    }

    #[test]
    fn nonce_prefix_differs_per_blob_and_ciphertext_differs() {
        let c = crypt(1);
        let d = data(5000);
        assert_ne!(enc(&c, &d), enc(&c, &d));
    }

    #[test]
    fn tampering_truncation_reorder_wrong_key_and_swap_are_detected() {
        let c = crypt(1);
        let d = data(SEG * 2 + 5);
        let sha = sha_hex(&d);
        let e = enc(&c, &d);
        let mut t = e.clone();
        t[HEADER_LEN + 10] ^= 1;
        assert_eq!(dec(&c, &sha, d.len() as u64, &t), Err(CryptError::Corrupt));
        // 끝 자르기(한 조각 통째로)
        let cut = &e[..e.len() - (5 + TAG)];
        assert!(dec(&c, &sha, d.len() as u64, cut).is_err());
        assert!(dec(&c, &sha, (SEG * 2) as u64, &e).is_err());
        // 조각 순서 바꾸기
        let (a, b) = (HEADER_LEN, HEADER_LEN + SEG + TAG);
        let mut sw = e.clone();
        let first = sw[a..b].to_vec();
        let second = sw[b..b + SEG + TAG].to_vec();
        sw[a..b].copy_from_slice(&second);
        sw[b..b + SEG + TAG].copy_from_slice(&first);
        assert_eq!(dec(&c, &sha, d.len() as u64, &sw), Err(CryptError::Corrupt));
        // 다른 키, 다른 해시 이름으로 열기(파일 바꿔치기), 꼬리 덧붙이기
        assert_eq!(
            dec(&crypt(2), &sha, d.len() as u64, &e),
            Err(CryptError::Corrupt)
        );
        assert_eq!(
            dec(&c, &sha_hex(b"x"), d.len() as u64, &e),
            Err(CryptError::Corrupt)
        );
        let mut ext = e.clone();
        ext.push(0);
        assert_eq!(dec(&c, &sha, d.len() as u64, &ext), Err(CryptError::Format));
        assert_eq!(
            dec(&c, &sha, 1, b"plaintext file....."),
            Err(CryptError::Format)
        );
    }

    #[test]
    fn short_input_is_an_error_not_a_panic() {
        let c = crypt(1);
        let mut out = Vec::new();
        assert!(c
            .encrypt_stream("ab", 10, &mut &b"abc"[..], &mut out)
            .is_err());
    }

    struct Mem(std::sync::Mutex<Option<String>>, bool);
    impl SecretBackend for Mem {
        fn get(&self, _n: &str) -> Result<Option<String>, String> {
            Ok(self.0.lock().unwrap().clone())
        }
        fn set(&self, _n: &str, v: &str) -> Result<(), String> {
            if self.1 {
                return Err("denied".into());
            }
            *self.0.lock().unwrap() = Some(v.to_string());
            Ok(())
        }
        fn delete(&self, _n: &str) -> Result<(), String> {
            Ok(())
        }
    }

    /// 읽기 오류(일시 오류)를 '키 없음'으로 보고 새 키를 만들어 덮어쓰면 기존 보관본이 열리지 않게 된다: 오류는 오류로 거절하고 아무것도 쓰지 않는다.
    #[test]
    fn a_read_error_never_creates_or_overwrites_a_key() {
        struct FlakyGet(std::sync::atomic::AtomicBool);
        impl SecretBackend for FlakyGet {
            fn get(&self, _n: &str) -> Result<Option<String>, String> {
                Err("locked".into())
            }
            fn set(&self, _n: &str, _v: &str) -> Result<(), String> {
                self.0.store(true, std::sync::atomic::Ordering::SeqCst);
                Ok(())
            }
            fn delete(&self, _n: &str) -> Result<(), String> {
                Ok(())
            }
        }
        let b = FlakyGet(Default::default());
        assert!(VaultCrypt::load_or_create(&b).is_err());
        assert!(
            !b.0.load(std::sync::atomic::Ordering::SeqCst),
            "set을 부르면 안 된다"
        );
    }

    #[test]
    fn key_is_created_once_stored_in_secrets_and_reused() {
        let m = Mem(Default::default(), false);
        let a = VaultCrypt::load_or_create(&m).unwrap();
        let e = enc(&a, b"hello world");
        let b = VaultCrypt::load_or_create(&m).unwrap();
        assert_eq!(
            dec(&b, &sha_hex(b"hello world"), 11, &e).unwrap(),
            b"hello world"
        );
        let bad = Mem(Default::default(), true);
        assert!(VaultCrypt::load_or_create(&bad).is_err());
        let broken = Mem(std::sync::Mutex::new(Some("not-base64!!".into())), false);
        assert!(VaultCrypt::load_or_create(&broken).is_err());
    }
}
