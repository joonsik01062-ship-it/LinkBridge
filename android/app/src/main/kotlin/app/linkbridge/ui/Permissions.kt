package app.linkbridge.ui

import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat

fun Context.hasPermissions(perms: List<String>): Boolean =
    perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

/**
 * 권한 요청 도우미. 기능 스위치가 켜질 때 그 기능의 권한만 요청한다(규격 10.4).
 * 반환된 함수는 (요청할 권한 목록, 결과 콜백)을 받는다. 이미 허용돼 있으면 대화상자 없이 바로 true.
 */
@Composable
fun rememberPermissionRequester(): (List<String>, (Boolean) -> Unit) -> Unit {
    var pending: ((Boolean) -> Unit)? = null
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        val cb = pending
        pending = null
        cb?.invoke(r.isNotEmpty() && r.values.all { it })
    }
    return remember(launcher) {
        { perms, cb ->
            if (perms.isEmpty()) cb(true)
            else {
                pending = cb
                launcher.launch(perms.toTypedArray())
            }
        }
    }
}

/** 권한 상태 갱신 트리거용(권한 대화상자 뒤 다시 읽기). */
@Composable
fun rememberRefreshTick(): State<Int> = remember { mutableIntStateOf(0) }
