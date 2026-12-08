package app.linkbridge.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat

fun Context.hasPermissions(perms: List<String>): Boolean =
    perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

/** 이 앱의 시스템 설정 화면(권한을 직접 허용하는 곳)을 연다. 두 번 거부하면 시스템 창이 더 안 뜨기 때문에 필요하다. */
fun Context.openAppSettings() {
    val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { startActivity(i) }
}

/**
 * 특수 접근(런타임 대화상자로 못 받는 것)이 지금 허용돼 있는지. 알림 접근·접근성은 시스템 설정 값으로 확인하고,
 * 화면 캡처 동의는 시작할 때마다 받는 것이라 미리 '허용됨'일 수 없다(항상 false).
 * 이 앱의 서비스는 아직 없으므로 사실상 모두 false이고, 기능 구현 때 서비스 이름 확인을 더한다.
 */
fun Context.specialAccessGranted(kind: SpecialAccess): Boolean = when (kind) {
    SpecialAccess.NONE -> true
    SpecialAccess.NOTIFICATION_LISTENER ->
        Settings.Secure.getString(contentResolver, "enabled_notification_listeners")?.contains(packageName) == true
    SpecialAccess.ACCESSIBILITY ->
        Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)?.contains(packageName) == true
    SpecialAccess.SCREEN_CAPTURE_CONSENT -> false
}

/**
 * 권한 요청 도우미. 기능 스위치가 켜질 때 그 기능의 권한만 요청한다(규격 10.4).
 * 반환된 함수는 (요청할 권한 목록, 결과 콜백)을 받는다. 이미 허용돼 있으면 대화상자 없이 바로 true.
 *
 * 요청이 겹치면(앞 요청이 아직 끝나지 않음) 뒤 요청은 줄에 세워 두었다가 앞 요청이 끝난 뒤 차례로 실행한다.
 * 그래서 앞 콜백이 사라지지 않는다. 시스템이 창 없이 바로 거부를 돌려줘도(두 번 거부한 경우) 콜백은 false로 불린다.
 */
@Composable
fun rememberPermissionRequester(): (List<String>, (Boolean) -> Unit) -> Unit {
    // 화면이 다시 그려져도 값이 유지되도록 remember로 감싼다(일반 지역 변수면 재구성 때 연결이 끊겨 콜백이 안 불린다).
    val pending = remember { ArrayDeque<Pair<List<String>, (Boolean) -> Unit>>() }
    val current = remember { arrayOfNulls<(Boolean) -> Unit>(1) }
    val launcherRef = remember { arrayOfNulls<(Array<String>) -> Unit>(1) }

    fun next() {
        if (current[0] != null) return
        val (perms, cb) = pending.removeFirstOrNull() ?: return
        if (perms.isEmpty()) { cb(true); next(); return }
        current[0] = cb
        launcherRef[0]?.invoke(perms.toTypedArray())
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        val cb = current[0]
        current[0] = null
        cb?.invoke(r.isNotEmpty() && r.values.all { it })
        next()
    }
    launcherRef[0] = { p -> launcher.launch(p) }
    return remember(launcher) {
        { perms, cb ->
            pending.addLast(perms to cb)
            next()
        }
    }
}
