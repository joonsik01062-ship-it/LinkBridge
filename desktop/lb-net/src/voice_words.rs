//! 말로 조작의 낱말 표와 이름 맞추기(순수 계산): 사이트 별명·검색 주소, 폴더·설정 화면, 프로그램 별명, 비슷한 이름 고르기.
//! 말한 글은 여기서 견주기만 하고 남기지 않는다.
use crate::voice_names::{MORE_APPS, MORE_SITES};

/// 사이트 하나.
#[derive(Debug, PartialEq, Eq)]
pub struct Site {
    /// 첫째가 화면에 보일 이름.
    pub names: &'static [&'static str],
    pub home: &'static str,
    /// `{}` 자리에 검색어가 들어간다. 없으면 구글에서 찾는다.
    pub search: Option<&'static str>,
    /// 이 사이트로 보는 호스트(뒤에 `/길`을 붙이면 그 길까지 맞아야 한다).
    pub hosts: &'static [&'static str],
}

macro_rules! site {
    ($names:expr, $home:expr, $search:expr, $hosts:expr) => {
        Site {
            names: &$names,
            home: $home,
            search: $search,
            hosts: &$hosts,
        }
    };
}

/// 첫 줄(구글)은 모르는 곳의 기본 검색이다.
pub const SITES: &[Site] = &[
    site!(
        [
            "구글",
            "google",
            "구글닷컴",
            "구글 검색",
            "인터넷",
            "브라우저"
        ],
        "https://www.google.com/",
        Some("https://www.google.com/search?q={}"),
        ["google.com", "google.co.kr"]
    ),
    site!(
        ["유튜브", "youtube", "유투브", "유튭", "너튜브"],
        "https://www.youtube.com/",
        Some("https://www.youtube.com/results?search_query={}"),
        ["youtube.com", "youtu.be"]
    ),
    site!(
        ["유튜브 뮤직", "youtube music"],
        "https://music.youtube.com/",
        Some("https://music.youtube.com/search?q={}"),
        ["music.youtube.com"]
    ),
    site!(
        ["네이버", "naver", "네이버 검색"],
        "https://www.naver.com/",
        Some("https://search.naver.com/search.naver?query={}"),
        ["naver.com"]
    ),
    site!(
        ["다음", "daum", "다음 사이트"],
        "https://www.daum.net/",
        Some("https://search.daum.net/search?q={}"),
        ["daum.net"]
    ),
    site!(
        ["네이버 지도", "지도", "네이버 맵", "naver map", "맵"],
        "https://map.naver.com/",
        Some("https://map.naver.com/p/search/{}"),
        ["map.naver.com"]
    ),
    site!(
        ["구글 지도", "구글 맵", "구글 맵스", "google maps"],
        "https://www.google.com/maps",
        Some("https://www.google.com/maps/search/{}"),
        ["google.com/maps", "google.co.kr/maps", "maps.google.com"]
    ),
    site!(
        ["카카오맵", "카카오 지도", "다음 지도", "kakaomap"],
        "https://map.kakao.com/",
        Some("https://map.kakao.com/?q={}"),
        ["map.kakao.com"]
    ),
    site!(
        ["쿠팡", "coupang"],
        "https://www.coupang.com/",
        Some("https://www.coupang.com/np/search?q={}"),
        ["coupang.com"]
    ),
    site!(
        ["네이버 쇼핑", "naver shopping"],
        "https://shopping.naver.com/",
        Some("https://search.shopping.naver.com/search/all?query={}"),
        ["shopping.naver.com", "search.shopping.naver.com"]
    ),
    site!(
        ["11번가", "십일번가"],
        "https://www.11st.co.kr/",
        Some("https://search.11st.co.kr/pc/total-search?kwd={}"),
        ["11st.co.kr"]
    ),
    site!(
        ["지마켓", "gmarket"],
        "https://www.gmarket.co.kr/",
        Some("https://www.gmarket.co.kr/n/search?keyword={}"),
        ["gmarket.co.kr"]
    ),
    site!(
        ["위키백과", "위키피디아", "wikipedia", "위키"],
        "https://ko.wikipedia.org/",
        Some("https://ko.wikipedia.org/w/index.php?search={}"),
        ["wikipedia.org"]
    ),
    site!(
        ["나무위키", "namuwiki"],
        "https://namu.wiki/",
        Some("https://namu.wiki/Search?q={}"),
        ["namu.wiki"]
    ),
    site!(
        ["깃허브", "github", "깃헙"],
        "https://github.com/",
        Some("https://github.com/search?q={}"),
        ["github.com"]
    ),
    site!(
        ["스택오버플로", "스택오버플로우", "stack overflow"],
        "https://stackoverflow.com/",
        Some("https://stackoverflow.com/search?q={}"),
        ["stackoverflow.com"]
    ),
    site!(
        ["넷플릭스", "netflix"],
        "https://www.netflix.com/",
        Some("https://www.netflix.com/search?q={}"),
        ["netflix.com"]
    ),
    site!(
        ["티빙", "tving"],
        "https://www.tving.com/",
        None,
        ["tving.com"]
    ),
    site!(
        ["웨이브", "wavve"],
        "https://www.wavve.com/",
        None,
        ["wavve.com"]
    ),
    site!(
        ["쿠팡플레이", "coupang play"],
        "https://www.coupangplay.com/",
        None,
        ["coupangplay.com"]
    ),
    site!(
        ["디즈니플러스", "디즈니", "disney plus"],
        "https://www.disneyplus.com/",
        None,
        ["disneyplus.com"]
    ),
    site!(
        ["치지직", "chzzk"],
        "https://chzzk.naver.com/",
        Some("https://chzzk.naver.com/search?query={}"),
        ["chzzk.naver.com"]
    ),
    site!(
        ["트위치", "twitch"],
        "https://www.twitch.tv/",
        Some("https://www.twitch.tv/search?term={}"),
        ["twitch.tv"]
    ),
    site!(
        ["네이버 웹툰", "웹툰"],
        "https://comic.naver.com/",
        Some("https://comic.naver.com/search?keyword={}"),
        ["comic.naver.com"]
    ),
    site!(
        ["네이버 사전", "사전", "영어 사전"],
        "https://dict.naver.com/",
        Some("https://dict.naver.com/search.dict?dicQuery={}"),
        ["dict.naver.com"]
    ),
    site!(
        ["네이버 뉴스", "뉴스"],
        "https://news.naver.com/",
        Some("https://search.naver.com/search.naver?where=news&query={}"),
        ["news.naver.com"]
    ),
    site!(
        ["네이버 메일", "naver mail"],
        "https://mail.naver.com/",
        None,
        ["mail.naver.com"]
    ),
    site!(
        ["네이버 카페"],
        "https://cafe.naver.com/",
        None,
        ["cafe.naver.com"]
    ),
    site!(
        ["네이버 블로그", "블로그"],
        "https://section.blog.naver.com/",
        Some("https://section.blog.naver.com/Search/Post.naver?keyword={}"),
        ["blog.naver.com", "section.blog.naver.com"]
    ),
    site!(
        ["파파고", "papago"],
        "https://papago.naver.com/",
        None,
        ["papago.naver.com"]
    ),
    site!(
        ["지메일", "gmail", "구글 메일"],
        "https://mail.google.com/",
        Some("https://mail.google.com/mail/u/0/#search/{}"),
        ["mail.google.com"]
    ),
    site!(
        ["구글 드라이브", "google drive"],
        "https://drive.google.com/",
        Some("https://drive.google.com/drive/search?q={}"),
        ["drive.google.com"]
    ),
    site!(
        ["구글 문서", "구글 독스", "google docs"],
        "https://docs.google.com/document/",
        None,
        ["docs.google.com"]
    ),
    site!(
        ["구글 캘린더", "구글 달력", "google calendar"],
        "https://calendar.google.com/",
        None,
        ["calendar.google.com"]
    ),
    site!(
        ["구글 번역", "번역기", "google translate"],
        "https://translate.google.com/",
        Some("https://translate.google.com/?text={}"),
        ["translate.google.com", "translate.google.co.kr"]
    ),
    site!(
        ["구글 클래스룸", "클래스룸", "google classroom"],
        "https://classroom.google.com/",
        None,
        ["classroom.google.com"]
    ),
    site!(
        ["인스타그램", "인스타", "instagram"],
        "https://www.instagram.com/",
        None,
        ["instagram.com"]
    ),
    site!(
        ["페이스북", "facebook"],
        "https://www.facebook.com/",
        Some("https://www.facebook.com/search/top?q={}"),
        ["facebook.com"]
    ),
    site!(
        ["트위터", "twitter", "엑스"],
        "https://x.com/",
        Some("https://x.com/search?q={}"),
        ["x.com", "twitter.com"]
    ),
    site!(
        ["아마존", "amazon"],
        "https://www.amazon.com/",
        Some("https://www.amazon.com/s?k={}"),
        ["amazon.com"]
    ),
    site!(
        ["왓챠", "watcha"],
        "https://watcha.com/",
        Some("https://watcha.com/search?query={}"),
        ["watcha.com"]
    ),
    site!(
        ["숲", "soop", "아프리카TV"],
        "https://www.sooplive.com/",
        None,
        ["sooplive.co.kr", "sooplive.com"]
    ),
    site!(
        ["스레드", "threads"],
        "https://www.threads.com/",
        None,
        ["threads.net", "threads.com"]
    ),
    site!(
        ["티스토리", "tistory"],
        "https://www.tistory.com/",
        None,
        ["tistory.com"]
    ),
    site!(
        ["브런치", "brunch"],
        "https://brunch.co.kr/",
        Some("https://brunch.co.kr/search?q={}"),
        ["brunch.co.kr"]
    ),
    site!(
        ["에브리타임", "에타", "everytime"],
        "https://everytime.kr/",
        None,
        ["everytime.kr"]
    ),
    site!(
        ["구글 시트", "구글 스프레드시트", "google sheets"],
        "https://sheets.google.com/",
        None,
        ["sheets.google.com", "docs.google.com/spreadsheets"]
    ),
    site!(
        ["옥션", "auction"],
        "https://www.auction.co.kr/",
        None,
        ["auction.co.kr"]
    ),
    site!(
        ["당근", "당근마켓"],
        "https://www.daangn.com/",
        None,
        ["daangn.com"]
    ),
    site!(
        ["알리익스프레스", "알리", "aliexpress"],
        "https://ko.aliexpress.com/",
        None,
        ["aliexpress.com"]
    ),
    site!(
        ["배달의민족", "배민"],
        "https://www.baemin.com/",
        None,
        ["baemin.com"]
    ),
    site!(
        ["디시인사이드", "디시", "dcinside"],
        "https://www.dcinside.com/",
        Some("https://search.dcinside.com/combine/q/{}"),
        ["dcinside.com"]
    ),
    site!(
        ["에펨코리아", "펨코", "fmkorea"],
        "https://www.fmkorea.com/",
        None,
        ["fmkorea.com"]
    ),
    site!(
        ["무신사", "musinsa"],
        "https://www.musinsa.com/",
        Some("https://www.musinsa.com/search/goods?keyword={}"),
        ["musinsa.com"]
    ),
    site!(
        ["챗지피티", "chatgpt", "지피티"],
        "https://chatgpt.com/",
        None,
        ["chatgpt.com"]
    ),
    site!(
        ["클로드", "claude"],
        "https://claude.ai/",
        None,
        ["claude.ai"]
    ),
];

