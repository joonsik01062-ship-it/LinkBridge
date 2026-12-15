//! 친구 파일 우편함(아이디어 12)과 즉석 모둠판(아이디어 23): 노트북에 임시 웹 서버를 열고 QR/주소로 친구 폰 브라우저가 들어온다. 앱 설치 필요 없음.
//! 이 기능은 LinkBridge 폰 연결(프레임)을 쓰지 않는다. 노트북 화면(방장)에서만 만들고 관리한다.
//!
//! **정직한 한계**: 연결은 HTTP라 같은 Wi-Fi의 다른 사람이 오가는 내용을 볼 수 있다(암호화 없음). 방 주소·코드는 추측하기 어렵게 8글자 무작위지만,
//! 주소를 아는 같은 Wi-Fi 사람은 누구나 들어올 수 있다. "한 사람 한 표"는 **브라우저·접속 기기 기준**이다: 같은 기기에서 시크릿 창으로 다시 들어오면 새 참가자가
//! 되지만 IP당 참가 3개로 막는다. 학교 Wi-Fi가 기기끼리 통신을 막으면(클라이언트 격리) 접속되지 않는다 — 핫스팟을 쓰세요.
//!
//! 안전: 기본 꺼짐 스위치, 방은 10분 뒤 닫히고(모둠판은 최대 2번 +10분 연장) 서버는 방이 없으면 닫힌다, LAN 주소 하나에만 묶음, 공인 주소 접속 거절,
//! 파일은 **방장이 [저장]을 눌러야만** 저장(그전엔 메모리에만, 거절·만료·종료 시 버림), 실행 파일(확장자·앞부분 모양)·25 MiB 초과·방당 30개/100 MiB 초과 거절,
//! IP당 업로드 8개, 이름은 노트북이 평탄화해 새 파일로만 저장, 폴더 목록 없음, 잘못된 코드는 404로만 답하고 반복하면 잠근다.
use crate::blobs::{blocked_ext, looks_executable, safe_name};
use crate::docsearch::tokenize;
use crate::websrv::{self, pct_decode, Head, Response, Router, ServerHandle};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::net::{IpAddr, SocketAddr};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

pub const ROOM_TTL: Duration = Duration::from_secs(600);
pub const MAX_EXTENDS: u8 = 2;
pub const MAX_FILE: usize = 25 * 1024 * 1024;
pub const MAX_PENDING_FILES: usize = 30;
pub const MAX_PENDING_BYTES: usize = 100 * 1024 * 1024;
pub const MAX_UPLOADS_PER_IP: u32 = 8;
pub const MAX_PEOPLE: usize = 60;
pub const MAX_TOKENS_PER_IP: u32 = 3;
pub const MAX_CARDS: usize = 120;
pub const MAX_CARDS_PER_PERSON: u32 = 3;
pub const MAX_CARD_CHARS: usize = 140;
pub const SIMILAR: f64 = 0.55;

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

// ───────────────────────── 비슷한 의견 묶기(순수) ─────────────────────────

fn norm(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(|c| c.to_lowercase())
        .collect()
}

fn dice<T: std::hash::Hash + Eq>(a: &HashSet<T>, b: &HashSet<T>) -> f64 {
    if a.is_empty() || b.is_empty() {
        return 0.0;
    }
    let n = a.intersection(b).count() as f64;
    2.0 * n / (a.len() + b.len()) as f64
}

fn char_bigrams(s: &str) -> HashSet<(char, char)> {
    let c: Vec<char> = s.chars().collect();
    c.windows(2).map(|w| (w[0], w[1])).collect()
}

/// 두 의견이 비슷한가: 글자 두 개씩 겹침(Dice)이나 조사를 뗀 낱말 겹침이 0.55 이상, 또는 한쪽이 다른 쪽을 통째로 품은 경우(3글자 이상).
pub fn similar(a: &str, b: &str) -> bool {
    let (na, nb) = (norm(a), norm(b));
    if na.is_empty() || nb.is_empty() {
        return false;
    }
    if na == nb {
        return true;
    }
    if na.chars().count().min(nb.chars().count()) >= 3 && (na.contains(&nb) || nb.contains(&na)) {
        return true;
    }
    let c = dice(&char_bigrams(&na), &char_bigrams(&nb));
    let ta: HashSet<String> = tokenize(a).into_iter().collect();
    let tb: HashSet<String> = tokenize(b).into_iter().collect();
    c.max(dice(&ta, &tb)) >= SIMILAR
}

