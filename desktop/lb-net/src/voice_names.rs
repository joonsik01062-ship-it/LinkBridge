//! 말로 조작의 이름표 덧붙임: 사용자가 준 '이지스' 명령 목록에서 가려 낸 사이트와 프로그램 이름.
//! 문 닫은 곳, 주소가 바뀐 곳, 확실하지 않은 곳과 명령 창(터미널)·맥 전용 프로그램은 뺐다. 모두 `https`다.
use crate::voice_words::Site;

macro_rules! more {
    ($(($names:expr, $home:expr, $search:expr, $hosts:expr);)*) => {
        &[$(Site { names: &$names, home: $home, search: $search, hosts: &$hosts },)*]
    };
}

/// (이름들, 첫 화면, 검색 주소, 주소로 알아볼 집). 집이 비어 있으면 이름으로만 찾는다.
/// 같은 이름의 프로그램이 깔려 있으면 프로그램이 먼저다.
#[rustfmt::skip]
pub const MORE_SITES: &[Site] = more![
    (["빙", "bing"], "https://www.bing.com/", Some("https://www.bing.com/search?q={}"), ["bing.com"]);
    (["덕덕고"], "https://duckduckgo.com/", Some("https://duckduckgo.com/?q={}"), ["duckduckgo.com"]);
    (["카카오"], "https://www.kakao.com/", None, ["kakao.com"]);
    (["줌닷컴"], "https://zum.com/", None, ["zum.com"]);
    (["구글슬라이드", "구글 프레젠테이션"], "https://slides.google.com/", None, []);
    (["구글포토"], "https://photos.google.com/", None, []);
    (["구글밋"], "https://meet.google.com/", None, []);
    (["구글킵"], "https://keep.google.com/", None, []);
    (["구글폼"], "https://forms.google.com/", None, []);
    (["구글어스"], "https://earth.google.com/", None, []);
    (["구글학술"], "https://scholar.google.com/", Some("https://scholar.google.com/scholar?q={}"), ["scholar.google.com"]);
    (["구글플레이"], "https://play.google.com/", None, []);
    (["구글뉴스"], "https://news.google.com/", Some("https://www.google.com/search?tbm=nws&q={}"), ["news.google.com"]);
    (["구글트렌드"], "https://trends.google.com/", None, []);
    (["구글애널리틱스"], "https://analytics.google.com/", None, []);
    (["구글계정"], "https://myaccount.google.com/", None, []);
    (["구글광고"], "https://ads.google.com/", None, []);
    (["유튜브스튜디오"], "https://studio.youtube.com/", None, []);
    (["유튜브프리미엄"], "https://www.youtube.com/premium", None, []);
    (["유튜브쇼츠"], "https://www.youtube.com/shorts", None, []);
    (["유튜브구독"], "https://www.youtube.com/feed/subscriptions", None, []);
    (["유튜브기록"], "https://www.youtube.com/feed/history", None, []);
    (["유튜브나중에볼동영상"], "https://www.youtube.com/playlist?list=WL", None, []);
    (["유튜브좋아요"], "https://www.youtube.com/playlist?list=LL", None, []);
    (["네이버증권", "네이버페이증권"], "https://finance.naver.com/", None, []);
    (["네이버시리즈"], "https://series.naver.com/", None, []);
    (["네이버파파고"], "https://papago.naver.com/", None, []);
    (["네이버페이"], "https://pay.naver.com/", None, []);
    (["네이버클라우드"], "https://mybox.naver.com/", None, []);
    (["네이버캘린더"], "https://calendar.naver.com/", None, []);
    (["네이버뮤직"], "https://vibe.naver.com/", None, []);
    (["네이버지식인"], "https://kin.naver.com/", Some("https://search.naver.com/search.naver?where=kin&query={}"), ["kin.naver.com"]);
    (["네이버부동산"], "https://land.naver.com/", None, []);
    (["네이버항공권"], "https://flight.naver.com/", None, []);
    (["네이버예약"], "https://booking.naver.com/", None, []);
    (["네이버스포츠"], "https://sports.naver.com/", None, []);
    (["네이버tv"], "https://tv.naver.com/", None, []);
    (["네이버밴드"], "https://band.us/", None, ["band.us"]);
    (["네이버치지직", "치지직웹"], "https://chzzk.naver.com/", None, []);
    (["다음카페"], "https://top.cafe.daum.net/", None, []);
    (["다음메일"], "https://mail.daum.net/", None, []);
    (["다음뉴스"], "https://news.daum.net/", None, []);
    (["다음웹툰"], "https://webtoon.kakao.com/", None, ["webtoon.kakao.com"]);
    (["카카오페이지"], "https://page.kakao.com/", None, ["page.kakao.com"]);
    (["카카오뱅크", "카카오뱅크웹"], "https://www.kakaobank.com/", None, ["kakaobank.com"]);
    (["지니", "지니뮤직"], "https://www.genie.co.kr/", Some("https://www.genie.co.kr/search/searchMain?query={}"), ["genie.co.kr"]);
    (["벅스"], "https://music.bugs.co.kr/", None, ["music.bugs.co.kr"]);
    (["플로"], "https://www.music-flo.com/", None, ["music-flo.com"]);
    (["스포티파이", "스포티파이웹"], "https://open.spotify.com/", Some("https://open.spotify.com/search/{}"), ["open.spotify.com"]);
    (["애플뮤직"], "https://music.apple.com/", None, ["music.apple.com"]);
    (["사운드클라우드"], "https://soundcloud.com/", None, ["soundcloud.com"]);
    (["딥저"], "https://www.deezer.com/", None, ["deezer.com"]);
    (["유튜브키즈"], "https://www.youtubekids.com/", None, ["youtubekids.com"]);
    (["아마존프라임비디오"], "https://www.primevideo.com/", None, ["primevideo.com"]);
    (["훌루"], "https://www.hulu.com/", None, ["hulu.com"]);
    (["애플티비"], "https://tv.apple.com/", None, ["tv.apple.com"]);
    (["라프텔"], "https://laftel.net/", None, ["laftel.net"]);
    (["트위치웹"], "https://www.twitch.tv/", None, []);
    (["비메오"], "https://vimeo.com/", None, ["vimeo.com"]);
    (["데일리모션"], "https://www.dailymotion.com/", None, ["dailymotion.com"]);
    (["크런치롤"], "https://www.crunchyroll.com/", None, ["crunchyroll.com"]);
    (["imdb"], "https://www.imdb.com/", Some("https://www.imdb.com/find/?q={}"), ["imdb.com"]);
    (["로튼토마토"], "https://www.rottentomatoes.com/", None, ["rottentomatoes.com"]);
    (["왓챠피디아"], "https://pedia.watcha.com/", None, []);
    (["레터박스"], "https://letterboxd.com/", None, ["letterboxd.com"]);
    (["씨지브이"], "https://www.cgv.co.kr/", None, ["cgv.co.kr"]);
    (["롯데시네마"], "https://www.lottecinema.co.kr/", None, ["lottecinema.co.kr"]);
    (["메가박스"], "https://www.megabox.co.kr/", None, ["megabox.co.kr"]);
    (["이베이"], "https://www.ebay.com/", Some("https://www.ebay.com/sch/i.html?_nkw={}"), ["ebay.com"]);
    (["다나와"], "https://www.danawa.com/", Some("https://search.danawa.com/dsearch.php?query={}"), ["danawa.com"]);
    (["에누리"], "https://www.enuri.com/", None, ["enuri.com"]);
    (["컬리"], "https://www.kurly.com/", None, ["kurly.com"]);
    (["오늘의집"], "https://ohou.se/", None, ["ohou.se"]);
    (["지그재그"], "https://zigzag.kr/", None, ["zigzag.kr"]);
    (["에이블리"], "https://m.a-bly.com/", None, ["m.a-bly.com"]);
    (["번개장터"], "https://m.bunjang.co.kr/", None, ["m.bunjang.co.kr"]);
    (["중고나라"], "https://web.joongna.com/", None, ["web.joongna.com"]);
    (["올리브영"], "https://www.oliveyoung.co.kr/", None, ["oliveyoung.co.kr"]);
    (["이케아"], "https://www.ikea.com/kr/ko", None, []);
    (["다이소몰"], "https://www.daisomall.co.kr/", None, ["daisomall.co.kr"]);
    (["요기요"], "https://www.yogiyo.co.kr/", None, ["yogiyo.co.kr"]);
    (["쿠팡이츠"], "https://www.coupangeats.com/", None, ["coupangeats.com"]);
    (["교보문고"], "https://www.kyobobook.co.kr/", Some("https://search.kyobobook.co.kr/search?keyword={}"), ["kyobobook.co.kr"]);
    (["예스이십사"], "https://www.yes24.com/", Some("https://www.yes24.com/Product/Search?query={}"), ["yes24.com"]);
    (["알라딘"], "https://www.aladin.co.kr/", Some("https://www.aladin.co.kr/search/wsearchresult.aspx?SearchWord={}"), ["aladin.co.kr"]);
    (["리디"], "https://ridibooks.com/", None, ["ridibooks.com"]);
    (["밀리의서재"], "https://www.millie.co.kr/", None, ["millie.co.kr"]);
    (["문피아"], "https://www.munpia.com/", None, ["munpia.com"]);
    (["노벨피아"], "https://novelpia.com/", None, ["novelpia.com"]);
    (["조아라"], "https://www.joara.com/", None, ["joara.com"]);
    (["영어위키"], "https://en.wikipedia.org/", None, []);
    (["위키낱말사전"], "https://ko.wiktionary.org/", None, ["ko.wiktionary.org"]);
    (["국립국어원"], "https://stdict.korean.go.kr/", None, ["stdict.korean.go.kr"]);
    (["우리말샘"], "https://opendict.korean.go.kr/", None, ["opendict.korean.go.kr"]);
    (["다음백과"], "https://100.daum.net/", None, []);
    (["두산백과"], "https://www.doopedia.co.kr/", None, ["doopedia.co.kr"]);
    (["한국민족문화대백과"], "https://encykorea.aks.ac.kr/", None, ["encykorea.aks.ac.kr"]);
    (["리브레위키"], "https://librewiki.net/", None, ["librewiki.net"]);
    (["깃랩"], "https://gitlab.com/", None, ["gitlab.com"]);
    (["비트버킷"], "https://bitbucket.org/", None, ["bitbucket.org"]);
    (["엠디엔"], "https://developer.mozilla.org/ko", Some("https://developer.mozilla.org/ko/search?q={}"), ["developer.mozilla.org"]);
    (["더블유삼스쿨"], "https://www.w3schools.com/", None, ["w3schools.com"]);
    (["코드펜"], "https://codepen.io/", None, ["codepen.io"]);
    (["제이에스피들"], "https://jsfiddle.net/", None, ["jsfiddle.net"]);
    (["리플릿"], "https://replit.com/", None, ["replit.com"]);
    (["코드샌드박스"], "https://codesandbox.io/", None, ["codesandbox.io"]);
    (["스택블리츠"], "https://stackblitz.com/", None, ["stackblitz.com"]);
    (["파이썬공식"], "https://www.python.org/", None, ["python.org"]);
    (["파이썬독스"], "https://docs.python.org/ko/3", None, []);
    (["피아이피아이"], "https://pypi.org/", Some("https://pypi.org/search/?q={}"), ["pypi.org"]);
    (["엔피엠"], "https://www.npmjs.com/", Some("https://www.npmjs.com/search?q={}"), ["npmjs.com"]);
    (["노드제이에스"], "https://nodejs.org/", None, ["nodejs.org"]);
    (["리액트"], "https://react.dev/", None, ["react.dev"]);
    (["뷰"], "https://vuejs.org/", None, ["vuejs.org"]);
    (["스벨트"], "https://svelte.dev/", None, ["svelte.dev"]);
    (["타입스크립트"], "https://www.typescriptlang.org/", None, ["typescriptlang.org"]);
    (["쿠버네티스"], "https://kubernetes.io/", None, ["kubernetes.io"]);
    (["도커허브"], "https://hub.docker.com/", Some("https://hub.docker.com/search?q={}"), ["hub.docker.com"]);
    (["캐글"], "https://www.kaggle.com/", None, ["kaggle.com"]);
    (["허깅페이스"], "https://huggingface.co/", None, ["huggingface.co"]);
    (["구글콜랩"], "https://colab.research.google.com/", None, []);
    (["주피터"], "https://jupyter.org/", None, ["jupyter.org"]);
    (["리트코드"], "https://leetcode.com/", None, ["leetcode.com"]);
    (["백준", "백준 온라인 저지"], "https://www.acmicpc.net/", None, ["acmicpc.net"]);
    (["프로그래머스"], "https://programmers.co.kr/", None, ["programmers.co.kr"]);
    (["코드포스"], "https://codeforces.com/", None, ["codeforces.com"]);
    (["해커랭크"], "https://www.hackerrank.com/", None, ["hackerrank.com"]);
    (["코딩도장"], "https://codingdojang.com/", None, ["codingdojang.com"]);
    (["생활코딩"], "https://opentutorials.org/", None, ["opentutorials.org"]);
    (["노마드코더"], "https://nomadcoders.co/", None, ["nomadcoders.co"]);
    (["인프런"], "https://www.inflearn.com/", None, ["inflearn.com"]);
    (["패스트캠퍼스"], "https://fastcampus.co.kr/", None, ["fastcampus.co.kr"]);
    (["코드잇"], "https://www.codeit.kr/", None, ["codeit.kr"]);
    (["엔트리"], "https://playentry.org/", None, ["playentry.org"]);
    (["스크래치"], "https://scratch.mit.edu/", None, ["scratch.mit.edu"]);
    (["코드닷오알지"], "https://code.org/", None, ["code.org"]);
    (["파이썬튜터"], "https://pythontutor.com/", None, ["pythontutor.com"]);
    (["벨로그"], "https://velog.io/", None, ["velog.io"]);
    (["미디엄"], "https://medium.com/", None, ["medium.com"]);
    (["데브"], "https://dev.to/", None, ["dev.to"]);
    (["해커뉴스"], "https://news.ycombinator.com/", None, ["news.ycombinator.com"]);
    (["디스이즈게임"], "https://www.thisisgame.com/", None, ["thisisgame.com"]);
    (["인벤"], "https://www.inven.co.kr/", None, ["inven.co.kr"]);
    (["루리웹"], "https://ruliweb.com/", None, ["ruliweb.com"]);
    (["더쿠"], "https://theqoo.net/", None, ["theqoo.net"]);
    (["클리앙"], "https://www.clien.net/", None, ["clien.net"]);
    (["뽐뿌"], "https://www.ppomppu.co.kr/", None, ["ppomppu.co.kr"]);
    (["오늘의유머"], "https://www.todayhumor.co.kr/", None, ["todayhumor.co.kr"]);
    (["블라인드"], "https://www.teamblind.com/", None, ["teamblind.com"]);
    (["레딧", "reddit"], "https://www.reddit.com/", Some("https://www.reddit.com/search/?q={}"), ["reddit.com"]);
    (["틱톡", "tiktok"], "https://www.tiktok.com/", None, ["tiktok.com"]);
    (["핀터레스트", "핀터레스트웹", "pinterest"], "https://www.pinterest.com/", Some("https://www.pinterest.com/search/pins/?q={}"), ["pinterest.com"]);
    (["링크드인", "linkedin"], "https://www.linkedin.com/", None, ["linkedin.com"]);
    (["디스코드", "디스코드웹"], "https://discord.com/app", None, []);
    (["텔레그램", "텔레그램웹"], "https://web.telegram.org/", None, ["web.telegram.org"]);
    (["왓츠앱", "왓츠앱웹"], "https://web.whatsapp.com/", None, ["web.whatsapp.com"]);
    (["블루스카이"], "https://bsky.app/", None, ["bsky.app"]);
    (["마스토돈"], "https://mastodon.social/", None, ["mastodon.social"]);
    (["스냅챗"], "https://www.snapchat.com/", None, ["snapchat.com"]);
    (["탐블러"], "https://www.tumblr.com/", None, ["tumblr.com"]);
    (["라인", "라인웹"], "https://line.me/", None, ["line.me"]);
    (["제미나이", "gemini"], "https://gemini.google.com/", None, []);
    (["퍼플렉시티"], "https://www.perplexity.ai/", None, ["perplexity.ai"]);
    (["코파일럿"], "https://copilot.microsoft.com/", None, ["copilot.microsoft.com"]);
    (["뤼튼"], "https://wrtn.ai/", None, ["wrtn.ai"]);
    (["미드저니"], "https://www.midjourney.com/", None, ["midjourney.com"]);
    (["캔바"], "https://www.canva.com/", None, ["canva.com"]);
    (["노션", "노션웹"], "https://www.notion.so/", None, ["notion.so"]);
    (["트렐로"], "https://trello.com/", None, ["trello.com"]);
    (["아사나"], "https://asana.com/", None, ["asana.com"]);
    (["지라"], "https://www.atlassian.com/software/jira", None, []);
    (["컨플루언스"], "https://www.atlassian.com/software/confluence", None, []);
    (["줌", "줌웹"], "https://zoom.us/", None, ["zoom.us"]);
    (["팀즈", "팀즈웹"], "https://teams.microsoft.com/", None, ["teams.microsoft.com"]);
    (["아웃룩", "아웃룩웹"], "https://outlook.live.com/", None, ["outlook.live.com"]);
    (["원드라이브", "원드라이브웹"], "https://onedrive.live.com/", None, ["onedrive.live.com"]);
    (["오피스웹"], "https://www.office.com/", None, ["office.com"]);
    (["드롭박스"], "https://www.dropbox.com/", None, ["dropbox.com"]);
    (["박스"], "https://www.box.com/", None, ["box.com"]);
    (["워드프레스"], "https://wordpress.com/", None, ["wordpress.com"]);
    (["윅스"], "https://www.wix.com/", None, ["wix.com"]);
    (["스퀘어스페이스"], "https://www.squarespace.com/", None, ["squarespace.com"]);
    (["깃북"], "https://www.gitbook.com/", None, ["gitbook.com"]);
    (["에어테이블"], "https://airtable.com/", None, ["airtable.com"]);
    (["미로"], "https://miro.com/", None, ["miro.com"]);
    (["루시드차트"], "https://www.lucidchart.com/", None, ["lucidchart.com"]);
    (["제트브레인"], "https://www.jetbrains.com/", None, ["jetbrains.com"]);
    (["마이크로소프트"], "https://www.microsoft.com/", None, ["microsoft.com"]);
    (["애플"], "https://www.apple.com/", None, ["apple.com"]);
    (["삼성"], "https://www.samsung.com/", None, ["samsung.com"]);
    (["엘지"], "https://www.lg.com/", None, ["lg.com"]);
    (["소니"], "https://www.sony.com/", None, ["sony.com"]);
    (["엔비디아"], "https://www.nvidia.com/", None, ["nvidia.com"]);
    (["에이엠디"], "https://www.amd.com/", None, ["amd.com"]);
    (["인텔"], "https://www.intel.com/", None, ["intel.com"]);
    (["구글클라우드"], "https://cloud.google.com/", None, []);
    (["에이더블유에스"], "https://aws.amazon.com/", None, []);
    (["애저"], "https://azure.microsoft.com/", None, ["azure.microsoft.com"]);
    (["파이어베이스"], "https://firebase.google.com/", None, []);
    (["파이어베이스콘솔"], "https://console.firebase.google.com/", None, []);
    (["버셀"], "https://vercel.com/", None, ["vercel.com"]);
    (["넷리파이"], "https://www.netlify.com/", None, ["netlify.com"]);
    (["클라우드플레어"], "https://www.cloudflare.com/", None, ["cloudflare.com"]);
    (["깃허브페이지"], "https://pages.github.com/", None, []);
    (["스피드테스트"], "https://www.speedtest.net/", None, ["speedtest.net"]);
    (["패스트닷컴"], "https://fast.com/", None, ["fast.com"]);
    (["정부24", "정부이십사"], "https://www.gov.kr/", None, ["gov.kr"]);
    (["홈택스"], "https://www.hometax.go.kr/", None, ["hometax.go.kr"]);
    (["국민건강보험"], "https://www.nhis.or.kr/", None, ["nhis.or.kr"]);
    (["국민연금"], "https://www.nps.or.kr/", None, ["nps.or.kr"]);
    (["나이스"], "https://www.neis.go.kr/", None, ["neis.go.kr"]);
    (["이비에스"], "https://www.ebs.co.kr/", None, ["ebs.co.kr"]);
    (["이비에스아이"], "https://www.ebsi.co.kr/", None, ["ebsi.co.kr"]);
    (["메가스터디"], "https://www.megastudy.net/", None, ["megastudy.net"]);
    (["대성마이맥"], "https://www.mimacstudy.com/", None, ["mimacstudy.com"]);
    (["이투스"], "https://www.etoos.com/", None, ["etoos.com"]);
    (["한국사능력검정"], "https://www.historyexam.go.kr/", None, ["historyexam.go.kr"]);
    (["큐넷"], "https://www.q-net.or.kr/", None, ["q-net.or.kr"]);
    (["토익"], "https://www.toeic.co.kr/", None, ["toeic.co.kr"]);
    (["토플"], "https://www.ets.org/toefl", None, []);
    (["한국장학재단"], "https://www.kosaf.go.kr/", None, ["kosaf.go.kr"]);
    (["대학어디가"], "https://www.adiga.kr/", None, ["adiga.kr"]);
    (["학교알리미"], "https://www.schoolinfo.go.kr/", None, ["schoolinfo.go.kr"]);
    (["교육부"], "https://www.moe.go.kr/", None, ["moe.go.kr"]);
    (["세종시교육청"], "https://www.sje.go.kr/", None, ["sje.go.kr"]);
    (["세종시청"], "https://www.sejong.go.kr/", None, ["sejong.go.kr"]);
    (["국립중앙도서관"], "https://www.nl.go.kr/", None, ["nl.go.kr"]);
    (["국회도서관"], "https://www.nanet.go.kr/", None, ["nanet.go.kr"]);
    (["리스"], "https://www.riss.kr/", None, ["riss.kr"]);
    (["디비피아"], "https://www.dbpia.co.kr/", None, ["dbpia.co.kr"]);
    (["케이비에스"], "https://www.kbs.co.kr/", None, ["kbs.co.kr"]);
    (["엠비씨"], "https://www.imbc.com/", None, ["imbc.com"]);
    (["에스비에스"], "https://www.sbs.co.kr/", None, ["sbs.co.kr"]);
    (["제이티비씨"], "https://jtbc.co.kr/", None, ["jtbc.co.kr"]);
    (["티비엔"], "https://tvn.cjenm.com/", None, ["tvn.cjenm.com"]);
    (["연합뉴스"], "https://www.yna.co.kr/", None, ["yna.co.kr"]);
    (["조선일보"], "https://www.chosun.com/", None, ["chosun.com"]);
    (["중앙일보"], "https://www.joongang.co.kr/", None, ["joongang.co.kr"]);
    (["동아일보"], "https://www.donga.com/", None, ["donga.com"]);
    (["한겨레"], "https://www.hani.co.kr/", None, ["hani.co.kr"]);
    (["경향신문"], "https://www.khan.co.kr/", None, ["khan.co.kr"]);
    (["한국경제"], "https://www.hankyung.com/", None, ["hankyung.com"]);
    (["매일경제"], "https://www.mk.co.kr/", None, ["mk.co.kr"]);
    (["서울경제"], "https://www.sedaily.com/", None, ["sedaily.com"]);
    (["비비씨"], "https://www.bbc.com/", None, ["bbc.com"]);
    (["씨엔엔"], "https://www.cnn.com/", None, ["cnn.com"]);
    (["뉴욕타임스"], "https://www.nytimes.com/", None, ["nytimes.com"]);
    (["로이터"], "https://www.reuters.com/", None, ["reuters.com"]);
    (["알자지라"], "https://www.aljazeera.com/", None, ["aljazeera.com"]);
    (["블룸버그"], "https://www.bloomberg.com/", None, ["bloomberg.com"]);
    (["기상청", "날씨누리"], "https://www.weather.go.kr/", None, ["weather.go.kr"]);
    (["에어코리아"], "https://www.airkorea.or.kr/", None, ["airkorea.or.kr"]);
    (["네이버날씨"], "https://weather.naver.com/", None, []);
    (["윈디"], "https://www.windy.com/", None, ["windy.com"]);
    (["국가재난안전"], "https://www.safekorea.go.kr/", None, ["safekorea.go.kr"]);
    (["소방청"], "https://www.nfa.go.kr/", None, ["nfa.go.kr"]);
    (["경찰청"], "https://www.police.go.kr/", None, ["police.go.kr"]);
    (["고속버스"], "https://www.kobus.co.kr/", None, ["kobus.co.kr"]);
    (["시외버스"], "https://txbus.t-money.co.kr/", None, ["txbus.t-money.co.kr"]);
    (["티머니"], "https://www.t-money.co.kr/", None, ["t-money.co.kr"]);
    (["티맵"], "https://www.tmap.co.kr/", None, ["tmap.co.kr"]);
    (["대한항공"], "https://www.koreanair.com/", None, ["koreanair.com"]);
    (["제주항공"], "https://www.jejuair.net/", None, ["jejuair.net"]);
    (["스카이스캐너"], "https://www.skyscanner.co.kr/", None, ["skyscanner.co.kr"]);
    (["아고다"], "https://www.agoda.com/", None, ["agoda.com"]);
    (["부킹닷컴"], "https://www.booking.com/", None, ["booking.com"]);
    (["에어비앤비"], "https://www.airbnb.co.kr/", None, ["airbnb.co.kr"]);
    (["야놀자"], "https://www.yanolja.com/", None, ["yanolja.com"]);
    (["트립어드바이저"], "https://www.tripadvisor.co.kr/", None, ["tripadvisor.co.kr"]);
    (["구글플라이트"], "https://www.google.com/travel/flights", None, []);
    (["한국관광공사"], "https://www.visitkorea.or.kr/", None, ["visitkorea.or.kr"]);
    (["국민은행"], "https://www.kbstar.com/", None, ["kbstar.com"]);
    (["신한은행"], "https://www.shinhan.com/", None, ["shinhan.com"]);
    (["우리은행"], "https://www.wooribank.com/", None, ["wooribank.com"]);
    (["하나은행"], "https://www.kebhana.com/", None, ["kebhana.com"]);
    (["농협"], "https://www.nonghyup.com/", None, ["nonghyup.com"]);
    (["기업은행"], "https://www.ibk.co.kr/", None, ["ibk.co.kr"]);
    (["토스"], "https://toss.im/", None, ["toss.im"]);
    (["케이뱅크"], "https://www.kbanknow.com/", None, ["kbanknow.com"]);
    (["우체국"], "https://www.epost.go.kr/", None, ["epost.go.kr"]);
    (["우체국택배"], "https://service.epost.go.kr/", None, ["service.epost.go.kr"]);
    (["씨제이대한통운"], "https://www.cjlogistics.com/", None, ["cjlogistics.com"]);
    (["한진택배"], "https://www.hanjin.com/", None, ["hanjin.com"]);
    (["롯데택배"], "https://www.lotteglogis.com/", None, ["lotteglogis.com"]);
    (["로젠택배"], "https://www.ilogen.com/", None, ["ilogen.com"]);
    (["한국거래소"], "https://www.krx.co.kr/", None, ["krx.co.kr"]);
    (["업비트"], "https://upbit.com/", None, ["upbit.com"]);
    (["빗썸"], "https://www.bithumb.com/", None, ["bithumb.com"]);
    (["코인원"], "https://coinone.co.kr/", None, ["coinone.co.kr"]);
    (["바이낸스"], "https://www.binance.com/", None, ["binance.com"]);
    (["코인마켓캡"], "https://coinmarketcap.com/", None, ["coinmarketcap.com"]);
    (["트레이딩뷰"], "https://www.tradingview.com/", None, ["tradingview.com"]);
    (["야후파이낸스"], "https://finance.yahoo.com/", None, ["finance.yahoo.com"]);
    (["인베스팅닷컴"], "https://kr.investing.com/", None, ["kr.investing.com"]);
    (["환율"], "https://finance.naver.com/marketindex", None, []);
    (["한국은행"], "https://www.bok.or.kr/", None, ["bok.or.kr"]);
    (["금융감독원"], "https://www.fss.or.kr/", None, ["fss.or.kr"]);
    (["스팀", "스팀웹"], "https://store.steampowered.com/", Some("https://store.steampowered.com/search/?term={}"), ["store.steampowered.com"]);
    (["에픽게임즈스토어"], "https://store.epicgames.com/", None, ["store.epicgames.com"]);
    (["지오지"], "https://www.gog.com/", None, ["gog.com"]);
    (["배틀넷", "배틀넷웹"], "https://www.blizzard.com/", None, ["blizzard.com"]);
    (["라이엇"], "https://www.riotgames.com/", None, ["riotgames.com"]);
    (["롤 홈페이지"], "https://www.leagueoflegends.com/ko-kr", None, []);
    (["오피지지", "op.gg"], "https://www.op.gg/", None, ["op.gg"]);
    (["딥롤"], "https://www.deeplol.gg/", None, ["deeplol.gg"]);
    (["발로란트", "발로란트웹"], "https://playvalorant.com/ko-kr", None, []);
    (["넥슨"], "https://www.nexon.com/", None, ["nexon.com"]);
    (["메이플스토리", "메이플스토리웹"], "https://maplestory.nexon.com/", None, ["maplestory.nexon.com"]);
    (["던전앤파이터"], "https://df.nexon.com/", None, ["df.nexon.com"]);
    (["에프씨온라인", "에프씨온라인웹"], "https://fconline.nexon.com/", None, ["fconline.nexon.com"]);
    (["로스트아크", "로스트아크웹"], "https://lostark.game.onstove.com/", None, ["lostark.game.onstove.com"]);
    (["스토브"], "https://www.onstove.com/", None, ["onstove.com"]);
    (["엔씨소프트"], "https://kr.ncsoft.com/", None, ["kr.ncsoft.com"]);
    (["리니지", "리니지웹"], "https://lineage.plaync.com/", None, ["lineage.plaync.com"]);
    (["블레이드앤소울"], "https://bns.plaync.com/", None, ["bns.plaync.com"]);
    (["펄어비스"], "https://www.pearlabyss.com/", None, ["pearlabyss.com"]);
    (["크래프톤"], "https://www.krafton.com/", None, ["krafton.com"]);
    (["배틀그라운드", "배틀그라운드웹"], "https://pubg.com/", None, ["pubg.com"]);
    (["오버워치", "오버워치웹"], "https://overwatch.blizzard.com/", None, ["overwatch.blizzard.com"]);
    (["마인크래프트", "마인크래프트웹"], "https://www.minecraft.net/", None, ["minecraft.net"]);
    (["로블록스", "로블록스웹"], "https://www.roblox.com/", None, ["roblox.com"]);
    (["포트나이트", "포트나이트웹"], "https://www.fortnite.com/", None, ["fortnite.com"]);
    (["원신", "원신웹"], "https://genshin.hoyoverse.com/", None, ["genshin.hoyoverse.com"]);
    (["호요버스"], "https://www.hoyoverse.com/", None, ["hoyoverse.com"]);
    (["게임메카"], "https://www.gamemeca.com/", None, ["gamemeca.com"]);
    (["아이템베이"], "https://www.itembay.com/", None, ["itembay.com"]);
    (["아이템매니아"], "https://www.itemmania.com/", None, ["itemmania.com"]);
    (["스피드런"], "https://www.speedrun.com/", None, ["speedrun.com"]);
    (["게임스팟"], "https://www.gamespot.com/", None, ["gamespot.com"]);
    (["아이지엔"], "https://www.ign.com/", None, ["ign.com"]);
    (["메타크리틱"], "https://www.metacritic.com/", None, ["metacritic.com"]);
    (["하우롱투비트"], "https://howlongtobeat.com/", None, ["howlongtobeat.com"]);
    (["픽사베이"], "https://pixabay.com/", None, ["pixabay.com"]);
    (["언스플래시"], "https://unsplash.com/", None, ["unsplash.com"]);
    (["펙셀스"], "https://www.pexels.com/", None, ["pexels.com"]);
    (["프리픽"], "https://www.freepik.com/", None, ["freepik.com"]);
    (["플래티콘"], "https://www.flaticon.com/", None, ["flaticon.com"]);
    (["어도비폰트"], "https://fonts.adobe.com/", None, ["fonts.adobe.com"]);
    (["구글폰트"], "https://fonts.google.com/", None, []);
    (["눈누"], "https://noonnu.cc/", None, ["noonnu.cc"]);
    (["컬러헌트"], "https://colorhunt.co/", None, ["colorhunt.co"]);
    (["어도비컬러"], "https://color.adobe.com/", None, ["color.adobe.com"]);
    (["드리블"], "https://dribbble.com/", None, ["dribbble.com"]);
    (["비핸스"], "https://www.behance.net/", None, ["behance.net"]);
    (["아이콘파인더"], "https://www.iconfinder.com/", None, ["iconfinder.com"]);
    (["리무브비지"], "https://www.remove.bg/", None, ["remove.bg"]);
    (["티니png"], "https://tinypng.com/", None, ["tinypng.com"]);
    (["스퀘어쉬"], "https://squoosh.app/", None, ["squoosh.app"]);
    (["아이러브pdf"], "https://www.ilovepdf.com/", None, ["ilovepdf.com"]);
    (["스몰피디에프"], "https://smallpdf.com/", None, ["smallpdf.com"]);
    (["포토피"], "https://www.photopea.com/", None, ["photopea.com"]);
    (["구글아트"], "https://artsandculture.google.com/", None, []);
    (["메트로폴리탄"], "https://www.metmuseum.org/", None, ["metmuseum.org"]);
    (["루브르"], "https://www.louvre.fr/", None, ["louvre.fr"]);
    (["국립중앙박물관"], "https://www.museum.go.kr/", None, ["museum.go.kr"]);
    (["국립현대미술관"], "https://www.mmca.go.kr/", None, ["mmca.go.kr"]);
    (["나사"], "https://www.nasa.gov/", None, ["nasa.gov"]);
    (["에이피오디"], "https://apod.nasa.gov/apod", None, []);
    (["스페이스엑스"], "https://www.spacex.com/", None, ["spacex.com"]);
    (["한국천문연구원"], "https://www.kasi.re.kr/", None, ["kasi.re.kr"]);
    (["카이스트"], "https://www.kaist.ac.kr/", None, ["kaist.ac.kr"]);
    (["서울대"], "https://www.snu.ac.kr/", None, ["snu.ac.kr"]);
    (["연세대"], "https://www.yonsei.ac.kr/", None, ["yonsei.ac.kr"]);
    (["고려대"], "https://www.korea.ac.kr/", None, ["korea.ac.kr"]);
    (["엠아이티"], "https://www.mit.edu/", None, ["mit.edu"]);
    (["스탠퍼드"], "https://www.stanford.edu/", None, ["stanford.edu"]);
    (["하버드"], "https://www.harvard.edu/", None, ["harvard.edu"]);
    (["칸아카데미"], "https://ko.khanacademy.org/", None, ["ko.khanacademy.org"]);
    (["코세라"], "https://www.coursera.org/", None, ["coursera.org"]);
    (["유다시티"], "https://www.udacity.com/", None, ["udacity.com"]);
    (["유데미"], "https://www.udemy.com/", None, ["udemy.com"]);
    (["에딕스"], "https://www.edx.org/", None, ["edx.org"]);
    (["케이무크"], "https://www.kmooc.kr/", None, ["kmooc.kr"]);
    (["두오링고"], "https://www.duolingo.com/", None, ["duolingo.com"]);
    (["캠브리지사전"], "https://dictionary.cambridge.org/", None, ["dictionary.cambridge.org"]);
    (["머리엄웹스터"], "https://www.merriam-webster.com/", None, ["merriam-webster.com"]);
    (["옥스포드사전"], "https://www.oxfordlearnersdictionaries.com/", None, ["oxfordlearnersdictionaries.com"]);
    (["네이버영어사전"], "https://en.dict.naver.com/", None, []);
    (["일본어사전"], "https://ja.dict.naver.com/", None, []);
    (["중국어사전"], "https://zh.dict.naver.com/", None, []);
    (["한자사전"], "https://hanja.dict.naver.com/", None, []);
    (["로또"], "https://www.dhlottery.co.kr/", None, ["dhlottery.co.kr"]);
    (["온라인스톱워치"], "https://www.online-stopwatch.com/", None, ["online-stopwatch.com"]);
    (["온라인계산기"], "https://www.calculator.net/", None, ["calculator.net"]);
    (["단위변환"], "https://www.unitconverters.net/", None, ["unitconverters.net"]);
    (["맞춤법검사기"], "https://nara-speller.co.kr/speller", None, []);
    (["글자수세기"], "https://wordcounter.net/", None, ["wordcounter.net"]);
    (["큐알코드만들기"], "https://www.qrcode-monkey.com/", None, ["qrcode-monkey.com"]);
    (["웨이백머신"], "https://web.archive.org/", None, ["web.archive.org"]);
    (["바이러스토탈"], "https://www.virustotal.com/", None, ["virustotal.com"]);
    (["내ip확인"], "https://www.whatismyip.com/", None, ["whatismyip.com"]);
];