/// 폴더와 설정 화면: (이름들, 여는 고정 글). 말한 글이 이 고정 글에 섞이는 일은 없다.
pub const PLACES: &[(&[&str], &str)] = &[
    (&["다운로드", "downloads", "내려받기"], "shell:Downloads"),
    (
        &["문서", "내 문서", "documents", "도큐먼트"],
        "shell:Personal",
    ),
    (&["사진", "그림", "pictures"], "shell:My Pictures"),
    (&["동영상", "비디오", "videos"], "shell:My Video"),
    (&["음악", "music"], "shell:My Music"),
    (
        &["바탕화면 폴더", "데스크톱 폴더", "바탕 화면"],
        "shell:Desktop",
    ),
    (
        &["내 컴퓨터", "내 PC", "컴퓨터", "this pc"],
        "shell:MyComputerFolder",
    ),
    (&["휴지통", "recycle bin"], "shell:RecycleBinFolder"),
    (
        &["설정", "윈도우 설정", "settings", "윈도 설정"],
        "ms-settings:",
    ),
    (&["블루투스", "bluetooth"], "ms-settings:bluetooth"),
    (
        &["와이파이", "wifi", "무선 네트워크", "와이파이 목록"],
        "ms-settings:network-wifi",
    ),
    (
        &["네트워크", "인터넷 설정", "network"],
        "ms-settings:network",
    ),
    (
        &["화면 설정", "디스플레이", "display", "해상도"],
        "ms-settings:display",
    ),
    (&["소리 설정", "사운드", "sound"], "ms-settings:sound"),
    (
        &["배터리 설정", "전원 설정", "배터리", "절전 설정"],
        "ms-settings:batterysaver",
    ),
    (&["알림 설정"], "ms-settings:notifications"),
    (
        &["앱 설정", "프로그램 제거", "설치된 앱", "앱 목록"],
        "ms-settings:appsfeatures",
    ),
    (
        &["기본 앱", "기본 브라우저 설정"],
        "ms-settings:defaultapps",
    ),
    (&["시작 프로그램"], "ms-settings:startupapps"),
    (
        &["윈도우 업데이트", "업데이트", "windows update"],
        "ms-settings:windowsupdate",
    ),
    (&["마우스 설정"], "ms-settings:mousetouchpad"),
    (&["터치패드 설정"], "ms-settings:devices-touchpad"),
    (&["키보드 설정"], "ms-settings:typing"),
    (&["프린터", "프린터 설정"], "ms-settings:printers"),
    (
        &["배경 화면", "배경 화면 설정", "배경"],
        "ms-settings:personalization-background",
    ),
    (&["개인 설정", "테마 설정"], "ms-settings:personalization"),
    (
        &["저장 공간", "용량", "저장소 설정"],
        "ms-settings:storagesense",
    ),
    (&["야간 모드", "야간 모드 설정"], "ms-settings:nightlight"),
    (&["시간 설정", "날짜 설정"], "ms-settings:dateandtime"),
    (&["언어 설정"], "ms-settings:regionlanguage"),
    (&["컴퓨터 정보", "노트북 정보"], "ms-settings:about"),
    (
        &["집중 지원 설정", "방해 금지 설정"],
        "ms-settings:quiethours",
    ),
    (&["멀티태스킹 설정"], "ms-settings:multitasking"),
    (&["클립보드 설정"], "ms-settings:clipboard"),
    (
        &["화면 배율 설정", "고급 디스플레이 설정"],
        "ms-settings:display-advanced",
    ),
    (&["펜 설정"], "ms-settings:pen"),
    (&["자동 실행 설정"], "ms-settings:autoplay"),
    (&["USB 설정"], "ms-settings:usb"),
    (
        &["이더넷 설정", "유선 인터넷 설정"],
        "ms-settings:network-ethernet",
    ),
    (
        &["비행기 모드 설정", "비행기 모드"],
        "ms-settings:network-airplanemode",
    ),
    (
        &["핫스팟 설정", "모바일 핫스팟"],
        "ms-settings:network-mobilehotspot",
    ),
    (&["프록시 설정"], "ms-settings:network-proxy"),
    (&["VPN 설정", "브이피엔 설정"], "ms-settings:network-vpn"),
    (&["색 설정", "다크 모드 설정"], "ms-settings:colors"),
    (&["테마 목록"], "ms-settings:themes"),
    (&["잠금 화면 설정"], "ms-settings:lockscreen"),
    (&["시작 메뉴 설정"], "ms-settings:personalization-start"),
    (&["작업 표시줄 설정"], "ms-settings:taskbar"),
    (&["글꼴 설정", "폰트 설정"], "ms-settings:fonts"),
    (&["선택적 기능 설정"], "ms-settings:optionalfeatures"),
    (&["계정 설정", "내 계정"], "ms-settings:yourinfo"),
    (&["로그인 옵션", "로그인 설정"], "ms-settings:signinoptions"),
    (&["가족 설정"], "ms-settings:family-group"),
    (&["지역 설정"], "ms-settings:regionformatting"),
    (&["음성 설정", "음성 인식 설정"], "ms-settings:speech"),
    (
        &["게임 설정", "게임 모드 설정"],
        "ms-settings:gaming-gamemode",
    ),
    (&["글자 크기 설정"], "ms-settings:easeofaccess-display"),
    (
        &["마우스 포인터 설정"],
        "ms-settings:easeofaccess-mousepointer",
    ),
    (&["돋보기 설정"], "ms-settings:easeofaccess-magnifier"),
    (&["색 필터 설정"], "ms-settings:easeofaccess-colorfilter"),
    (&["고대비 설정"], "ms-settings:easeofaccess-highcontrast"),
    (&["자막 설정"], "ms-settings:easeofaccess-closedcaptioning"),
    (&["개인 정보 설정"], "ms-settings:privacy"),
    (&["위치 설정"], "ms-settings:privacy-location"),
    (
        &["카메라 권한 설정", "카메라 설정"],
        "ms-settings:privacy-webcam",
    ),
    (
        &["마이크 권한 설정", "마이크 설정"],
        "ms-settings:privacy-microphone",
    ),
    (&["업데이트 기록"], "ms-settings:windowsupdate-history"),
    (
        &["윈도우 보안 설정", "윈도우 보안"],
        "ms-settings:windowsdefender",
    ),
    (&["정품 인증 설정"], "ms-settings:activation"),
    (&["문제 해결 설정"], "ms-settings:troubleshoot"),
    (&["볼륨 믹서", "앱 볼륨"], "ms-settings:apps-volume"),
];

