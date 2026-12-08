package app.linkbridge.ui

import android.Manifest
import android.os.Build
import app.linkbridge.R

/** 켜질 때 필요한 별도 접근(런타임 권한 대화상자로 못 받는 것). */
enum class SpecialAccess { NONE, NOTIFICATION_LISTENER, ACCESSIBILITY, SCREEN_CAPTURE_CONSENT }

/**
 * 기능 스위치 정의(규격 10.4: 스위치를 켤 때 그 기능의 권한만 요청).
 * [available]이 false이면 스위치는 비활성이고 '준비 중'으로 표시되며 권한도 요청하지 않는다.
 * 기능을 구현할 때 [available]을 true로 바꾸고 AndroidManifest에 해당 권한을 함께 추가한다.
 */
data class FeatureSpec(
    val id: String,
    val title: Int,
    val desc: Int,
    val available: Boolean,
    val lanOnly: Boolean = false,
    val special: SpecialAccess = SpecialAccess.NONE,
    val permissions: (sdk: Int) -> List<String> = { emptyList() },
)

object Features {
    val all: List<FeatureSpec> = listOf(
        FeatureSpec("file", R.string.feature_file, R.string.feature_file_desc, available = false),
        FeatureSpec("clipboard", R.string.feature_clipboard, R.string.feature_clipboard_desc, available = false),
        FeatureSpec(
            "notification", R.string.feature_notification, R.string.feature_notification_desc, available = false,
            special = SpecialAccess.NOTIFICATION_LISTENER,
        ),
        FeatureSpec(
            "sms", R.string.feature_sms, R.string.feature_sms_desc, available = false,
            permissions = { listOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS) },
        ),
        FeatureSpec(
            "call", R.string.feature_call, R.string.feature_call_desc, available = false, lanOnly = true,
            permissions = {
                listOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS)
            },
        ),
        FeatureSpec(
            "screen", R.string.feature_screen, R.string.feature_screen_desc, available = false, lanOnly = true,
            special = SpecialAccess.SCREEN_CAPTURE_CONSENT,
        ),
        FeatureSpec(
            "handoff", R.string.feature_handoff, R.string.feature_handoff_desc, available = false, lanOnly = true,
            special = SpecialAccess.ACCESSIBILITY,
        ),
        FeatureSpec(
            "photo", R.string.feature_photo, R.string.feature_photo_desc, available = false, lanOnly = true,
            permissions = { sdk ->
                if (sdk >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.READ_MEDIA_IMAGES)
                else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            },
        ),
        FeatureSpec(
            "background", R.string.feature_background, R.string.feature_background_desc, available = false,
            permissions = { sdk -> if (sdk >= Build.VERSION_CODES.TIRAMISU) listOf(Manifest.permission.POST_NOTIFICATIONS) else emptyList() },
        ),
        FeatureSpec("relay", R.string.feature_relay, R.string.feature_relay_desc, available = false),
    )
}
