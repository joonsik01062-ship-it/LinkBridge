//! 최저가 찾기: 다나와 검색 화면을 열고, 화면의 글을 읽어(UI Automation) 말한 물건의 가장 싼 값을 말한다.
//! 페이지의 글은 **믿을 수 없는 자료**다: 값과 상품 이름을 골라 말할 뿐, 거기 적힌 말을 따르거나 누르지 않는다.
//! 조금이라도 헷갈리면 값을 지어내지 않고 "확실하지 않아요"라고 한다. 결제·로그인·장바구니는 하지 않는다.
use super::*;
use std::fmt::Write as _;

/// 상품 이름으로 볼 링크의 글자 수(띄어쓰기·기호 뺀).
const TITLE_MIN: usize = 8;
/// 화면이 다 뜨고 두 번 똑같이 읽힐 때까지 기다리는 한도.
const READ_MS: u64 = 12_000;
const AGAIN_MS: u64 = 1_200;

const UNSURE: &str = "최저가는 확실하지 않아요. 노트북 화면을 봐 주세요.";

const NO_WORD: &str = "말한 낱말이 이름에 없음";

/// 말하지 않았는데 이름에 있으면 다른 물건(딸린 것).
const EXTRAS: &[&str] = &[
    "케이스",
    "커버",
    "필름",
    "강화유리",
    "보호",
    "거치대",
    "받침",
    "충전기",
    "충전독",
    "케이블",
    "어댑터",
    "젠더",
    "스트랩",
    "파우치",
    "가방",
    "스킨",
    "스티커",
    "키링",
    "이어팁",
    "이어캡",
    "호환",
    "전용",
    "리필",
    "부품",
    "교체용",
    "키스킨",
    "액세서리",
    "악세사리",
    "보관함",
    "클립",
    "홀더",
    "렌즈",
];
/// 말하지 않았는데 있으면 다른 조건(중고·빌리기·통신사 가격).
const TERMS: &[&str] = &[
    "중고",
    "리퍼",
    "반품",
    "전시",
    "진열",
    "렌탈",
    "렌트",
    "대여",
    "구독",
    "약정",
    "번호이동",
    "기기변경",
    "신규가입",
    "공시",
    "요금제",
    "할부",
];
/// 말하지 않았는데 있으면 다른 모델. 영어는 앞뒤가 영어가 아닐 때만.
const MODELS: &[&str] = &[
    "울트라",
    "플러스",
    "프로",
    "맥스",
    "미니",
    "엣지",
    "라이트",
    "+",
];
const MODELS_EN: &[&str] = &[
    "ultra", "plus", "pro", "max", "mini", "edge", "fe", "se", "lite",
];
/// 모델 이름처럼 보이지만 아닌 낱말.
const NOT_MODELS: &[&str] = &[
    "프로세서",
    "프로젝터",
    "프로그램",
    "프로모션",
    "백라이트",
    "라이트닝",
];
/// 상품 이름이 아닌 링크.
const NOT_TITLE: &[&str] = &[
    "더보기",
    "상품비교",
    "비교하기",
    "관심상품",
    "장바구니",
    "바로가기",
    "상품평",
    "상품의견",
    "카드혜택",
    "카드할인",
    "쇼핑몰",
    "판매처",
    "가격정보",
];

/// 견주기 좋게: 글자·숫자·'+'만, 그 앞에 띈 것이 있었는지와 함께.
struct Flat {
    c: Vec<char>,
    gap: Vec<bool>,
}

fn flat(s: &str) -> Flat {
    let (mut c, mut gap, mut space) = (Vec::new(), Vec::new(), true);
    for x in s.chars().flat_map(char::to_lowercase) {
        if x.is_alphanumeric() || x == '+' {
            c.push(x);
            gap.push(space);
            space = false;
        } else {
            space = true;
        }
    }
    Flat { c, gap }
}

