package app.linkbridge.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.linkbridge.R
import kotlinx.coroutines.delay

/** 두 번째 실행부터의 짧은 시작 장면(약 1.5초): 로고와 이름만 보이고 사라진다. 누르면 바로 넘어간다. */
@Composable
fun IntroSplash(onDone: () -> Unit) {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        alpha.animateTo(1f, tween(300))
        delay(900)
        alpha.animateTo(0f, tween(300))
        onDone()
    }
    Column(
        Modifier.fillMaxSize().background(Color(0xFF01030C))
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onDone),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.graphicsLayer { this.alpha = alpha.value }, horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.lb_logo), contentDescription = null, modifier = Modifier.size(168.dp))
            Spacer(Modifier.height(20.dp))
            Text("LinkBridge", color = Color(0xFFF4F8FF), fontSize = 30.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            Text("두 기기를 하나처럼", color = Color(0xFFB9CAE8), fontSize = 14.sp)
        }
    }
}