/// 각 의견의 묶음 번호(그 묶음에서 가장 앞선 의견의 위치). 한 줄로 이어지는 묶음(A~B, B~C)은 함께 묶는다.
pub fn group_ids(texts: &[String]) -> Vec<usize> {
    let n = texts.len();
    let mut p: Vec<usize> = (0..n).collect();
    fn find(p: &mut [usize], x: usize) -> usize {
        let mut r = x;
        while p[r] != r {
            r = p[r];
        }
        let mut c = x;
        while p[c] != r {
            let nx = p[c];
            p[c] = r;
            c = nx;
        }
        r
    }
    for i in 0..n {
        for j in i + 1..n {
            if similar(&texts[i], &texts[j]) {
                let (a, b) = (find(&mut p, i), find(&mut p, j));
                if a != b {
                    p[a.max(b)] = a.min(b);
                }
            }
        }
    }
    (0..n).map(|i| find(&mut p, i)).collect()
}

// ───────────────────────── 방 ─────────────────────────

struct Upload {
    id: u32,
    name: String,
    sender: String,
    subject: String,
    data: Vec<u8>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum UpState {
    Pending,
    Saved,
    Rejected,
}

struct Mailbox {
    code: String,
    expires: Instant,
    expected: Vec<String>,
    pending: Vec<Upload>,
    state: HashMap<u32, UpState>,
    saved: Vec<(String, String, String)>, // (보낸 사람, 파일, 저장 위치)
    per_ip: HashMap<IpAddr, u32>,
    next_id: u32,
    ended: bool,
    /// 몸을 읽기 전에 잡아 둔 업로드 용량(파일 수, 바이트). 처리·실패 때 돌려놓는다.
    reserved_files: usize,
    reserved_bytes: usize,
}

struct Card {
    id: u32,
    text: String,
    token: String,
    nick: String,
    approved: bool,
}

struct Person {
    posted: u32,
    vote: Option<u32>,
}

struct Board {
    code: String,
    expires: Instant,
    anonymous: bool,
    moderate: bool,
    closed: bool,
    extends: u8,
    cards: Vec<Card>,
    people: HashMap<String, Person>,
    per_ip: HashMap<IpAddr, u32>,
    next_id: u32,
    /// 카드 집합이 바뀔 때마다 오르는 값, 그리고 묶음 계산을 마친 시점의 값.
    cards_ver: u64,
    gid_ver: u64,
    /// 카드 id → 묶음 번호(카드 집합이 바뀔 때만 다시 계산: 전역 락 안에서 O(n²)를 피한다).
    gid: HashMap<u32, usize>,
}

impl Board {
    fn ensure_groups(&mut self) {
        if self.gid_ver == self.cards_ver && !(self.gid.is_empty() && !self.cards.is_empty()) {
            return;
        }
        let texts: Vec<String> = self.cards.iter().map(|c| c.text.clone()).collect();
        let ids = group_ids(&texts);
        self.gid = self.cards.iter().zip(ids).map(|(c, g)| (c.id, g)).collect();
        self.gid_ver = self.cards_ver;
    }
}

#[derive(Default)]
struct Rooms {
    mailbox: Option<Mailbox>,
    board: Option<Board>,
}

pub trait ShareBackend: Send + Sync {
    /// `Downloads/LinkBridge/<folder>/<name>`에 **새 파일**로 저장(덮어쓰기 없음). 보여 줄 위치를 돌려준다.
    fn save(&self, folder: &str, name: &str, data: &[u8]) -> Result<String, String>;
    fn lan_ip(&self) -> Option<IpAddr>;
}

fn rand_bytes<const N: usize>() -> [u8; N] {
    let mut b = [0u8; N];
    let _ = getrandom::getrandom(&mut b);
    b
}

/// 8글자 방 코드(헷갈리는 글자 뺀 31글자).
pub fn new_code() -> String {
    const A: &[u8] = b"23456789abcdefghjkmnpqrstuvwxyz";
    rand_bytes::<8>()
        .iter()
        .map(|b| A[(*b as usize) % A.len()] as char)
        .collect()
}

fn new_token() -> String {
    rand_bytes::<16>()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

fn valid_token(t: &str) -> bool {
    t.len() == 32 && t.bytes().all(|c| c.is_ascii_hexdigit())
}

fn clean_label(s: &str, max: usize) -> String {
    s.chars()
        .filter(|c| !c.is_control())
        .collect::<String>()
        .trim()
        .chars()
        .take(max)
        .collect()
}

pub struct Shared {
    rooms: Mutex<Rooms>,
}

impl Shared {
    fn code_of(head: &Head) -> Option<(&str, char, Vec<&str>)> {
        let mut it = head.path.trim_matches('/').split('/');
        let kind = it.next()?;
        let code = it.next()?;
        if code.len() != 8 || !code.bytes().all(|c| c.is_ascii_alphanumeric()) {
            return None;
        }
        let k = match kind {
            "m" => 'm',
            "b" => 'b',
            _ => return None,
        };
        Some((code, k, it.collect()))
    }

    fn body_cap_at(&self, head: &Head, now: Instant) -> usize {
        if head.method != "POST" {
            return 0;
        }
        let Some((code, k, rest)) = Self::code_of(head) else {
            return 0;
        };
        let g = lock(&self.rooms);
        match (k, rest.as_slice()) {
            ('m', ["up"])
                if g.mailbox
                    .as_ref()
                    .is_some_and(|m| !m.ended && m.code == code && now < m.expires) =>
            {
                MAX_FILE
            }
            ('b', ["card"]) if g.board.as_ref().is_some_and(|b| b.code == code) => 1024,
            ('b', ["join"]) | ('b', ["vote"])
                if g.board.as_ref().is_some_and(|b| b.code == code) =>
            {
                16
            }
            _ => 0,
        }
    }

    /// 업로드 몸을 읽기 전에 큐 한도(개수·바이트)에 맞춰 용량을 예약한다. 업로드가 아니면 `Ok(0)`.
    pub fn reserve_at(&self, head: &Head, now: Instant) -> Result<usize, Response> {
        if head.method != "POST" {
            return Ok(0);
        }
        let Some((code, 'm', rest)) = Self::code_of(head) else {
            return Ok(0);
        };
        if rest.as_slice() != ["up"] {
            return Ok(0);
        }
        let mut g = lock(&self.rooms);
        let Some(m) = g
            .mailbox
            .as_mut()
            .filter(|m| !m.ended && m.code == code && now < m.expires)
        else {
            return Ok(0);
        };
        let len = head.content_length;
        let pend: usize = m.pending.iter().map(|u| u.data.len()).sum();
        if len == 0 {
            return Ok(0);
        }
        if m.pending.len() + m.reserved_files >= MAX_PENDING_FILES
            || pend + m.reserved_bytes + len > MAX_PENDING_BYTES
        {
            return Err(Response::json(
                503,
                &json!({"ok": false, "message": "우편함이 가득 찼어요. 방장이 정리한 뒤 다시 올려 주세요."}),
            ));
        }
        m.reserved_files += 1;
        m.reserved_bytes += len;
        Ok(len)
    }

    /// `reserve_at`이 잡은 용량을 돌려놓는다.
    pub fn release_at(&self, head: &Head, reserved: usize) {
        if reserved == 0 {
            return;
        }
        let Some((code, _, _)) = Self::code_of(head) else {
            return;
        };
        let mut g = lock(&self.rooms);
        if let Some(m) = g.mailbox.as_mut().filter(|m| m.code == code) {
            m.reserved_files = m.reserved_files.saturating_sub(1);
            m.reserved_bytes = m.reserved_bytes.saturating_sub(reserved);
        }
    }

    pub fn handle_at(&self, peer: IpAddr, head: &Head, body: Vec<u8>, now: Instant) -> Response {
        let Some((code, k, rest)) = Self::code_of(head) else {
            return Response::not_found();
        };
        let mut g = lock(&self.rooms);
        match k {
            'm' => {
                let Some(m) = g.mailbox.as_mut().filter(|m| m.code == code) else {
                    return Response::not_found();
                };
                if m.ended || now >= m.expires {
                    return Response::text(410, "우편함이 닫혔어요.");
                }
                match (head.method.as_str(), rest.as_slice()) {
                    ("GET", []) => Response::html(
                        crate::webshare_pages::MAILBOX
                            .replace("%NOTICE%", crate::webshare_pages::NOTICE),
                    ),
                    ("GET", ["st"]) => {
                        let id = head.q("id").and_then(|s| s.parse::<u32>().ok());
                        let s = id.and_then(|i| m.state.get(&i)).copied();
                        let name = match s {
                            Some(UpState::Pending) => "pending",
                            Some(UpState::Saved) => "saved",
                            _ => "rejected",
                        };
                        Response::json(200, &json!({"state": name}))
                    }
                    ("POST", ["up"]) => Self::upload(m, peer, head, body),
                    _ => Response::not_found(),
                }
            }
            'b' => {
                let Some(b) = g.board.as_mut().filter(|b| b.code == code) else {
                    return Response::not_found();
                };
                if now >= b.expires {
                    b.closed = true;
                }
                match (head.method.as_str(), rest.as_slice()) {
                    ("GET", []) => Response::html(
                        crate::webshare_pages::BOARD
                            .replace("%NOTICE%", crate::webshare_pages::NOTICE),
                    ),
                    ("POST", ["join"]) => Self::join(b, peer),
                    ("GET", ["state"]) => Self::state(b, head, now),
                    ("POST", ["card"]) => Self::post_card(b, head, body),
                    ("POST", ["vote"]) => Self::vote(b, head),
                    _ => Response::not_found(),
                }
            }
            _ => Response::not_found(),
        }
    }

    fn upload(m: &mut Mailbox, peer: IpAddr, head: &Head, body: Vec<u8>) -> Response {
        let fail =
            |status: u16, msg: &str| Response::json(status, &json!({"ok": false, "message": msg}));
        let name = head
            .header("x-name")
            .and_then(pct_decode)
            .unwrap_or_default();
        let name = safe_name(&name, "");
        if name.is_empty() {
            return fail(400, "파일 이름이 올바르지 않아요.");
        }
        if blocked_ext(&name) || looks_executable(&body[..body.len().min(1024)]) {
            return fail(403, "실행 파일은 올릴 수 없어요.");
        }
        if body.is_empty() {
            return fail(400, "빈 파일이에요.");
        }
        let sender = head
            .header("x-sender")
            .and_then(pct_decode)
            .map(|s| clean_label(&s, 20))
            .unwrap_or_default();
        if sender.is_empty() {
            return fail(400, "이름을 적어 주세요.");
        }
        let subject = head
            .header("x-subject")
            .and_then(pct_decode)
            .map(|s| clean_label(&s, 20))
            .unwrap_or_default();
        let pend_bytes: usize = m.pending.iter().map(|u| u.data.len()).sum();
        // 예약분에는 이 요청 자신이 들어 있다(예약 없이 불린 경우엔 자기 몫만 센다).
        if m.pending.len() + m.reserved_files.max(1) > MAX_PENDING_FILES
            || pend_bytes + m.reserved_bytes.max(body.len()) > MAX_PENDING_BYTES
        {
            return fail(
                503,
                "우편함이 가득 찼어요. 방장이 정리한 뒤 다시 올려 주세요.",
            );
        }
        let n = m.per_ip.entry(peer).or_insert(0);
        if *n >= MAX_UPLOADS_PER_IP {
            return fail(429, "이 기기에서 올릴 수 있는 개수를 넘었어요.");
        }
        *n += 1;
        m.next_id += 1;
        let id = m.next_id;
        m.state.insert(id, UpState::Pending);
        m.pending.push(Upload {
            id,
            name,
            sender,
            subject,
            data: body,
        });
        Response::json(200, &json!({"ok": true, "id": id}))
    }

    fn join(b: &mut Board, peer: IpAddr) -> Response {
        let fail = |msg: &str| Response::json(403, &json!({"message": msg}));
        if b.people.len() >= MAX_PEOPLE {
            return fail("참가자가 가득 찼어요.");
        }
        let n = b.per_ip.entry(peer).or_insert(0);
        if *n >= MAX_TOKENS_PER_IP {
            return fail("이 기기에서 참여할 수 있는 횟수를 넘었어요.");
        }
        *n += 1;
        let t = new_token();
        b.people.insert(
            t.clone(),
            Person {
                posted: 0,
                vote: None,
            },
        );
        Response::json(
            200,
            &json!({"token": t, "anonymous": b.anonymous, "moderate": b.moderate}),
        )
    }

    fn token<'a>(b: &Board, head: &'a Head) -> Option<&'a str> {
        head.header("x-token")
            .filter(|t| valid_token(t) && b.people.contains_key(*t))
    }