impl Flat {
    fn text(&self) -> String {
        self.c.iter().collect()
    }
    /// 낱말이 들어 있나. 숫자로 끝나거나 시작하면 붙은 숫자가 더 있으면 안 된다("s2"는 "s25"가 아니다).
    fn has(&self, token: &[char]) -> bool {
        let n = token.len();
        if n == 0 || n > self.c.len() {
            return false;
        }
        (0..=self.c.len() - n).any(|i| {
            let head = i == 0
                || self.gap[i]
                || !(token[0].is_ascii_digit() && self.c[i - 1].is_ascii_digit());
            let j = i + n;
            let tail = j == self.c.len()
                || self.gap[j]
                || !(token[n - 1].is_ascii_digit() && self.c[j].is_ascii_digit());
            head && tail && self.c[i..j] == *token
        })
    }
    /// 영어 낱말이 따로 있나(앞뒤에 영어가 붙어 있지 않다).
    fn word(&self, w: &str) -> bool {
        let w: Vec<char> = w.chars().collect();
        let n = w.len();
        if n > self.c.len() {
            return false;
        }
        (0..=self.c.len() - n).any(|i| {
            let j = i + n;
            self.c[i..j] == *w
                && (i == 0 || self.gap[i] || !self.c[i - 1].is_ascii_alphabetic())
                && (j == self.c.len() || self.gap[j] || !self.c[j].is_ascii_alphabetic())
        })
    }
}

/// 말한 물건.
pub(super) struct Want {
    tokens: Vec<Vec<char>>,
    all: Flat,
}

/// "256gb"·"1tb" 같은 담는 크기인가.
fn size_token(t: &str) -> bool {
    let d = t
        .trim_end_matches("gb")
        .trim_end_matches("tb")
        .trim_end_matches("기가");
    d.len() < t.len() && !d.is_empty() && d.chars().all(|c| c.is_ascii_digit())
}

/// 글 속의 담는 크기들.
fn sizes(f: &Flat) -> Vec<String> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < f.c.len() {
        if !f.c[i].is_ascii_digit() {
            i += 1;
            continue;
        }
        let mut j = i;
        while j < f.c.len() && f.c[j].is_ascii_digit() && (j == i || !f.gap[j]) {
            j += 1;
        }
        let unit: String = f.c[j..f.c.len().min(j + 2)].iter().collect();
        if unit == "gb" || unit == "tb" {
            out.push(f.c[i..j].iter().collect::<String>() + &unit);
        }
        i = j;
    }
    out
}

impl Want {
    pub(super) fn new(q: &str) -> Want {
        let tokens = q
            .split_whitespace()
            .map(|t| flat(&t.replace("기가", "GB")).c)
            .filter(|t| !t.is_empty())
            .collect();
        Want {
            tokens,
            all: flat(&q.replace("기가", "GB")),
        }
    }

    /// 이 상품 이름(과 그 줄의 글)이 다른 물건인 까닭. 맞으면 `None`.
    pub(super) fn other(&self, title: &str, row: &str) -> Option<&'static str> {
        let (t, r) = (flat(title), flat(row));
        let said = self.all.text();
        let title_text = t.text();
        for tok in &self.tokens {
            let s: String = tok.iter().collect();
            let found = t.has(tok) || (size_token(&s) && r.has(tok));
            if !found {
                return Some(NO_WORD);
            }
        }
        // 담는 크기를 말했으면 그 줄에 다른 크기만 있는 값은 뺀다.
        let mine: Vec<String> = sizes(&self.all);
        let here = sizes(&r);
        if !mine.is_empty() && !here.is_empty() && !here.iter().any(|x| mine.contains(x)) {
            return Some("다른 용량");
        }
        let row_text = r.text();
        let new = |w: &str, hay: &str| hay.contains(w) && !said.contains(w);
        if TERMS
            .iter()
            .any(|w| new(w, &title_text) || new(w, &row_text))
        {
            return Some("중고·렌탈·약정 같은 다른 조건");
        }
        if EXTRAS.iter().any(|w| new(w, &title_text)) {
            return Some("딸린 물건(액세서리)");
        }
        let mut name = title_text.clone();
        for w in NOT_MODELS {
            name = name.replace(w, " ");
        }
        let air = ["아이폰에어", "아이패드에어", "맥북에어"]
            .iter()
            .any(|w| new(w, &name));
        if air
            || MODELS.iter().any(|w| new(w, &name))
            || MODELS_EN.iter().any(|w| t.word(w) && !self.all.word(w))
        {
            return Some("다른 모델(울트라·프로 같은 말)");
        }
        None
    }

    /// 한 칸의 이름들 가운데 말한 물건인 것. 말한 낱말이 다 든 이름 중 하나라도 다른 물건 말이 있으면 뺀다.
    fn judge(&self, names: &[String], row: &str, before: &str) -> Result<String, &'static str> {
        let near = flat(before).text();
        let said = self.all.text();
        // "중고 보상" 같은 말이 아니라 값 바로 앞에 붙은 조건만 본다.
        if TERMS.iter().any(|w| near.ends_with(w) && !said.contains(w)) {
            return Err("중고·렌탈·약정 같은 다른 조건");
        }
        let mut good = None;
        let mut first = None;
        for n in names {
            match self.other(n, row) {
                None => good = good.or_else(|| Some(n.clone())),
                Some(NO_WORD) => {
                    first.get_or_insert(NO_WORD);
                }
                Some(why) => return Err(why),
            }
        }
        good.ok_or_else(|| first.unwrap_or(NO_WORD))
    }

    /// 말한 낱말이 하나라도 있나(기록에는 이런 것만 남긴다).
    fn near(&self, title: &str) -> bool {
        let t = flat(title);
        self.tokens.iter().any(|x| t.has(x))
    }
}

