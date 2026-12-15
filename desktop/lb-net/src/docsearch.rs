//! 내 자료 색인·검색(아이디어 10 "그거 어디 갔지", 30 "내 자료에게 질문"). 순수 규칙: 폴더 훑기, 글 쪼개기, 낱말 나누기, BM25 키워드 검색.
//! 의미 검색·AI·답 생성은 없다. 같은 글자(낱말)가 들어 있는 문단만 찾고, 근거가 약하면 "찾지 못했어요"로 끝낸다.
//!
//! 안전: 사용자가 고른 폴더 안만 훑고(링크는 따라가지 않는다), 제외 폴더·숨김·개발 폴더(`node_modules`·`.git` 등)는 건너뛴다.
//! 파일 수·글 크기·깊이에 상한이 있고, 파일 내용·이름은 로그에 남기지 않는다.
use std::collections::{HashMap, HashSet};
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::time::SystemTime;

pub const MAX_FILES: usize = 20_000;
pub const MAX_VISIT: usize = 60_000;
pub const MAX_DEPTH: usize = 8;
/// 내용을 읽는 글 파일 한 개의 상한(바이트).
pub const MAX_TEXT_FILE: u64 = 1024 * 1024;
/// 메모리에 두는 글 조각 전체 상한(바이트).
pub const MAX_TEXT_TOTAL: usize = 24 * 1024 * 1024;
pub const CHUNK_TARGET: usize = 320;
pub const CHUNK_MAX: usize = 520;
pub const MAX_ROOTS: usize = 5;

#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    /// txt·md·csv 같은 글 파일(내용 검색).
    Text,
    /// 코드(내용 검색).
    Code,
    /// 워드·한글·피디에프 등(이름·날짜만).
    Doc,
    Sheet,
    Slide,
    Image,
    Other,
}

impl Kind {
    pub fn as_str(self) -> &'static str {
        match self {
            Kind::Text => "text",
            Kind::Code => "code",
            Kind::Doc => "doc",
            Kind::Sheet => "sheet",
            Kind::Slide => "slide",
            Kind::Image => "image",
            Kind::Other => "other",
        }
    }
    pub fn parse(s: &str) -> Option<Kind> {
        Some(match s {
            "text" => Kind::Text,
            "code" => Kind::Code,
            "doc" => Kind::Doc,
            "sheet" => Kind::Sheet,
            "slide" => Kind::Slide,
            "image" => Kind::Image,
            "other" => Kind::Other,
            _ => return None,
        })
    }
    pub fn has_content(self) -> bool {
        matches!(self, Kind::Text | Kind::Code)
    }
}

pub fn kind_of(ext: &str) -> Kind {
    match ext {
        "txt" | "md" | "markdown" | "csv" | "tsv" | "log" | "json" | "xml" | "yaml" | "yml"
        | "ini" | "toml" | "tex" | "srt" => Kind::Text,
        "py" | "js" | "ts" | "java" | "kt" | "c" | "h" | "cpp" | "hpp" | "cs" | "rs" | "go"
        | "rb" | "php" | "swift" | "html" | "htm" | "css" | "sql" | "sh" | "bat" | "ps1" | "r"
        | "m" | "ipynb" => Kind::Code,
        "doc" | "docx" | "docm" | "hwp" | "hwpx" | "pdf" | "rtf" | "odt" => Kind::Doc,
        "xls" | "xlsx" | "xlsm" | "ods" => Kind::Sheet,
        "ppt" | "pptx" | "pptm" | "odp" | "key" => Kind::Slide,
        "png" | "jpg" | "jpeg" | "gif" | "bmp" | "webp" | "heic" | "svg" => Kind::Image,
        _ => Kind::Other,
    }
}

/// 건너뛸 폴더 이름(개발 도구가 만든 큰 폴더).
fn skip_dir(n: &str) -> bool {
    let l = n.to_lowercase();
    n.starts_with('.')
        || matches!(
            l.as_str(),
            "node_modules" | "target" | "__pycache__" | "venv" | "build" | "dist" | "$recycle.bin"
        )
}

fn skip_file(n: &str) -> bool {
    n.starts_with('.') || n.starts_with("~$") || n.ends_with('~')
}

#[derive(Clone, Debug)]
pub struct FileEntry {
    pub id: u32,
    pub root: u16,
    /// 색인 폴더 기준 상대 경로(`/`로 통일).
    pub rel: String,
    pub name: String,
    pub name_lc: String,
    pub ext: String,
    pub mtime_ms: u64,
    pub size: u64,
    pub kind: Kind,
}