    fn state(b: &mut Board, head: &Head, now: Instant) -> Response {
        let Some(tok) = Self::token(b, head) else {
            return Response::json(403, &json!({"message": "다시 참여해 주세요."}));
        };
        b.ensure_groups();
        let b = &*b;
        let me = &b.people[tok];
        let votes = vote_counts(b);
        let shown: Vec<&Card> = b
            .cards
            .iter()
            .filter(|c| c.approved || c.token == tok)
            .collect();
        let mut groups: Vec<(usize, Vec<Value>, u32)> = Vec::new();
        for (i, c) in shown.iter().enumerate() {
            let v = votes.get(&c.id).copied().unwrap_or(0);
            let item = json!({"id": c.id, "text": c.text, "votes": v, "pending": !c.approved,
                "nick": if b.anonymous || c.nick.is_empty() { Value::Null } else { json!(c.nick) },
                "mine_vote": me.vote == Some(c.id)});
            let gi = b.gid.get(&c.id).copied().unwrap_or(i);
            match groups.iter_mut().find(|g| g.0 == gi) {
                Some(g) => {
                    g.1.push(item);
                    g.2 += v;
                }
                None => groups.push((gi, vec![item], v)),
            }
        }
        groups.sort_by_key(|g| std::cmp::Reverse(g.2));
        let gj: Vec<Value> = groups
            .into_iter()
            .map(|(_, cards, v)| json!({"label": cards[0]["text"], "votes": v, "cards": cards}))
            .collect();
        Response::json(
            200,
            &json!({"anonymous": b.anonymous, "closed": b.closed, "expires_in": b.expires.saturating_duration_since(now).as_secs(),
                "me": {"vote": me.vote, "posted": me.posted, "max_cards": MAX_CARDS_PER_PERSON}, "groups": gj}),
        )
    }

