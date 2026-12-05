package com.hongguo.android

import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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

/**
 * 我的 › 已下载: one card per drama; opening a drama lists its downloaded episodes, and tapping a finished one plays it
 * straight from its file. The page follows the queue only while it is visible.
 */
@Composable
internal fun OfflineDownloadsScreen(onBack: () -> Unit, onPlay: (seriesId: String, episodeId: String) -> Unit) {
    val downloads = OfflineDownloads.sharedOrNull()
    val snapshot = downloads?.state?.collectAsStateWithLifecycle()?.value ?: OfflineSnapshot()
    // Opening this page is a good moment to re-check a queue that was waiting for Wi-Fi.
    LaunchedEffect(Unit) { downloads?.kick() }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    val groups = snapshot.items.groupBy { it.seriesId }
    val current = openSeries?.takeIf { it in groups }
    BackHandler(enabled = current != null) { openSeries = null }
    val navClearance = LocalNavClearance.current
    Column(
        Modifier.fillMaxSize().testTag("offline_downloads_screen").verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 28.dp + navClearance),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val title = current?.let { snapshot.series[it]?.title?.ifBlank { null } ?: "未命名短剧" } ?: "已下载"
        PageHeader(title, if (current != null) "返回已下载" else "返回我的", "offline_downloads_back") {
            if (current != null) openSeries = null else onBack()
        }
        if (downloads == null) return@Column
        if (current == null) {
            OfflineSettingsCard(snapshot, downloads)
            if (groups.isEmpty()) {
                Text("还没有下载的剧集。在播放页点标题栏的下载按钮，可以下载本集、之后的剧集或整部剧。",
                    color = Muted, fontSize = 13.sp, lineHeight = 20.sp,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp).testTag("offline_downloads_empty"))
            }
            groups.forEach { (seriesId, items) ->
                OfflineSeriesCard(snapshot.series[seriesId], items) { openSeries = seriesId }
            }
        } else {
            val items = groups[current].orEmpty().sortedBy { it.episodeIndex }
            val shape = RoundedCornerShape(22.dp)
            Surface(shape = shape, color = CardSurface, modifier = Modifier.fillMaxWidth().border(1.dp, Line, shape)) {
                Column {
                    items.forEachIndexed { i, item ->
                        if (i > 0) HorizontalDivider(color = Line.copy(alpha = 0.55f), modifier = Modifier.padding(horizontal = 16.dp))
                        OfflineEpisodeRow(item, downloads) { onPlay(current, item.episodeId) }
                    }
                }
            }
        }
        Text("下载的剧集只保存在本应用内，用于离线播放；「清理缓存」不会删除它们。默认只在 Wi-Fi 下载，省电模式下暂停。",
            color = Muted, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(horizontal = 4.dp))
    }
}

@Composable
private fun OfflineSettingsCard(snapshot: OfflineSnapshot, downloads: OfflineDownloads) {
    val shape = RoundedCornerShape(22.dp)
    Surface(shape = shape, color = CardSurface, modifier = Modifier.fillMaxWidth().border(1.dp, Line, shape)) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("共占用", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(CacheStorage.formatBytes(snapshot.savedBytes), color = Muted, fontSize = 12.sp)
            }
            SettingSwitch(
                title = "允许使用移动数据下载",
                subtitle = "关闭时只在 Wi-Fi 下载；省电模式下始终暂停",
                checked = snapshot.allowMetered,
                tag = "offline_allow_metered",
                onChange = downloads::setAllowMetered,
            )
        }
    }
}

@Composable
private fun OfflineSeriesCard(series: OfflineSeries?, items: List<OfflineItem>, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val done = items.filter { it.state == OfflineState.DONE }
    val pending = items.count { it.state != OfflineState.DONE && it.state != OfflineState.FAILED }
    val failed = items.count { it.state == OfflineState.FAILED }
    val title = series?.title?.ifBlank { null } ?: "未命名短剧"
    Surface(shape = shape, color = CardSurface,
        modifier = Modifier.fillMaxWidth().border(1.dp, Line, shape).clip(shape).clickable(onClick = onOpen)
            .testTag("offline_series_${items.first().seriesId}")) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Cover(series?.cover.orEmpty(), title, Modifier.width(54.dp).aspectRatio(DramaPosterRatio).clip(RoundedCornerShape(10.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        "${done.size} 集已下载 · ${CacheStorage.formatBytes(done.sumOf { it.bytes })}",
                        if (pending > 0) "$pending 集待下载" else null,
                        if (failed > 0) "$failed 集失败" else null,
                    ).joinToString(" · "),
                    color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(AppIcons.ChevronRight, null, Modifier.size(18.dp), tint = Muted)
        }
    }
}

/** A finished episode plays on tap; the others show their state with retry / cancel. */
@Composable
private fun OfflineEpisodeRow(item: OfflineItem, downloads: OfflineDownloads, onPlay: () -> Unit) {
    val playable = item.state == OfflineState.DONE
    Row(
        Modifier.fillMaxWidth().clickable(enabled = playable, onClickLabel = "播放", onClick = onPlay)
            .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp).testTag("offline_episode_${item.episodeId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(if (playable) AppIcons.PlayFilled else AppIcons.Download, null, Modifier.size(18.dp), tint = if (playable) AccentInk else Muted)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("第 ${item.episodeIndex} 集", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(offlineStatus(item), color = if (item.state == OfflineState.FAILED) Orange else Muted,
                fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (item.state == OfflineState.FAILED) SmallAction("重试", "offline_retry_${item.episodeId}") { downloads.retry(item.episodeId) }
        SmallAction(if (playable) "删除" else "取消", "offline_remove_${item.episodeId}") { downloads.remove(item.episodeId) }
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

/** The 已下载 row of 我的 and 存储设置. It follows only counts and states, so download progress never recomposes it. */
@Composable
internal fun OfflineDownloadsEntry(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val summaryFlow = remember {
        OfflineDownloads.sharedOrNull()?.state?.map { snapshot ->
            Triple(snapshot.items.count { it.state == OfflineState.DONE }, snapshot.savedBytes,
                snapshot.items.count { it.state != OfflineState.DONE && it.state != OfflineState.FAILED })
        }?.distinctUntilChanged()
    }
    val summary = summaryFlow?.collectAsStateWithLifecycle(Triple(0, 0L, 0))?.value ?: Triple(0, 0L, 0)
    val (saved, bytes, pending) = summary
    Row(
        modifier = modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(Cream), contentAlignment = Alignment.Center) {
            Icon(AppIcons.Download, null, Modifier.size(19.dp), tint = Ink)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text("已下载", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    saved == 0 && pending == 0 -> "下载的剧集可离线播放"
                    pending > 0 && saved > 0 -> "$saved 集 · ${CacheStorage.formatBytes(bytes)} · $pending 集待下载"
                    pending > 0 -> "$pending 集待下载"
                    else -> "$saved 集 · ${CacheStorage.formatBytes(bytes)}"
                },
                color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(AppIcons.ChevronRight, null, Modifier.size(18.dp), tint = Muted)
    }
}
