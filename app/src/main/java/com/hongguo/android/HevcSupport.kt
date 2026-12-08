package com.hongguo.android

import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/**
 * Whether the device decodes HEVC (H.265) in hardware. Where it does, HEVC at the same resolution is the better
 * choice: smaller files to download and the same decoder load. A software-only HEVC decoder costs far more power
 * than hardware H.264, so then H.264 stays first.
 */
internal fun hasHardwareHevcDecoder(): Boolean = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
        !info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) } &&
            isHardwareCodec(info.name, if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated && !info.isSoftwareOnly else null)
    }
}.getOrDefault(false)

/** [platformAnswer] is the codec's own flag (API 29+); older releases go by the well-known software codec names. */
internal fun isHardwareCodec(name: String, platformAnswer: Boolean?): Boolean {
    if (platformAnswer != null) return platformAnswer
    val lower = name.lowercase()
    return !(lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.startsWith("omx.ffmpeg.") ||
        lower.startsWith("c2.ffmpeg.") || lower.contains(".sw.") || lower.endsWith(".sw"))
}