/// 나무를 편 것.
struct El<'a> {
    node: &'a PageNode,
    parent: usize,
    kids: Vec<usize>,
    /// 이 아래의 글 조각 자리(시작, 끝).
    span: (usize, usize),
    /// 이 아래(자신 포함)에 상품 이름 링크·값이 있나.
    title: bool,
    price: bool,
}

struct Doc<'a> {
    els: Vec<El<'a>>,
    /// (글, 그 글이 적힌 마디).
    leaves: Vec<(&'a str, usize)>,
}

fn title_like(name: &str) -> bool {
    let f = flat(name);
    let text = f.text();
    f.c.len() >= TITLE_MIN
        && f.c.iter().any(|c| c.is_alphabetic())
        && prices_in(name).is_empty()
        && !NOT_TITLE.iter().any(|w| text.contains(w))
        && !text.ends_with('몰')
        && !text.ends_with("스토어")
}

fn walk<'a>(d: &mut Doc<'a>, node: &'a PageNode, parent: usize) -> usize {
    let me = d.els.len();
    d.els.push(El {
        node,
        parent,
        kids: Vec::new(),
        span: (d.leaves.len(), 0),
        title: node.link && title_like(&node.name),
        price: false,
    });
    if node.kids.is_empty() && !node.name.trim().is_empty() {
        d.leaves.push((node.name.trim(), me));
    }
    for k in &node.kids {
        let i = walk(d, k, me);
        d.els[me].kids.push(i);
        d.els[me].title |= d.els[i].title;
    }
    d.els[me].span.1 = d.leaves.len();
    me
}

/// 글 속의 "1,234,000원"들: (값, 시작, 끝).
fn prices_in(s: &str) -> Vec<(u64, usize, usize)> {
    let b = s.as_bytes();
    let mut out = Vec::new();
    let mut i = 0;
    while i < b.len() {
        if !b[i].is_ascii_digit() {
            i += 1;
            continue;
        }
        let start = i;
        while i < b.len() && (b[i].is_ascii_digit() || b[i] == b',') {
            i += 1;
        }
        let mut j = i;
        while j < b.len() && b[j] == b' ' {
            j += 1;
        }
        if s[j..].starts_with('원') {
            if let Some(v) = number(&s[start..i]) {
                out.push((v, start, j + '원'.len_utf8()));
            }
        }
    }
    out
}

/// 쉼표가 있으면 세 자리씩 맞아야 값이다.
fn number(s: &str) -> Option<u64> {
    let mut g = s.split(',');
    let first = g.next()?;
    let rest: Vec<&str> = g.collect();
    if first.is_empty()
        || (!rest.is_empty() && (first.len() > 3 || rest.iter().any(|x| x.len() != 3)))
    {
        return None;
    }
    let digits = first.to_string() + &rest.concat();
    (digits.len() <= 10).then(|| digits.parse().ok()).flatten()
}

/// 값 앞뒤의 글로 보아 물건값이 아닌가(월 요금·배송비·적립·할인액).
fn not_a_price(before: &str, after: &str) -> bool {
    let squeeze = |s: &str| s.chars().filter(|c| !c.is_whitespace()).collect::<String>();
    let b = squeeze(before);
    let tail: String = {
        let v: Vec<char> = b.chars().collect();
        v[v.len().saturating_sub(8)..].iter().collect()
    };
    let tail = tail.trim_end_matches([':', '(', '-', '+', '약']);
    const BEFORE: &[&str] = &[
        "월",
        "월납",
        "배송비",
        "배송료",
        "적립",
        "적립금",
        "할인",
        "쿠폰",
        "포인트",
        "당",
        "정가",
        "추가",
        "혜택",
        "캐시",
        "캐시백",
        "보증금",
        "설치비",
    ];
    let a = squeeze(after);
    const AFTER: &[&str] = &["/월", "적립", "할인", "캐시", "포인트", "페이백", "상당"];
    BEFORE.iter().any(|w| tail.ends_with(w)) || AFTER.iter().any(|w| a.starts_with(w))
}

