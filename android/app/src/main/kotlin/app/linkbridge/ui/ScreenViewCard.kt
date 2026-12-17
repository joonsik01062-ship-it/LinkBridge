package app.linkbridge.ui

/** 화면 열기·조종 화면이 이미 열려 있는지(둘 중 하나가 켜져 있으면 다른 하나를 시작하지 않는다). 옛 화면 보기 카드는 조종 탭·링으로 대체되어 지웠다. */
internal fun busyNow() = app.linkbridge.link.ScreenSource.active || app.linkbridge.link.ScreenViewer.active