    fn post_card(b: &mut Board, head: &Head, body: Vec<u8>) -> Response {
        let fail = |msg: &str| Response::json(200, &json!({"ok": false, "message": msg}));
        let Some(tok) = Self::token(b, head).map(str::to_string) else {
            return Response::json(403, &json!({"ok": false, "message": "다시 참여해 주세요."}));
        };
        if b.closed {
            return fail("마감됐어요.");
        }
        let Ok(text) = String::from_utf8(body) else {
            return fail("글을 읽지 못했어요.");
        };
        let text: String = text
            .chars()
            .map(|c| if c.is_control() { ' ' } else { c })
            .collect();
        let text = text.split_whitespace().collect::<Vec<_>>().join(" ");
        if text.is_empty() || text.chars().count() > MAX_CARD_CHARS {
            return fail("1~140자로 적어 주세요.");
        }
        if b.cards.len() >= MAX_CARDS {
            return fail("의견이 가득 찼어요.");
        }
        if b.cards
            .iter()
            .any(|c| c.token == tok && norm(&c.text) == norm(&text))
        {
            return fail("같은 의견을 이미 올렸어요.");
        }
        let p = b.people.get_mut(&tok).expect("token checked");
        if p.posted >= MAX_CARDS_PER_PERSON {
            return fail("한 사람이 올릴 수 있는 의견 수를 넘었어요.");
        }
        p.posted += 1;
        let nick = if b.anonymous {
            String::new()
        } else {
            head.header("x-nick")
                .and_then(pct_decode)
                .map(|s| clean_label(&s, 12))
                .unwrap_or_default()
        };
        b.next_id += 1;
        let id = b.next_id;
        let approved = !b.moderate;
        b.cards_ver += 1;
        b.cards.push(Card {
            id,
            text,
            token: tok,
            nick,
            approved,
        });
        Response::json(200, &json!({"ok": true, "pending": !approved}))
    }