/// 값 하나: (값, 그 글이 적힌 마디, 앞 글, 뒤 글).
fn find_prices(d: &Doc) -> Vec<(u64, usize, String, String)> {
    let mut out = Vec::new();
    let around = |i: usize| d.leaves.get(i).map_or("", |l| l.0);
    for (i, &(text, at)) in d.leaves.iter().enumerate() {
        let before = |upto: &str| {
            let prev = if i > 0 { around(i - 1) } else { "" };
            format!("{prev} {upto}")
        };
        for (v, s, e) in prices_in(text) {
            let after = format!("{} {}", &text[e..], around(i + 1));
            out.push((v, at, before(&text[..s]), after));
        }
        // "1,234,000" 다음 조각이 "원".
        let t = text.trim_end();
        let tail = t.len()
            - t.chars()
                .rev()
                .take_while(|c| c.is_ascii_digit() || *c == ',')
                .count();
        let next = around(i + 1);
        if tail < t.len() && next.starts_with('원') {
            if let Some(v) = number(&t[tail..]) {
                let after = format!("{} {}", &next['원'.len_utf8()..], around(i + 2));
                // 두 조각을 함께 감싼 마디.
                let both = d.els[at].parent;
                out.push((v, both, before(&t[..tail]), after));
            }
        }
    }
    out.retain(|p| p.0 >= 100);
    out
}

fn joined(d: &Doc, el: usize) -> String {
    let (a, b) = d.els[el].span;
    d.leaves[a..b]
        .iter()
        .map(|l| l.0)
        .collect::<Vec<_>>()
        .join(" ")
}

/// 이 마디 아래의 상품 이름들(화면 차례).
fn titles(d: &Doc, el: usize, out: &mut Vec<String>) {
    let e = &d.els[el];
    if !e.title {
        return;
    }
    if e.node.link && title_like(&e.node.name) {
        out.push(e.node.name.trim().to_string());
        return;
    }
    for &k in &e.kids {
        titles(d, k, out);
    }
}

/// 값이 속한 상품 칸: 위로 올라가다 처음 상품 이름이 있는 마디. 여러 상품을 함께 묶은 마디(목록)면 `None`.
fn card(d: &Doc, at: usize) -> Option<usize> {
    let (mut from, mut now) = (usize::MAX, at);
    loop {
        let e = &d.els[now];
        if e.title {
            let whole = |k: &usize| d.els[*k].title && d.els[*k].price;
            let others = e.kids.iter().filter(|k| **k != from && whole(k)).count();
            let many = e.kids.iter().filter(|k| whole(k)).count() >= 2;
            // 내가 올라온 쪽에는 이름이 없었다: 옆에 이름과 값을 다 가진 칸이 있으면 남의 이름이다.
            if many || (others >= 1 && from != usize::MAX) {
                return None;
            }
            return Some(now);
        }
        if now == 0 {
            return None;
        }
        from = now;
        now = e.parent;
    }
}

/// 고른 상품 하나.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct Found {
    pub price: u64,
    pub title: String,
    /// 값이 적힌 줄("256GB").
    pub row: String,
}