#[derive(Clone, Debug)]
pub struct Chunk {
    pub file: u32,
    pub line: u32,
    pub text: String,
    pub len: u32,
}

#[derive(Default)]
pub struct Index {
    pub roots: Vec<PathBuf>,
    pub files: Vec<FileEntry>,
    pub chunks: Vec<Chunk>,
    postings: HashMap<String, Vec<(u32, u16)>>,
    avg_len: f64,
    pub truncated: bool,
    pub built_ms: u64,
    pub content_files: u32,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Cls {
    Ascii,
    Hangul,
    Sep,
}

fn cls(c: char) -> Cls {
    if c.is_ascii_alphanumeric() {
        Cls::Ascii
    } else if ('\u{AC00}'..='\u{D7A3}').contains(&c)
        || ('\u{3131}'..='\u{318E}').contains(&c)
        || ('\u{4E00}'..='\u{9FFF}').contains(&c)
    {
        Cls::Hangul
    } else if c.is_alphanumeric() {
        Cls::Ascii
    } else {
        Cls::Sep
    }
}

const PARTICLES1: [char; 12] = [
    '는', '은', '이', '가', '을', '를', '의', '에', '도', '로', '와', '과',
];
const PARTICLES2: [&str; 8] = [
    "에서", "으로", "에게", "까지", "부터", "이다", "하는", "한다",
];

/// 낱말 나누기. 영문·숫자는 낱말 통째로, 한글(한자)은 끝의 조사를 떼고 두 글자씩 겹쳐 쪼갠다(조사·어미가 달라도 같은 낱말로 맞게).
/// 한 글자 낱말과 한 글자 영문은 버린다(숫자는 둔다).
pub fn tokenize(s: &str) -> Vec<String> {
    let mut out = Vec::new();
    let chars: Vec<char> = s.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let c = cls(chars[i]);
        if c == Cls::Sep {
            i += 1;
            continue;
        }
        let mut j = i;
        while j < chars.len() && cls(chars[j]) == c {
            j += 1;
        }
        let run = &chars[i..j];
        i = j;
        if c == Cls::Ascii {
            let w: String = run.iter().collect::<String>().to_lowercase();
            if w.chars().count() >= 2 || w.chars().all(|x| x.is_ascii_digit()) {
                out.push(w);
            }
            continue;
        }
        let mut w: Vec<char> = run.to_vec();
        if w.len() >= 4 {
            let tail: String = w[w.len() - 2..].iter().collect();
            if PARTICLES2.contains(&tail.as_str()) {
                w.truncate(w.len() - 2);
            }
        }
        if w.len() >= 3 && PARTICLES1.contains(&w[w.len() - 1]) {
            w.pop();
        }
        match w.len() {
            0 | 1 => {}
            2 => out.push(w.iter().collect()),
            _ => {
                for k in 0..w.len() - 1 {
                    out.push(w[k..k + 2].iter().collect());
                }
            }
        }
    }
    out
}

/// 질문에서 뜻 없는 말(무엇·알려 줘 등)을 뺀 검색 낱말.
const STOP: &[&str] = &[
    "무엇", "어디", "알려", "주세", "세요", "어떻", "어떤", "누구", "언제", "얼마", "자료", "파일",
    "문서", "내용", "관련", "대해", "설명", "찾아", "보여", "무슨", "the", "is", "of", "and",
    "what", "where", "how", "what", "file", "that", "뭐야", "뭔가", "뭔지", "뭐예", "인가", "엇인",
    "가요", "니까", "있나", "있어", "있는", "어때",
];

pub fn query_terms(q: &str) -> Vec<String> {
    let mut seen = HashSet::new();
    tokenize(q)
        .into_iter()
        .filter(|t| !STOP.contains(&t.as_str()))
        .filter(|t| seen.insert(t.clone()))
        .collect()
}