    fn vote(b: &mut Board, head: &Head) -> Response {
        let fail = |msg: &str| Response::json(200, &json!({"ok": false, "message": msg}));
        let Some(tok) = Self::token(b, head).map(str::to_string) else {
            return Response::json(403, &json!({"ok": false, "message": "다시 참여해 주세요."}));
        };
        if b.closed {
            return fail("마감됐어요.");
        }
        let Some(id) = head.q("card").and_then(|s| s.parse::<u32>().ok()) else {
            return fail("의견을 고르지 못했어요.");
        };
        if !b.cards.iter().any(|c| c.id == id && c.approved) {
            return fail("없는 의견이에요.");
        }
        // 한 사람 한 표: 같은 의견을 다시 누르면 취소, 다른 의견을 누르면 표를 옮긴다.
        let p = b.people.get_mut(&tok).expect("token checked");
        p.vote = if p.vote == Some(id) { None } else { Some(id) };
        Response::json(200, &json!({"ok": true}))
    }
}

fn vote_counts(b: &Board) -> HashMap<u32, u32> {
    let mut m = HashMap::new();
    for p in b.people.values() {
        if let Some(v) = p.vote {
            *m.entry(v).or_insert(0) += 1;
        }
    }
    m
}

struct WebRouter(Arc<Shared>);

impl Router for WebRouter {
    fn body_cap(&self, head: &Head) -> usize {
        self.0.body_cap_at(head, Instant::now())
    }
    fn handle(&self, peer: IpAddr, head: &Head, body: Vec<u8>) -> Response {
        self.0.handle_at(peer, head, body, Instant::now())
    }
    fn reserve(&self, head: &Head) -> Result<usize, Response> {
        self.0.reserve_at(head, Instant::now())
    }
    fn release(&self, head: &Head, reserved: usize) {
        self.0.release_at(head, reserved)
    }
}

// ───────────────────────── 화면용 상태·서비스 ─────────────────────────

