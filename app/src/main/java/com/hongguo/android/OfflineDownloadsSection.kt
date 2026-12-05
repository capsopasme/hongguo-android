package com.hongguo.android

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** 存储设置 › 已下载: in-app offline episodes, grouped by drama. Hidden until something has been queued. */
@Composable
internal fun OfflineDownloadsSection(onOpenSeries: (String) -> Unit) {
    val downloads = OfflineDownloads.sharedOrNull() ?: return
    val snapshot by downloads.state.collectAsStateWithLifecycle()
    // Opening this page is a good moment to re-check a queue that was waiting for Wi-Fi.
    LaunchedEffect(Unit) { downloads.kick() }
    if (snapshot.items.isEmpty()) return
    val cardShape = RoundedCornerShape(22.dp)
    Surface(
        shape = cardShape,
        color = CardSurface,
        modifier = Modifier.fillMaxWidth().border(1.dp, Line, cardShape).testTag("offline_downloads"),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("已下载", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(CacheStorage.formatBytes(snapshot.savedBytes), color = Muted, fontSize = 12.sp)
            }
            SettingSwitch(
                title = "允许使用移动数据下载",
                subtitle = "关闭时只在 Wi-Fi 下载；省电模式下始终暂停",
                checked = snapshot.allowMetered,
                tag = "offline_allow_metered",
                onChange = downloads::setAllowMetered,
            )
            snapshot.items.groupBy { it.seriesId }.forEach { (seriesId, items) ->
                HorizontalDivider(color = Line.copy(alpha = 0.55f), modifier = Modifier.padding(horizontal = 16.dp))
                val title = snapshot.series[seriesId]?.title?.ifBlank { null } ?: "未命名短剧"
                Text(
                    title,
                    color = AccentInk,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clickable { onOpenSeries(seriesId) }
                        .padding(horizontal = 16.dp, vertical = 12.dp).testTag("offline_series_$seriesId"),
                )
                items.sortedBy { it.episodeIndex }.forEach { item -> OfflineRow(item, downloads) }
            }
        }
    }
}

@Composable
private fun OfflineRow(item: OfflineItem, downloads: OfflineDownloads) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("第 ${item.episodeIndex} 集", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(offlineStatus(item), color = if (item.state == OfflineState.FAILED) Orange else Muted,
                fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (item.state == OfflineState.FAILED) SmallAction("重试", "offline_retry_${item.episodeId}") { downloads.retry(item.episodeId) }
        SmallAction(if (item.state == OfflineState.DONE) "删除" else "取消", "offline_remove_${item.episodeId}") {
            downloads.remove(item.episodeId)
        }
    }
}

internal fun offlineStatus(item: OfflineItem): String = when (item.state) {
    OfflineState.DONE -> "已下载 · ${CacheStorage.formatBytes(item.bytes)}"
    OfflineState.DOWNLOADING -> if (item.total > 0) "下载中 ${item.done * 100 / item.total}%" else "正在获取片源"
    OfflineState.QUEUED -> "排队中"
    OfflineState.WAITING -> item.message.ifBlank { "等待中" }
    OfflineState.FAILED -> item.message.ifBlank { "下载失败" }
}

@Composable
private fun SmallAction(label: String, tag: String, onClick: () -> Unit) {
    Surface(
        shape = CircleShape,
        color = Cream,
        modifier = Modifier.clip(CircleShape).testTag(tag).clickable(onClick = onClick),
    ) {
        Text(label, color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
    }
}