/// 글을 문단 단위로 쪼갠다. (시작 줄 번호(1부터), 글) 목록. 한 조각은 `CHUNK_TARGET`자 안팎, `CHUNK_MAX`자를 넘기지 않는다.
pub fn chunk_text(text: &str) -> Vec<(u32, String)> {
    let mut out: Vec<(u32, String)> = Vec::new();
    let mut cur = String::new();
    let mut cur_line = 1u32;
    let flush = |cur: &mut String, line: u32, out: &mut Vec<(u32, String)>| {
        let t = cur.trim();
        if !t.is_empty() {
            out.push((line, t.to_string()));
        }
        cur.clear();
    };
    for (n, raw) in text.lines().enumerate() {
        let ln = n as u32 + 1;
        let line = raw.trim_end();
        if line.trim().is_empty() {
            if cur.chars().count() >= 40 {
                flush(&mut cur, cur_line, &mut out);
            }
            continue;
        }
        if cur.is_empty() {
            cur_line = ln;
        }
        let mut rest: &str = line;
        loop {
            let room = CHUNK_MAX.saturating_sub(cur.chars().count() + 1);
            let rc = rest.chars().count();
            if rc <= room {
                if !cur.is_empty() {
                    cur.push('\n');
                }
                cur.push_str(rest);
                break;
            }
            // 너무 긴 줄: 남는 자리만큼 잘라 넣고 새 조각.
            let take = room.max(1);
            let idx = rest
                .char_indices()
                .nth(take)
                .map(|(i, _)| i)
                .unwrap_or(rest.len());
            if !cur.is_empty() {
                cur.push('\n');
            }
            cur.push_str(&rest[..idx]);
            flush(&mut cur, cur_line, &mut out);
            cur_line = ln;
            rest = &rest[idx..];
            if rest.is_empty() {
                break;
            }
        }
        if cur.chars().count() >= CHUNK_TARGET {
            flush(&mut cur, cur_line, &mut out);
        }
    }
    flush(&mut cur, cur_line, &mut out);
    out
}

