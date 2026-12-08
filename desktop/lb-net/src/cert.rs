use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};

/// 자체서명 P-256 신원. 개인키(PKCS#8 DER)는 이 구조체 밖으로 로그·직렬화하지 않는다.
pub struct Identity {
    pub cert_der: Vec<u8>,
    key_pkcs8: Vec<u8>,
    pub spki_der: Vec<u8>,
}

impl std::fmt::Debug for Identity {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Identity")
            .field("fingerprint", &self.fingerprint_hex())
            .finish_non_exhaustive()
    }
}

impl Identity {
    pub fn generate(name: &str) -> Result<Self, String> {
        let key = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256).map_err(|e| e.to_string())?;
        let mut params = CertificateParams::new(Vec::<String>::new()).map_err(|e| e.to_string())?;
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, name);
        params.distinguished_name = dn;
        let cert = params.self_signed(&key).map_err(|e| e.to_string())?;
        Ok(Self {
            cert_der: cert.der().to_vec(),
            spki_der: key.public_key_der(),
            key_pkcs8: key.serialize_der(),
        })
    }

    /// 이미 저장된 PKCS#8 키로 복원(인증서는 다시 만든다. 같은 키면 지문 동일).
    pub fn from_pkcs8(name: &str, pkcs8: &[u8]) -> Result<Self, String> {
        let key = KeyPair::try_from(pkcs8).map_err(|e| e.to_string())?;
        let mut params = CertificateParams::new(Vec::<String>::new()).map_err(|e| e.to_string())?;
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, name);
        params.distinguished_name = dn;
        let cert = params.self_signed(&key).map_err(|e| e.to_string())?;
        Ok(Self {
            cert_der: cert.der().to_vec(),
            spki_der: key.public_key_der(),
            key_pkcs8: pkcs8.to_vec(),
        })
    }

    /// 같은 키로 신원을 하나 더 만든다(서버 스레드에 넘길 때 사용). 키 바이트는 밖으로 나가지 않는다.
    pub fn duplicate(&self, name: &str) -> Result<Self, String> {
        Self::from_pkcs8(name, &self.key_pkcs8)
    }

    /// 지문 = SHA-256(SPKI DER) (프로토콜 4.1)
    pub fn fingerprint(&self) -> [u8; 32] {
        lb_core::pairing::fingerprint(&self.spki_der)
    }
    pub fn fingerprint_hex(&self) -> String {
        lb_core::pairing::fingerprint_hex(&self.spki_der)
    }
    /// 보안 저장소에 넣기 위한 키 바이트(호출처가 로그에 찍지 말 것).
    pub(crate) fn key_bytes(&self) -> &[u8] {
        &self.key_pkcs8
    }
    pub fn rustls_chain(&self) -> Vec<CertificateDer<'static>> {
        vec![CertificateDer::from(self.cert_der.clone())]
    }
    pub fn rustls_key(&self) -> PrivateKeyDer<'static> {
        PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(self.key_pkcs8.clone()))
    }
}

/// 인증서 DER에서 SPKI DER 추출.
pub fn spki_of_cert(cert_der: &[u8]) -> Result<Vec<u8>, String> {
    let (_, c) = x509_parser::parse_x509_certificate(cert_der).map_err(|e| e.to_string())?;
    Ok(c.tbs_certificate.subject_pki.raw.to_vec())
}