#[derive(Debug, Default, PartialEq, Eq)]
pub(super) struct Read {
    /// 상품 칸마다 가장 싼 값(싼 것부터).
    pub found: Vec<Found>,
    /// 다른 물건으로 본 것: (값, 이름, 까닭).
    pub left: Vec<(u64, String, &'static str)>,
    pub prices: usize,
    /// 어느 상품의 것인지 모르는 값.
    pub loose: usize,
    pub cut: bool,
    /// 상품 이름처럼 보인 링크 수(하나도 못 찾았을 때 까닭을 보려고).
    pub names: usize,
}

/// 페이지 나무에서 말한 물건의 값들을 고른다.
pub(super) fn read(want: &Want, tree: &PageTree) -> Read {
    let mut d = Doc {
        els: Vec::new(),
        leaves: Vec::new(),
    };
    walk(&mut d, &tree.root, 0);
    let prices = find_prices(&d);
    for p in &prices {
        let mut now = p.1;
        loop {
            d.els[now].price = true;
            if now == 0 {
                break;
            }
            now = d.els[now].parent;
        }
    }
    let mut out = Read {
        prices: prices.len(),
        cut: tree.cut,
        names: d
            .els
            .iter()
            .filter(|e| e.node.link && title_like(&e.node.name))
            .count(),
        ..Read::default()
    };
    let mut cards: Vec<(usize, Found)> = Vec::new();
    let real: Vec<_> = prices
        .into_iter()
        .filter(|p| !not_a_price(&p.2, &p.3))
        .collect();
    // 마디마다 그 아래 물건값 수: 값이 하나뿐인 가장 큰 마디가 그 값의 줄이다.
    let mut under = vec![0usize; d.els.len()];
    for p in &real {
        let mut now = p.1;
        loop {
            under[now] += 1;
            if now == 0 {
                break;
            }
            now = d.els[now].parent;
        }
    }
    for (price, at, before, _) in real {
        let Some(card) = card(&d, at) else {
            out.loose += 1;
            continue;
        };
        let mut names = Vec::new();
        titles(&d, card, &mut names);
        let Some(first) = names.first().cloned() else {
            out.loose += 1;
            continue;
        };
        let mut top = at;
        while top != card && d.els[top].parent != card && under[d.els[top].parent] == 1 {
            top = d.els[top].parent;
        }
        let row = if top == card {
            String::new()
        } else {
            joined(&d, top)
        };
        // 값 바로 앞의 말("중고")도 본다: 한 줄에 값이 둘이면 줄 글만으로는 안 보인다.
        match want.judge(&names, &row, &before) {
            Err(why) => {
                let title = first;
                if names.iter().any(|n| want.near(n))
                    && !out.left.iter().any(|l| l.1 == title && l.2 == why)
                {
                    out.left.push((price, title, why));
                }
            }
            Ok(title) => {
                let row = label(&row);
                let f = Found { price, title, row };
                match cards.iter_mut().find(|c| c.0 == card) {
                    Some(c) if price < c.1.price => c.1 = f,
                    Some(_) => {}
                    None => cards.push((card, f)),
                }
            }
        }
    }
    out.found = cards.into_iter().map(|c| c.1).collect();
    out.found.sort_by_key(|f| f.price);
    out
}

/// 줄의 글에서 값을 뺀 앞부분.
fn label(row: &str) -> String {
    let end = prices_in(row).first().map_or(row.len(), |p| p.1);
    // 목록 앞의 점("•"·"◦")은 뗀다.
    let t = row[..end]
        .trim_start_matches(|c: char| !c.is_alphanumeric())
        .trim();
    if t.chars().count() > 20 {
        String::new()
    } else {
        t.to_string()
    }
}

/// 가장 싼 값을 그대로 말해도 되나. 안 되면 까닭.
pub(super) fn doubt(r: &Read) -> Option<&'static str> {
    if r.found.is_empty() {
        return Some("말한 것과 딱 맞는 상품의 값을 찾지 못했어요.");
    }
    if r.cut {
        return Some("화면이 너무 커서 다 읽지 못했어요.");
    }
    let low = r.found[0].price;
    let mid = r.found[r.found.len() / 2].price;
    let top = r.found[r.found.len() - 1].price;
    if (r.found.len() >= 3 && low * 2 < mid) || (r.found.len() == 2 && low * 5 < top * 2) {
        return Some("하나만 유난히 싸서 다른 물건일 수 있어요.");
    }
    None
}

/// 페이지 나무에서 가장 싼 값을 골라 말할 글을 만든다(시험에서도 부른다). 확실하지 않으면 까닭.
pub fn lowest(q: &str, tree: &PageTree) -> Result<String, String> {
    let r = read(&Want::new(q), tree);
    match doubt(&r) {
        Some(why) => Err(why.to_string()),
        None => Ok(answer(&r)),
    }
}

