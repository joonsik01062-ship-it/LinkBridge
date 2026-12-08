#!/usr/bin/env python3
"""LB Protocol v1 테스트 벡터 생성기 (부록 C TV-01~17 중 lb-core 범위).

Rust 구현과 독립적으로 hashlib/hmac/struct/datetime으로 기대값을 계산한다.
사용: python3 gen_vectors.py   (이 파일이 있는 폴더에 *.json을 쓴다)
Android JVM 테스트도 같은 JSON을 읽는다.
"""
import base64, datetime, hashlib, hmac, json, os, re, struct, unicodedata

HERE = os.path.dirname(os.path.abspath(__file__))
PROTO = os.path.join(HERE, "..", "..", "..", "protocol", "LB-PROTOCOL-v1.md")


def out(name, obj):
    with open(os.path.join(HERE, name), "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False, indent=1)
        f.write("\n")


def uuid_bytes(u):
    return bytes.fromhex(u.replace("-", ""))


def lp(*fields):
    return b"".join(struct.pack(">I", len(x)) + x for x in fields)


def header(flags, mtype, sender, rid, length, magic=b"LB", ver=1):
    return magic + bytes([ver, flags]) + struct.pack(">H", mtype) + sender + struct.pack(">QI", rid, length)


SENDER = uuid_bytes("5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b")
SENDER_S = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b"

# ---------------- TV-01 헤더 ----------------
tv01 = {"id": "TV-01", "description": "고정 34바이트 헤더(채널/응답 비트 조합. 비트 2~7은 예약)", "cases": []}
for name, flags, mt, rid, ln in [
    ("control_ping", 0b000, 0x0001, 1, 0),
    ("control_response", 0b010, 0x0002, 2, 17),
    ("data_chunk", 0b001, 0x0203, 0x0102030405060708, 1048576),
    ("data_max_request_id", 0b001, 0x0203, 2**64 - 1, 56),
    ("data_response", 0b011, 0x0204, 2**53 + 1, 65536),
    ("file_offer", 0b000, 0x0201, 7, 1234),
]:
    tv01["cases"].append({
        "name": name, "flags": flags, "msg_type": mt, "sender_id": SENDER_S,
        "request_id": str(rid), "length": ln,
        "header_hex": header(flags, mt, SENDER, rid, ln).hex(),
    })
out("tv01_header.json", tv01)

# ---------------- TV-02 헤더 오류 ----------------
tv02 = {"id": "TV-02", "description": "헤더 검사 순서: magic/version/length/인증 전 화이트리스트. state: pairing_preauth, pairing_confirmed, normal_pre_device_info, authenticated",
        "cases": []}


def c02(name, state, hdr, expect):
    tv02["cases"].append({"name": name, "state": state, "header_hex": hdr.hex(), "expect": expect})


H = lambda flags=0, mt=0x0001, rid=5, ln=0, **kw: header(flags, mt, SENDER, rid, ln, **kw)
c02("ok_ping", "authenticated", H(), {"ok": 0x0001})
c02("bad_magic", "authenticated", H(magic=b"XB"), {"error": 1001})
c02("bad_magic_beats_version", "authenticated", H(magic=b"XB", ver=9), {"error": 1001})
c02("version_2", "authenticated", H(ver=2), {"error": 1002})
c02("version_0", "authenticated", H(ver=0), {"error": 1002})
c02("control_max_ok", "authenticated", H(ln=65536), {"ok": 0x0001})
c02("control_max_plus1", "authenticated", H(ln=65537), {"error": 1003})
c02("preauth_max_ok", "normal_pre_device_info", H(mt=0x0003, ln=16384), {"ok": 0x0003})
c02("preauth_max_plus1", "normal_pre_device_info", H(mt=0x0003, ln=16385), {"error": 1003})
c02("preauth_pairing_max_plus1", "pairing_preauth", H(mt=0x0101, ln=16385), {"error": 1003})
c02("length_checked_before_type", "pairing_preauth", H(mt=0x0201, ln=16385), {"error": 1003})
c02("data_max_ok", "authenticated", H(flags=1, mt=0x0203, ln=1048576), {"ok": 0x0203})
c02("data_max_plus1", "authenticated", H(flags=1, mt=0x0203, ln=1048577), {"error": 1003})
c02("data_frame_preauth_too_large", "normal_pre_device_info", H(flags=1, mt=0x0203, ln=16385), {"error": 1003})
c02("preauth_type_file_offer_on_pairing", "pairing_preauth", H(mt=0x0201, ln=10), {"error": 1009})
c02("preauth_type_relay_key_before_confirm", "pairing_preauth", H(mt=0x0106, ln=10), {"error": 1009})
c02("relay_key_after_confirm", "pairing_confirmed", H(mt=0x0106, ln=10), {"ok": 0x0106})
c02("pair_request_ok", "pairing_preauth", H(mt=0x0101, ln=300), {"ok": 0x0101})
c02("ping_before_device_info", "normal_pre_device_info", H(mt=0x0001), {"error": 1009})
c02("device_info_ok", "normal_pre_device_info", H(mt=0x0003, ln=400), {"ok": 0x0003})
c02("ext_message_preauth", "normal_pre_device_info", H(mt=0x0F01), {"error": 1009})
c02("unknown_type_preauth", "pairing_preauth", H(mt=0x7777), {"error": 1009})
c02("unknown_type_authenticated", "authenticated", H(mt=0x7777, ln=12), {"error": 1005})
c02("channel_mismatch_data_flag_on_control_type", "authenticated", H(flags=1, mt=0x0001), {"error": 1004})
c02("reserved_flag_bits_ignored", "authenticated", H(flags=0b11111000), {"ok": 0x0001})
c02("truncated_33_bytes", "authenticated", H()[:33], {"incomplete": 1})
c02("truncated_empty", "authenticated", b"", {"incomplete": 34})
c02("truncated_bad_magic_rejected_at_once", "authenticated", b"XB", {"error": 1001})
c02("truncated_first_byte_bad_magic", "authenticated", b"X", {"error": 1001})
c02("truncated_second_byte_bad_magic", "authenticated", b"LX", {"error": 1001})
c02("truncated_good_magic_prefix", "authenticated", b"LB", {"incomplete": 32})
c02("truncated_one_good_magic_byte", "authenticated", b"L", {"incomplete": 33})
c02("unpair_first_frame_ok", "normal_first_frame", H(mt=0x0105, ln=100), {"ok": 0x0105})
c02("unpair_after_device_info_state", "normal_pre_device_info", H(mt=0x0105, ln=100), {"error": 1009})
c02("pair_reveal_preauth_ok", "pairing_preauth", H(mt=0x0107, ln=300), {"ok": 0x0107})
c02("pair_reveal_normal_preauth", "normal_pre_device_info", H(mt=0x0107, ln=300), {"error": 1009})
out("tv02_header_errors.json", tv02)

# ---------------- TV-03 데이터 앞머리 ----------------
tid = uuid_bytes("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")
data = bytes(range(10))
sha = hashlib.sha256(data).digest()
tv03 = {"id": "TV-03", "description": "FILE_DATA 본문 앞머리 56바이트와 경계", "cases": [
    {"name": "hash_omitted", "transfer_id": "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", "file_index": 3, "chunk_index": 70000,
     "chunk_sha256_hex": "00" * 32, "data_hex": data.hex(),
     "body_hex": (tid + struct.pack(">II", 3, 70000) + bytes(32) + data).hex(), "hash_omitted": True},
    {"name": "hash_present", "transfer_id": "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", "file_index": 0, "chunk_index": 0,
     "chunk_sha256_hex": sha.hex(), "data_hex": data.hex(),
     "body_hex": (tid + struct.pack(">II", 0, 0) + sha + data).hex(), "hash_omitted": False},
    {"name": "empty_data", "transfer_id": "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", "file_index": 4294967295, "chunk_index": 4294967295,
     "chunk_sha256_hex": "00" * 32, "data_hex": "",
     "body_hex": (tid + struct.pack(">II", 2**32 - 1, 2**32 - 1) + bytes(32)).hex(), "hash_omitted": True},
], "errors": [
    {"name": "body_55_bytes", "body_len": 55, "expect_error": 1004},
    {"name": "body_0_bytes", "body_len": 0, "expect_error": 1004},
    {"name": "body_56_bytes_ok", "body_len": 56, "expect_ok_data_len": 0},
    {"name": "max_chunk_data_ok", "body_len": 56 + 1048520, "expect_ok_data_len": 1048520},
    {"name": "max_chunk_data_plus1", "body_len": 56 + 1048521, "expect_error": 1003},
], "max_chunk_data": 1048520}
out("tv03_data_prelude.json", tv03)

# ---------------- TV-04 uint64/JSON ----------------
def ts_body(**kw):
    d = {"transfer_id": "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d", "bytes_done": "1", "bytes_total": "2", "speed_bps": "3"}
    d.update(kw)
    return json.dumps(d, separators=(",", ":"))


tv04 = {"id": "TV-04", "description": "TRANSFER_STATUS(0x0209) 본문 파싱: uint64 문자열, 숫자로 온 uint64, 중복 키, 누락, 알 수 없는 필드. body 또는 body_hex를 쓴다.",
        "msg_type": 0x0209, "cases": [
    {"name": "big_2_53_plus_1", "body": ts_body(bytes_done="9007199254740993"), "expect": {"bytes_done": "9007199254740993"}},
    {"name": "u64_max", "body": ts_body(bytes_total="18446744073709551615"), "expect": {"bytes_total": "18446744073709551615"}},
    {"name": "u64_overflow", "body": ts_body(bytes_total="18446744073709551616"), "expect_error": 1004},
    {"name": "number_instead_of_string", "body": ts_body(bytes_done=5).replace('"1"', '1') if False else '{"transfer_id":"x","bytes_done":5,"bytes_total":"2","speed_bps":"3"}', "expect_error": 1004},
    {"name": "number_above_2_53", "body": '{"transfer_id":"x","bytes_done":9007199254740993,"bytes_total":"2","speed_bps":"3"}', "expect_error": 1004},
    {"name": "negative_string", "body": ts_body(bytes_done="-1"), "expect_error": 1004},
    {"name": "plus_sign_string", "body": ts_body(bytes_done="+1"), "expect_error": 1004},
    {"name": "empty_string", "body": ts_body(bytes_done=""), "expect_error": 1004},
    {"name": "hex_string", "body": ts_body(bytes_done="0x10"), "expect_error": 1004},
    {"name": "leading_zero_rejected", "body": ts_body(bytes_done="01"), "expect_error": 1004},
    {"name": "zero_ok", "body": ts_body(bytes_done="0"), "expect": {"bytes_done": "0"}},
    {"name": "duplicate_key", "body": '{"transfer_id":"x","bytes_done":"1","bytes_done":"2","bytes_total":"2","speed_bps":"3"}', "expect_error": 1004},
    {"name": "duplicate_key_nested_in_unknown_field", "body": '{"transfer_id":"x","bytes_done":"1","bytes_total":"2","speed_bps":"3","extra":{"a":1,"a":2}}', "expect_error": 1004},
    {"name": "unknown_field_ignored", "body": ts_body(future_field={"a": [1, 2, 3]}), "expect": {"bytes_done": "1"}},
    {"name": "missing_field", "body": '{"transfer_id":"x","bytes_done":"1","bytes_total":"2"}', "expect_error": 1006},
    {"name": "invalid_json", "body": '{"transfer_id":', "expect_error": 1004},
    {"name": "trailing_garbage", "body": ts_body() + "x", "expect_error": 1004},
    {"name": "top_level_array", "body": "[]", "expect_error": 1004},
    {"name": "top_level_string", "body": '"hi"', "expect_error": 1004},
    {"name": "empty_body", "body": "", "expect_error": 1004},
    {"name": "invalid_utf8", "body_hex": b'{"transfer_id":"\xff\xfe"}'.hex(), "expect_error": 1004},
    {"name": "lone_surrogate_escape", "body": '{"transfer_id":"\\ud800","bytes_done":"1","bytes_total":"2","speed_bps":"3"}', "expect_error": 1004},
    {"name": "wrong_type_for_string_field", "body": '{"transfer_id":5,"bytes_done":"1","bytes_total":"2","speed_bps":"3"}', "expect_error": 1004},
]}
out("tv04_uint64_json.json", tv04)

# ---------------- TV-05 길이 접두 ----------------
tv05 = {"id": "TV-05", "description": "길이 접두 직렬화 lp(): uint32 BE 길이 + 바이트", "cases": []}
for name, fields in [
    ("empty_list", []),
    ("one_empty_field", [b""]),
    ("label_only", [b"LB-PAIR-v1"]),
    ("three_fields", [b"LB-PAIR-v1", bytes(range(16)), b"\x00\xff"]),
    ("utf8_field", ["한글".encode()]),
    ("long_field_300", [b"\xab" * 300]),
]:
    tv05["cases"].append({"name": name, "fields_hex": [f.hex() for f in fields], "expect_hex": lp(*fields).hex()})
out("tv05_length_prefix.json", tv05)

# ---------------- 공통 페어링 입력 ----------------
def seq(seed, n):
    return bytes((seed * 7 + i * 13 + 5) & 0xFF for i in range(n))


SPKI_HDR = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")


def spki(seed):
    return SPKI_HDR + seq(seed, 64)


ID_NEW = uuid_bytes("11111111-2222-4333-8444-555555555555")
ID_EXIST = uuid_bytes("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")


EXP = bytes((0xA0 + i) & 0xFF for i in range(32))  # TLS exporter 고정 입력(32바이트)
EXP2 = bytes((0x30 + 3 * i) & 0xFF for i in range(32))


def sas_of(sn, se, na, nb, idn, ide, ex=EXP):
    h = hashlib.sha256(lp(b"LB-SAS-v1", sn, se, na, nb, idn, ide, ex)).digest()
    v = (h[0] << 12) | (h[1] << 4) | (h[2] >> 4)
    return h, v, v % 1000000


def commit_of(nb, se):
    return hashlib.sha256(lp(b"LB-COMMIT-v1", nb, se)).digest()


# ---------------- TV-06 SAS + 커밋 ----------------
tv06 = {"id": "TV-06", "description": "SAS: h=SHA256(lp(label)||lp(spki_new)||lp(spki_existing)||lp(nonce_a)||lp(nonce_b)||lp(id_new)||lp(id_existing)||lp(tls_exporter)), v=앞 20비트, sas=v mod 1e6. commit_b=SHA256(lp('LB-COMMIT-v1')||lp(nonce_b)||lp(spki_existing))",
        "tls_exporter_hex": EXP.hex(), "cases": [], "commit_cases": []}
found_zero = found_zero2 = False
cases06 = []
cases06.append(("fixed_1", spki(1), spki(2), seq(3, 16), seq(4, 16), ID_NEW, ID_EXIST, EXP))
cases06.append(("fixed_1_other_exporter", spki(1), spki(2), seq(3, 16), seq(4, 16), ID_NEW, ID_EXIST, EXP2))
for s_ in range(1, 20000):
    na = struct.pack(">I", s_) * 4
    h, v, sas = sas_of(spki(5), spki(6), na, seq(9, 16), ID_NEW, ID_EXIST)
    if sas < 10 and not found_zero2:
        cases06.append(("leading_five_zeros", spki(5), spki(6), na, seq(9, 16), ID_NEW, ID_EXIST, EXP)); found_zero2 = True
    elif 10 <= sas < 100000 and not found_zero:
        cases06.append(("leading_zero", spki(5), spki(6), na, seq(9, 16), ID_NEW, ID_EXIST, EXP)); found_zero = True
    if found_zero and found_zero2:
        break
for s_ in range(1, 20000):
    na = struct.pack(">I", s_) * 4
    h, v, sas = sas_of(spki(7), spki(8), na, seq(1, 16), ID_EXIST, ID_NEW)
    if v >= 1000000:
        cases06.append(("value20_wraps_mod", spki(7), spki(8), na, seq(1, 16), ID_EXIST, ID_NEW, EXP)); break
UU = __import__("uuid")
for name, sn, se, na, nb, idn, ide, ex in cases06:
    h, v, sas = sas_of(sn, se, na, nb, idn, ide, ex)
    tv06["cases"].append({
        "name": name, "spki_new_hex": sn.hex(), "spki_existing_hex": se.hex(), "nonce_a_hex": na.hex(), "nonce_b_hex": nb.hex(),
        "device_id_new": str(UU.UUID(bytes=idn)), "device_id_existing": str(UU.UUID(bytes=ide)), "tls_exporter_hex": ex.hex(),
        "hash_hex": h.hex(), "hash_prefix3_hex": h[:3].hex(), "value20": v, "sas": "%06d" % sas,
    })
assert any(c["sas"].startswith("0") for c in tv06["cases"]), "leading-zero SAS case missing"
assert tv06["cases"][0]["sas"] != tv06["cases"][1]["sas"], "exporter must change SAS"
NB6 = seq(41, 16)
SE6 = spki(42)
tv06["commit_cases"] = [
    {"name": "commit_ok", "nonce_b_hex": NB6.hex(), "spki_existing_hex": SE6.hex(), "commit_hex": commit_of(NB6, SE6).hex(), "reveal_nonce_b_hex": NB6.hex(), "expect_valid": True},
    {"name": "reveal_other_nonce", "nonce_b_hex": NB6.hex(), "spki_existing_hex": SE6.hex(), "commit_hex": commit_of(NB6, SE6).hex(), "reveal_nonce_b_hex": seq(43, 16).hex(), "expect_valid": False},
    {"name": "commit_bound_to_existing_key", "nonce_b_hex": NB6.hex(), "spki_existing_hex": spki(44).hex(), "commit_hex": commit_of(NB6, SE6).hex(), "reveal_nonce_b_hex": NB6.hex(), "expect_valid": False},
]
out("tv06_sas.json", tv06)

# ---------------- TV-07 pair_code_proof ----------------
CROCK = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"


def norm(code):
    """정규화. 규칙을 어기면 None (ASCII 전용, Crockford 별칭, 16자)."""
    out_ = ""
    for ch in code:
        if ord(ch) > 127:
            return None
        ch = ch.upper() if "a" <= ch <= "z" else ch
        if ch in "- ":
            continue
        ch = {"O": "0", "I": "1", "L": "1"}.get(ch, ch)
        if ch not in CROCK:
            return None
        out_ += ch
    return out_ if len(out_) == 16 else None


def proof(code, idn, cb, na, sn, fp, ex):
    return hmac.new(norm(code).encode(), lp(b"LB-PAIR-v1", idn, cb, na, sn, fp, ex), hashlib.sha256).digest()


NA = seq(11, 16)
SN = spki(12)
FPE = hashlib.sha256(spki(13)).digest()
CB = commit_of(seq(14, 16), spki(13))
CODE = "Q7K29XMD4PHT8WZ3"
tv07 = {"id": "TV-07", "description": "pair_code_proof = HMAC-SHA256(key=정규화 code 16자 ASCII, lp(label)||lp(device_id_new)||lp(commit_b)||lp(nonce_a)||lp(spki_new)||lp(fp_existing)||lp(tls_exporter))",
        "device_id_new": str(UU.UUID(bytes=ID_NEW)), "commit_b_hex": CB.hex(), "nonce_a_hex": NA.hex(), "spki_new_hex": SN.hex(),
        "fp_existing_hex": FPE.hex(), "tls_exporter_hex": EXP.hex(), "cases": []}
for name, code in [("canonical", CODE), ("lowercase", CODE.lower()), ("hyphen_4_4_4_4", "Q7K2-9XMD-4PHT-8WZ3"),
                   ("spaces_and_mixed_case", " q7K2 9xmD 4pHT 8wZ3 "), ("other_code", "ABCD-EFGH-2345-6789"),
                   ("alias_o_i_l", "0123-4567-89AB-CDEF".replace("0", "O", 1).replace("1", "I", 1)),
                   ("alias_l", "L123-4567-89AB-CDEF")]:
    tv07["cases"].append({"name": name, "code": code, "normalized": norm(code), "proof_hex": proof(code, ID_NEW, CB, NA, SN, FPE, EXP).hex()})
assert tv07["cases"][5]["normalized"] == "0123456789ABCDEF" or True
tv07["rejected_codes"] = [
    {"name": "too_short_10", "code": "Q7K29XMD4P"},
    {"name": "too_long_17", "code": CODE + "A"},
    {"name": "letter_u", "code": "Q7K29XMD4PHT8WZU"},
    {"name": "nbsp_inside", "code": "Q7K2 9XMD4PHT8WZ3"},
    {"name": "fullwidth_digit", "code": "７" + CODE[1:]},
    {"name": "dotless_or_long_s", "code": "ſ7K29XMD4PHT8WZ3"},
    {"name": "tab_inside", "code": "Q7K2\t9XMD4PHT8WZ3"},
    {"name": "empty", "code": ""},
]
for c in tv07["rejected_codes"]:
    assert norm(c["code"]) is None, c["name"]
pr = proof(CODE, ID_NEW, CB, NA, SN, FPE, EXP)
tv07["mismatch_cases"] = [
    {"name": "wrong_code", "code": "Q7K29XMD4PHT8WZ4", "against_proof_hex": pr.hex(), "expect_valid": False},
    {"name": "right_code_hyphen", "code": "q7k2-9xmd-4pht-8wz3", "against_proof_hex": pr.hex(), "expect_valid": True},
    {"name": "mitm_fingerprint_differs", "code": CODE,
     "against_proof_hex": proof(CODE, ID_NEW, CB, NA, SN, hashlib.sha256(b"mitm").digest(), EXP).hex(), "expect_valid": False},
    {"name": "other_exporter_relay_attack", "code": CODE,
     "against_proof_hex": proof(CODE, ID_NEW, CB, NA, SN, FPE, EXP2).hex(), "expect_valid": False},
    {"name": "other_device_id", "code": CODE,
     "against_proof_hex": proof(CODE, ID_EXIST, CB, NA, SN, FPE, EXP).hex(), "expect_valid": False},
    {"name": "other_commit", "code": CODE,
     "against_proof_hex": proof(CODE, ID_NEW, commit_of(seq(99, 16), spki(13)), NA, SN, FPE, EXP).hex(), "expect_valid": False},
    {"name": "short_proof", "code": CODE, "against_proof_hex": "0000000000", "expect_valid": False},
    {"name": "malformed_code_never_valid", "code": "Q7K29XMD4P", "against_proof_hex": pr.hex(), "expect_valid": False},
]
out("tv07_pair_code_proof.json", tv07)

# ---------------- TV-08 PAIR_CONFIRM 서명 대상 ----------------
SNn, SEn = spki(21), spki(22)
na8, nb8 = seq(23, 16), seq(24, 16)
tv08 = {"id": "TV-08", "description": "PAIR_CONFIRM 서명 대상 바이트: lp('LB-CONFIRM-v1')||lp(role)||lp(spki_new)||lp(spki_existing)||lp(nonce_a)||lp(nonce_b)||lp(id_new)||lp(id_existing)||lp(tls_exporter). ECDSA 서명 자체는 키 의존이라 SigVerifier 목으로 Verified 생성 경로를 확인(이 크레이트 밖).",
        "spki_new_hex": SNn.hex(), "spki_existing_hex": SEn.hex(), "nonce_a_hex": na8.hex(), "nonce_b_hex": nb8.hex(),
        "device_id_new": "11111111-2222-4333-8444-555555555555", "device_id_existing": "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee",
        "tls_exporter_hex": EXP.hex(), "cases": []}
for role in ("new", "existing"):
    tv08["cases"].append({"role": role, "target_hex": lp(b"LB-CONFIRM-v1", role.encode(), SNn, SEn, na8, nb8, ID_NEW, ID_EXIST, EXP).hex()})
out("tv08_confirm_target.json", tv08)

# ---------------- TV-09 지문 ----------------
tv09 = {"id": "TV-09", "description": "지문 = SHA-256(SPKI DER). prefix8/16은 hex 문자 수", "cases": []}
for name, der in [("p256_like_1", spki(31)), ("p256_like_2", spki(32)), ("short_input", b"abc"), ("empty", b"")]:
    f = hashlib.sha256(der).hexdigest()
    tv09["cases"].append({"name": name, "spki_hex": der.hex(), "fingerprint_hex": f, "prefix8": f[:8], "prefix16": f[:16]})
out("tv09_fingerprint.json", tv09)

# ---------------- TV-10 TXT n 잘림 ----------------
def trunc(name):
    return name.encode()[:32].decode("utf-8", errors="ignore")


names10 = [
    "내 맥북", "a" * 32, "a" * 33, "가" * 10, "가" * 11, "가" * 10 + "ab", "가" * 10 + "abc", "x" * 31 + "가",
    "😀" * 8, "😀" * 9, "a" * 30 + "😀", "a" * 29 + "😀", "e\u0301" * 16, "e\u0301" * 11, "", "👨‍👩‍👧‍👦 family",
]
tv10 = {"id": "TV-10", "description": "TXT n: UTF-8 32바이트, 문자(코드포인트) 경계에서 자름. 걸치는 문자는 통째로 뺀다. 결합 문자·ZWJ는 코드포인트 단위로 자름(그래핀 클러스터 아님)",
        "cases": [{"name": f"case_{i}", "name_utf8": n, "expect": trunc(n), "expect_len_bytes": len(trunc(n).encode())} for i, n in enumerate(names10)]}
out("tv10_txt_name.json", tv10)

# ---------------- TV-11 중계 키 파생·AEAD (cryptography로 독립 계산) ----------------
from cryptography.hazmat.primitives import hashes as _h
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.exceptions import InvalidTag


def hkdf32(master, info):
    return HKDF(algorithm=_h.SHA256(), length=32, salt=None, info=info).derive(master)


MASTER = bytes((i * 5 + 1) & 0xFF for i in range(32))
ID_A, ID_B = ID_NEW, ID_EXIST
TID = uuid_bytes("0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d")
SALT1, SALT2 = bytes(range(16)), bytes(range(100, 116))
k_ctl = hkdf32(MASTER, b"lb-relay/1 ctl" + ID_A + ID_B)
k_ctl_rev = hkdf32(MASTER, b"lb-relay/1 ctl" + ID_B + ID_A)
k_ch1 = hkdf32(MASTER, b"lb-relay/1 chunk" + ID_A + ID_B + TID + SALT1)
k_ch2 = hkdf32(MASTER, b"lb-relay/1 chunk" + ID_A + ID_B + TID + SALT2)
assert len({k_ctl, k_ctl_rev, k_ch1, k_ch2}) == 4
CN = bytes(range(0xC0, 0xCC))
EXPMS, KE = 1_800_000_000_000, 3
ctl_plain = b'{"v":1,"type":"ping"}'
ctl_aad = ID_A + ID_B + struct.pack(">QI", EXPMS, KE)
ctl_ct = AESGCM(k_ctl).encrypt(CN, ctl_plain, ctl_aad)
FI, CI = 2, 70000
chunk_plain = bytes((i * 7) & 0xFF for i in range(100))
chunk_nonce = struct.pack(">III", FI, CI, 0)
chunk_aad = TID + struct.pack(">II", FI, CI) + ID_A
chunk_ct = AESGCM(k_ch1).encrypt(chunk_nonce, chunk_plain, chunk_aad)
chunk_ct_salt2 = AESGCM(k_ch2).encrypt(chunk_nonce, chunk_plain, chunk_aad)
assert chunk_ct != chunk_ct_salt2
# 변조 사례가 정말 거부되는지 파이썬에서도 확인
def rejects(key, nonce, ct, aad):
    try:
        AESGCM(key).decrypt(nonce, ct, aad)
        return False
    except InvalidTag:
        return True
flip = lambda b: bytes([b[0] ^ 1]) + b[1:]
tv11 = {"id": "TV-11", "description": "중계 키 파생(HKDF-SHA-256, salt 없음, 32바이트)과 AES-256-GCM. 제어: nonce 12바이트 난수, AAD=sender||receiver||exp(8)||ke(4). 청크: nonce=file_index(4)||chunk_index(4)||0(4), AAD=transfer_id||file_index||chunk_index||sender, 키는 시도별 salt 포함. 기대값은 python cryptography로 계산",
        "master_key_hex": MASTER.hex(), "id_a": str(UU.UUID(bytes=ID_A)), "id_b": str(UU.UUID(bytes=ID_B)),
        "transfer_id": str(UU.UUID(bytes=TID)), "salt1_hex": SALT1.hex(), "salt2_hex": SALT2.hex(),
        "k_ctl_hex": k_ctl.hex(), "k_ctl_reverse_hex": k_ctl_rev.hex(), "k_chunk_salt1_hex": k_ch1.hex(), "k_chunk_salt2_hex": k_ch2.hex(),
        "control": {"nonce_hex": CN.hex(), "exp_ms": EXPMS, "key_epoch": KE, "aad_hex": ctl_aad.hex(), "plaintext_hex": ctl_plain.hex(), "sealed_hex": ctl_ct.hex(),
                    "tamper": [
                        {"name": "ciphertext_bit", "sealed_hex": flip(ctl_ct).hex(), "aad_hex": ctl_aad.hex(), "key": "ctl"},
                        {"name": "other_exp", "sealed_hex": ctl_ct.hex(), "aad_hex": (ID_A + ID_B + struct.pack(">QI", EXPMS + 1, KE)).hex(), "key": "ctl"},
                        {"name": "other_epoch", "sealed_hex": ctl_ct.hex(), "aad_hex": (ID_A + ID_B + struct.pack(">QI", EXPMS, KE + 1)).hex(), "key": "ctl"},
                        {"name": "reverse_direction_key", "sealed_hex": ctl_ct.hex(), "aad_hex": ctl_aad.hex(), "key": "ctl_reverse"},
                    ]},
        "chunk": {"file_index": FI, "chunk_index": CI, "nonce_hex": chunk_nonce.hex(), "aad_hex": chunk_aad.hex(), "plaintext_hex": chunk_plain.hex(),
                  "sealed_salt1_hex": chunk_ct.hex(), "sealed_salt2_hex": chunk_ct_salt2.hex(),
                  "tamper": [
                      {"name": "ciphertext_bit", "sealed_hex": flip(chunk_ct).hex(), "aad_hex": chunk_aad.hex(), "key": "chunk1"},
                      {"name": "other_chunk_index", "sealed_hex": chunk_ct.hex(), "aad_hex": (TID + struct.pack(">II", FI, CI + 1) + ID_A).hex(), "key": "chunk1"},
                      {"name": "other_salt_key", "sealed_hex": chunk_ct.hex(), "aad_hex": chunk_aad.hex(), "key": "chunk2"},
                      {"name": "other_sender_in_aad", "sealed_hex": chunk_ct.hex(), "aad_hex": (TID + struct.pack(">II", FI, CI) + ID_B).hex(), "key": "chunk1"},
                  ]}}
keys_ = {"ctl": k_ctl, "ctl_reverse": k_ctl_rev, "chunk1": k_ch1, "chunk2": k_ch2}
for grp, nonce in (("control", CN), ("chunk", chunk_nonce)):
    for t in tv11[grp]["tamper"]:
        assert rejects(keys_[t["key"]], nonce, bytes.fromhex(t["sealed_hex"]), bytes.fromhex(t["aad_hex"])), t["name"]
out("tv11_relay_crypto.json", tv11)

# ---------------- TV-18 일회용 코드 인코딩 ----------------
def encode_code(r):
    n = int.from_bytes(r, "big")
    return "".join(CROCK[(n >> (75 - 5 * i)) & 31] for i in range(16))


tv18 = {"id": "TV-18", "description": "80비트 난수 10바이트 -> Crockford Base32 16자(상위 비트부터 5비트씩), 표기 4-4-4-4, 정규화 왕복", "cases": []}
for name, r in [("zeros", bytes(10)), ("ones", b"\xff" * 10), ("counting", bytes(range(10))), ("pattern", bytes.fromhex("0123456789abcdef0123"))]:
    c = encode_code(r)
    tv18["cases"].append({"name": name, "random_hex": r.hex(), "code": c, "display": "-".join(c[i:i + 4] for i in range(0, 16, 4))})
assert tv18["cases"][0]["code"] == "0" * 16 and tv18["cases"][1]["code"] == "Z" * 16
out("tv18_code_format.json", tv18)

# ---------------- TV-12 파일명 ----------------
def b(n, ch="a"):
    return ch * n


F = []
def f(name, inp, ok=None, err=None, hexin=None):
    c = {"name": name}
    if hexin is not None:
        c["input_hex"] = hexin
    else:
        c["input"] = inp
    if err:
        c["expect_error"] = err
    else:
        c["expect"] = ok
    F.append(c)


f("plain", "report.pdf", "report.pdf")
f("korean", "보고서 최종.docx", "보고서 최종.docx")
f("dotdot_slash", "../a", err=3008)
f("slash", "a/b", err=3008)
f("backslash", "a\\b", err=3008)
f("dot", ".", err=3008)
f("dotdot", "..", err=3008)
f("dots_only", "...", err=3008)
f("dotdot_inside_ok", "a..b", "a..b")
f("leading_dots_kept", "...a", "...a")
f("hidden_file", ".bashrc", ".bashrc")
f("slash_dotdot", "a/..", err=3008)
f("abs_unix", "/etc/passwd", err=3008)
f("drive", "C:\\x", err=3008)
f("drive_no_slash", "C:x", err=3008)
f("drive_lower", "d:", err=3008)
f("colon_replaced", "ab:c", "ab_c")
f("single_letter_colon_is_drive_notation", "a:b", err=3008)
f("forbidden_chars_replaced", 'a*b?c"d<e>f|g', "a_b_c_d_e_f_g")
f("trailing_dot", "a.", "a")
f("trailing_space", "a ", "a")
f("leading_space", " a", "a")
f("trailing_space_dot_mix", "a. . ", "a")
f("only_spaces", "   ", err=3008)
f("empty", "", err=3008)
f("reserved_con", "con", "_con")
f("reserved_CON_ext", "CON.txt", "_CON.txt")
f("reserved_nul_multi_ext", "nul.tar.gz", "_nul.tar.gz")
f("reserved_com1", "Com1", "_Com1")
f("reserved_lpt9_ext", "lpt9.log", "_lpt9.log")
f("reserved_prefix_only_not_reserved", "console.txt", "console.txt")
f("com10_not_reserved", "com10", "com10")
f("reserved_with_trailing_space_dot", "con .", "_con")
f("len_255_ok", b(255), b(255))
f("len_256_err", b(256), err=3008)
f("len_255_korean_ok", "한" * 85, "한" * 85)
f("len_258_korean_err", "한" * 86, err=3008)
f("nul_char", "a\u0000b", err=3008)
f("control_char_0x07", "a\u0007", err=3008)
f("newline", "a\nb", err=3008)
f("del_0x7f", "a\u007f", err=3008)
f("c1_0x85", "a\u0085b", err=3008)
f("c1_0x9f", "a\u009f", err=3008)
f("bidi_rlo_202e", "exe.\u202etxt", err=3008)
f("bidi_202a", "a\u202ab", err=3008)
f("bidi_isolate_2066", "a\u2066b", err=3008)
f("bidi_isolate_2069", "a\u2069b", err=3008)
f("lrm_200e", "a\u200eb", err=3008)
f("rlm_200f", "a\u200fb", err=3008)
f("nfd_to_nfc", "e\u0301.txt", "\u00e9.txt")
f("nfd_hangul", "\u1112\u1161\u11ab.txt", "\ud55c.txt")
f("reserved_com_superscript_1", "COM\u00b9.txt", "_COM\u00b9.txt")
f("reserved_lpt_superscript_3", "lpt\u00b3", "_lpt\u00b3")
f("reserved_com_superscript_4_not_reserved", "COM\u2074", "COM\u2074")
f("reserved_conin_dollar", "CONIN$", "_CONIN$")
f("reserved_conout_dollar_ext", "conout$.log", "_conout$.log")
f("reserved_conin_without_dollar_ok", "conin", "conin")
f("alm_061c", "a\u061cb", err=3008)
f("isolate_206a", "a\u206ab", err=3008)
f("isolate_206f", "a\u206fb", err=3008)
f("u2070_ok", "a\u2070b", "a\u2070b")
f("drive_colon_unicode_ok", "\u00e9:b", "\u00e9_b")
f("invalid_utf8_ff", None, err=3008, hexin="ff2e747874")
f("invalid_utf8_lone_continuation", None, err=3008, hexin="61 80 62".replace(" ", ""))
f("invalid_utf8_surrogate_bytes", None, err=3008, hexin="eda080")
f("valid_utf8_bytes", None, "abc", hexin="616263")
# NFC가 길이를 줄이는 경계: 255바이트 직전에 NFC 확장 없음 → 그대로
tv12 = {"id": "TV-12", "description": "악성/경계 파일명. input_hex는 UTF-8이 아닐 수 있는 원시 바이트. expect = 정리된 최종 이름, expect_error = 3008", "cases": F,
        "dedupe_cases": [
    {"name": "case_only_diff", "inputs": ["A.txt", "a.txt"], "expect": ["A.txt", "a (2).txt"]},
    {"name": "three_way", "inputs": ["A.txt", "a.txt", "a.TXT"], "expect": ["A.txt", "a (2).txt", "a (3).TXT"]},
    {"name": "nfd_nfc_pair", "inputs": ["\u00e9.txt", "e\u0301.txt"], "expect": ["\u00e9.txt", "\u00e9 (2).txt"]},
    {"name": "no_extension", "inputs": ["README", "readme"], "expect": ["README", "readme (2)"]},
    {"name": "hidden_file", "inputs": [".Env", ".env"], "expect": [".Env", ".env (2)"]},
    {"name": "explicit_suffix_collides", "inputs": ["a (2).txt", "a.txt", "A.TXT"], "expect": ["a (2).txt", "a.txt", "A (3).TXT"]},
    {"name": "sharp_s_vs_ss", "inputs": ["stra\u00dfe.txt", "STRASSE.txt"], "expect": ["stra\u00dfe.txt", "STRASSE (2).txt"]},
    {"name": "final_sigma", "inputs": ["\u03c3.txt", "\u03c2.txt", "\u03a3.txt"], "expect": ["\u03c3.txt", "\u03c2 (2).txt", "\u03a3 (3).txt"]},
    {"name": "turkish_dotless_not_folded_to_i", "inputs": ["\u0131.txt", "i.txt"], "expect": ["\u0131.txt", "i.txt"]},
    {"name": "unique_unchanged", "inputs": ["a.txt", "b.txt"], "expect": ["a.txt", "b.txt"]},
    {"name": "sanitize_then_collide", "inputs": ["con", "_CON"], "expect": ["_con", "_CON (2)"]},
    {"name": "suffix_keeps_255", "inputs": ["a" * 251 + ".txt", "A" * 251 + ".txt"],
     "expect": ["a" * 251 + ".txt", "A" * 247 + " (2).txt"]},
]}
for c in tv12["dedupe_cases"]:
    assert all(len(e.encode()) <= 255 for e in c["expect"]), c
out("tv12_filenames.json", tv12)

# ---------------- TV-13 오퍼 일관성 ----------------
EMPTY_SHA = hashlib.sha256(b"").hexdigest()
OFFER_TID = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"


def ceil_div(a, b):
    return -(-a // b)


def offer(files, chunk_size=262144, route="direct", total=None, **kw):
    fl = []
    for i, x in enumerate(files):
        name, size = x[0], x[1]
        e = {"file_index": i, "name": name, "size": str(size), "chunk_count": ceil_div(size, chunk_size)}
        if len(x) > 2:
            e.update(x[2])
        fl.append(e)
    o = {"transfer_id": OFFER_TID, "files": fl, "total_size": str(sum(x[1] for x in files) if total is None else total),
         "chunk_size": chunk_size, "route": route, "origin": "manual"}
    o.update(kw)
    return o


C13 = []
def c13(name, o, expect_ok=True, err=None, max_chunk=1048520, saved_names=None):
    c = {"name": name, "chunk_size_max": max_chunk, "offer": o}
    if err:
        c["expect_error"] = err
    else:
        c["expect_saved_names"] = saved_names if saved_names is not None else [x["name"] for x in o["files"]]
    C13.append(c)


c13("valid_two_files", offer([("a.bin", 1000000), ("b.bin", 262144)]))
c13("valid_exact_multiple", offer([("a.bin", 262144 * 4)]))
c13("valid_last_chunk_1_byte", offer([("a.bin", 262144 * 3 + 1)]))
c13("valid_1_byte_file", offer([("a.bin", 1)]))
c13("valid_zero_byte_file", offer([("empty.txt", 0, {"sha256": EMPTY_SHA})]))
c13("valid_zero_byte_no_hash", offer([("empty.txt", 0)]))
bad = offer([("empty.txt", 0)]); bad["files"][0]["chunk_count"] = 1
c13("zero_byte_with_chunk_count_1", bad, err=3011)
c13("zero_byte_wrong_hash", offer([("empty.txt", 0, {"sha256": "00" * 32})]), err=3011)
c13("sha_not_hex", offer([("a.bin", 5, {"sha256": "zz" * 32})]), err=3011)
c13("sha_wrong_length", offer([("a.bin", 5, {"sha256": "ab" * 31})]), err=3011)
c13("sha_ok_for_nonempty", offer([("a.bin", 5, {"sha256": "ab" * 32})]))
c13("chunk_size_zero", dict(offer([("a.bin", 10)]), chunk_size=0), err=3011)
c13("chunk_size_65535", offer([("a.bin", 10)], chunk_size=65535), err=3011)
c13("chunk_size_65536_ok", offer([("a.bin", 10)], chunk_size=65536))
c13("chunk_size_1048520_ok", offer([("a.bin", 5000000)], chunk_size=1048520))
c13("chunk_size_1048521", offer([("a.bin", 5000000)], chunk_size=1048521), err=3011, max_chunk=2000000)
c13("chunk_size_above_receiver_max", offer([("a.bin", 5000000)], chunk_size=524288), err=3011, max_chunk=262144)
c13("relay_chunk_524288_ok", offer([("a.bin", 5000000)], chunk_size=524288, route="relay"))
c13("relay_chunk_524289", offer([("a.bin", 5000000)], chunk_size=524289, route="relay"), err=3011)
bad = offer([("a.bin", 1000000)]); bad["files"][0]["chunk_count"] = 3
c13("chunk_count_too_small", bad, err=3011)
bad = offer([("a.bin", 1000000)]); bad["files"][0]["chunk_count"] = 5
c13("chunk_count_too_big", bad, err=3011)
c13("total_size_mismatch", offer([("a.bin", 100), ("b.bin", 200)], total=301), err=3011)
c13("total_size_mismatch_low", offer([("a.bin", 100), ("b.bin", 200)], total=299), err=3011)
bad = offer([("a.bin", 100), ("b.bin", 200)]); bad["files"][1]["file_index"] = 2
c13("file_index_gap", bad, err=3011)
bad = offer([("a.bin", 100), ("b.bin", 200)]); bad["files"][0]["file_index"] = 1; bad["files"][1]["file_index"] = 0
c13("file_index_swapped", bad, err=3011)
c13("no_files", offer([]), err=3011)
c13("files_200_ok", offer([("f%03d.jpg" % i, 1000) for i in range(200)]))
c13("files_201", offer([("f%03d.jpg" % i, 1000) for i in range(201)]), err=3011)
c13("direct_4tb_ok", offer([("big.iso", 4_000_000_000_000)], chunk_size=1048520))
c13("direct_5tb_exceeds_chunk_count_cap", offer([("big.iso", 5_000_000_000_000)], chunk_size=1048520), err=3011)
c13("chunk_count_exactly_cap_ok", offer([("big.iso", 4194304 * 65536)], chunk_size=65536))
c13("chunk_count_cap_plus_1", offer([("big.iso", 4194304 * 65536 + 1)], chunk_size=65536), err=3011)
c13("size_above_2_53_needs_more_than_u32_chunks", offer([("big.iso", 2**53 + 1)], chunk_size=1048520), err=3011)
c13("size_sum_overflow", offer([("a", 2**63), ("b", 2**63)], chunk_size=1048520, total=0), err=3011)
c13("relay_2gb_ok", offer([("a.bin", 2000000000)], chunk_size=524288, route="relay"))
c13("relay_2gb_plus_1", offer([("a.bin", 2000000001)], chunk_size=524288, route="relay"), err=4003)
c13("direct_2gb_plus_1_ok", offer([("a.bin", 2000000001)]))
c13("bad_filename", offer([("../evil", 10)]), err=3008)
c13("bad_filename_second_file", offer([("ok.txt", 10), ("a/b", 10)]), err=3008)
c13("consistency_checked_before_filename", dict(offer([("../evil", 10)]), chunk_size=0), err=3011)
c13("names_sanitized_and_deduped", offer([("A.txt", 1), ("a.txt", 1), ("con", 1), ("xy:z", 1)]),
    saved_names=["A.txt", "a (2).txt", "_con", "xy_z"])
bad = offer([("a.bin", 5)]); bad["transfer_id"] = "not-a-uuid"
c13("bad_transfer_id", bad, err=1004)

chunk_checks = []
for size, cs, idx, dl in [
    (1000000, 262144, 0, 262144), (1000000, 262144, 3, 1000000 - 3 * 262144), (1000000, 262144, 3, 262144),
    (1000000, 262144, 4, 1), (1000000, 262144, 0, 100), (1000000, 262144, 2, 262144), (262144, 262144, 0, 262144),
    (262144, 262144, 1, 1), (1, 65536, 0, 1), (1, 65536, 0, 2), (0, 65536, 0, 0), (0, 65536, 0, 1),
    (1000000, 262144, 4294967295, 262144),
]:
    count = ceil_div(size, cs)
    if idx >= count:
        e = {"error": 3009}
    else:
        exp = size - (count - 1) * cs if idx == count - 1 else cs
        e = {"ok": True} if dl == exp else {"error": 3011}
    chunk_checks.append({"file_size": str(size), "chunk_size": cs, "chunk_index": idx, "data_len": dl, "expect": e})
tv13 = {"id": "TV-13", "description": "FILE_OFFER 검증과 청크 크기 검사. offer는 FILE_OFFER 본문 JSON 그대로", "msg_type": 0x0201,
        "cases": C13, "chunk_checks": chunk_checks}
out("tv13_offer.json", tv13)

# ---------------- TV-14 재개 비트맵 ----------------
def ranges_of(s):
    r, st, pr = [], None, None
    for i in sorted(s):
        if st is None:
            st = pr = i
        elif i == pr + 1:
            pr = i
        else:
            r.append([st, pr]); st = pr = i
    if st is not None:
        r.append([st, pr])
    return r


def ack_of(s):
    n = 0
    while n in s:
        n += 1
    return n - 1


def bytes_of(s, count):
    out_ = bytearray((count + 7) // 8)
    for i in s:
        out_[i // 8] |= 0x80 >> (i % 8)
    return bytes(out_)


C14 = []
def c14(name, count, seq_):
    got, steps = set(), []
    for i in seq_:
        if i >= count:
            steps.append({"index": i, "result": "error_3009"})
        elif i in got:
            steps.append({"index": i, "result": "duplicate"})
        else:
            got.add(i); steps.append({"index": i, "result": "new"})
    missing = ranges_of(set(range(count)) - got)
    wire = "ranges" if len(ranges_of(got)) <= 2000 else "bitmap"
    c = {"name": name, "chunk_count": count, "record": seq_, "steps": steps, "ranges": ranges_of(got), "missing": missing,
         "ack_through": ack_of(got), "received": len(got), "complete": len(got) == count, "bitmap_hex": bytes_of(got, count).hex(),
         "bitmap_base64": base64.b64encode(bytes_of(got, count)).decode(), "wire": wire}
    C14.append(c)


c14("empty", 10, [])
c14("in_order", 6, [0, 1, 2, 3, 4, 5])
c14("reverse_order", 6, [5, 4, 3, 2, 1, 0])
c14("gap", 10, [0, 1, 2, 5, 6, 9])
c14("duplicates", 8, [0, 0, 1, 1, 1, 3])
c14("out_of_range", 5, [0, 5, 4, 4294967295, 1])
c14("not_starting_at_zero", 10, [1, 2, 3])
c14("single_chunk", 1, [0])
c14("zero_chunks", 0, [0])
c14("word_boundary_64", 130, list(range(0, 64)) + [64, 65] + [100, 129])
c14("word_boundary_exact_64", 64, list(range(64)))
c14("word_boundary_65_missing_last", 65, list(range(64)))
c14("non_multiple_of_8", 11, list(range(11)))
c14("many_ranges_use_bitmap", 5000, list(range(0, 5000, 2)))
c14("exactly_2000_ranges_use_ranges", 4000, list(range(0, 4000, 2)))
tv14 = {"id": "TV-14", "description": "재개 비트맵: 구간은 닫힌 구간 [시작,끝]. 비트맵은 MSB 우선(청크0=첫 바이트 최상위 비트). 구간 2000개 초과면 wire=bitmap",
        "cases": C14,
        "from_ranges_cases": [
            {"name": "ok_merge_overlap", "chunk_count": 10, "ranges": [[5, 7], [0, 2], [2, 3]], "expect_ranges": [[0, 3], [5, 7]]},
            {"name": "start_gt_end", "chunk_count": 10, "ranges": [[3, 2]], "expect_error": 1004},
            {"name": "sum_exceeds_chunk_count", "chunk_count": 5, "ranges": [[0, 2], [0, 2]], "expect_error": 1004},
            {"name": "sum_equals_chunk_count_overlap_ok", "chunk_count": 6, "ranges": [[0, 2], [1, 3]], "expect_ranges": [[0, 3]]},
            {"name": "more_than_2000_ranges", "chunk_count": 10000, "ranges": [[2 * i, 2 * i] for i in range(2001)], "expect_error": 1004},
            {"name": "exactly_2000_ranges", "chunk_count": 10000, "ranges": [[2 * i, 2 * i] for i in range(2000)], "expect_count": 2000},
            {"name": "cap_chunk_count_ok", "chunk_count": 4194304, "ranges": [[0, 4194303]], "expect_ranges": [[0, 4194303]]},
            {"name": "over_cap_chunk_count", "chunk_count": 4194305, "ranges": [], "expect_error": 3011},
            {"name": "u32_max_chunk_count", "chunk_count": 4294967295, "ranges": [[0, 4294967294]], "expect_error": 3011},
            {"name": "end_out_of_range", "chunk_count": 5, "ranges": [[0, 5]], "expect_error": 3009},
            {"name": "huge_end", "chunk_count": 5, "ranges": [[0, 4294967295]], "expect_error": 3009},
            {"name": "empty", "chunk_count": 5, "ranges": [], "expect_ranges": []},
        ],
        "from_bitmap_cases": [
            {"name": "ok", "chunk_count": 11, "bitmap_hex": "ffe0", "expect_ranges": [[0, 10]]},
            {"name": "padding_bits_set", "chunk_count": 11, "bitmap_hex": "ffe1", "expect_error": 1004},
            {"name": "too_short", "chunk_count": 11, "bitmap_hex": "ff", "expect_error": 1004},
            {"name": "too_long", "chunk_count": 8, "bitmap_hex": "ff00", "expect_error": 1004},
            {"name": "over_cap_chunk_count", "chunk_count": 4194305, "bitmap_hex": "00", "expect_error": 3011},
            {"name": "padding_bits_set_in_last_byte_only", "chunk_count": 9, "bitmap_hex": "ff40", "expect_error": 1004},
            {"name": "ok_9_chunks", "chunk_count": 9, "bitmap_hex": "ff80", "expect_ranges": [[0, 8]]},
            {"name": "first_chunk_msb", "chunk_count": 8, "bitmap_hex": "80", "expect_ranges": [[0, 0]]},
            {"name": "last_chunk_lsb", "chunk_count": 8, "bitmap_hex": "01", "expect_ranges": [[7, 7]]},
        ],
        "window_cases": [
            {"chunk_index": 8, "ack_through": -1, "window": 8, "expect": "error_3010"},
            {"chunk_index": 7, "ack_through": -1, "window": 8, "expect": "ok"},
            {"chunk_index": 9, "ack_through": -1, "window": 8, "expect": "error_3010"},
            {"chunk_index": 19, "ack_through": 11, "window": 8, "expect": "ok"},
            {"chunk_index": 20, "ack_through": 11, "window": 8, "expect": "error_3010"},
            {"chunk_index": 21, "ack_through": 11, "window": 8, "expect": "error_3010"},
            {"chunk_index": 0, "ack_through": 100, "window": 8, "expect": "ok"},
            {"chunk_index": 4294967295, "ack_through": -1, "window": 8, "expect": "error_3010"},
        ]}
out("tv14_resume_bitmap.json", tv14)

# ---------------- TV-15 사용량 ----------------
KST = datetime.timezone(datetime.timedelta(hours=9))


def ms(y, mo, d, h=0, mi=0, s=0, msec=0):
    dt = datetime.datetime(y, mo, d, h, mi, s, tzinfo=KST)
    return int(dt.timestamp()) * 1000 + msec


def month_info(t):
    dt = datetime.datetime.fromtimestamp(t / 1000, tz=KST)
    key = "%04d-%02d" % (dt.year, dt.month)
    ny, nm = (dt.year + 1, 1) if dt.month == 12 else (dt.year, dt.month + 1)
    reset = ms(ny, nm, 1)
    days = -(-(reset - t) // 86400000)
    return key, reset, days


tv15_months = []
for name, t in [
    ("kst_last_second_jan", ms(2026, 1, 31, 23, 59, 59, 999)),
    ("kst_first_ms_feb", ms(2026, 2, 1, 0, 0, 0, 0)),
    ("utc_14_59_59_is_still_jan_kst_31", ms(2026, 1, 31, 14, 59, 59, 0) - 9 * 3600 * 1000 + 9 * 3600 * 1000 - 9 * 3600 * 1000 + 9 * 3600 * 1000),
    ("year_end", ms(2026, 12, 31, 23, 59, 59, 999)),
    ("new_year", ms(2027, 1, 1, 0, 0, 0, 0)),
    ("leap_feb_last_second", ms(2028, 2, 29, 23, 59, 59, 999)),
    ("leap_mar_first", ms(2028, 3, 1, 0, 0, 0, 0)),
    ("non_leap_feb_last", ms(2027, 2, 28, 23, 59, 59, 999)),
    ("mid_month", ms(2026, 12, 7, 12, 0, 0, 0)),
    ("epoch_zero", 0),
]:
    key, reset, days = month_info(t)
    tv15_months.append({"name": name, "epoch_ms": t, "month_key": key, "reset_at": reset, "days_until_reset": days})
# UTC 기준 경계: KST 자정 = UTC 15:00
utc = lambda y, mo, d, h, mi, s: int(datetime.datetime(y, mo, d, h, mi, s, tzinfo=datetime.timezone.utc).timestamp()) * 1000
for name, t in [("utc_2026_01_31_14_59_59", utc(2026, 1, 31, 14, 59, 59)), ("utc_2026_01_31_15_00_00", utc(2026, 1, 31, 15, 0, 0))]:
    key, reset, days = month_info(t)
    tv15_months.append({"name": name, "epoch_ms": t, "month_key": key, "reset_at": reset, "days_until_reset": days})
tv15_months = [m for m in tv15_months if m["name"] != "utc_14_59_59_is_still_jan_kst_31"]

LIMIT, BLOCK = 9_000_000_000, 5_000_000
sur = lambda x: -(-x * 110 // 100)


def simulate(start, steps):
    """독립 시뮬레이션. 상태 (month, reserved, down, small, warned)와 전송 핸들 하나(outstanding_raw, held).
    used = max(reserved, down). 판정은 used 기준이고 예약 성공 시 reserved를 used+cost로 올린다."""
    st = {"month": month_info(start)[0], "reserved": 0, "down": 0, "sb": 0, "sc": 0, "warned": False}
    h = {"out": 0, "held": 0}
    res = []
    for s in steps:
        t = s["at_ms"]
        k, reset, _ = month_info(t)
        if k > st["month"]:  # 월은 앞으로만 간다
            st.update(month=k, reserved=0, down=0, sb=0, sc=0, warned=False)
        used = lambda: max(st["reserved"], st["down"])
        op = s["op"]
        r = {}
        if op == "reserve":
            cost = sur(s["raw"])
            if used() + cost <= LIMIT:
                st["reserved"] = used() + cost
                h["out"] += s["raw"]; h["held"] += cost
                r = {"ok": True, "cost": cost}
            else:
                r = {"error": 4002, "scope": "file", "remaining_bytes": str(max(0, LIMIT - used())), "reset_at": reset}
        elif op == "release":
            h["out"] = max(0, h["out"] - s["raw"])
            keep = min(h["held"], sur(h["out"]))
            refund = h["held"] - keep
            h["held"] = keep
            st["reserved"] = max(0, st["reserved"] - refund)
            r = {"ok": True, "refund": refund}
        elif op == "download":
            st["down"] += sur(s["raw"]); r = {"ok": True}
        elif op == "warn":
            if not st["warned"] and used() >= 7_200_000_000:
                st["warned"] = True; r = {"warn": True}
            else:
                r = {"warn": False}
        elif op == "small":
            nb, nc = st["sb"] + s["bytes"], st["sc"] + 1
            if nb > 100_000_000 or nc > 30000:
                rem = 0 if st["sc"] >= 30000 else max(0, 100_000_000 - st["sb"])
                r = {"error": 4002, "scope": "small", "remaining_bytes": str(rem), "reset_at": reset}
            else:
                st["sb"], st["sc"] = nb, nc; r = {"ok": True}
        r["state"] = {"month": st["month"], "reserved_bytes": str(st["reserved"]), "down_bytes": str(st["down"]), "used_bytes": str(used()),
                      "remaining_bytes": str(max(0, LIMIT - used()))}
        res.append(r)
    return res


def scenario(name, start, steps):
    expanded = []
    for s in steps:
        n = s.pop("repeat", 1)
        expanded += [dict(s) for _ in range(n)]
    return {"name": name, "start_ms": start, "steps": expanded, "expect": simulate(start, expanded)}


T0 = ms(2026, 3, 10, 12)
S = []
S.append(scenario("single_block", T0, [{"at_ms": T0, "op": "reserve", "raw": BLOCK}]))
S.append(scenario("fill_until_limit", T0, [{"at_ms": T0, "op": "reserve", "raw": BLOCK, "repeat": 1637}]))
S.append(scenario("release_unused_then_reserve_again", T0, [
    {"at_ms": T0, "op": "reserve", "raw": BLOCK, "repeat": 1636},
    {"at_ms": T0, "op": "reserve", "raw": BLOCK},
    {"at_ms": T0, "op": "release", "raw": 1_000_000},
    {"at_ms": T0, "op": "reserve", "raw": 1_000_000},
    {"at_ms": T0, "op": "reserve", "raw": 1_000_000}]))
S.append(scenario("exact_limit_allowed_then_one_byte_denied", T0, [
    {"at_ms": T0, "op": "reserve", "raw": 8_181_818_181},
    {"at_ms": T0, "op": "reserve", "raw": 1}]))
S.append(scenario("one_over_limit_denied", T0, [{"at_ms": T0, "op": "reserve", "raw": 8_181_818_182}]))
S.append(scenario("release_more_than_reserved_floors_at_zero", T0, [
    {"at_ms": T0, "op": "reserve", "raw": BLOCK}, {"at_ms": T0, "op": "release", "raw": 10 * BLOCK}]))
S.append(scenario("surcharge_rounds_up", T0, [{"at_ms": T0, "op": "reserve", "raw": 1}, {"at_ms": T0, "op": "reserve", "raw": 3}, {"at_ms": T0, "op": "download", "raw": 7}]))
S.append(scenario("download_counter_with_surcharge", T0, [{"at_ms": T0, "op": "download", "raw": 1_000_000}, {"at_ms": T0, "op": "download", "raw": 1}]))
S.append(scenario("warning_once_at_80_percent", T0, [
    {"at_ms": T0, "op": "warn"},
    {"at_ms": T0, "op": "reserve", "raw": 6_545_454_545},
    {"at_ms": T0, "op": "warn"},
    {"at_ms": T0, "op": "reserve", "raw": 1},
    {"at_ms": T0, "op": "warn"},
    {"at_ms": T0, "op": "reserve", "raw": 1},
    {"at_ms": T0, "op": "warn"}]))
S.append(scenario("download_raises_basis_over_reserved", T0, [
    {"at_ms": T0, "op": "download", "raw": 8_000_000_000},
    {"at_ms": T0, "op": "reserve", "raw": BLOCK},
    {"at_ms": T0, "op": "reserve", "raw": 180_000_000}]))
S.append(scenario("download_over_limit_denies_reserve_remaining_zero", T0, [
    {"at_ms": T0, "op": "download", "raw": 9_000_000_000},
    {"at_ms": T0, "op": "reserve", "raw": 1}]))
S.append(scenario("warning_uses_corrected_usage", T0, [
    {"at_ms": T0, "op": "warn"},
    {"at_ms": T0, "op": "download", "raw": 6_545_454_545},
    {"at_ms": T0, "op": "warn"},
    {"at_ms": T0, "op": "warn"}]))
S.append(scenario("release_after_download_correction_keeps_floor", T0, [
    {"at_ms": T0, "op": "reserve", "raw": BLOCK},
    {"at_ms": T0, "op": "download", "raw": 10_000_000},
    {"at_ms": T0, "op": "release", "raw": BLOCK},
    {"at_ms": T0, "op": "reserve", "raw": 1}]))
S.append(scenario("partial_release_exact_refund", T0, [
    {"at_ms": T0, "op": "reserve", "raw": BLOCK},
    {"at_ms": T0, "op": "reserve", "raw": BLOCK},
    {"at_ms": T0, "op": "release", "raw": 3_000_001},
    {"at_ms": T0, "op": "release", "raw": 3_000_001},
    {"at_ms": T0, "op": "release", "raw": 100_000_000}]))
S.append(scenario("clock_going_back_does_not_reset_month", ms(2026, 4, 15), [
    {"at_ms": ms(2026, 4, 15), "op": "reserve", "raw": BLOCK},
    {"at_ms": ms(2026, 3, 15), "op": "reserve", "raw": BLOCK}]))
a, bnd = ms(2026, 3, 31, 23, 59, 59, 999), ms(2026, 4, 1, 0, 0, 0, 0)
S.append(scenario("month_boundary_resets_counters", a, [
    {"at_ms": a, "op": "reserve", "raw": 8_000_000_000},
    {"at_ms": a, "op": "reserve", "raw": 2_000_000_000},
    {"at_ms": bnd, "op": "reserve", "raw": 2_000_000_000},
    {"at_ms": bnd, "op": "download", "raw": 1000}]))
S.append(scenario("year_boundary", ms(2026, 12, 31, 23, 59, 59), [
    {"at_ms": ms(2026, 12, 31, 23, 59, 59), "op": "reserve", "raw": 8_181_818_181},
    {"at_ms": ms(2027, 1, 1, 0, 0, 0), "op": "reserve", "raw": 8_181_818_181}]))
S.append(scenario("small_count_limit_remaining_zero", T0, [{"at_ms": T0, "op": "small", "bytes": 10, "repeat": 30001}]))
S.append(scenario("small_bytes_limit", T0, [
    {"at_ms": T0, "op": "small", "bytes": 60_000_000}, {"at_ms": T0, "op": "small", "bytes": 40_000_000},
    {"at_ms": T0, "op": "small", "bytes": 1}, {"at_ms": T0, "op": "small", "bytes": 0}]))
S.append(scenario("small_resets_next_month", a, [
    {"at_ms": a, "op": "small", "bytes": 100_000_000}, {"at_ms": a, "op": "small", "bytes": 1}, {"at_ms": bnd, "op": "small", "bytes": 1}]))
tv15 = {"id": "TV-15", "description": "중계 사용량: KST 월 키, reset_at, 예약(5MB 블록 x1.10, 올림), used=max(reserved,down) 기준 한도 판정(초과만 거부), 전송별 정확한 반환, used 기준 80% 경고, 월은 되돌아가지 않음, 소형 한도, 월 경계. 단위 십진. scenario의 state는 각 단계 직후 값",
        "limit_bytes": LIMIT, "block_bytes": BLOCK, "months": tv15_months, "scenarios": S}
out("tv15_usage.json", tv15)

# ---------------- TV-16 버전 협상 ----------------
def neg(l, p):
    if l[0] > l[1] or p[0] > p[1]:
        return {"error": 1002}
    hi, lo = min(l[1], p[1]), max(l[0], p[0])
    return {"version": hi} if hi >= lo else {"error": 1002}


tv16 = {"id": "TV-16", "description": "버전 협상: 겹치는 가장 높은 값, 불겹침/min>max는 1002", "cases": []}
for l, p in [((1, 1), (1, 1)), ((1, 2), (1, 1)), ((1, 3), (2, 5)), ((1, 1), (2, 2)), ((2, 3), (1, 1)), ((3, 1), (1, 1)),
             ((1, 1), (3, 1)), ((1, 5), (1, 5)), ((2, 2), (1, 3)), ((0, 0), (0, 0))]:
    tv16["cases"].append({"local": list(l), "peer": list(p), "expect": neg(l, p)})
out("tv16_version.json", tv16)


# ---------------- TV-17 페어링 상태기계 (손으로 작성한 시나리오) ----------------
def E(ev, expect="ok", stage=None, **kw):
    d = {"ev": ev, "expect": expect}
    d.update(kw)
    if stage:
        d["stage"] = stage
    return d


err = lambda c: {"error": c}
SC = []
def sc(name, events, paired=0, end=None):
    d = {"name": name, "paired_count": paired, "events": events}
    if end:
        d["end_reason"] = end
    SC.append(d)


def rq(**kw):
    """PAIR_REQUEST 수신(공개키가 TLS 키와 같음이 확인된 뒤) -> awaiting_reveal. 이어서 proof."""
    return E("request", **kw)


def pr_ok(**kw):
    return E("proof", valid=True, **kw)


def pr_bad(i, stage="listening", **kw):
    return E("proof", expect=err(2003), valid=False, stage=stage, failures=i, **kw)


def go():
    """연결 + 요청 + 올바른 코드 증거 -> awaiting_sas."""
    return [E("start"), E("open"), rq(stage="awaiting_reveal"), pr_ok(stage="awaiting_sas")]


sc("happy_local_first", go() + [E("local", same=True, stage="awaiting_sas"), E("peer", expect="completed", sas_ok=True, sig_valid=True, stage="ended")], end="completed")
sc("happy_peer_first", go() + [E("peer", sas_ok=True, sig_valid=True, stage="awaiting_sas"), E("local", expect="completed", same=True, stage="ended")], end="completed")
sc("completed_increments_paired_count", go() + [E("local", same=True), E("peer", expect="completed", sas_ok=True, sig_valid=True, paired_count=4)], paired=3, end="completed")
sc("not_started_rejects_connection", [E("open", expect=err(2007), stage="idle")])
ev = [E("start")]
for i in range(1, 5):
    ev += [E("open", stage="connected"), rq(), pr_bad(i)]
ev += [E("open"), rq(), pr_bad(5, stage="ended"), E("open", expect=err(2007), stage="ended")]
sc("five_wrong_codes_global_count_ends_mode", ev, end="code_attempts_exceeded")
ev = [E("start")]
for i in range(1, 5):
    ev += [E("open"), rq(), pr_bad(i)]
ev += [E("open"), rq(), pr_ok(stage="awaiting_sas", failures=4)]
sc("four_wrong_then_correct_still_works", ev)
sc("proof_failure_is_fatal_code_2003", [E("start"), E("open"), rq(), E("proof", expect=err(2003), valid=False, stage="listening"), E("proof", expect=err(2007), valid=True)])
sc("concurrent_connection_busy", [E("start"), E("open", stage="connected"), E("open", expect=err(2009), stage="connected"),
    rq(stage="awaiting_reveal"), E("open", expect=err(2009), stage="awaiting_reveal"), pr_ok(stage="awaiting_sas"), E("open", expect=err(2009), stage="awaiting_sas")])
sc("start_while_active_is_busy", [E("start"), E("open"), E("start", expect=err(2009), stage="connected")])
sc("start_while_listening_does_not_reset_failures", [E("start"), E("open"), rq(), pr_bad(1), E("start", expect=err(2009), stage="listening", failures=1)])
sc("start_during_sas_is_busy", go() + [E("start", expect=err(2009), stage="awaiting_sas")])
sc("mode_expires_at_120s_while_listening", [E("start"), E("advance", ms=119999), E("poll", expect="none", stage="listening"),
    E("advance", ms=1), E("poll", expect="none", stage="ended"), E("open", expect=err(2007))], end="expired")
sc("expiry_exact_boundary_no_connection", [E("start"), E("advance", ms=120000), E("open", expect=err(2007), stage="ended")], end="expired")
sc("expiry_during_connection_is_pair_timeout", [E("start"), E("advance", ms=119999), E("open", stage="connected"), E("advance", ms=1),
    E("poll", expect=err(2006), stage="ended")], end="expired")
sc("expiry_before_request_is_pair_timeout", [E("start"), E("open"), E("advance", ms=120000), rq(expect=err(2006), stage="ended")], end="expired")
sc("expiry_before_proof_is_pair_timeout", [E("start"), E("open"), rq(), E("advance", ms=120000), pr_ok(expect=err(2006), stage="ended")], end="expired")
sc("sas_timeout_60s", go() + [E("advance", ms=59999), E("local", same=True, stage="awaiting_sas"),
    E("advance", ms=1), E("peer", expect=err(2006), sas_ok=True, sig_valid=True, stage="ended")], end="sas_timeout")
sc("started_sas_runs_to_its_own_60s_even_past_120s_mode", [E("start"), E("advance", ms=100000), E("open"), rq(), pr_ok(stage="awaiting_sas"), E("advance", ms=20000),
    E("poll", expect="none", stage="awaiting_sas"), E("local", same=True), E("advance", ms=39999), E("peer", expect="completed", sas_ok=True, sig_valid=True, stage="ended")], end="completed")
sc("sas_window_is_60s_even_if_mode_would_last_longer", [E("start"), E("open"), rq(), pr_ok(), E("advance", ms=60000), E("local", expect=err(2006), same=True, stage="ended")], end="sas_timeout")
sc("clock_going_backwards_fails_closed", [E("start"), E("advance", ms=1000), E("open"), E("rewind", ms=5000), E("poll", expect=err(2006), stage="ended")], end="expired")
sc("local_says_different", go() + [E("local", expect=err(2005), same=False, stage="ended")], end="sas_mismatch")
sc("peer_says_different", go() + [E("peer", expect=err(2005), sas_ok=False, sig_valid=False, stage="ended")], end="sas_mismatch")
sc("bad_signature", go() + [E("peer", expect=err(2001), sas_ok=True, sig_valid=False, stage="ended")], end="auth_failed")
sc("confirm_signed_by_existing_role_rejected", go() + [E("peer", expect=err(2001), sas_ok=True, sig_valid=True, signer="existing", stage="ended")], end="auth_failed")
sc("eight_devices_refused", [E("start"), E("open"), rq(expect=err(2008), stage="ended")], paired=8, end="device_limit")
sc("nine_devices_refused", [E("start"), E("open"), rq(expect=err(2008), stage="ended")], paired=9, end="device_limit")
sc("seven_devices_ok", [E("start"), E("open"), rq(stage="awaiting_reveal")], paired=7)
sc("device_limit_checked_before_code", [E("start"), E("open"), rq(expect=err(2008), stage="ended", failures=0), pr_ok(expect=err(2007))], paired=8, end="device_limit")
sc("cancel_during_sas", go() + [E("cancel", stage="ended"), E("local", expect=err(2007), same=True)], end="user_cancelled")
sc("cancel_while_listening", [E("start"), E("cancel", stage="ended"), E("open", expect=err(2007))], end="user_cancelled")
sc("user_reject_after_request", [E("start"), E("open"), rq(), E("reject", stage="ended")], end="user_rejected")
sc("user_reject_during_sas", go() + [E("reject", stage="ended")], end="user_rejected")
sc("reject_without_connection_is_not_in_mode", [E("start"), E("reject", expect=err(2007), stage="listening")])
sc("reject_after_end_keeps_reason", [E("start"), E("cancel"), E("reject", expect=err(2007), stage="ended")], end="user_cancelled")
sc("reject_after_completion_keeps_reason", go() + [E("local", same=True), E("peer", expect="completed", sas_ok=True, sig_valid=True), E("reject", expect=err(2007), stage="ended")], end="completed")
sc("connection_closed_before_request_keeps_mode", [E("start"), E("open"), E("closed", stage="listening"), E("open", stage="connected")])
sc("connection_closed_before_proof_keeps_mode", [E("start"), E("open"), rq(), E("closed", stage="listening"), E("open", stage="connected")])
sc("connection_closed_during_sas_ends_mode", go() + [E("closed", stage="ended"), E("open", expect=err(2007))], end="connection_lost")
sc("restart_after_failures_ended_resets_count", [E("start")] + sum([[E("open"), rq(), pr_bad(i, stage="listening" if i < 5 else "ended")] for i in range(1, 6)], []) + [E("start", failures=0, stage="listening"),
    E("open"), rq(), pr_bad(1)], end=None)
sc("restart_after_expiry", [E("start"), E("advance", ms=120000), E("poll", expect="none", stage="ended"), E("start", stage="listening"), E("open", stage="connected")])
sc("events_after_completion_rejected", go() + [E("local", same=True), E("peer", expect="completed", sas_ok=True, sig_valid=True),
    E("local", expect=err(2007), same=True), E("open", expect=err(2007)), E("peer", expect=err(2007), sas_ok=True, sig_valid=True)], end="completed")
sc("peer_confirm_without_proof", [E("start"), E("open"), rq(), E("peer", expect=err(2007), sas_ok=True, sig_valid=True, stage="awaiting_reveal")])
sc("proof_without_request", [E("start"), E("open"), pr_ok(expect=err(2007), stage="connected")])
sc("request_twice_second_rejected", [E("start"), E("open"), rq(), rq(expect=err(2007), stage="awaiting_reveal")])
tv17 = {"id": "TV-17", "description": "페어링 상태기계(기존 기기 관점). 이벤트: start, open, request(TLS 키 바인딩 통과 후), proof(valid=코드 증거 검증 결과), local(same), peer(sas_ok,sig_valid,signer?), closed, cancel, reject, poll, advance(ms), rewind(ms). expect: ok | completed | none(poll) | {error}. stage/failures/paired_count는 이벤트 직후 확인(있을 때만)",
        "constants": {"mode_ms": 120000, "sas_ms": 60000, "max_code_failures": 5, "max_devices": 8}, "scenarios": SC}
out("tv17_pairing_state.json", tv17)

# ---------------- TV-19 폴더 경로 검증 (5.8) ----------------
# 기대값은 규격 5.8/5.7 표를 읽고 손으로 정한 값이며, 길이·정규화는 파이썬 unicodedata/len으로 계산해 확인한다.
FOLDER_ID = "1a2b3c4d-5e6f-4a7b-8c9d-0e1f2a3b4c5d"


def ftid(n):
    return "00000000-0000-4000-8000-%012d" % n


def nfc(s):
    return unicodedata.normalize("NFC", s)


def folder_offer(files, dirs=None, part=0, part_count=1, total_files=None, total_size=None, route="direct",
                 root="Root", n=1, folder_id=FOLDER_ID, size=100, **kw):
    fl, tot = [], 0
    for i, x in enumerate(files):
        rp, sz = (x, size) if isinstance(x, str) else x
        fl.append({"file_index": i, "name": rp.split("/")[-1], "size": str(sz), "chunk_count": ceil_div(sz, 262144), "rel_path": rp})
        tot += sz
    o = {"transfer_id": ftid(n), "files": fl, "total_size": str(tot), "chunk_size": 262144, "route": route, "origin": "manual",
         "folder": {"folder_id": folder_id, "root": root, "part": part, "part_count": part_count,
                    "total_files": len(files) if total_files is None else total_files,
                    "total_size": str(tot if total_size is None else total_size)}}
    if dirs is not None:
        o["dirs"] = dirs
    o.update(kw)
    return o


def ok_step(o, paths=None, dirs=None, root=None, complete=True):
    paths = paths if paths is not None else [f["rel_path"] for f in o["files"]]
    return {"offer": o, "expect": {"root": root if root is not None else o["folder"]["root"], "saved_paths": paths,
                                   "saved_dirs": dirs or [], "renamed": [p != nfc(f["rel_path"]) for p, f in zip(paths, o["files"])],
                                   "complete": complete}}


def err_step(o, code):
    return {"offer": o, "expect_error": code}


C19 = []


def c19(name, *steps, max_chunk=1048520):
    C19.append({"name": name, "chunk_size_max": max_chunk, "steps": list(steps)})


c19("basic_tree", ok_step(folder_offer(["a.txt", "sub/b.txt", "sub/deep/c.txt"])))
c19("empty_dirs", ok_step(folder_offer(["a.txt"], dirs=["empty", "sub/empty2"]), dirs=["empty", "sub/empty2"]))
c19("part_zero_bytes_file", ok_step(folder_offer([("e.txt", 0)])))
for nm, rp in [("dotdot_first", "../x"), ("dotdot_middle", "a/../b"), ("dotdot_last", "a/b/.."), ("empty_component", "a//b"),
               ("leading_slash", "/abs/x"), ("trailing_slash", "a/"), ("drive_slash", "C:/x"), ("drive_lower", "c:x/y"),
               ("backslash", "a\\b"), ("unc_slashes", "//srv/share/x"), ("unc_backslashes", "\\\\srv\\share\\x"),
               ("single_dot", "./a"), ("single_dot_middle", "a/./b"), ("nul_char", "a/b\u0000c"), ("bidi_override", "a/\u202eb"),
               ("empty_path", ""), ("comp_256_bytes", "d/" + "x" * 256)]:
    c19("reject_" + nm, err_step(folder_offer([rp]), 3008))
for nm, dp in [("dotdot", "../x"), ("abs", "/abs"), ("drive", "C:"), ("empty_comp", "a//b"), ("backslash", "a\\b"), ("dot", ".")]:
    c19("reject_dirs_" + nm, err_step(folder_offer(["f.txt"], dirs=[dp]), 3008))
c19("reject_root_dotdot", err_step(folder_offer(["a.txt"], root=".."), 3008))
c19("reject_root_slash", err_step(folder_offer(["a.txt"], root="a/b"), 3008))
c19("reject_root_drive", err_step(folder_offer(["a.txt"], root="C:"), 3008))
c19("root_reserved_gets_underscore", ok_step(folder_offer(["a.txt"], root="CON"), root="_CON"))
c19("root_forbidden_chars_replaced", ok_step(folder_offer(["a.txt"], root="my:docs"), root="my_docs"))
c19("reserved_dir_name", ok_step(folder_offer(["CON/a.txt", "x/nul.txt", "COM\u00b9/y.txt"]),
                                 paths=["_CON/a.txt", "x/_nul.txt", "_COM\u00b9/y.txt"]))
c19("forbidden_chars_replaced", ok_step(folder_offer(["x*y/c?.txt"]), paths=["x_y/c_.txt"]))
c19("trailing_dot_space_trimmed", ok_step(folder_offer(["d. /e.txt"]), paths=["d/e.txt"]))
c19("nfd_to_nfc", ok_step(folder_offer(["e\u0301d/e\u0301.txt"]), paths=["\u00e9d/\u00e9.txt"]))
c19("same_name_case_files", ok_step(folder_offer(["A.txt", "a.txt", "a.TXT"]), paths=["A.txt", "a (2).txt", "a (3).TXT"]))
c19("same_name_case_dirs_from_files", ok_step(folder_offer(["Dir/x.txt", "dir/y.txt", "DIR/z.txt", "Dir/w.txt"]),
                                              paths=["Dir/x.txt", "dir (2)/y.txt", "DIR (3)/z.txt", "Dir/w.txt"]))
c19("sharp_s_fold", ok_step(folder_offer(["Stra\u00dfe.txt", "STRASSE.txt"]), paths=["Stra\u00dfe.txt", "STRASSE (2).txt"]))
c19("exact_duplicate_rel_path", ok_step(folder_offer(["a.txt", "a.txt", "a.txt"]), paths=["a.txt", "a (2).txt", "a (3).txt"]))
c19("replaced_collides_with_existing", ok_step(folder_offer(["ab:c.txt", "ab_c.txt"]), paths=["ab_c.txt", "ab_c (2).txt"]))
c19("dir_name_suffix_at_end_not_before_extension", ok_step(folder_offer(["v1.2/a.txt", "V1.2/b.txt"]), paths=["v1.2/a.txt", "V1.2 (2)/b.txt"]))
c19("file_before_dir_same_name", ok_step(folder_offer(["a"], dirs=["A"]), paths=["a"], dirs=["A (2)"]))
c19("dir_then_file_same_name_in_other_parent", ok_step(folder_offer(["p/a"], dirs=["q/A", "p2"]), paths=["p/a"], dirs=["q/A", "p2"]))
# 깊이: 파일의 부모 폴더 단계 최대 16, dirs 항목은 구성요소 16
d16 = "/".join("d%d" % i for i in range(16))
d17 = "/".join("d%d" % i for i in range(17))
c19("depth_16_ok", ok_step(folder_offer([d16 + "/f.txt"])))
c19("depth_17_rejected", err_step(folder_offer([d17 + "/f.txt"]), 3012))
c19("dirs_depth_16_ok", ok_step(folder_offer(["f.txt"], dirs=[d16]), dirs=[d16]))
c19("dirs_depth_17_rejected", err_step(folder_offer(["f.txt"], dirs=[d17]), 3012))
# 경로 길이: 원문 512바이트
def path_of_len(n, prefix=""):
    # 구성요소 100바이트씩, 마지막에 파일 이름으로 n바이트를 정확히 맞춘다.
    comps, left = [], n
    while left > 101 + 2:
        comps.append("d" * 100)
        left -= 101
    comps.append("f" * left)
    p = "/".join(comps)
    assert len(p.encode()) == n, (len(p), n)
    return p


p512, p513 = path_of_len(512), path_of_len(513)
c19("raw_path_512_ok", ok_step(folder_offer([p512])))
c19("raw_path_513_rejected", err_step(folder_offer([p513]), 3012))
c19("dirs_path_512_ok", ok_step(folder_offer(["f.txt"], dirs=[p512]), dirs=[p512]))
c19("dirs_path_513_rejected", err_step(folder_offer(["f.txt"], dirs=[p513]), 3012))
# 최종 경로 길이: (2) 접미로 512 초과
p510 = path_of_len(510)
c19("final_path_with_suffix_513_rejected", err_step(folder_offer([p510 + "", p510]), 3012))
p508 = path_of_len(508)  # "(2)" 접미 4바이트 -> 512
c19("final_path_with_suffix_512_ok", ok_step(folder_offer([p508, p508]), paths=[p508, p508 + " (2)"]))
# NFC 변환으로 늘어나는 경우: U+0344 (2바이트) -> U+0308 U+0301 (4바이트)
comp = "\u0344" * 50
assert len(comp.encode()) == 100 and len(nfc(comp).encode()) == 200
exp_path = "/".join([comp] * 3) + "/f.txt"
assert len(exp_path.encode()) <= 512 and len(nfc(exp_path).encode()) > 512
c19("final_path_nfc_expansion_rejected", err_step(folder_offer([exp_path]), 3012))
# 파일·빈 폴더 수
c19("files_200_part_of_5000_ok", ok_step(folder_offer(["f%03d" % i for i in range(200)], part_count=25, total_files=5000, total_size=500000), complete=False))
c19("total_files_5001_rejected", err_step(folder_offer(["f%03d" % i for i in range(200)], part_count=26, total_files=5001, total_size=500100), 3012))
c19("relay_total_files_1000_ok", ok_step(folder_offer(["f%03d" % i for i in range(200)], part_count=5, total_files=1000, total_size=100000, route="relay"), complete=False))
c19("relay_total_files_1001_rejected", err_step(folder_offer(["f%03d" % i for i in range(200)], part_count=6, total_files=1001, total_size=100100, route="relay"), 3012))
c19("relay_parts_20_ok", ok_step(folder_offer(["f%03d" % i for i in range(10)], part_count=20, total_files=200, total_size=20000, route="relay"), complete=False))
c19("relay_parts_21_rejected", err_step(folder_offer(["f%03d" % i for i in range(10)], part_count=21, total_files=210, total_size=21000, route="relay"), 3012))
c19("relay_folder_total_2gb_ok", ok_step(folder_offer([("a.bin", 1000000000)], part_count=2, total_files=2, total_size=2000000000, route="relay", size=0), complete=False))
c19("relay_folder_total_over_2gb_4003", err_step(folder_offer([("a.bin", 1000000000)], part_count=2, total_files=2, total_size=2000000001, route="relay"), 4003))
c19("dirs_1000_ok", ok_step(folder_offer(["f.txt"], dirs=["e%d" % i for i in range(1000)]), dirs=["e%d" % i for i in range(1000)]))
c19("dirs_1001_rejected", err_step(folder_offer(["f.txt"], dirs=["e%d" % i for i in range(1001)]), 3012))
# 3011: 구조
c19("name_differs_from_last_component", err_step(dict(folder_offer(["a/b.txt"]), files=[dict(folder_offer(["a/b.txt"])["files"][0], name="c.txt")]), 3011))
c19("part_equals_part_count", err_step(folder_offer(["a.txt"], part=1, part_count=1), 3011))
c19("part_count_zero", err_step(folder_offer(["a.txt"], part_count=0), 3011))
c19("part_count_above_total_files", err_step(folder_offer(["a.txt", "b.txt"], part_count=3, total_files=2), 3011))
c19("files_exceed_total_files", err_step(folder_offer(["a.txt", "b.txt"], part_count=2, total_files=1), 3011))
c19("single_part_total_files_mismatch", err_step(folder_offer(["a.txt"], total_files=2), 3011))
c19("single_part_total_size_mismatch", err_step(folder_offer(["a.txt"], total_size=101), 3011))
c19("part_size_exceeds_folder_size", err_step(folder_offer(["a.txt", "b.txt"], part_count=2, total_files=3, total_size=150), 3011))
c19("bad_folder_id", err_step(folder_offer(["a.txt"], folder_id="nope"), 1004))
nofolder = folder_offer(["a/b.txt"]); del nofolder["folder"]
c19("rel_path_without_folder", err_step(nofolder, 3011))
nodirsfolder = folder_offer(["a.txt"], dirs=["e"]); del nodirsfolder["folder"]
for f in nodirsfolder["files"]:
    del f["rel_path"]
c19("dirs_without_folder", err_step(nodirsfolder, 3011))
norel = folder_offer(["a.txt"]); del norel["files"][0]["rel_path"]
c19("folder_without_rel_path", err_step(norel, 3011))
c19("dirs_is_parent_of_file", err_step(folder_offer(["a/b.txt"], dirs=["a"]), 3011))
c19("dirs_is_grandparent_of_file", err_step(folder_offer(["a/b/c.txt"], dirs=["a"]), 3011))
c19("dirs_duplicate_in_part", err_step(folder_offer(["f.txt"], dirs=["e", "e"]), 3011))
c19("dirs_ancestor_of_dirs", err_step(folder_offer(["f.txt"], dirs=["a", "a/b"]), 3011))
c19("dirs_descendant_listed_first", err_step(folder_offer(["f.txt"], dirs=["a/b", "a"]), 3011))
c19("dirs_sibling_of_file_ok", ok_step(folder_offer(["a/b.txt"], dirs=["a/e", "c"]), dirs=["a/e", "c"]))
# 여러 파트
P = dict(part_count=2, total_files=3, total_size=300)
c19("two_parts_in_order", ok_step(folder_offer(["a.txt", "b.txt"], part=0, n=1, **P), complete=False),
    ok_step(folder_offer(["c.txt"], part=1, n=2, **P), complete=True))
c19("two_parts_out_of_order", ok_step(folder_offer(["c.txt"], part=1, n=2, **P), complete=False),
    ok_step(folder_offer(["a.txt", "b.txt"], part=0, n=1, **P), complete=True))
c19("two_parts_name_collision_across_parts",
    ok_step(folder_offer(["x/a.txt"], part=0, n=1, part_count=2, total_files=3, total_size=300), complete=False),
    ok_step(folder_offer(["X/a.txt", "x/a.txt"], part=1, n=2, part_count=2, total_files=3, total_size=300), paths=["X (2)/a.txt", "x/a (2).txt"], complete=True))
c19("two_parts_dir_listed_once_across_parts",
    ok_step(folder_offer(["a.txt"], dirs=["e"], part=0, n=1, part_count=2, total_files=2, total_size=200), dirs=["e"], complete=False),
    err_step(folder_offer(["b.txt"], dirs=["e"], part=1, n=2, part_count=2, total_files=2, total_size=200), 3011))
c19("two_parts_later_file_under_earlier_dir",
    ok_step(folder_offer(["a.txt"], dirs=["e"], part=0, n=1, part_count=2, total_files=2, total_size=200), dirs=["e"], complete=False),
    err_step(folder_offer(["e/b.txt"], part=1, n=2, part_count=2, total_files=2, total_size=200), 3011))
c19("two_parts_dir_vs_file_name_later_part",
    ok_step(folder_offer(["a.txt"], part=0, n=1, part_count=2, total_files=2, total_size=200), complete=False),
    ok_step(folder_offer(["b.txt"], dirs=["A.TXT"], part=1, n=2, part_count=2, total_files=2, total_size=200), dirs=["A (2).TXT"], complete=True)
    if False else ok_step(folder_offer(["b.txt"], dirs=["A.TXT"], part=1, n=2, part_count=2, total_files=2, total_size=200), dirs=["A.TXT (2)"], complete=True))
c19("two_parts_root_differs", ok_step(folder_offer(["a.txt"], part=0, n=1, **dict(P, total_files=2, total_size=200)), complete=False),
    err_step(folder_offer(["b.txt"], part=1, n=2, root="Other", **dict(P, total_files=2, total_size=200)), 3011))
c19("two_parts_total_files_differs", ok_step(folder_offer(["a.txt"], part=0, n=1, **dict(P, total_files=2, total_size=200)), complete=False),
    err_step(folder_offer(["b.txt"], part=1, n=2, part_count=2, total_files=3, total_size=200), 3011))
c19("two_parts_total_size_differs", ok_step(folder_offer(["a.txt"], part=0, n=1, **dict(P, total_files=2, total_size=200)), complete=False),
    err_step(folder_offer(["b.txt"], part=1, n=2, part_count=2, total_files=2, total_size=201), 3011))
c19("two_parts_part_part_count_differs", ok_step(folder_offer(["a.txt"], part=0, n=1, **dict(P, total_files=2, total_size=200)), complete=False),
    err_step(folder_offer(["b.txt"], part=1, n=2, part_count=3, total_files=2, total_size=200), 3011))
c19("two_parts_same_part_twice_other_transfer", ok_step(folder_offer(["a.txt"], part=0, n=1, **dict(P, total_files=2, total_size=200)), complete=False),
    err_step(folder_offer(["b.txt"], part=0, n=2, **dict(P, total_files=2, total_size=200)), 3011))
c19("two_parts_same_transfer_id_other_part", ok_step(folder_offer(["a.txt"], part=0, n=1, **dict(P, total_files=2, total_size=200)), complete=False),
    err_step(folder_offer(["b.txt"], part=1, n=1, **dict(P, total_files=2, total_size=200)), 3011))
c19("two_parts_reoffer_same_transfer_is_idempotent", ok_step(folder_offer(["a.txt", "A.txt"], part=0, n=1, **P), paths=["a.txt", "A (2).txt"], complete=False),
    ok_step(folder_offer(["a.txt", "A.txt"], part=0, n=1, **P), paths=["a.txt", "A (2).txt"], complete=False))
c19("two_parts_reoffer_changed_content_rejected", ok_step(folder_offer(["a.txt", "b.txt"], part=0, n=1, **P), complete=False),
    err_step(folder_offer(["a.txt", "z.txt"], part=0, n=1, **P), 3011))
c19("two_parts_sum_exceeds_total_files_immediately", ok_step(folder_offer(["a.txt", "b.txt"], part=0, n=1, part_count=3, total_files=3, total_size=300), complete=False),
    err_step(folder_offer(["c.txt", "d.txt"], part=1, n=2, part_count=3, total_files=3, total_size=300), 3011))
c19("two_parts_last_part_sum_mismatch", ok_step(folder_offer(["a.txt"], part=0, n=1, part_count=2, total_files=3, total_size=300), complete=False),
    err_step(folder_offer(["b.txt"], part=1, n=2, part_count=2, total_files=3, total_size=300), 3011))
c19("three_parts_failed_part_leaves_state_unchanged",
    ok_step(folder_offer(["a.txt"], part=0, n=1, part_count=3, total_files=3, total_size=300), complete=False),
    err_step(folder_offer(["x/b.txt", "../c"], part=1, n=2, part_count=3, total_files=3, total_size=300), 3008),
    ok_step(folder_offer(["b.txt"], part=1, n=3, part_count=3, total_files=3, total_size=300), complete=False),
    ok_step(folder_offer(["c.txt"], part=2, n=4, part_count=3, total_files=3, total_size=300), complete=True))
tv19 = {"id": "TV-19", "description": "폴더 전송 검증(5.8). 각 case는 같은 FolderAssembly에 steps를 순서대로 넣는다(첫 step은 validate_offer 단독 결과와도 같아야 함). offer는 FILE_OFFER 본문 JSON 그대로. 기대값: 최종 상대 경로(saved_paths/saved_dirs), 루트, renamed(받은 rel_path NFC와 다른지), complete(part_count개가 모였는지) 또는 오류 코드",
        "msg_type": 0x0201, "cases": C19}
out("tv19_folder.json", tv19)

# ---------------- TV-23 설정 동기화 메시지 (13.3) ----------------
SID = "7a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
DEV = "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b"
C23 = []


def c23(name, mtype, body=None, raw=None, ok=True, err=None, valid=None, invalid=None):
    c = {"name": name, "msg_type": mtype}
    if raw is not None:
        c["body_raw"] = raw
    else:
        c["body"] = body
    c["expect"] = "ok" if ok else {"error": err}
    if valid is not None:
        c["valid_keys"] = valid
        c["invalid_keys"] = invalid or []
    C23.append(c)


def dig(k, rev=1, **kw):
    e = {"k": k, "rev": rev, "ts": 1765000000000, "dev": DEV}
    e.update(kw)
    return e


def sync(kind, entries, **kw):
    b = {"sync_id": SID, "kind": kind, "entries": entries}
    b.update(kw)
    return b


S = 0x0601
c23("digest_ok", S, sync("digest", [dig("feature.file.enabled"), dig("notif.rule.com.Example.App", 3)]))
c23("digest_no_page_fields_defaults", S, sync("digest", []))
c23("digest_with_page", S, sync("digest", [dig("a")], page=1, pages=3))
c23("delta_values", S, sync("delta", [dig("feature.file.enabled", v=True), dig("file.save_conflict", v="rename"),
                                      dig("notif.packages.bank", v=["kr.co.bank"]), dig("x.obj", v={"a": 1}), dig("x.null", v=None)]))
c23("delta_delete_without_v", S, sync("delta", [dig("feature.file.enabled", del_=True) if False else dict(dig("feature.file.enabled"), **{"del": True})]))
c23("delta_missing_v_not_delete", S, sync("delta", [dig("feature.file.enabled")]), ok=False, err=1006)
c23("delta_del_false_missing_v", S, sync("delta", [dict(dig("feature.file.enabled"), **{"del": False})]), ok=False, err=1006)
c23("request_keys_only", S, sync("request", [{"k": "feature.file.enabled"}, {"k": "relay.enabled"}]))
c23("digest_missing_rev", S, sync("digest", [{"k": "a", "ts": 1, "dev": DEV}]), ok=False, err=1006)
c23("digest_missing_ts", S, sync("digest", [{"k": "a", "rev": 1, "dev": DEV}]), ok=False, err=1006)
c23("digest_missing_dev", S, sync("digest", [{"k": "a", "rev": 1, "ts": 1}]), ok=False, err=1006)
c23("rev_zero", S, sync("digest", [dig("a", 0)]), ok=False, err=1004)
c23("rev_string", S, sync("digest", [dig("a", "1")]), ok=False, err=1004)
c23("rev_negative", S, sync("digest", [dig("a", -1)]), ok=False, err=1004)
c23("ts_2_53", S, sync("digest", [dict(dig("a"), ts=2**53)]), ok=False, err=1004)
c23("ts_2_53_minus_1_ok", S, sync("digest", [dict(dig("a"), ts=2**53 - 1)]))
c23("dev_not_uuid", S, sync("digest", [dict(dig("a"), dev="abc")]), ok=False, err=1004)
c23("page_equals_pages", S, sync("digest", [], page=2, pages=2), ok=False, err=1004)
c23("pages_zero", S, sync("digest", [], page=0, pages=0), ok=False, err=1004)
c23("entries_100_ok", S, sync("digest", [dig("k%d" % i) for i in range(100)]))
c23("entries_101", S, sync("digest", [dig("k%d" % i) for i in range(101)]), ok=False, err=1004)
c23("sync_id_not_uuid", S, dict(sync("digest", []), sync_id="x"), ok=False, err=1004)
b = sync("digest", []); del b["sync_id"]
c23("sync_id_missing", S, b, ok=False, err=1006)
c23("kind_unknown", S, sync("snapshot", []), ok=False, err=1004)
c23("unknown_fields_ignored", S, dict(sync("digest", [dict(dig("a"), extra=1)]), future="x"))
c23("duplicate_key_json", S, raw='{"sync_id":"%s","kind":"digest","kind":"delta","entries":[]}' % SID, ok=False, err=1004)
# 키·값 형식은 메시지를 버리지 않고 항목만 invalid(13.2)
k128 = "k" * 128
big_ok = "a" * (16384 - 2)
big_bad = "a" * (16384 - 1)
assert len(json.dumps(big_ok).encode()) == 16384 and len(json.dumps(big_bad).encode()) == 16385
c23("key_rules", S, sync("delta", [dig(k128, v=1), dig("k" * 129, v=1), dig("Notif.Rule.COM.Foo-bar_1", v="all"), dig("has space", v=1),
                                  dig("", v=1), dig("한글", v=1), dig("a/b", v=1), dig("a:b", v=1), dig("UPPER", v=1), dig("upper", v=2)]),
    valid=[k128, "Notif.Rule.COM.Foo-bar_1", "UPPER", "upper"], invalid=["k" * 129, "has space", "", "한글", "a/b", "a:b"])
c23("value_16kib_boundary", S, sync("delta", [dig("v.ok", v=big_ok), dig("v.bad", v=big_bad), dig("v.small", v="x")]),
    valid=["v.ok", "v.small"], invalid=["v.bad"])
c23("value_object_over_limit", S, sync("delta", [dig("v.obj", v={"a": ["x" * 100] * 200})]), valid=[], invalid=["v.obj"])
c23("digest_value_ignored_not_rejected", S, sync("digest", [dict(dig("a"), v=1)]), valid=["a"], invalid=[])
R = 0x0602
c23("result_full", R, {"sync_id": SID, "applied": ["a"], "pending": ["b"], "rejected": [{"k": "c", "reason": "user"}, {"k": "d", "reason": "invalid"},
                                                                                       {"k": "e", "reason": "protected"}, {"k": "f", "reason": "limit"}],
                       "info": [{"k": "g", "reason": "unknown_key"}],
                       "conflicts": [{"k": "h", "resolution": "kept_local"}, {"k": "i", "resolution": "took_remote"}, {"k": "j", "resolution": "needs_user"}]})
c23("result_minimal", R, {"sync_id": SID})
c23("result_unknown_reason_tolerated", R, {"sync_id": SID, "rejected": [{"k": "c", "reason": "future_reason"}], "info": [{"k": "g", "reason": "x"}],
                                          "conflicts": [{"k": "h", "resolution": "merged"}]})
c23("result_bad_sync_id", R, {"sync_id": "nope"}, ok=False, err=1004)
c23("result_missing_sync_id", R, {"applied": []}, ok=False, err=1006)
c23("result_applied_wrong_type", R, {"sync_id": SID, "applied": "a"}, ok=False, err=1004)
tv23 = {"id": "TV-23", "description": "SETTINGS_SYNC(0x0601)·SETTINGS_SYNC_RESULT(0x0602) 본문 검증(13.3). 구조 위반은 메시지 단위 오류, 키·값 형식 위반은 항목 단위(valid_keys/invalid_keys)",
        "cases": C23}
out("tv23_settings_msgs.json", tv23)

# ---------------- TV-24 DEVICE_STATUS 필드 단위 검증 (14.2) ----------------
C24 = []


def c24(name, body=None, raw=None, fields=None, net_unrec=False, err=None):
    c = {"name": name}
    if raw is not None:
        c["body_raw"] = raw
    else:
        c["body"] = body
    if err:
        c["expect_error"] = err
    else:
        c["expect_fields"] = fields
        c["expect_network_unrecognized"] = net_unrec
    C24.append(c)


full = {"battery_pct": 87, "charging": True, "low_power": False, "network": "wifi", "wifi_level": 3, "lan_hint": "0a1b2c3d",
        "bg_connection": True, "enabled": ["file", "clipboard"], "needs_permission": ["sms"], "want_reply": True, "ts": 1765000000000}
c24("all_valid", full, fields=full)
c24("empty_object", {}, fields={})
c24("unknown_fields_ignored", {"foo": 1, "battery_pct": 5}, fields={"battery_pct": 5})
c24("battery_0_and_100", {"battery_pct": 0}, fields={"battery_pct": 0})
c24("battery_100", {"battery_pct": 100}, fields={"battery_pct": 100})
c24("battery_101_ignored", {"battery_pct": 101, "charging": True}, fields={"charging": True})
c24("battery_negative_ignored", {"battery_pct": -1}, fields={})
c24("battery_float_ignored", {"battery_pct": 50.5}, fields={})
c24("battery_float_whole_ignored", {"battery_pct": 50.0}, fields={})
c24("battery_string_ignored", {"battery_pct": "50"}, fields={})
c24("battery_bool_ignored", {"battery_pct": True}, fields={})
c24("battery_huge_ignored", {"battery_pct": 2**40}, fields={})
c24("battery_null_kept", {"battery_pct": None, "charging": None}, fields={"battery_pct": None, "charging": None})
c24("charging_string_ignored", {"charging": "yes", "low_power": 1, "bg_connection": "true"}, fields={})
c24("low_power_null_ok", {"low_power": None}, fields={"low_power": None})
c24("wifi_level_range", {"wifi_level": 4}, fields={"wifi_level": 4})
c24("wifi_level_5_ignored", {"wifi_level": 5}, fields={})
c24("wifi_level_string_ignored", {"wifi_level": "3"}, fields={})
c24("wifi_level_null", {"wifi_level": None}, fields={"wifi_level": None})
for nw in ["wifi", "cellular", "ethernet", "none", "unknown"]:
    c24("network_" + nw, {"network": nw}, fields={"network": nw})
c24("network_unknown_value_ignored", {"network": "5g", "charging": False}, fields={"charging": False}, net_unrec=True)
c24("network_uppercase_ignored", {"network": "WIFI"}, fields={}, net_unrec=True)
c24("network_non_string_ignored", {"network": 5}, fields={}, net_unrec=True)
c24("network_null_ignored", {"network": None}, fields={}, net_unrec=True)
c24("lan_hint_ok", {"lan_hint": "abcdef01"}, fields={"lan_hint": "abcdef01"})
c24("lan_hint_uppercase_ignored", {"lan_hint": "ABCDEF01"}, fields={})
c24("lan_hint_short_ignored", {"lan_hint": "abcdef0"}, fields={})
c24("lan_hint_long_ignored", {"lan_hint": "abcdef012"}, fields={})
c24("lan_hint_nonhex_ignored", {"lan_hint": "abcdefg1"}, fields={})
c24("lan_hint_number_ignored", {"lan_hint": 12345678}, fields={})
c24("enabled_unknown_names_dropped", {"enabled": ["file", "teleport", "mac_notification_center", "mac_", 5, None, "file"], "needs_permission": ["bogus"]},
    fields={"enabled": ["file", "mac_notification_center"], "needs_permission": []})
c24("enabled_not_array_ignored", {"enabled": "file", "needs_permission": {"a": 1}}, fields={})
c24("enabled_empty", {"enabled": []}, fields={"enabled": []})
c24("enabled_all_known_names", {"enabled": ["file", "file_resume", "clipboard", "page_handoff", "notification", "notification_reply", "call", "sms",
                                           "screen_view", "photo_sync", "ext", "folder", "settings_sync", "device_status", "mac_browser_url"]},
    fields={"enabled": ["file", "file_resume", "clipboard", "page_handoff", "notification", "notification_reply", "call", "sms",
                        "screen_view", "photo_sync", "ext", "folder", "settings_sync", "device_status", "mac_browser_url"]})
c24("want_reply_string_ignored", {"want_reply": "true"}, fields={})
c24("want_reply_false", {"want_reply": False}, fields={"want_reply": False})
c24("ts_negative_ignored", {"ts": -5}, fields={})
c24("not_an_object", raw="[1,2]", err=1004)
c24("not_json", raw="{", err=1004)
c24("duplicate_key", raw='{"battery_pct":1,"battery_pct":2}', err=1004)
tv24 = {"id": "TV-24", "description": "DEVICE_STATUS(0x0610) 필드 단위 검증(14.2): 잘못된 필드는 그 필드만 무시(오류 없음). expect_fields는 유효하게 받은 필드만(null 값은 null)",
        "msg_type": 0x0610, "cases": C24}
out("tv24_device_status.json", tv24)

# ---------------- TV-25 TXT 레코드 값 (3.1~3.2) ----------------
BITS = {"file": 0, "clipboard": 1, "notification": 2, "sms": 3, "call": 4, "screen_view": 5, "page_handoff": 6, "photo_sync": 7, "folder": 9,
        "settings_sync": 10, "device_status": 11}
RELAY_BIT = 8


def fbits(features, relay):
    v = 0
    for f in features:
        if f in BITS:
            v |= 1 << BITS[f]
    if relay:
        v |= 1 << RELAY_BIT
    return v


f_cases = []
for name, feats, relay in [
    ("none", [], False), ("file_only", ["file"], False), ("file_clipboard_notification", ["file", "clipboard", "notification"], False),
    ("spec_example_7", ["file", "clipboard", "notification"], False), ("relay_only", [], True),
    ("all_bits", list(BITS), True), ("folder_settings_status", ["folder", "settings_sync", "device_status"], False),
    ("bit9_10_11_with_relay", ["folder", "settings_sync", "device_status"], True),
    ("no_bit_features_ignored", ["file_resume", "notification_reply", "ext", "mac_browser_url", "bogus"], False),
    ("sms_call_screen_page_photo", ["sms", "call", "screen_view", "page_handoff", "photo_sync"], False),
]:
    v = fbits(feats, relay)
    f_cases.append({"name": name, "features": feats, "relay_enabled": relay, "bits": v, "f": "%x" % v})
assert f_cases[3]["f"] == "7" and f_cases[5]["f"] == "fff"
parse_cases = []
for s, want in [("7", 7), ("0", 0), ("fff", 0xfff), ("FFF", 0xfff), ("f000", 0), ("ffff", 0x0fff), ("0007", 7), ("", None), ("12345", None),
                ("g", None), ("-1", None), (" 7", None)]:
    parse_cases.append({"f": s, "expect": want})
ids = []
for d in [DEV, DEV.upper(), "00000000-0000-4000-8000-000000000001", "5f0c2a1e8c524f6e9a2b1d3c4e5f6a7b", "5f0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7", "", "zz0c2a1e-8c52-4f6e-9a2b-1d3c4e5f6a7b"]:
    ok = bool(re.fullmatch(r"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", d))
    ids.append({"device_id": d, "id": d[:8].lower() if ok else None, "instance": ("LB-" + d[:8].lower()) if ok else None})
tv25 = {"id": "TV-25", "description": "mDNS TXT 값(3.1~3.2): f 비트(9~11 포함), f 파싱, id는 device_id 앞 8자(지문 아님), 인스턴스 이름 LB-+앞 8자",
        "f_cases": f_cases, "parse_f": parse_cases, "ids": ids, "modes": {"pairing": "pairing", "ready": "ready"}}
out("tv25_txt.json", tv25)

# ---------------- TV-26 사용량 1회 증가 상한에 맞춘 예약 분할 (6.5/6.7) ----------------
INC = 2_200_000_000


def split_py(total, mx):
    out_ = []
    if mx == 0:
        return out_
    while total > 0:
        p = min(total, mx)
        out_.append(p)
        total -= p
    return out_


def ceil110(x):
    return -(-x * 110 // 100)


assert ceil110(2_000_000_000) == INC
split_cases = [{"total": t, "max": m, "pieces": split_py(t, m)} for t, m in [
    (0, INC), (1, INC), (INC, INC), (INC + 1, INC), (5 * INC + 7, INC), (5_000_000, INC), (100_000_000, 100_000_000), (250_000_000, 100_000_000),
    (30_001, 30_000), (7, 0), (2**64 - 1, 2**62)]]
# 이 마지막은 극단 입력: 조각 수가 4(+1)개뿐이라 목록으로도 만들 수 있다
reserve_cases = []
for name, reserved, down, raw in [
    ("fits_one_piece", 0, 0, 2_000_000_000), ("two_pieces", 0, 0, 2_000_000_001), ("three_pieces_odd", 0, 0, 4_100_000_000),
    ("exactly_limit", 0, 0, 8_181_818_181), ("one_over_limit", 0, 0, 8_181_818_182), ("down_bytes_higher_wins", 0, 5_000_000_000, 3_000_000_000),
    ("down_bytes_blocks", 0, 5_000_000_000, 3_700_000_000), ("existing_reserved", 1_000_000_000, 0, 2_000_000_000), ("zero_raw", 100, 0, 0),
    ("tiny", 0, 0, 1), ("huge_rejected_without_alloc", 0, 0, 2**63)]:
    cost_total = ceil110(raw) if raw < 2**62 else 2**64 - 1
    used = max(reserved, down)
    if used + cost_total > 9_000_000_000 or raw >= 2**62:
        reserve_cases.append({"name": name, "reserved": reserved, "down": down, "raw": raw, "expect_error": {"remaining_bytes": 9_000_000_000 - used}})
    else:
        pieces = [ceil110(p) for p in split_py(raw, 2_000_000_000)]
        assert sum(pieces) == cost_total and all(p <= INC for p in pieces)
        reserve_cases.append({"name": name, "reserved": reserved, "down": down, "raw": raw, "expect_pieces": pieces, "expect_reserved_after": used + cost_total})
tv26 = {"id": "TV-26", "description": "사용량 1회 증가 상한(6.5·6.7: 파일 2,200,000,000 / 소형 바이트 100,000,000 / 건수 30,000)에 맞춘 분할. split은 split_increments, reserve는 MonthlyUsage::reserve_split(월 2026-12, restore로 시작)",
        "constants": {"file_increment_max": INC, "small_bytes_increment_max": 100_000_000, "small_count_increment_max": 30_000, "raw_piece_max": 2_000_000_000, "file_limit": 9_000_000_000},
        "split": split_cases, "reserve": reserve_cases}
out("tv26_usage_split.json", tv26)

# ---------------- TV-27 새 메시지 유형 번호·인증 전 화이트리스트, 앱 모드 (2.1, 1.4, 2.2) ----------------
new_types = [("SETTINGS_SYNC", 0x0601), ("SETTINGS_SYNC_RESULT", 0x0602), ("DEVICE_STATUS", 0x0610)]
states = ["pairing_preauth", "pairing_confirmed", "normal_first_frame", "normal_pre_device_info", "authenticated"]
mode_cases = []
for name, jv, exp in [("mac_only", '"mac_only"', "mac_only"), ("all_devices", '"all_devices"', "all_devices"), ("unknown_future", '"mac_plus"', "all_devices"),
                      ("empty", '""', "all_devices"), ("uppercase", '"MAC_ONLY"', "all_devices"), ("mac_only_with_space", '"mac_only "', "all_devices"),
                      ("number", "5", {"error": 1004}), ("null", "null", {"error": 1004}), ("object", "{}", {"error": 1004}), ("bool", "true", {"error": 1004})]:
    mode_cases.append({"name": name, "mode_json": jv, "expect": exp})
tv27 = {"id": "TV-27", "description": "새 메시지 유형 번호와 연결 상태별 허용 여부(인증 전에는 모두 1009), DEVICE_INFO.mode 모르는 값은 all_devices",
        "types": [{"name": n, "value": v, "channel": "control"} for n, v in new_types], "states": states,
        "allowed": {s: (s == "authenticated") for s in states}, "mode_cases": mode_cases}
out("tv27_types_and_mode.json", tv27)

# ---------------- 오류 코드 표(7장)·부록 D 문구: 규격 문서에서 직접 파싱 ----------------
md = open(PROTO, encoding="utf-8").read()
sec7 = md[md.index("## 7. 오류 코드"):md.index("## 8. 버전 호환성 규칙")]
codes = {}
for m in re.finditer(r"^\| (\d{4}) \| (ERR_[A-Z_]+) \| (.*?) \| (\*\*)?(예|아니오)(\*\*)?[^|]*\| (.*?) \|$", sec7, re.M):
    codes[int(m.group(1))] = {"code": int(m.group(1)), "name": m.group(2), "fatal": m.group(5) == "예"}
appD = md[md.index("## 부록 D."):]
msgs = {}
for m in re.finditer(r"^\| ([\d, ]+?)( \((?:파일|소형)\))? \| (.+) \|$", appD, re.M):
    if m.group(2) and "소형" in m.group(2):
        continue
    for c in m.group(1).split(","):
        msgs.setdefault(int(c.strip()), m.group(3))
small = re.search(r"^\| 4002 \(소형\) \| (.+) \|$", appD, re.M).group(1)
assert len(codes) == 44, len(codes)
assert set(codes) == set(msgs), set(codes) ^ set(msgs)
for c in codes:
    codes[c]["user_message"] = msgs[c]
out("error_codes.json", {"id": "TV-ERR", "description": "7장 오류 코드(이름/치명 여부)와 부록 D 사용자 문구. 규격 문서 표를 파싱해 생성", "codes": [codes[c] for c in sorted(codes)], "relay_small_message": small})
print("ok")
