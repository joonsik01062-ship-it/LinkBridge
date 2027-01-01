; LinkBridge NSIS 설치 훅 (tauri.conf.json > bundle.windows.nsis.installerHooks)
; Tauri 기본 '실행 중' 검사는 파일을 복사하기 직전에야 돈다. 그 전에 '이전 버전 제거' 화면이 먼저 돌아서,
; 앱이 켜져 있으면(특히 관리자 권한) "제거할 수 없습니다!"만 보인다. 그래서 첫 화면이 뜰 때 먼저 확인한다.
; 무인(/S) 설치에서는 화면이 없어 이 함수가 돌지 않고, Tauri 기본 검사만 돈다.
; 실행 파일 이름은 Cargo 패키지 이름(linkbridge-desktop)이다. 이 파일은 Tauri의 define보다 먼저 읽혀 직접 적는다.

!define MUI_CUSTOMFUNCTION_GUIINIT LbCloseRunningApp

Function LbCloseRunningApp
  nsis_tauri_utils::FindProcess "linkbridge-desktop.exe"
  Pop $0
  StrCmp $0 0 0 lb_done

  MessageBox MB_OKCANCEL|MB_ICONINFORMATION "LinkBridge가 켜져 있어요.$\n$\n[확인]을 누르면 끄고 설치를 계속합니다." IDOK lb_kill
  Quit

  lb_kill:
    nsis_tauri_utils::KillProcess "linkbridge-desktop.exe"
    Pop $0
    Sleep 1500
    nsis_tauri_utils::FindProcess "linkbridge-desktop.exe"
    Pop $0
    StrCmp $0 0 0 lb_done
    ; 관리자 권한으로 켜진 앱은 보통 권한 설치기가 끌 수 없다.
    MessageBox MB_RETRYCANCEL|MB_ICONEXCLAMATION "LinkBridge를 끄지 못했어요(관리자 권한으로 켜졌을 수 있어요).$\n$\n1. 화면 오른쪽 아래 ^ 를 누르세요.$\n2. LinkBridge 아이콘을 마우스 오른쪽으로 누르고 [끝내기].$\n3. 여기서 [다시 시도].$\n$\n안 되면 컴퓨터를 다시 시작한 뒤 설치하세요." IDRETRY lb_kill
    Quit

  lb_done:
FunctionEnd

; 새 아이콘이 바로 보이도록, 설치가 끝나면 Windows에 아이콘을 다시 읽으라고 알린다(SHCNE_ASSOCCHANGED).
!macro NSIS_HOOK_POSTINSTALL
  ; 탐색기에서 파일을 오른쪽 누르면 "폰으로 보내기"(이 사용자에게만, 관리자 권한 불필요).
  WriteRegStr HKCU "Software\Classes\*\shell\LinkBridgeSend" "MUIVerb" "폰으로 보내기"
  WriteRegStr HKCU "Software\Classes\*\shell\LinkBridgeSend" "Icon" "$INSTDIR\linkbridge-desktop.exe"
  WriteRegStr HKCU "Software\Classes\*\shell\LinkBridgeSend\command" "" '"$INSTDIR\linkbridge-desktop.exe" --hidden --send "%1"'
  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0x1000, p 0, p 0)'

  ; 방화벽 허용(개인 네트워크, 같은 공유기 안에서만). 이미 있으면 묻지 않는다. 무인 설치는 건너뛴다.
  IfSilent lb_fw_done
  nsExec::Exec '"$SYSDIR\netsh.exe" advfirewall firewall show rule name="LinkBridge"'
  Pop $0
  StrCmp $0 "0" lb_fw_done
  MessageBox MB_YESNO|MB_ICONQUESTION "폰이 이 노트북에 연결할 수 있게 방화벽에서 LinkBridge를 허용할까요?$\n(집·개인 네트워크, 같은 공유기 안에서만)$\n$\n[예]를 누르면 Windows가 관리자 허락을 한 번 물어요." IDNO lb_fw_done
  ; 예전에 [취소]를 눌러 생긴 차단 규칙이 있으면 허용 규칙을 이기므로 이 앱의 규칙을 먼저 지운다.
  ExecShell "runas" "$SYSDIR\cmd.exe" '/c netsh advfirewall firewall delete rule name=all dir=in program="$INSTDIR\linkbridge-desktop.exe" & netsh advfirewall firewall add rule name="LinkBridge" dir=in action=allow program="$INSTDIR\linkbridge-desktop.exe" profile=private remoteip=localsubnet' SW_HIDE
  lb_fw_done:
!macroend

!macro NSIS_HOOK_POSTUNINSTALL
  DeleteRegKey HKCU "Software\Classes\*\shell\LinkBridgeSend"
  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0x1000, p 0, p 0)'
!macroend
