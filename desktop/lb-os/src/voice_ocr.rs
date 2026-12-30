//! 말로 조작: 화면의 눈에 보이는 글자를 윈도우에 들어 있는 글자 인식(Windows.Media.Ocr)으로 읽는다. 인터넷을 쓰지 않는다.
//! 화면 그림과 읽은 글은 저장하지도 기록하지도 않는다(돌려주고 버린다).
//! 화면 보기(폰으로 화면 보내기)와는 상관없이 따로 한 장을 찍는다.
use crate::voice_os::{OcrFail, OcrWord};
use crate::Rect;
use windows::core::HSTRING;
use windows::Globalization::Language;
use windows::Graphics::Imaging::{BitmapPixelFormat, SoftwareBitmap};
use windows::Media::Ocr::OcrEngine;
use windows::Storage::Streams::DataWriter;
use windows::Win32::System::Com::{CoInitializeEx, COINIT_MULTITHREADED};

/// 읽는 방법: (키우는 배율의 한도, 흑백·반전으로 다듬기, 언어). 작은 낱말은 한 방법으로는 통째로 빠지거나 틀리게 읽힐 때가 있다.
const PASSES: [(f32, bool, &str); 5] = [
    (2.0, false, "ko"),
    (2.0, true, "ko"),
    (1.5, true, "ko"),
    (2.0, false, "en-US"),
    (3.0, true, "ko"),
];

/// 한 줄의 (낱말, (x, y, 너비, 높이)).
type Line = Vec<(String, (f32, f32, f32, f32))>;

fn engine(tag: &str) -> Result<OcrEngine, OcrFail> {
    let lang = Language::CreateLanguage(&HSTRING::from(tag)).map_err(|_| OcrFail::Failed)?;
    // 한국어가 없으면 까닭을 알린다. 다른 언어가 없으면 그 방법만 건너뛴다.
    let missing = if tag == "ko" {
        OcrFail::Korean
    } else {
        OcrFail::Failed
    };
    if !OcrEngine::IsLanguageSupported(&lang).map_err(|_| OcrFail::Failed)? {
        return Err(missing);
    }
    OcrEngine::TryCreateFromLanguage(&lang).map_err(|_| missing)
}

fn recognize(
    engine: &OcrEngine,
    w: usize,
    h: usize,
    px: &[u8],
) -> windows::core::Result<Vec<Line>> {
    let data = DataWriter::new()?;
    data.WriteBytes(px)?;
    let buffer = data.DetachBuffer()?;
    let image = SoftwareBitmap::CreateCopyFromBuffer(
        &buffer,
        BitmapPixelFormat::Bgra8,
        w as i32,
        h as i32,
    )?;
    let found = engine.RecognizeAsync(&image)?.get()?.Lines()?;
    let mut out = Vec::new();
    for i in 0..found.Size()? {
        let words = found.GetAt(i)?.Words()?;
        let mut line = Vec::new();
        for j in 0..words.Size()? {
            let word = words.GetAt(j)?;
            let r = word.BoundingRect()?;
            line.push((word.Text()?.to_string(), (r.X, r.Y, r.Width, r.Height)));
        }
        out.push(line);
    }
    Ok(out)
}

/// 창(`page`면 그 안의 웹 페이지 본문)에 보이는 글자를 줄마다 읽는다. 자리는 화면 좌표.
/// 부르는 쪽이 그 창이 맨 앞인지 본다(화면을 찍으므로 덮은 것이 있으면 그것이 읽힌다).
/// `pass`는 읽는 방법([`PASSES`])의 번호.
pub fn screen_text(win: u64, page: bool, pass: u8) -> Result<Vec<Vec<OcrWord>>, OcrFail> {
    let (zoom, clean, lang) = *PASSES.get(usize::from(pass)).ok_or(OcrFail::Failed)?;
    // SAFETY: 이 스레드의 COM을 연다. 부르는 스레드(말로 조작 실행)는 앱과 함께 살아서 닫지 않는다.
    unsafe {
        let _ = CoInitializeEx(None, COINIT_MULTITHREADED);
    }
    crate::dpi::make_thread_aware();
    let engine = engine(lang)?;
    // 화면을 보는 동안 꺼지지 않게 대기 시간을 다시 센다.
    crate::power::poke_display();
    let area = page
        .then(|| crate::voice_uia::ui_page_rect(win))
        .flatten()
        .or_else(|| crate::window_rect(win))
        .ok_or(OcrFail::Failed)?;
    let all: Rect = crate::desktop_bounds().ok_or(OcrFail::Failed)?;
    let (l, t) = (area.left.max(all.left), area.top.max(all.top));
    let (r, b) = (area.right.min(all.right), area.bottom.min(all.bottom));
    if r - l < 8 || b - t < 8 {
        return Err(OcrFail::Failed);
    }
    let (sw, sh, px) = crate::voice_sys::grab_desktop().ok_or(OcrFail::Failed)?;
    let cut = (
        (l - all.left) as usize,
        (t - all.top) as usize,
        (r - l) as usize,
        (b - t) as usize,
    );
    if cut.0 + cut.2 > sw as usize || cut.1 + cut.3 > sh as usize {
        return Err(OcrFail::Failed);
    }
    let max = OcrEngine::MaxImageDimension().map_err(|_| OcrFail::Failed)?;
    let k = (max as f32 / cut.2.max(cut.3) as f32).min(zoom);
    let (w, h, mut big) = crate::voice_scale::scaled(&px, sw as usize, cut, k);
    drop(px);
    if clean {
        crate::voice_scale::plain(&mut big);
    }
    let lines = recognize(&engine, w, h, &big).map_err(|_| OcrFail::Failed)?;
    let at = |v: f32, o: i32| o + (v / k).round() as i32;
    let one = |(text, (x, y, w, h)): (String, (f32, f32, f32, f32))| OcrWord {
        text,
        rect: Rect {
            left: at(x, l),
            top: at(y, t),
            right: at(x + w, l),
            bottom: at(y + h, t),
        },
    };
    Ok(lines
        .into_iter()
        .map(|line| line.into_iter().map(one).collect())
        .collect())
}