/// 천 단위 쉼표.
fn won(v: u64) -> String {
    let s = v.to_string();
    let mut out = String::new();
    for (i, c) in s.chars().enumerate() {
        if i > 0 && (s.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(c);
    }
    out + "원"
}

/// 페이지 글을 답에 실을 때: 이상한 글자를 빼고 줄인다.
fn tame(s: &str, max: usize) -> String {
    let t: String = s.chars().filter(|c| !bad_char(*c)).collect();
    let mut out: String = t.chars().take(max).collect();
    if t.chars().count() > max {
        out.push('…');
    }
    out
}

pub(super) fn answer(r: &Read) -> String {
    let f = &r.found[0];
    let row = if f.row.is_empty() {
        String::new()
    } else {
        format!(" ({})", tame(&f.row, 20))
    };
    format!(
        "가장 싼 것은 {}이에요. 상품은 {}{row}. 다나와 검색 첫 화면의 {}개 상품과 비교했어요. 노트북 화면에서 확인해 주세요.",
        won(f.price),
        tame(&f.title, 60),
        r.found.len()
    )
}

/// 틀렸을 때 볼 기록: 물건 이름, 고른 상품과 뺀 상품. 그 밖의 화면 글·주소·계정은 담지 않는다.
fn record(q: &str, r: &Read, said: &str) -> String {
    let mut o = format!(
        "최저가 찾기 기록(마지막 한 번)\n찾은 물건: {q}\n한 말: {said}\n상품 이름 {}개, 읽은 값 {}개, 주인 모를 값 {}개, 다 읽음 {}\n\n[고른 상품]\n",
        r.names,
        r.prices,
        r.loose,
        if r.cut { "아니요" } else { "예" }
    );
    for f in r.found.iter().take(20) {
        let _ = writeln!(
            o,
            "{} | {} | {}",
            won(f.price),
            tame(&f.title, 100),
            tame(&f.row, 30)
        );
    }
    o.push_str("\n[뺀 상품]\n");
    for l in r.left.iter().take(30) {
        let _ = writeln!(o, "{} | {} | {}", won(l.0), tame(&l.1, 100), l.2);
    }
    o
}

/// 주소의 %XX와 +를 풀어 견주기 좋게.
fn plain_address(a: &str) -> String {
    let b = a.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        let hex = |x: u8| char::from(x).to_digit(16);
        match (b[i], b.get(i + 1).copied(), b.get(i + 2).copied()) {
            (b'%', Some(h), Some(l)) if hex(h).is_some() && hex(l).is_some() => {
                out.push((hex(h).unwrap_or(0) * 16 + hex(l).unwrap_or(0)) as u8);
                i += 3;
            }
            (c, ..) => {
                out.push(c);
                i += 1;
            }
        }
    }
    flat(&String::from_utf8_lossy(&out).replace('+', " ")).text()
}

impl Ctx<'_> {
    pub(super) fn price(&mut self, q: &str) -> Done {
        let Some(site) = words::more_site("다나와") else {
            return fail(UNSURE);
        };
        self.search(Some(site), q)?;
        let Some(w) = self.target.clone().filter(|_| !self.lost) else {
            return fail("최저가는 확실하지 않아요. 브라우저에 화면이 뜬 것을 확인하지 못했어요.");
        };
        let want = Want::new(q);
        let asked = flat(q).text().replace('+', "");
        // 지금 그 창이 정말 이 물건의 다나와 검색 화면인가(앞서 보던 화면을 읽지 않게).
        let there = |os: &dyn VoiceOs| {
            os.address(w.id).is_some_and(|a| {
                let a = plain_address(&a);
                a.contains("danawa") && a.contains(&asked)
            })
        };
        let end = self.os.now_ms() + READ_MS;
        let mut last: Option<Read> = None;
        let mut steady = false;
        while self.os.now_ms() < end {
            self.pause(AGAIN_MS)?;
            self.check()?;
            if !there(self.os) {
                continue;
            }
            let Some(tree) = self.os.page_tree(w.id) else {
                continue;
            };
            let now = read(&want, &tree);
            steady = !now.found.is_empty() && last.as_ref().is_some_and(|l| l.found == now.found);
            last = Some(now);
            if steady {
                break;
            }
        }
        let Some(r) = last else {
            self.os
                .price_record(&record(q, &Read::default(), "화면을 읽지 못함"));
            return fail("최저가는 확실하지 않아요. 화면의 글을 읽지 못했어요.");
        };
        let why =
            doubt(&r).or_else(|| (!steady).then_some("화면이 계속 바뀌어서 값을 정하지 못했어요."));
        match why {
            Some(why) => {
                self.os.price_record(&record(q, &r, why));
                Err(Stop::Fail(format!("{UNSURE} {why}"), Vec::new()))
            }
            None => {
                let said = answer(&r);
                self.os.price_record(&record(q, &r, &said));
                Ok(said)
            }
        }
    }
}

#[cfg(test)]
#[path = "voice_price_tests.rs"]
mod tests;