fn mtime_ms(t: SystemTime) -> u64 {
    t.duration_since(SystemTime::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 글 파일을 읽는다. 크기 상한 초과·NUL 바이트(바이너리)·UTF-8이 아니면 `None`(내용 없이 이름만 색인).
fn read_text(p: &Path, max: u64) -> Option<String> {
    let f = fs::File::open(p).ok()?;
    let mut buf = Vec::new();
    f.take(max + 1).read_to_end(&mut buf).ok()?;
    if buf.len() as u64 > max || buf.contains(&0) {
        return None;
    }
    let s = String::from_utf8(buf).ok()?;
    Some(s.strip_prefix('\u{feff}').unwrap_or(&s).to_string())
}

fn is_under(p: &Path, base: &Path) -> bool {
    p.starts_with(base)
}

impl Index {
    /// 고른 폴더들을 훑어 색인을 만든다. `excludes`는 제외할 폴더(실제 경로). 폴더 검사(`validate_root`)는 호출 쪽이 이미 했다.
    pub fn build(roots: &[PathBuf], excludes: &[PathBuf], now_ms: u64) -> Index {
        let mut ix = Index {
            roots: roots.to_vec(),
            built_ms: now_ms,
            ..Default::default()
        };
        let mut visited = 0usize;
        let mut text_total = 0usize;
        for (ri, root) in roots.iter().enumerate().take(MAX_ROOTS) {
            let mut stack: Vec<(PathBuf, usize)> = vec![(root.clone(), 0)];
            while let Some((dir, depth)) = stack.pop() {
                let Ok(rd) = fs::read_dir(&dir) else { continue };
                let mut ents: Vec<_> = rd.flatten().collect();
                ents.sort_by_key(|e| e.file_name());
                for e in ents {
                    visited += 1;
                    if visited > MAX_VISIT || ix.files.len() >= MAX_FILES {
                        ix.truncated = true;
                        break;
                    }
                    let name = e.file_name().to_string_lossy().to_string();
                    let Ok(md) = fs::symlink_metadata(e.path()) else {
                        continue;
                    };
                    let ft = md.file_type();
                    if ft.is_symlink() {
                        continue;
                    }
                    let path = e.path();
                    if ft.is_dir() {
                        if skip_dir(&name) || depth + 1 > MAX_DEPTH {
                            continue;
                        }
                        if excludes.iter().any(|x| is_under(&path, x)) {
                            continue;
                        }
                        stack.push((path, depth + 1));
                        continue;
                    }
                    if !ft.is_file() || skip_file(&name) {
                        continue;
                    }
                    let rel = path
                        .strip_prefix(root)
                        .map(|r| r.to_string_lossy().replace('\\', "/"))
                        .unwrap_or_else(|_| name.clone());
                    let ext = name
                        .rsplit_once('.')
                        .map(|(_, e)| e.to_lowercase())
                        .unwrap_or_default();
                    let kind = kind_of(&ext);
                    let id = ix.files.len() as u32;
                    ix.files.push(FileEntry {
                        id,
                        root: ri as u16,
                        rel,
                        name_lc: name.to_lowercase(),
                        name,
                        ext,
                        mtime_ms: md.modified().map(mtime_ms).unwrap_or(0),
                        size: md.len(),
                        kind,
                    });
                    if kind.has_content() && text_total < MAX_TEXT_TOTAL {
                        if let Some(t) = read_text(&path, MAX_TEXT_FILE) {
                            let mut had = false;
                            for (line, c) in chunk_text(&t) {
                                text_total += c.len();
                                ix.chunks.push(Chunk {
                                    file: id,
                                    line,
                                    len: 0,
                                    text: c,
                                });
                                had = true;
                                if text_total >= MAX_TEXT_TOTAL {
                                    ix.truncated = true;
                                    break;
                                }
                            }
                            if had {
                                ix.content_files += 1;
                            }
                        }
                    }
                }
                if ix.truncated && (visited > MAX_VISIT || ix.files.len() >= MAX_FILES) {
                    break;
                }
            }
        }
        ix.finish();
        ix
    }

    /// 낱말 목록(역색인)을 만든다.
    fn finish(&mut self) {
        let mut total = 0u64;
        for (ci, c) in self.chunks.iter_mut().enumerate() {
            let toks = tokenize(&c.text);
            c.len = toks.len() as u32;
            total += toks.len() as u64;
            let mut tf: HashMap<&str, u16> = HashMap::new();
            for t in &toks {
                let e = tf.entry(t.as_str()).or_insert(0);
                *e = e.saturating_add(1);
            }
            for (t, n) in tf {
                self.postings
                    .entry(t.to_string())
                    .or_default()
                    .push((ci as u32, n));
            }
        }
        self.avg_len = if self.chunks.is_empty() {
            1.0
        } else {
            (total as f64 / self.chunks.len() as f64).max(1.0)
        };
    }

    pub fn file(&self, id: u32) -> Option<&FileEntry> {
        self.files.get(id as usize)
    }

    /// 파일의 실제 경로(색인 폴더 안인지 다시 확인하지 않는다 — 호출 쪽이 `resolve_safe`를 쓴다).
    pub fn path_of(&self, id: u32) -> Option<PathBuf> {
        let f = self.file(id)?;
        let root = self.roots.get(f.root as usize)?;
        Some(root.join(&f.rel))
    }

    fn idf(&self, term: &str) -> f64 {
        let n = self.chunks.len() as f64;
        let df = self.postings.get(term).map(|v| v.len()).unwrap_or(0) as f64;
        (1.0 + (n - df + 0.5) / (df + 0.5)).ln()
    }

    /// BM25로 문단을 고른다. 근거 규칙: 질문 낱말(뜻 없는 말 제외)의 중요도 합 중 60% 이상이 한 문단에 들어 있어야 하고(낱말이 하나뿐이면 그것),
    /// 두 낱말 이상이면 서로 다른 낱말 2개 이상이 맞아야 한다. 이 규칙을 못 넘으면 빈 목록(= 모른다).
    pub fn ask(&self, question: &str, limit: usize) -> Vec<Passage> {
        let q = query_terms(question);
        if q.is_empty() || self.chunks.is_empty() {
            return vec![];
        }
        let idf: Vec<f64> = q.iter().map(|t| self.idf(t)).collect();
        let idf_sum: f64 = idf.iter().sum();
        let (k1, b) = (1.2f64, 0.75f64);
        let mut score: HashMap<u32, (f64, f64, usize)> = HashMap::new();
        for (t, w) in q.iter().zip(&idf) {
            let Some(p) = self.postings.get(t) else {
                continue;
            };
            for (ci, tf) in p {
                let len = self.chunks[*ci as usize].len as f64;
                let tf = f64::from(*tf);
                let s = w * (tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * len / self.avg_len));
                let e = score.entry(*ci).or_insert((0.0, 0.0, 0));
                e.0 += s;
                e.1 += w;
                e.2 += 1;
            }
        }
        let need_n = q.len().min(2);
        let mut v: Vec<(u32, f64)> = score
            .into_iter()
            .filter(|(_, (_, wsum, n))| *n >= need_n && *wsum >= 0.6 * idf_sum)
            .map(|(ci, (s, _, _))| (ci, s))
            .collect();
        v.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
        let mut per_file: HashMap<u32, usize> = HashMap::new();
        let mut out = Vec::new();
        for (ci, s) in v {
            let c = &self.chunks[ci as usize];
            let n = per_file.entry(c.file).or_insert(0);
            if *n >= 2 {
                continue;
            }
            *n += 1;
            out.push(Passage {
                file: c.file,
                line: c.line,
                text: c.text.clone(),
                score: s,
            });
            if out.len() >= limit {
                break;
            }
        }
        out
    }

    /// 파일 찾기. 이름(부분 글자·낱말)에 맞으면 가중치 3, 내용에 맞으면 BM25 점수. 날짜·종류 조건은 모두 지켜야 한다.
    pub fn find(&self, q: &FileQuery) -> Vec<FileHit> {
        let terms = query_terms(&q.text);
        let raw_words: Vec<String> = q
            .text
            .split_whitespace()
            .map(|w| w.to_lowercase())
            .filter(|w| !STOP.contains(&w.as_str()) && w.chars().count() >= 2)
            .collect();
        let mut content: HashMap<u32, (f64, u32)> = HashMap::new(); // 파일 -> (점수, 가장 좋은 문단 번호)
        if !terms.is_empty() {
            let idf: Vec<f64> = terms.iter().map(|t| self.idf(t)).collect();
            let (k1, b) = (1.2f64, 0.75f64);
            let mut cs: HashMap<u32, f64> = HashMap::new();
            for (t, w) in terms.iter().zip(&idf) {
                let Some(p) = self.postings.get(t) else {
                    continue;
                };
                for (ci, tf) in p {
                    let len = self.chunks[*ci as usize].len as f64;
                    let tf = f64::from(*tf);
                    *cs.entry(*ci).or_insert(0.0) +=
                        w * (tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * len / self.avg_len));
                }
            }
            for (ci, s) in cs {
                let f = self.chunks[ci as usize].file;
                let e = content.entry(f).or_insert((0.0, ci));
                if s > e.0 {
                    *e = (s, ci);
                }
            }
        }
        let mut hits = Vec::new();
        for f in &self.files {
            if let Some(k) = q.kind {
                if f.kind != k {
                    continue;
                }
            }
            if f.mtime_ms < q.since_ms || f.mtime_ms > q.until_ms {
                continue;
            }
            let mut score = 0.0;
            let mut reason = String::new();
            let name_hit = raw_words
                .iter()
                .filter(|w| {
                    f.name_lc.contains(w.as_str()) || f.rel.to_lowercase().contains(w.as_str())
                })
                .count();
            if name_hit > 0 {
                score += 3.0 * name_hit as f64;
                reason = "이름이나 폴더 이름에 들어 있는 말이 있어요".to_string();
            }
            let mut line = 0;
            if let Some((s, ci)) = content.get(&f.id) {
                score += s;
                line = self.chunks[*ci as usize].line;
                reason = if name_hit > 0 {
                    "이름과 내용에 모두 있어요".to_string()
                } else {
                    format!("내용({line}번째 줄 근처)에 있어요")
                };
            }
            if terms.is_empty() && raw_words.is_empty() {
                // 날짜·종류만으로 찾기: 최근 것부터.
                score = 0.001 + f.mtime_ms as f64 / 1e18;
                reason = "조건(날짜·종류)에 맞아요".to_string();
            } else if score <= 0.0 {
                continue;
            }
            hits.push(FileHit {
                id: f.id,
                score,
                reason,
                line,
            });
        }
        hits.sort_by(|a, b| {
            b.score
                .partial_cmp(&a.score)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then(
                    self.files[b.id as usize]
                        .mtime_ms
                        .cmp(&self.files[a.id as usize].mtime_ms),
                )
        });
        hits.truncate(q.limit.clamp(1, 50));
        hits
    }
}