/// 프로그램 별명: (서로 같은 이름들, 실행 파일).
pub const APPS: &[(&[&str], &str)] = &[
    (
        &["크롬", "구글 크롬", "chrome", "google chrome"],
        "chrome.exe",
    ),
    (
        &[
            "엣지",
            "에지",
            "마이크로소프트 엣지",
            "microsoft edge",
            "edge",
        ],
        "msedge.exe",
    ),
    (
        &["웨일", "네이버 웨일", "whale", "naver whale"],
        "whale.exe",
    ),
    (&["파이어폭스", "firefox"], "firefox.exe"),
    (&["메모장", "notepad"], "notepad.exe"),
    (&["계산기", "calculator"], "calculatorapp.exe"),
    (&["그림판", "paint"], "mspaint.exe"),
    (&["카카오톡", "카톡", "kakaotalk"], "kakaotalk.exe"),
    (&["워드", "word", "microsoft word", "ms워드"], "winword.exe"),
    (&["엑셀", "excel", "microsoft excel"], "excel.exe"),
    (
        &[
            "파워포인트",
            "파포",
            "피피티",
            "ppt",
            "powerpoint",
            "microsoft powerpoint",
        ],
        "powerpnt.exe",
    ),
    (&["한글", "한컴 한글", "hwp", "아래아한글"], "hwp.exe"),
    (&["디스코드", "discord"], "discord.exe"),
    (&["스팀", "steam"], "steam.exe"),
    (&["줌", "zoom", "zoom workplace"], "zoom.exe"),
    (&["팀즈", "teams", "microsoft teams"], "ms-teams.exe"),
    (&["슬랙", "slack"], "slack.exe"),
    (&["노션", "notion"], "notion.exe"),
    (
        &[
            "비주얼 스튜디오 코드",
            "vs code",
            "브이에스 코드",
            "visual studio code",
        ],
        "code.exe",
    ),
    (
        &["파이참", "pycharm", "pycharm community edition"],
        "pycharm64.exe",
    ),
    (
        &["파일 탐색기", "탐색기", "file explorer", "윈도우 탐색기"],
        "explorer.exe",
    ),
    (&["작업 관리자", "task manager"], "taskmgr.exe"),
    (
        &["캡처 도구", "snipping tool", "캡쳐 도구"],
        "snippingtool.exe",
    ),
    (&["카메라", "camera"], "windowscamera.exe"),
    (&["시계", "알람", "clock"], "time.exe"),
    (&["달력", "캘린더", "calendar"], ""),
    (&["스포티파이", "spotify"], "spotify.exe"),
    (&["멜론", "melon"], "melon.exe"),
    (&["곰플레이어", "gom player"], "gom.exe"),
    (&["팟플레이어", "potplayer"], "potplayermini64.exe"),
    (&["라인", "line"], "line.exe"),
    (&["텔레그램", "telegram"], "telegram.exe"),
    (&["오비에스", "obs", "obs studio"], "obs64.exe"),
    (&["포토샵", "photoshop"], "photoshop.exe"),
    (&["롤", "리그 오브 레전드", "league of legends"], ""),
    (&["마인크래프트", "minecraft", "minecraft launcher"], ""),
    (&["터미널", "terminal"], "windowsterminal.exe"),
    (&["제어판", "control panel"], ""),
    (&["아웃룩", "outlook"], "olk.exe"),
    (&["원노트", "onenote"], "onenote.exe"),
    (&["한쇼", "hshow"], "hshow.exe"),
    (&["한셀", "hcell"], "hcell.exe"),
    (&["스카이프", "skype"], "skype.exe"),
    (&["발로란트", "valorant"], ""),
    (&["로블록스", "roblox", "roblox player"], ""),
    (&["메이플스토리", "maplestory"], ""),
    (&["배틀그라운드", "pubg", "pubg battlegrounds"], ""),
    (&["오버워치", "overwatch"], ""),
    (
        &["에픽게임즈", "epic games", "epic games launcher"],
        "epicgameslauncher.exe",
    ),
    (
        &["일러스트레이터", "illustrator", "adobe illustrator"],
        "illustrator.exe",
    ),
    (&["프리미어", "premiere", "adobe premiere"], ""),
    (&["피그마", "figma"], "figma.exe"),
    (&["블렌더", "blender"], "blender.exe"),
    (&["캡컷", "capcut"], "capcut.exe"),
    (&["비주얼 스튜디오", "visual studio"], "devenv.exe"),
    (&["파이썬", "python"], ""),
    (&["인텔리제이", "intellij", "intellij idea"], "idea64.exe"),
    (&["안드로이드 스튜디오", "android studio"], "studio64.exe"),
    (&["유니티", "unity", "unity hub"], "unity hub.exe"),
    (&["옵시디언", "obsidian"], "obsidian.exe"),
    (&["원드라이브", "onedrive"], ""),
    (&["스티커 메모", "sticky notes"], ""),
    (&["날씨앱", "날씨", "weather"], ""),
    (&["반디집", "bandizip"], "bandizip.exe"),
    (&["알집", "alzip"], "alzip.exe"),
    (&["브이엠웨어", "vmware"], "vmware.exe"),
    (&["스토어", "microsoft store", "마이크로소프트 스토어"], ""),
];