#[derive(Clone, Debug, serde::Serialize)]
pub struct RoomInfo {
    pub kind: String,
    pub url: String,
    pub code: String,
    pub qr_svg: String,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct UploadView {
    pub id: u32,
    pub name: String,
    pub sender: String,
    pub subject: String,
    pub size: usize,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct MailboxView {
    pub info: RoomInfo,
    pub expires_in: u64,
    pub ended: bool,
    pub pending: Vec<UploadView>,
    pub saved: Vec<(String, String, String)>,
    /// 방장이 적어 둔 제출자 중 아직 파일을 올리지 않은 사람.
    pub missing: Vec<String>,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct CardView {
    pub id: u32,
    pub text: String,
    pub votes: u32,
    pub approved: bool,
    pub nick: String,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct GroupView {
    pub label: String,
    pub votes: u32,
    pub cards: Vec<CardView>,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct BoardView {
    pub info: RoomInfo,
    pub expires_in: u64,
    pub closed: bool,
    pub anonymous: bool,
    pub moderate: bool,
    pub people: usize,
    pub voted: usize,
    pub groups: Vec<GroupView>,
    pub can_extend: bool,
}

#[derive(Clone, Debug, serde::Serialize)]
pub struct ShareView {
    pub enabled: bool,
    pub serving: bool,
    pub mailbox: Option<MailboxView>,
    pub board: Option<BoardView>,
}

pub struct ShareService {
    backend: Arc<dyn ShareBackend>,
    enabled: AtomicBool,
    shared: Arc<Shared>,
    server: Mutex<Option<ServerHandle>>,
    addr: Mutex<Option<SocketAddr>>,
}

fn qr_svg(payload: &str) -> String {
    let Ok(qr) = qrcode::QrCode::new(payload.as_bytes()) else {
        return String::new();
    };
    let svg = qr
        .render::<qrcode::render::svg::Color<'_>>()
        .min_dimensions(200, 200)
        .quiet_zone(true)
        .dark_color(qrcode::render::svg::Color("#000000"))
        .light_color(qrcode::render::svg::Color("#ffffff"))
        .build();
    svg.find("<svg")
        .map(|i| svg[i..].to_string())
        .unwrap_or(svg)
}

impl ShareService {
    pub fn new(backend: Arc<dyn ShareBackend>, enabled: bool) -> Arc<ShareService> {
        Arc::new(ShareService {
            backend,
            enabled: AtomicBool::new(enabled),
            shared: Arc::new(Shared {
                rooms: Mutex::new(Rooms::default()),
            }),
            server: Mutex::new(None),
            addr: Mutex::new(None),
        })
    }

    pub fn enabled(&self) -> bool {
        self.enabled.load(Ordering::SeqCst)
    }

    pub fn set_enabled(&self, on: bool) {
        self.enabled.store(on, Ordering::SeqCst);
        if !on {
            self.close_all();
        }
    }

    pub fn close_all(&self) {
        *lock(&self.shared.rooms) = Rooms::default();
        *lock(&self.server) = None; // Drop으로 서버 멈춤
        *lock(&self.addr) = None;
    }

    fn ensure_server(&self) -> Result<SocketAddr, String> {
        if let Some(a) = *lock(&self.addr) {
            return Ok(a);
        }
        let ip = self
            .backend
            .lan_ip()
            .ok_or("같은 Wi-Fi 주소를 찾지 못했어요. Wi-Fi나 핫스팟에 연결해 주세요.")?;
        let h = websrv::start(ip, Arc::new(WebRouter(self.shared.clone())))?;
        let a = h.addr;
        *lock(&self.server) = Some(h);
        *lock(&self.addr) = Some(a);
        Ok(a)
    }

    fn info(&self, kind: &str, path: &str, code: &str, a: SocketAddr) -> RoomInfo {
        let url = format!("http://{}:{}/{}/{}/", a.ip(), a.port(), path, code);
        RoomInfo {
            kind: kind.into(),
            qr_svg: qr_svg(&url),
            url,
            code: code.into(),
        }
    }

    pub fn start_mailbox(&self, expected: &[String]) -> Result<RoomInfo, String> {
        if !self.enabled() {
            return Err("먼저 '임시 웹 공유' 스위치를 켜 주세요.".into());
        }
        let a = self.ensure_server()?;
        let code = new_code();
        let mut g = lock(&self.shared.rooms);
        if g.mailbox.as_ref().is_some_and(|m| !m.ended) {
            return Err("이미 열린 우편함이 있어요. 먼저 닫아 주세요.".into());
        }
        let expected: Vec<String> = expected
            .iter()
            .map(|s| clean_label(s, 20))
            .filter(|s| !s.is_empty())
            .take(60)
            .collect();
        g.mailbox = Some(Mailbox {
            code: code.clone(),
            expires: Instant::now() + ROOM_TTL,
            expected,
            pending: vec![],
            state: HashMap::new(),
            saved: vec![],
            per_ip: HashMap::new(),
            next_id: 0,
            ended: false,
            reserved_files: 0,
            reserved_bytes: 0,
        });
        drop(g);
        Ok(self.info("mailbox", "m", &code, a))
    }

    pub fn start_board(&self, anonymous: bool, moderate: bool) -> Result<RoomInfo, String> {
        if !self.enabled() {
            return Err("먼저 '임시 웹 공유' 스위치를 켜 주세요.".into());
        }
        let a = self.ensure_server()?;
        let code = new_code();
        let mut g = lock(&self.shared.rooms);
        if g.board.as_ref().is_some_and(|b| !b.closed) {
            return Err("이미 열린 모둠판이 있어요. 먼저 닫아 주세요.".into());
        }
        g.board = Some(Board {
            code: code.clone(),
            expires: Instant::now() + ROOM_TTL,
            anonymous,
            moderate,
            closed: false,
            extends: 0,
            cards: vec![],
            people: HashMap::new(),
            per_ip: HashMap::new(),
            next_id: 0,
            cards_ver: 1,
            gid_ver: 0,
            gid: HashMap::new(),
        });
        drop(g);
        Ok(self.info("board", "b", &code, a))
    }

    /// 방장이 [저장]: 대기 중인 파일을 새 파일로 저장한다. 성공하면 저장 위치.
    pub fn approve_upload(&self, id: u32) -> Result<String, String> {
        let up = {
            let mut g = lock(&self.shared.rooms);
            let m = g.mailbox.as_mut().ok_or("우편함이 없어요.")?;
            let i = m
                .pending
                .iter()
                .position(|u| u.id == id)
                .ok_or("이미 처리했거나 없는 파일이에요.")?;
            m.pending.remove(i)
        };
        let folder = format!("우편함/{}", safe_name(&up.subject, "과목없음"));
        let place = match self.backend.save(&folder, &up.name, &up.data) {
            Ok(p) => p,
            Err(e) => {
                // 저장 실패: 다시 시도할 수 있게 대기 목록으로 되돌린다.
                if let Some(m) = lock(&self.shared.rooms).mailbox.as_mut() {
                    m.pending.push(up);
                }
                return Err(e);
            }
        };
        let mut g = lock(&self.shared.rooms);
        if let Some(m) = g.mailbox.as_mut() {
            m.state.insert(id, UpState::Saved);
            m.saved.push((up.sender, up.name, place.clone()));
        }
        Ok(place)
    }

    pub fn reject_upload(&self, id: u32) -> bool {
        let mut g = lock(&self.shared.rooms);
        let Some(m) = g.mailbox.as_mut() else {
            return false;
        };
        let n = m.pending.len();
        m.pending.retain(|u| u.id != id);
        m.state.insert(id, UpState::Rejected);
        m.pending.len() != n
    }

    pub fn close_mailbox(&self) {
        {
            let mut g = lock(&self.shared.rooms);
            if let Some(m) = g.mailbox.as_mut() {
                m.ended = true;
                m.pending.clear(); // 승인 안 된 파일은 저장 없이 버린다
            }
        }
        self.stop_if_idle();
    }

    pub fn approve_card(&self, id: u32, ok: bool) -> bool {
        let mut g = lock(&self.shared.rooms);
        let Some(b) = g.board.as_mut() else {
            return false;
        };
        if ok {
            match b.cards.iter_mut().find(|c| c.id == id) {
                Some(c) => {
                    c.approved = true;
                    true
                }
                None => false,
            }
        } else {
            let n = b.cards.len();
            b.cards.retain(|c| c.id != id);
            b.cards_ver += 1;
            for p in b.people.values_mut() {
                if p.vote == Some(id) {
                    p.vote = None;
                }
            }
            b.cards.len() != n
        }
    }

    pub fn close_board(&self) {
        {
            let mut g = lock(&self.shared.rooms);
            if let Some(b) = g.board.as_mut() {
                b.closed = true;
            }
        }
        self.stop_if_idle();
    }

    /// 모둠판 +10분(최대 2번).
    pub fn extend_board(&self) -> bool {
        let mut g = lock(&self.shared.rooms);
        match g.board.as_mut() {
            Some(b) if !b.closed && b.extends < MAX_EXTENDS => {
                b.extends += 1;
                b.expires += ROOM_TTL;
                true
            }
            _ => false,
        }
    }

    /// 투표 결과를 글로 만들어 `다운로드/LinkBridge/모둠판`에 새 파일로 저장한다. 익명 모드면 이름은 쓰지 않는다.
    pub fn save_board_result(&self, stamp: &str) -> Result<String, String> {
        let text = {
            let g = lock(&self.shared.rooms);
            let b = g.board.as_ref().ok_or("모둠판이 없어요.")?;
            board_result_text(b)
        };
        self.backend.save(
            "모둠판",
            &format!("결과-{}.txt", safe_name(stamp, "now")),
            text.as_bytes(),
        )
    }

    fn stop_if_idle(&self) {
        let idle = {
            let g = lock(&self.shared.rooms);
            g.mailbox.as_ref().is_none_or(|m| m.ended) && g.board.as_ref().is_none_or(|b| b.closed)
        };
        if idle {
            *lock(&self.server) = None;
            *lock(&self.addr) = None;
        }
    }

    /// 1초마다: 만료된 방을 닫고, 열린 방이 없으면 서버를 멈춘다.
    pub fn tick(&self) {
        self.tick_at(Instant::now());
    }

    pub fn tick_at(&self, now: Instant) {
        {
            let mut g = lock(&self.shared.rooms);
            if let Some(m) = g.mailbox.as_mut() {
                if !m.ended && now >= m.expires {
                    m.ended = true;
                    m.pending.clear();
                }
            }
            if let Some(b) = g.board.as_mut() {
                if !b.closed && now >= b.expires {
                    b.closed = true;
                }
            }
        }
        self.stop_if_idle();
    }

    pub fn view(&self) -> ShareView {
        let now = Instant::now();
        let a = *lock(&self.addr);
        let mut g = lock(&self.shared.rooms);
        if let Some(b) = g.board.as_mut() {
            b.ensure_groups();
        }
        let mk = |kind: &str, path: &str, code: &str| -> RoomInfo {
            match a {
                Some(a) => self.info(kind, path, code, a),
                // 서버가 이미 멈춘 방: 주소 없이 코드만
                None => RoomInfo {
                    kind: kind.into(),
                    url: String::new(),
                    code: code.into(),
                    qr_svg: String::new(),
                },
            }
        };
        let mailbox = g.mailbox.as_ref().map(|m| {
            let got: HashSet<String> = m
                .pending
                .iter()
                .map(|u| u.sender.to_lowercase())
                .chain(m.saved.iter().map(|s| s.0.to_lowercase()))
                .collect();
            MailboxView {
                info: mk("mailbox", "m", &m.code),
                expires_in: m.expires.saturating_duration_since(now).as_secs(),
                ended: m.ended,
                pending: m
                    .pending
                    .iter()
                    .map(|u| UploadView {
                        id: u.id,
                        name: u.name.clone(),
                        sender: u.sender.clone(),
                        subject: u.subject.clone(),
                        size: u.data.len(),
                    })
                    .collect(),
                saved: m.saved.clone(),
                missing: m
                    .expected
                    .iter()
                    .filter(|e| !got.contains(&e.to_lowercase()))
                    .cloned()
                    .collect(),
            }
        });
        let board = g.board.as_ref().map(|b| {
            let votes = vote_counts(b);
            let mut groups: Vec<(usize, GroupView)> = Vec::new();
            for (i, c) in b.cards.iter().enumerate() {
                let v = votes.get(&c.id).copied().unwrap_or(0);
                let cv = CardView {
                    id: c.id,
                    text: c.text.clone(),
                    votes: v,
                    approved: c.approved,
                    nick: if b.anonymous {
                        String::new()
                    } else {
                        c.nick.clone()
                    },
                };
                let gi = b.gid.get(&c.id).copied().unwrap_or(i);
                match groups.iter_mut().find(|x| x.0 == gi) {
                    Some(x) => {
                        x.1.votes += if c.approved { v } else { 0 };
                        x.1.cards.push(cv);
                    }
                    None => groups.push((
                        gi,
                        GroupView {
                            label: c.text.clone(),
                            votes: if c.approved { v } else { 0 },
                            cards: vec![cv],
                        },
                    )),
                }
            }
            let mut gv: Vec<GroupView> = groups.into_iter().map(|x| x.1).collect();
            gv.sort_by_key(|g| std::cmp::Reverse(g.votes));
            BoardView {
                info: mk("board", "b", &b.code),
                expires_in: b.expires.saturating_duration_since(now).as_secs(),
                closed: b.closed,
                anonymous: b.anonymous,
                moderate: b.moderate,
                people: b.people.len(),
                voted: b.people.values().filter(|p| p.vote.is_some()).count(),
                groups: gv,
                can_extend: !b.closed && b.extends < MAX_EXTENDS,
            }
        });
        ShareView {
            enabled: self.enabled(),
            serving: a.is_some(),
            mailbox,
            board,
        }
    }
}

/// 결과 글: 묶음별 표 수 순위. 익명 모드면 작성자 이름 없음.
fn board_result_text(b: &Board) -> String {
    let votes = vote_counts(b);
    let cards: Vec<&Card> = b.cards.iter().filter(|c| c.approved).collect();
    let texts: Vec<String> = cards.iter().map(|c| c.text.clone()).collect();
    let gid = group_ids(&texts);
    let mut groups: Vec<(usize, u32, Vec<String>)> = Vec::new();
    for (i, c) in cards.iter().enumerate() {
        let v = votes.get(&c.id).copied().unwrap_or(0);
        let line = if b.anonymous || c.nick.is_empty() {
            c.text.clone()
        } else {
            format!("{} ({})", c.text, c.nick)
        };
        match groups.iter_mut().find(|g| g.0 == gid[i]) {
            Some(g) => {
                g.1 += v;
                g.2.push(line);
            }
            None => groups.push((gid[i], v, vec![line])),
        }
    }
    groups.sort_by_key(|g| std::cmp::Reverse(g.1));
    let mut s = String::from("모둠판 결과\n");
    if b.anonymous {
        s.push_str("(익명 모드)\n");
    }
    s.push_str(&format!(
        "참가 {}명, 투표 {}명\n\n",
        b.people.len(),
        b.people.values().filter(|p| p.vote.is_some()).count()
    ));
    for (n, (_, v, lines)) in groups.iter().enumerate() {
        s.push_str(&format!("{}위  {}표  {}\n", n + 1, v, lines[0]));
        for l in &lines[1..] {
            s.push_str(&format!("      비슷한 의견: {l}\n"));
        }
    }
    s
}

#[cfg(test)]
#[path = "webshare_tests.rs"]
mod tests;