#[derive(Clone, Debug)]
pub struct Passage {
    pub file: u32,
    pub line: u32,
    pub text: String,
    pub score: f64,
}

#[derive(Clone, Debug)]
pub struct FileHit {
    pub id: u32,
    pub score: f64,
    pub reason: String,
    pub line: u32,
}

#[derive(Clone, Debug)]
pub struct FileQuery {
    pub text: String,
    pub kind: Option<Kind>,
    pub since_ms: u64,
    pub until_ms: u64,
    pub limit: usize,
}

const DAY: u64 = 86_400_000;

/// 질문 속 날짜 말("어제", "오늘", "이번 주", "지난주", "최근 3일", "지난달")을 찾아 (남은 글, 시작, 끝(ms), 설명)으로 돌려준다.
/// 기준은 파일을 **마지막으로 고친 날**이다(본 날짜가 아니다). `offset_min`은 폰의 시간대(UTC에서 분 단위, 한국 +540).
pub fn parse_when(q: &str, now_ms: u64, offset_min: i32) -> (String, u64, u64, Option<String>) {
    let off = i64::from(offset_min) * 60_000;
    let local = now_ms as i64 + off;
    let day_start = local.div_euclid(DAY as i64) * DAY as i64 - off; // 오늘 0시(UTC ms)
    let today = day_start.max(0) as u64;
    // 요일: 1970-01-01은 목요일. 월요일 = 0.
    let days = local.div_euclid(DAY as i64);
    let dow = (days + 3).rem_euclid(7) as u64;
    let rules: [(&str, u64, u64, &str); 8] = [
        (
            "그저께",
            today.saturating_sub(2 * DAY),
            today.saturating_sub(DAY),
            "그저께",
        ),
        ("어제", today.saturating_sub(DAY), today, "어제"),
        ("오늘", today, today + DAY, "오늘"),
        (
            "지난주",
            today.saturating_sub((dow + 7) * DAY),
            today.saturating_sub(dow * DAY),
            "지난주",
        ),
        (
            "이번 주",
            today.saturating_sub(dow * DAY),
            today + DAY,
            "이번 주",
        ),
        (
            "이번주",
            today.saturating_sub(dow * DAY),
            today + DAY,
            "이번 주",
        ),
        (
            "지난달",
            today.saturating_sub(31 * DAY),
            today,
            "최근 한 달",
        ),
        (
            "저번주",
            today.saturating_sub((dow + 7) * DAY),
            today.saturating_sub(dow * DAY),
            "지난주",
        ),
    ];
    let mut rest = q.to_string();
    for (w, s, e, label) in rules {
        if rest.contains(w) {
            rest = rest.replace(w, " ");
            return (rest, s, e, Some(format!("{label}에 고친 파일")));
        }
    }
    // 최근 N일
    if let Some(p) = rest.find("최근") {
        let tail = &rest[p + "최근".len()..];
        let digits: String = tail
            .trim_start()
            .chars()
            .take_while(|c| c.is_ascii_digit())
            .collect();
        if let Ok(n) = digits.parse::<u64>() {
            if (1..=365).contains(&n) && tail.trim_start()[digits.len()..].starts_with('일') {
                let cut = rest.len() - tail.trim_start().len() + digits.len() + '일'.len_utf8();
                rest = format!("{} {}", &rest[..p], &rest[cut..]);
                return (
                    rest,
                    today.saturating_sub(n * DAY),
                    today + DAY,
                    Some(format!("최근 {n}일 안에 고친 파일")),
                );
            }
        }
    }
    (rest, 0, u64::MAX, None)
}