/// 프로그램 이름들(한국어로 부르는 이름, 시작 메뉴에 적힌 이름).
#[rustfmt::skip]
pub const MORE_APPS: &[&[&str]] = &[
    &["오페라", "Opera"],
    &["브레이브", "Brave"],
    &["비발디", "Vivaldi"],
    &["삼성인터넷", "Samsung Internet"],
    &["액세스", "Access"],
    &["퍼블리셔", "Publisher"],
    &["비지오", "Visio"],
    &["한컴타자", "한컴타자연습", "Hancom Typing"],
    &["워드패드", "WordPad"],
    &["장치관리자", "Device Manager"],
    &["디스크관리", "Disk Management"],
    &["서비스관리", "Services"],
    &["이벤트뷰어", "Event Viewer"],
    &["리소스모니터", "Resource Monitor"],
    &["시스템정보", "System Information"],
    &["문자표", "Character Map"],
    &["메일앱", "Mail"],
    &["사진앱", "Photos"],
    &["녹음기", "음성녹음기", "사운드레코더", "Voice Recorder"],
    &["영화및티비", "Movies and TV"],
    &["미디어플레이어", "Media Player"],
    &["지도앱", "Maps"],
    &["엑스박스", "Xbox"],
    &["게임바", "Xbox Game Bar"],
    &["돋보기", "Magnifier"],
    &["화상키보드", "On-Screen Keyboard"],
    &["내레이터", "Narrator"],
    &["원격데스크톱", "Remote Desktop"],
    &["빠른지원", "Quick Assist"],
    &["작업스케줄러", "Task Scheduler"],
    &["디스크정리", "Disk Cleanup"],
    &["클립챔프", "Clipchamp"],
    &["휴대폰연결", "Phone Link"],
    &["아이튠즈", "iTunes"],
    &["웹스톰", "WebStorm"],
    &["이클립스", "Eclipse"],
    &["서브라임텍스트", "서브라임", "Sublime Text"],
    &["도커", "Docker Desktop"],
    &["깃허브데스크톱", "GitHub Desktop"],
    &["포스트맨", "Postman"],
    &["디비버", "DBeaver"],
    &["마이에스큐엘워크벤치", "MySQL Workbench"],
    &["언리얼엔진", "언리얼", "Unreal Engine"],
    &["고도엔진", "Godot"],
    &["아두이노", "Arduino IDE"],
    &["주피터노트북", "주피터", "Jupyter Notebook"],
    &["아나콘다", "Anaconda Navigator"],
    &["스크래치앱", "Scratch"],
    &["커서에디터", "Cursor"],
    &["제드에디터", "Zed"],
    &["애프터이펙트", "After Effects"],
    &["라이트룸", "Lightroom"],
    &["인디자인", "InDesign"],
    &["아크로뱃", "Acrobat"],
    &["아크로뱃리더", "피디에프리더", "Acrobat Reader"],
    &["다빈치리졸브", "다빈치", "DaVinci Resolve"],
    &["오다시티", "Audacity"],
    &["크리타", "Krita"],
    &["김프", "GIMP"],
    &["잉크스케이프", "Inkscape"],
    &["클립스튜디오", "Clip Studio Paint"],
    &["메디방", "MediBang"],
    &["베가스", "Vegas Pro"],
    &["켄라이브", "Kdenlive"],
    &["핸드브레이크", "HandBrake"],
    &["캔바앱", "Canva"],
    &["루미온", "Lumion"],
    &["스케치업", "SketchUp"],
    &["오토캐드", "AutoCAD"],
    &["퓨전360", "Fusion 360"],
    &["마야", "Maya"],
    &["시네마포디", "Cinema 4D"],
    &["지브러시", "ZBrush"],
    &["서브스턴스페인터", "Substance Painter"],
    &["에프엘스튜디오", "FL Studio"],
    &["에이블톤", "Ableton Live"],
    &["큐베이스", "Cubase"],
    &["리퍼", "Reaper"],
    &["브이엘씨", "VLC"],
    &["케이엠플레이어", "KMPlayer"],
    &["윈도우미디어플레이어", "Windows Media Player"],
    &["푸바", "foobar2000"],
    &["에이아이엠피", "AIMP"],
    &["윈앰프", "Winamp"],
    &["엠피씨", "MPC-HC"],
    &["위챗", "WeChat"],
    &["왓츠앱", "WhatsApp"],
    &["시그널앱", "Signal"],
    &["웹엑스", "Webex"],
    &["에버노트", "Evernote"],
    &["트렐로앱", "Trello"],
    &["조테로", "Zotero"],
    &["타이포라", "Typora"],
    &["매터모스트", "Mattermost"],
    &["잔디", "Jandi"],
    &["네이버웍스", "Naver Works"],
    &["애플뮤직", "Apple Music"],
    &["지니뮤직앱", "Genie Music"],
    &["벅스앱", "Bugs"],
    &["배틀넷", "Battle.net"],
    &["라이엇클라이언트", "Riot Client"],
    &["원신", "Genshin Impact"],
    &["로스트아크", "Lost Ark"],
    &["넥슨런처", "Nexon Launcher"],
    &["포트나이트", "Fortnite"],
    &["서든어택", "Sudden Attack"],
    &["에프씨온라인", "피파온라인", "FC Online"],
    &["리니지", "Lineage"],
    &["검은사막", "Black Desert"],
    &["지포스익스피리언스", "GeForce Experience"],
    &["월페이퍼엔진", "Wallpaper Engine"],
    &["이에이앱", "EA app"],
    &["유비소프트커넥트", "Ubisoft Connect"],
    &["지오지갤럭시", "GOG Galaxy"],
    &["파섹", "Parsec"],
    &["도타2", "Dota 2"],
    &["카운터스트라이크", "씨에스투", "Counter-Strike 2"],
    &["에이펙스", "Apex Legends"],
    &["테라리아", "Terraria"],
    &["스타듀밸리", "Stardew Valley"],
    &["어몽어스", "Among Us"],
    &["시티즈스카이라인", "Cities Skylines"],
    &["엘든링", "Elden Ring"],
    &["팰월드", "Palworld"],
    &["하스스톤", "Hearthstone"],
    &["스타크래프트", "StarCraft"],
    &["디아블로", "Diablo"],
    &["와우", "월드오브워크래프트", "World of Warcraft"],
    &["스타크래프트투", "Starcraft II"],
    &["칠집", "세븐집", "7-Zip"],
    &["윈라", "WinRAR"],
    &["에브리싱", "Everything"],
    &["쉐어엑스", "ShareX"],
    &["그린샷", "Greenshot"],
    &["팀뷰어", "TeamViewer"],
    &["애니데스크", "AnyDesk"],
    &["큐비토렌트", "qBittorrent"],
    &["드롭박스앱", "Dropbox"],
    &["비트워든", "Bitwarden"],
    &["원패스워드", "1Password"],
    &["씨클리너", "CCleaner"],
    &["맬웨어바이트", "Malwarebytes"],
    &["브이쓰리", "안랩", "V3"],
    &["알약", "Alyac"],
    &["에이치더블유인포", "HWiNFO"],
    &["씨피유지", "CPU-Z"],
    &["애프터버너", "MSI Afterburner"],
    &["루퍼스", "Rufus"],
    &["에처", "balenaEtcher"],
    &["버추얼박스", "VirtualBox"],
    &["하이퍼브이", "Hyper-V Manager"],
    &["와이어샤크", "Wireshark"],
    &["키패스", "KeePass"],
    &["플럭스", "f.lux"],
    &["파워토이", "PowerToys"],
    &["디토", "Ditto"],
    &["오토핫키", "AutoHotkey"],
    &["레인미터", "Rainmeter"],
    &["앙키", "Anki"],
    &["지오지브라", "GeoGebra"],
    &["듀오링고앱", "Duolingo"],
    &["라이블리", "Lively Wallpaper"],
    &["엔비디아제어판", "Nvidia Control Panel"],
    &["에이엠디소프트웨어", "AMD Software"],
    &["인텔그래픽", "Intel Graphics"],
    &["엑스박스콘솔", "Xbox Console Companion"],
    &["퍼플렉시티앱", "Perplexity"],
    &["킨들", "Kindle"],
    &["리디북스앱", "Ridibooks"],
    &["삼성노트", "Samsung Notes"],
    &["삼성플로우", "Samsung Flow"],
    &["갤럭시북익스피리언스", "Galaxy Book Experience"],
    &["엘지그램링크", "LG Gram Link"],
    &["나히믹", "Nahimic"],
    &["리얼텍오디오", "Realtek Audio"],
    &["레이저시냅스", "Razer Synapse"],
    &["로지텍지허브", "Logitech G Hub"],
    &["아이큐", "Corsair iCUE"],
    &["스팀링크", "Steam Link"],
    &["문라이트", "Moonlight"],
    &["선샤인", "Sunshine"],
    &["애니뷰어", "AnyViewer"],
    &["러스트데스크", "RustDesk"],
];