/// 단추 글자: 말한 낱말과 화면 글자가 다른 언어여도 맞게.
const BUTTONS: &[&[&str]] = &[
    &["로그인", "log in", "sign in", "login"],
    &["로그아웃", "log out", "sign out", "logout"],
    &["확인", "ok", "오케이"],
    &["취소", "cancel"],
    &["닫기", "close", "x", "엑스"],
    &["다음", "next"],
    &["이전", "previous", "back"],
    &["저장", "save"],
    &["저장 안 함", "don't save"],
    &["검색", "search", "돋보기"],
    &["구독", "subscribe"],
    &["좋아요", "like"],
    &["건너뛰기", "skip", "광고 건너뛰기", "skip ad"],
    &["설정", "settings", "톱니바퀴", "톱니"],
    &["홈", "home"],
    &["파일", "file"],
    &["편집", "edit"],
    &["보기", "view"],
    &["도움말", "help"],
    &["예", "yes"],
    &["아니요", "아니오", "no"],
    &["메뉴", "menu", "햄버거"],
    &["추가", "add", "플러스", "+"],
];

/// 견주기 좋게: 소문자로 바꾸고 글자·숫자만 남긴다(띄어쓰기·문장 부호 무시).
pub fn norm(s: &str) -> String {
    s.chars()
        .filter(|c| c.is_alphanumeric() || *c == '+')
        .flat_map(char::to_lowercase)
        .collect()
}

/// 끝에 붙는 말을 뗀 모양들("크롬 앱" → "크롬"). 첫째는 늘 원래 글.
fn variants(s: &str) -> Vec<String> {
    let full = norm(s);
    let mut v = vec![full.clone()];
    for tail in [
        "홈페이지",
        "프로그램",
        "사이트",
        "브라우저",
        "폴더",
        "화면",
        "설정",
        "페이지",
        "앱",
        "창",
        "탭",
        "버튼",
        "단추",
        "링크",
        "메뉴",
    ] {
        if let Some(cut) = full.strip_suffix(tail) {
            if !cut.is_empty() {
                v.push(cut.to_string());
            }
        }
    }
    v
}

fn same(names: &[&str], n: &str) -> bool {
    names.iter().any(|x| norm(x) == n)
}

/// 사이트 이름이 꼭 맞을 때.
pub fn site_named(s: &str) -> Option<&'static Site> {
    let full = norm(s);
    if ["설정", "폴더", "앱", "프로그램"]
        .iter()
        .any(|t| full.ends_with(t))
    {
        return None; // "인터넷 설정"·"유튜브 앱"은 사이트를 말한 것이 아니다
    }
    variants(s)
        .iter()
        .find_map(|v| SITES.iter().find(|x| same(x.names, v)))
}