/// 질문 속 종류 말("사진", "코드", "엑셀", "발표" 등)을 찾아 (남은 글, 종류)로 돌려준다.
pub fn parse_kind(q: &str) -> (String, Option<Kind>) {
    let rules: [(&[&str], Kind); 5] = [
        (&["사진", "이미지", "그림 파일"], Kind::Image),
        (&["코드", "소스"], Kind::Code),
        (&["엑셀", "스프레드시트", "표 파일"], Kind::Sheet),
        (&["피피티", "발표 자료", "슬라이드", "ppt"], Kind::Slide),
        (&["워드", "한글 파일", "pdf", "피디에프"], Kind::Doc),
    ];
    for (ws, k) in rules {
        for w in ws {
            if q.to_lowercase().contains(w) {
                return (q.to_lowercase().replace(w, " "), Some(k));
            }
        }
    }
    (q.to_string(), None)
}

/// 문단에서 질문 낱말이 처음 나오는 곳 둘레의 짧은 발췌(최대 `max`자). 못 찾으면 앞부분.
pub fn excerpt(text: &str, q: &str, max: usize) -> String {
    let words: Vec<String> = q
        .split_whitespace()
        .map(|w| w.to_lowercase())
        .filter(|w| w.chars().count() >= 2)
        .collect();
    let lc = text.to_lowercase();
    let pos = words
        .iter()
        .filter_map(|w| lc.find(w.as_str()))
        .min()
        .unwrap_or(0);
    // lc와 text의 바이트 위치가 다를 수 있으므로(대소문자 변환) 글자 수로 옮긴다.
    let ci = lc[..pos].chars().count();
    let start = ci.saturating_sub(max / 4);
    let s: String = text.chars().skip(start).take(max).collect();
    let mut out = String::new();
    if start > 0 {
        out.push('…');
    }
    out.push_str(s.trim());
    if text.chars().count() > start + max {
        out.push('…');
    }
    out
}

