package com.hongguo.android

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Only a picture wider than tall gains anything from landscape, so only such episodes offer 全屏观看. */
internal fun isLandscapeVideo(width: Int, height: Int): Boolean = width > 0 && height > 0 && width > height

/**
 * Top of the 全屏观看 button, in the same unit as the container: just under a picture fitted to the container's
 * width and centred vertically, as the player surface draws it.
 */
internal fun fullScreenButtonTop(containerWidth: Float, containerHeight: Float, videoWidth: Int, videoHeight: Int, gap: Float): Float {
    if (videoWidth <= 0 || videoHeight <= 0 || containerWidth <= 0f || containerHeight <= 0f) return containerHeight / 2 + gap
    val pictureHeight = minOf(containerHeight, containerWidth * videoHeight / videoWidth)
    return (containerHeight + pictureHeight) / 2 + gap
}

/**
 * 画面比例。适应（默认）：等比完整显示，形状不同时留黑边，画面不变形、不被单向放大；铺满：拉伸到盖满整个屏幕，
 * 画面不裁切（字幕完整），但会略微变形（20:9 手机上约 1.25 倍），单方向放大也会让画面变软。拉伸交给 PlayerView 的 RESIZE_MODE_FILL，SurfaceView 的缩放由显示合成
 * 硬件完成，不增加 GPU 负担。
 */
enum class VideoScaleMode(val key: String) {
    FIT("fit"),
    FILL("fill");

    companion object {
        internal const val PREF = "player_video_scale"
        fun fromKey(key: String?): VideoScaleMode = entries.firstOrNull { it.key == key } ?: FIT
    }
}

/**
 * 铺满允许的最大形状差：画面在一个方向上被拉伸的比例最多约 1.33 倍（按 1 - 1/拉伸倍数 计为 25%）。
 * 9:16 竖剧在 20:9 手机竖屏、16:9 横向视频在横屏时约 20%，都在范围内；竖屏放横向视频（约 75%）或横屏放竖剧时
 * 拉伸会严重变形，这时始终按适应显示。
 */
internal const val MaxFillCropFraction = .25f

/** 形状几乎一致时铺满看不出差别，不提供切换。 */
internal const val MinFillCropFraction = .02f

/** 铺满时画面与屏幕的形状差（1 - 1/拉伸倍数）：0 表示形状相同。尺寸未知时为 0。 */
internal fun fillCropFraction(containerWidth: Float, containerHeight: Float, videoWidth: Int, videoHeight: Int): Float {
    if (videoWidth <= 0 || videoHeight <= 0 || containerWidth <= 0f || containerHeight <= 0f) return 0f
    val container = containerWidth / containerHeight
    val video = videoWidth.toFloat() / videoHeight
    val ratio = if (video > container) video / container else container / video
    return 1f - 1f / ratio
}

/** 当前画面与播放区的组合是否值得、也适合提供「铺满」。 */
internal fun fillAvailable(containerWidth: Float, containerHeight: Float, videoWidth: Int, videoHeight: Int): Boolean =
    fillCropFraction(containerWidth, containerHeight, videoWidth, videoHeight) in MinFillCropFraction..MaxFillCropFraction

/** 实际是否铺满：用户选了铺满，且画面与屏幕的形状差在范围内。 */
internal fun pictureFills(mode: VideoScaleMode, containerWidth: Float, containerHeight: Float,
                          videoWidth: Int, videoHeight: Int): Boolean =
    mode == VideoScaleMode.FILL && fillAvailable(containerWidth, containerHeight, videoWidth, videoHeight)

/** 全屏观看 turns the screen to landscape; leaving it returns to portrait even while the phone is held sideways. */
internal fun Activity.requestPlayerFullScreen(fullScreen: Boolean) {
    requestedOrientation = if (fullScreen) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
}

/** Only the portrait player's 全屏观看 button requests a fixed landscape orientation. */
internal fun backReturnsToPortrait(requestedOrientation: Int?): Boolean =
    requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

@Composable
internal fun FullScreenWatchButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(onClick = onClick, color = Color.White.copy(alpha = .14f), contentColor = Color.White, shape = RoundedCornerShape(8.dp),
        modifier = modifier.testTag("player_full_screen").semantics { role = Role.Button; contentDescription = "全屏观看" }) {
        Row(Modifier.padding(horizontal = 13.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(AppIcons.ScreenRotation, null, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            Text("全屏观看", fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}