/// 덧붙인 사이트([`MORE_SITES`]) 이름이 꼭 맞을 때.
pub fn more_site(s: &str) -> Option<&'static Site> {
    let full = norm(s);
    if ["설정", "폴더", "앱", "프로그램"]
        .iter()
        .any(|t| full.ends_with(t))
    {
        return None;
    }
    variants(s)
        .iter()
        .find_map(|v| MORE_SITES.iter().find(|x| same(x.names, v)))
}

/// 조금 틀리게 들린 사이트 이름(하나로 좁혀질 때만).
pub fn site_like(s: &str) -> Option<&'static Site> {
    let names: Vec<(usize, &str)> = SITES
        .iter()
        .enumerate()
        .flat_map(|(i, x)| x.names.iter().map(move |n| (i, *n)))
        .collect();
    let q = norm(s);
    let mut hit = names
        .iter()
        .filter(|(_, n)| close(&q, &norm(n)))
        .map(|(i, _)| *i);
    let first = hit.next()?;
    hit.all(|i| i == first).then(|| &SITES[first])
}

/// 주소(주소창 글, `https://`가 없어도 됨)로 사이트를 찾는다. 더 자세히 맞는 쪽이 이긴다.
pub fn site_of_url(url: &str) -> Option<&'static Site> {
    let rest = url.split_once("://").map_or(url, |(_, r)| r);
    let end = rest.find(['?', '#']).unwrap_or(rest.len());
    let (host, path) = rest[..end].split_once('/').unwrap_or((&rest[..end], ""));
    let host = host.split(':').next().unwrap_or("").to_ascii_lowercase();
    let mut best: Option<(usize, &Site)> = None;
    for s in SITES.iter().chain(MORE_SITES) {
        for h in s.hosts {
            let (want, dir) = h.split_once('/').unwrap_or((h, ""));
            let host_ok = host == want
                || host
                    .strip_suffix(want)
                    .is_some_and(|left| left.ends_with('.'));
            let dir_ok = dir.is_empty() || path == dir || path.starts_with(&format!("{dir}/"));
            if host_ok && dir_ok && best.is_none_or(|(n, _)| h.len() > n) {
                best = Some((h.len(), s));
            }
        }
    }
    best.map(|(_, s)| s)
}

/// 폴더·설정 화면을 여는 고정 글.
pub fn place_named(s: &str) -> Option<&'static str> {
    // "블루투스 설정"처럼 통째로 있는 이름을 먼저, 다음에 끝말을 뗀 이름.
    variants(s)
        .iter()
        .find_map(|v| PLACES.iter().find(|p| same(p.0, v)))
        .map(|p| p.1)
}

/// 검색 결과 주소. 검색 주소가 없는 사이트는 `None`.
pub fn search_url(site: &Site, query: &str) -> Option<String> {
    Some(site.search?.replace("{}", &encode(query.trim())))
}

/// 주소에 넣을 수 있게(UTF-8 바이트를 %XX로).
pub fn encode(s: &str) -> String {
    let mut o = String::with_capacity(s.len() * 3);
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) {
            o.push(char::from(b));
        } else {
            o.push_str(&format!("%{b:02X}"));
        }
    }
    o
}

/// 이름 하나를 찾을 때 함께 볼 이름들(원래 글 먼저, 다음에 별명).
pub fn also_known(s: &str) -> Vec<String> {
    let base = variants(s);
    let mut v = base.clone();
    let mut add = |names: &[&str]| {
        if base.iter().any(|b| same(names, b)) {
            v.extend(names.iter().map(|n| norm(n)));
        }
    };
    APPS.iter().for_each(|a| add(a.0));
    MORE_APPS.iter().for_each(|a| add(a));
    SITES.iter().chain(MORE_SITES).for_each(|x| add(x.names));
    BUTTONS.iter().for_each(|b| add(b));
    let mut seen = Vec::new();
    v.retain(|x| {
        !x.is_empty() && !seen.contains(x) && {
            seen.push(x.clone());
            true
        }
    });
    v
}

/// 별명으로 아는 실행 파일 이름.
pub fn exe_named(s: &str) -> Option<&'static str> {
    variants(s)
        .iter()
        .find_map(|v| APPS.iter().find(|a| same(a.0, v)))
        .map(|a| a.1)
        .filter(|e| !e.is_empty())
}

/// 고른 결과.
#[derive(Debug, PartialEq, Eq)]
pub enum Pick {
    One(usize),
    /// 똑같이 잘 맞는 것이 여럿(나온 차례).
    Many(Vec<usize>),
    None,
}

/// `names` 가운데 `query`에 가장 잘 맞는 것. 꼭 맞음 > 별명 > 앞이 맞음 > 들어 있음 > 비슷함.
pub fn pick<S: AsRef<str>>(query: &str, names: &[S]) -> Pick {
    let q = norm(query);
    if q.is_empty() {
        return Pick::None;
    }
    let all = also_known(query);
    let mut best = 0u8;
    let mut hits = Vec::new();
    for (i, n) in names.iter().enumerate() {
        let n = norm(n.as_ref());
        let s = score(&q, &all, &n);
        if s > best {
            best = s;
            hits.clear();
        }
        if s == best && s > 0 {
            hits.push(i);
        }
    }
    match hits.len() {
        0 => Pick::None,
        1 => Pick::One(hits[0]),
        _ => Pick::Many(hits),
    }
}

/// 단추 고르기: [`pick`]과 같되 뜻이 거꾸로인 것("저장" ↔ "저장 안 함", "구독" ↔ "구독 취소")은 아예 빼고 고른다.
pub fn pick_button<S: AsRef<str>>(query: &str, names: &[S]) -> Pick {
    let want = polarity(query);
    let q = norm(query);
    let all = also_known(query);
    let left: Vec<usize> = (0..names.len())
        .filter(|i| {
            let n = names[*i].as_ref();
            norm(n) == q
                || (polarity(n) == want
                    && !all.iter().any(|q| turned(q, n))
                    && !turned(&norm(n), query))
        })
        .collect();
    let kept: Vec<&str> = left.iter().map(|i| names[*i].as_ref()).collect();
    match pick(query, &kept) {
        Pick::One(i) => Pick::One(left[i]),
        Pick::Many(v) => Pick::Many(v.into_iter().map(|i| left[i]).collect()),
        Pick::None => Pick::None,
    }
}

/// `name`이 말한 것과 뜻이 거꾸로인가("저장" ↔ "저장 안 함").
pub(crate) fn turned_name(say: &str, name: &str) -> bool {
    polarity(say) != polarity(name) || turned(say, name) || turned(&norm(name), say)
}