/// 색인 폴더 안의 실제 파일인지 확인해 경로를 돌려준다(링크·폴더 밖 경로 거절). 열기·보내기 직전에 쓴다.
pub fn resolve_safe(ix: &Index, id: u32) -> Option<PathBuf> {
    let p = ix.path_of(id)?;
    let md = fs::symlink_metadata(&p).ok()?;
    if md.file_type().is_symlink() || !md.is_file() {
        return None;
    }
    let real = fs::canonicalize(&p).ok()?;
    let root = fs::canonicalize(ix.roots.get(ix.file(id)?.root as usize)?).ok()?;
    real.starts_with(&root).then_some(real)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let d = std::env::temp_dir().join(format!(
            "lb-ds-{name}-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(SystemTime::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir_all(&d).unwrap();
        d
    }

    fn sample() -> (PathBuf, Index) {
        let d = tmp("s");
        fs::write(
            d.join("과학.md"),
            "# 광합성\n\n식물은 빛 에너지를 이용해 이산화탄소와 물로 포도당을 만든다. 이것을 광합성이라고 한다.\n\n세포 호흡은 포도당을 분해해 에너지를 얻는 과정이다.\n",
        )
        .unwrap();
        fs::write(
            d.join("영어.txt"),
            "Today we study the past tense of irregular verbs.\n",
        )
        .unwrap();
        fs::create_dir_all(d.join("제외")).unwrap();
        fs::write(d.join("제외/비밀.txt"), "광합성 비밀 노트 광합성 광합성").unwrap();
        fs::create_dir_all(d.join("node_modules")).unwrap();
        fs::write(d.join("node_modules/x.txt"), "광합성").unwrap();
        fs::write(d.join("보고서.docx"), b"PK\x03\x04zip").unwrap();
        fs::write(d.join("사진.png"), b"\x89PNG\r\n\x1a\n\0\0").unwrap();
        fs::write(d.join(".hidden.txt"), "광합성").unwrap();
        let ex = fs::canonicalize(d.join("제외")).unwrap();
        let root = fs::canonicalize(&d).unwrap();
        let ix = Index::build(&[root], &[ex], 1_000);
        (d, ix)
    }

    #[test]
    fn tokenizer_strips_particles_and_makes_bigrams() {
        assert_eq!(tokenize("광합성은"), vec!["광합", "합성"]);
        assert_eq!(
            tokenize("광합성을 합니다"),
            vec!["광합", "합성", "합니", "니다"]
        );
        assert_eq!(tokenize("Hello, World 42 a"), vec!["hello", "world", "42"]);
        assert_eq!(tokenize("물"), Vec::<String>::new());
        assert_eq!(tokenize("과학"), vec!["과학"]);
    }

    #[test]
    fn excluded_hidden_and_dev_folders_are_not_indexed() {
        let (d, ix) = sample();
        let names: Vec<&str> = ix.files.iter().map(|f| f.name.as_str()).collect();
        assert!(names.contains(&"과학.md") && names.contains(&"영어.txt"));
        assert!(names.contains(&"보고서.docx") && names.contains(&"사진.png"));
        assert!(!names.contains(&"비밀.txt"), "제외 폴더");
        assert!(!names.contains(&"x.txt"), "node_modules");
        assert!(!names.contains(&".hidden.txt"));
        // 제외 폴더의 글은 검색 결과에도 없다
        let r = ix.ask("광합성", 10);
        assert!(r
            .iter()
            .all(|p| ix.file(p.file).unwrap().name != "비밀.txt"));
        let f = ix.find(&FileQuery {
            text: "비밀".into(),
            kind: None,
            since_ms: 0,
            until_ms: u64::MAX,
            limit: 10,
        });
        assert!(f.is_empty());
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn ask_returns_source_passage_and_unknown_returns_nothing() {
        let (d, ix) = sample();
        let r = ix.ask("광합성이 뭐야?", 5);
        assert!(!r.is_empty());
        let p = &r[0];
        assert_eq!(ix.file(p.file).unwrap().name, "과학.md");
        assert!(p.text.contains("광합성"));
        // 출처 문단이 실제 파일 안에 있다
        let real = fs::read_to_string(ix.path_of(p.file).unwrap()).unwrap();
        assert!(real.contains(p.text.lines().next().unwrap()));
        // 자료에 없는 질문은 모른다
        assert!(ix.ask("양자컴퓨터는 무엇인가요", 5).is_empty());
        assert!(ix.ask("", 5).is_empty());
        assert!(ix.ask("무엇 알려 주세요", 5).is_empty());
        // 부분만 맞는 질문(한 낱말만 일치)은 근거로 치지 않는다
        assert!(ix.ask("광합성 양자컴퓨터 블록체인 인공위성", 5).is_empty());
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn find_by_name_content_kind_and_date() {
        let (d, ix) = sample();
        let q = |t: &str, k: Option<Kind>, s: u64| FileQuery {
            text: t.into(),
            kind: k,
            since_ms: s,
            until_ms: u64::MAX,
            limit: 10,
        };
        let h = ix.find(&q("과학", None, 0));
        assert_eq!(ix.file(h[0].id).unwrap().name, "과학.md");
        assert!(h[0].reason.contains("이름"));
        let h = ix.find(&q("포도당", None, 0));
        assert_eq!(ix.file(h[0].id).unwrap().name, "과학.md");
        assert!(h[0].reason.contains("내용"));
        let h = ix.find(&q("", Some(Kind::Image), 0));
        assert_eq!(h.len(), 1);
        assert_eq!(ix.file(h[0].id).unwrap().name, "사진.png");
        // 먼 미래 이후만 → 없음
        assert!(ix.find(&q("과학", None, u64::MAX / 2)).is_empty());
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn when_and_kind_words() {
        let now = 1_700_000_000_000u64; // 2023-11-14 22:13 UTC (수요일, 한국 15일 07:13 수요일)
        let (rest, s, e, why) = parse_when("어제 본 과학 자료", now, 540);
        assert!(why.unwrap().contains("어제"));
        assert!(!rest.contains("어제") && rest.contains("과학"));
        assert!(e - s == DAY && e <= now + DAY);
        let (_, s, e, why) = parse_when("최근 3일 영어", now, 540);
        assert!(why.is_some() && e - s == 4 * DAY);
        let (rest, s, e, why) = parse_when("과학", now, 540);
        assert!(why.is_none() && s == 0 && e == u64::MAX && rest == "과학");
        assert_eq!(parse_kind("사진 모아줘").1, Some(Kind::Image));
        assert_eq!(parse_kind("과학").1, None);
    }

    #[test]
    fn chunks_are_bounded_and_keep_line_numbers() {
        let long = "가".repeat(1500);
        let t = format!("첫째 문단입니다 첫째 문단입니다 첫째 문단입니다.\n\n{long}\n\n끝");
        let c = chunk_text(&t);
        assert!(c.iter().all(|(_, s)| s.chars().count() <= CHUNK_MAX));
        assert_eq!(c[0].0, 1);
        assert!(c.len() >= 4);
        assert!(c.iter().any(|(l, _)| *l == 3));
    }

    #[test]
    fn resolve_safe_rejects_missing_and_dirs() {
        let (d, ix) = sample();
        let id = ix.files.iter().find(|f| f.name == "영어.txt").unwrap().id;
        assert!(resolve_safe(&ix, id).is_some());
        fs::remove_file(d.join("영어.txt")).unwrap();
        assert!(resolve_safe(&ix, id).is_none());
        assert!(resolve_safe(&ix, 9999).is_none());
        let _ = fs::remove_dir_all(d);
    }

    #[test]
    fn excerpt_centers_on_query_word() {
        let t = format!("{} 광합성 이야기 {}", "가".repeat(300), "나".repeat(300));
        let e = excerpt(&t, "광합성", 120);
        assert!(e.contains("광합성") && e.chars().count() <= 124);
    }
}