/// 단추 이름에서 글쇠 표시("(D)"·"&")와 뒤의 "..."를 뗀다: "휴지통 비우기(B)..." → "휴지통 비우기".
pub fn plain(name: &str) -> String {
    let t = name.split('\t').next().unwrap_or("").replace('&', "");
    let mut out = String::new();
    let mut rest = t.as_str();
    while let Some(i) = rest.find('(') {
        let mut inner = rest[i + 1..].chars();
        let key = inner.next().is_some_and(|c| c.is_ascii_alphanumeric());
        out.push_str(&rest[..i]);
        if key && inner.next() == Some(')') {
            rest = &rest[i + 3..];
        } else {
            out.push('(');
            rest = &rest[i + 1..];
        }
    }
    out.push_str(rest);
    out.trim_end_matches(|c: char| c.is_whitespace() || matches!(c, '.' | '…'))
        .trim()
        .to_string()
}

/// 소문자 낱말들.
fn parts(name: &str) -> Vec<String> {
    plain(name)
        .to_lowercase()
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .map(str::to_string)
        .collect()
}

/// 누르면 파일이나 프로그램이 지워지는 단추인가. "삭제된 메일"·"휴지통"처럼 여는 것과
/// "즐겨찾기에서 제거"처럼 목록에서만 빼는 것은 아니다. 첫 낱말이나 끝 낱말이 '지우다'일 때만 그렇게 본다.
pub fn deletes(name: &str) -> bool {
    const DO: &[&str] = &[
        "삭제",
        "삭제하기",
        "영구삭제",
        "제거",
        "제거하기",
        "지우기",
        "delete",
        "uninstall",
        "remove",
        "erase",
    ];
    let w = parts(name);
    let tight = norm(&plain(name));
    let any = |v: &[&str]| v.iter().any(|x| tight.contains(x));
    // 되돌리는 것과 목록·고정에서만 빼는 것.
    if any(&["취소", "cancel", "undo"])
        || any(&[
            "즐겨찾기",
            "시작화면",
            "작업표시줄",
            "favorites",
            "quickaccess",
            "fromstart",
            "taskbar",
        ])
    {
        return false;
    }
    let is = |x: Option<&String>| x.is_some_and(|x| DO.contains(&x.as_str()));
    let bin = any(&["휴지통", "recyclebin"])
        && any(&["비우", "이동", "보내", "버리", "empty", "move", "send"]);
    is(w.first())
        || is(w.last())
        || bin
        || any(&[
            "영구삭제",
            "영구적으로삭제",
            "완전히삭제",
            "permanentlydelete",
        ])
}

/// 지우기·보내기·돈 내기처럼 되돌리기 어려운 단추일 수 있나. 자리나 색으로 찾았을 때는 누르지 않고 묻는다.
/// 넓게 본다(한 번 더 묻게 될 뿐이다).
pub fn weighty(name: &str) -> bool {
    const HAS: &[&str] = &[
        "삭제",
        "지우",
        "제거",
        "비우",
        "보내",
        "전송",
        "발송",
        "제출",
        "결제",
        "결재",
        "구매",
        "구입",
        "주문",
        "송금",
        "이체",
        "입금",
        "출금",
        "충전",
        "후원",
        "탈퇴",
        "해지",
        "예약",
        "신청",
        "게시",
        "올리기",
        "등록",
        "초기화",
        "재설정",
        "동의",
        "승인",
        "구독",
        "checkout",
        "placeorder",
        "unsubscribe",
    ];
    const WORDS: &[&str] = &[
        "delete",
        "remove",
        "erase",
        "clear",
        "empty",
        "trash",
        "discard",
        "send",
        "submit",
        "pay",
        "payment",
        "paypal",
        "buy",
        "purchase",
        "order",
        "transfer",
        "donate",
        "subscribe",
        "post",
        "publish",
        "tweet",
        "confirm",
        "agree",
        "accept",
        "approve",
        "reset",
        "uninstall",
        "book",
    ];
    let tight = norm(&plain(name));
    HAS.iter().any(|x| tight.contains(x))
        || parts(name).iter().any(|w| WORDS.contains(&w.as_str()))
        || deletes(name)
        || resets(name)
}

/// 윈도우 설정에서 지우거나 처음으로 되돌리거나 밖에서 들어오게 하는 단추인가.
pub fn resets(name: &str) -> bool {
    let tight = norm(&plain(name));
    let w = parts(name);
    deletes(name)
        || [
            "초기화",
            "재설정",
            "지금정리",
            "모두삭제",
            "원격데스크톱",
            "remotedesktop",
            "개발자모드",
            "developermode",
            "cleanupnow",
            "cleanup",
        ]
        .iter()
        .any(|x| tight.contains(x))
        || w.iter().any(|x| x == "reset" || x == "uninstall")
}

/// (안 한다는 말이 있나, 되돌린다는 말이 있나).
fn polarity(s: &str) -> (bool, bool) {
    let low = s.to_lowercase().replace('\u{2019}', "'");
    let words: Vec<&str> = low
        .split(|c: char| !c.is_alphanumeric() && c != '\'')
        .filter(|w| !w.is_empty())
        .collect();
    let tight = norm(s);
    let not = words.iter().any(|w| {
        matches!(
            *w,
            "안" | "못" | "not" | "never" | "don't" | "dont" | "without" | "deny" | "refuse"
        )
    }) || (words.first() == Some(&"no"))
        || [
            "않",
            "안함",
            "안해",
            "하지마",
            "하지말",
            "금지",
            "거부",
            "거절",
            "아니요",
            "아니오",
            "비허용",
        ]
        .iter()
        .any(|x| tight.contains(x));
    let undo = ["취소", "해제", "해지", "철회", "비활성"]
        .iter()
        .any(|x| tight.contains(x))
        || words.iter().any(|w| {
            matches!(
                *w,
                "cancel" | "undo" | "remove" | "disable" | "turn off" | "off"
            )
        });
    (not, undo)
}

/// `name`의 어떤 낱말이 `q` 앞에 반대말 머리(un-, dis-, 비, 미, 불)를 붙인 것인가.
fn turned(q: &str, name: &str) -> bool {
    q.chars().count() >= 2
        && name
            .to_lowercase()
            .split(|c: char| !c.is_alphanumeric())
            .any(|w| {
                ["un", "dis", "de", "비", "미", "불"]
                    .iter()
                    .any(|p| w.strip_prefix(p).is_some_and(|x| x.starts_with(q)))
            })
}

fn score(q: &str, all: &[String], n: &str) -> u8 {
    // 한 글자는 어디에나 들어 있어서 꼭 맞을 때만 본다.
    let long = |x: &str| x.chars().count() >= 2;
    if n.is_empty() {
        0
    } else if n == q {
        6
    } else if all.iter().any(|a| a == n) {
        5
    } else if all.iter().any(|a| long(a) && n.starts_with(a.as_str())) {
        4
    } else if all.iter().any(|a| long(a) && n.contains(a.as_str())) {
        3
    } else if close(q, n) {
        2
    } else {
        0
    }
}

/// 한글을 자모로 풀어 조금(대략 넷 중 하나까지) 다르면 비슷하다고 본다.
fn close(a: &str, b: &str) -> bool {
    // "1번"과 "2번"은 비슷한 것이 아니다.
    let digits = |s: &str| s.chars().filter(char::is_ascii_digit).collect::<String>();
    if digits(a) != digits(b) {
        return false;
    }
    let (a, b) = (jamo(a), jamo(b));
    let n = a.len().max(b.len());
    if a.len().min(b.len()) < 4 || a.len().abs_diff(b.len()) > n / 4 {
        return false;
    }
    distance(&a, &b) <= n / 4
}

pub(crate) fn jamo(s: &str) -> Vec<u32> {
    let mut o = Vec::new();
    for c in s.chars() {
        let x = c as u32;
        if (0xAC00..=0xD7A3).contains(&x) {
            let k = x - 0xAC00;
            o.push(0x1100 + k / 588);
            o.push(0x1161 + k % 588 / 28);
            let tail = k % 28;
            if tail > 0 {
                o.push(0x11A7 + tail);
            }
        } else {
            o.push(x);
        }
    }
    o
}

pub(crate) fn distance(a: &[u32], b: &[u32]) -> usize {
    let mut row: Vec<usize> = (0..=b.len()).collect();
    for (i, x) in a.iter().enumerate() {
        let mut diag = row[0];
        row[0] = i + 1;
        for (j, y) in b.iter().enumerate() {
            let keep = diag + usize::from(x != y);
            diag = row[j + 1];
            row[j + 1] = keep.min(row[j] + 1).min(diag + 1);
        }
    }
    row[b.len()]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sites_by_name_and_by_address() {
        for (say, home) in [
            ("유튜브", "https://www.youtube.com/"),
            ("구글 사이트", "https://www.google.com/"),
            ("GitHub", "https://github.com/"),
            ("네이버 지도", "https://map.naver.com/"),
        ] {
            assert_eq!(site_named(say).unwrap().home, home, "{say}");
        }
        assert!(site_named("메모장").is_none());
        assert_eq!(site_like("유트브").unwrap().names[0], "유튜브");
        for (url, name) in [
            ("youtube.com/results?search_query=a", "유튜브"),
            ("https://music.youtube.com/", "유튜브 뮤직"),
            ("https://www.google.com/maps/place/x", "구글 지도"),
            ("https://www.google.com/search?q=/maps", "구글"),
            ("map.naver.com/p/", "네이버 지도"),
            ("https://www.naver.com:443/", "네이버"),
        ] {
            assert_eq!(site_of_url(url).unwrap().names[0], name, "{url}");
        }
        assert!(site_of_url("https://notyoutube.com/").is_none());
        assert!(site_of_url("https://youtube.com.evil.kr/").is_none());
    }

    #[test]
    fn every_site_address_is_valid_and_belongs_to_its_site() {
        for s in SITES {
            crate::page_handoff::validate_url(s.home).unwrap();
            assert_eq!(site_of_url(s.home), Some(s), "{}", s.home);
            if let Some(u) = search_url(s, "가 나&b=\"/../") {
                crate::page_handoff::validate_url(&u).unwrap();
                assert!(!u.contains("{}") && !u.contains("b=\""), "{u}");
                assert!(
                    u.starts_with("https://") && site_of_url(&u).is_some(),
                    "{u}"
                );
            }
        }
    }

    #[test]
    fn added_sites_are_https_and_do_not_take_over_known_ones() {
        for s in MORE_SITES {
            crate::page_handoff::validate_url(s.home).unwrap();
            assert!(s.home.starts_with("https://"), "{}", s.home);
            if !s.hosts.is_empty() {
                assert_eq!(site_of_url(s.home), Some(s), "{}", s.home);
            }
            if let Some(u) = search_url(s, "가 나&b") {
                crate::page_handoff::validate_url(&u).unwrap();
                assert!(u.starts_with("https://") && !u.contains("{}"), "{u}");
            }
        }
        for (url, name) in [
            ("https://www.youtube.com/shorts/a", "유튜브"),
            ("https://studio.youtube.com/", "유튜브"),
            ("https://en.wikipedia.org/wiki/A", "위키백과"),
            ("https://kin.naver.com/a", "네이버지식인"),
        ] {
            assert_eq!(site_of_url(url).unwrap().names[0], name, "{url}");
        }
        assert_eq!(more_site("백준").unwrap().home, "https://www.acmicpc.net/");
        assert!(more_site("스포티파이 앱").is_none());
        let apps = ["Spotify", "Visual Studio", "Adobe Photoshop 2025"];
        assert_eq!(pick("스포티파이", &apps), Pick::One(0));
        assert_eq!(pick("포토샵", &apps), Pick::One(2));
    }

    #[test]
    fn button_names_lose_only_their_key_marks() {
        for (a, b) in [
            ("삭제(D)", "삭제"),
            ("휴지통 비우기(&B)...", "휴지통 비우기"),
            ("Uninstall…", "Uninstall"),
            ("열기(O)\tCtrl+O", "열기"),
            ("사진 (2024)", "사진 (2024)"),
            ("한글(가) (", "한글(가) ("),
        ] {
            assert_eq!(plain(a), b);
        }
        for n in [
            "PC에서 제거",
            "이 항목 삭제",
            "Move to Recycle Bin",
            "Remove",
        ] {
            assert!(deletes(n), "{n}");
        }
        for n in [
            "삭제된 파일 보기",
            "제거된 앱 목록",
            "Undelete",
            "Recycle Bin",
        ] {
            assert!(!deletes(n), "{n}");
        }
    }

    #[test]
    fn names_are_unique_and_places_are_fixed_targets() {
        let mut seen = Vec::new();
        let lists = SITES
            .iter()
            .map(|s| s.names)
            .chain(PLACES.iter().map(|p| p.0))
            .chain(APPS.iter().map(|a| a.0))
            .chain(MORE_APPS.iter().copied());
        for n in lists.flatten() {
            let n = norm(n);
            assert!(!seen.contains(&n), "{n} 겹침");
            seen.push(n);
        }
        // 덧붙인 사이트는 프로그램과는 겹쳐도 되지만(프로그램이 먼저) 사이트·폴더·설정과는 안 된다.
        let mut seen: Vec<String> = SITES
            .iter()
            .map(|s| s.names)
            .chain(PLACES.iter().map(|p| p.0))
            .flatten()
            .map(|n| norm(n))
            .collect();
        for n in MORE_SITES.iter().flat_map(|s| s.names) {
            let n = norm(n);
            assert!(!seen.contains(&n), "{n} 겹침");
            seen.push(n);
        }
        for p in PLACES {
            assert!(p.1.starts_with("shell:") || p.1.starts_with("ms-settings:"));
        }
        assert_eq!(place_named("블루투스 설정"), Some("ms-settings:bluetooth"));
        assert_eq!(place_named("다운로드 폴더"), Some("shell:Downloads"));
        assert_eq!(place_named("화면 설정"), Some("ms-settings:display"));
    }

    #[test]
    fn buttons_never_gain_or_lose_a_negation() {
        let one = |q: &str, n: &[&str]| match pick_button(q, n) {
            Pick::One(i) => Some(i),
            _ => None,
        };
        assert_eq!(one("저장", &["저장 안 함", "취소"]), None);
        assert_eq!(one("저장", &["저장 안 함", "저장(S)"]), Some(1));
        assert_eq!(one("저장 안 함", &["저장", "저장 안 함(N)"]), Some(1));
        assert_eq!(one("저장 안 함", &["저장"]), None);
        assert_eq!(one("저장 안 함", &["Save", "Don\u{2019}t Save"]), Some(1));
        assert_eq!(one("저장", &["Don't save"]), None);
        assert_eq!(one("동의", &["동의하지 않음"]), None);
        assert_eq!(one("동의", &["비동의"]), None);
        assert_eq!(one("허용", &["허용 안 함", "허용"]), Some(1));
        assert_eq!(one("구독", &["구독 취소"]), None);
        assert_eq!(one("구독", &["Unsubscribe"]), None);
        assert_eq!(one("subscribe", &["Unsubscribe"]), None);
        assert_eq!(one("취소", &["확인", "취소"]), Some(1));
        assert_eq!(one("취소", &["Cancel"]), Some(0));
        assert_eq!(one("아니요", &["예", "No"]), Some(1));
        assert_eq!(one("안내", &["안내 데스크"]), Some(0));
        assert_eq!(one("버튼 1", &["버튼 2"]), None);
    }

    /// 폰이 정리해서 보내는 이름(`VoiceWords.kt`)을 노트북도 안다.
    #[test]
    fn names_the_phone_sends_are_known_here() {
        for n in [
            "구글",
            "유튜브",
            "네이버",
            "다음",
            "네이버 지도",
            "구글 지도",
            "카카오맵",
            "쿠팡",
            "위키백과",
            "나무위키",
            "깃허브",
            "지도",
            "지메일",
            "네이버 메일",
            "네이버 카페",
            "네이버 블로그",
            "네이버 뉴스",
            "네이버 웹툰",
            "네이버 쇼핑",
            "네이버 사전",
            "유튜브 뮤직",
            "넷플릭스",
            "디즈니플러스",
            "티빙",
            "웨이브",
            "왓챠",
            "쿠팡플레이",
            "치지직",
            "트위치",
            "숲",
            "인스타그램",
            "페이스북",
            "트위터",
            "스레드",
            "티스토리",
            "브런치",
            "에브리타임",
            "구글 드라이브",
            "구글 문서",
            "구글 시트",
            "구글 캘린더",
            "구글 번역",
            "구글 클래스룸",
            "파파고",
            "스택오버플로",
            "11번가",
            "지마켓",
            "옥션",
            "당근",
            "무신사",
            "알리익스프레스",
            "아마존",
            "배달의민족",
            "디시인사이드",
            "에펨코리아",
        ] {
            let s = site_named(n).unwrap_or_else(|| panic!("{n}"));
            assert!(s.names.contains(&n), "{n}");
        }
        for n in [
            "다운로드",
            "문서",
            "사진",
            "동영상",
            "음악",
            "휴지통",
            "바탕 화면",
            "설정",
            "블루투스",
            "와이파이",
            "인터넷 설정",
            "디스플레이",
            "소리 설정",
            "배터리 설정",
            "윈도우 업데이트",
            "프린터",
            "마우스 설정",
            "키보드 설정",
            "알림 설정",
            "앱 설정",
        ] {
            assert!(place_named(n).is_some(), "{n}");
        }
        // 끝말을 떼면 사이트 이름이 되는 설정은 설정이 이긴다.
        assert!(site_named("인터넷 설정").is_none());
    }

    #[test]
    fn picking_prefers_exact_then_alias_then_part_then_close() {
        let apps = ["Google Chrome", "Notepad", "Notepad++", "Excel", "Discord"];
        assert_eq!(pick("크롬", &apps), Pick::One(0));
        assert_eq!(pick("메모장", &apps), Pick::One(1));
        assert_eq!(pick("엑셀 프로그램", &apps), Pick::One(3));
        assert_eq!(pick("디스 코드", &apps), Pick::One(4));
        assert_eq!(
            pick("discrod", &apps),
            Pick::None,
            "두 글자 자리바꿈은 멀다"
        );
        assert_eq!(pick("discoord", &apps), Pick::One(4));
        assert_eq!(pick("없는이름", &apps), Pick::None);
        let tabs = ["고양이 - YouTube", "강아지 - YouTube", "NAVER"];
        assert_eq!(pick("유튜브", &tabs), Pick::Many(vec![0, 1]));
        assert_eq!(pick("고양이", &tabs), Pick::One(0));
        assert_eq!(pick("네이버 탭", &tabs), Pick::One(2));
        // 꼭 맞는 단추가 긴 이름을 이긴다.
        let b = ["로그인 상태 유지", "Sign in", "로그인"];
        assert_eq!(pick("로그인", &b), Pick::One(2));
        assert_eq!(pick("로그인", &b[..2]), Pick::One(1));
        assert_eq!(pick("", &b), Pick::None);
        assert_eq!(pick("a", &["abc"]), Pick::None);
    }

    #[test]
    fn encoding_covers_korean_and_symbols() {
        assert_eq!(encode("가 a+b"), "%EA%B0%80%20a%2Bb");
    }
}
