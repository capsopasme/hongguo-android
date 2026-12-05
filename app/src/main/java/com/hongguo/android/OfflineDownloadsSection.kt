package com.hongguo.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * 我的 › 已下载, laid out like a video app's download manager: one card per drama with its live progress; opening a
 * drama lists its episodes (tap a finished one to play it from its file, pause / resume / retry the others); 编辑
 * selects dramas or episodes to delete. The page follows the queue only while it is visible.
 */
@Composable
internal fun OfflineDownloadsScreen(onBack: () -> Unit, onPlay: (seriesId: String, episodeId: String) -> Unit) {
    val downloads = OfflineDownloads.sharedOrNull()
    val snapshot = downloads?.state?.collectAsStateWithLifecycle()?.value ?: OfflineSnapshot()
    // Opening this page is a good moment to re-check a queue that was waiting for Wi-Fi.
    LaunchedEffect(Unit) { downloads?.kick() }
    var openSeries by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var confirmDelete by remember { mutableStateOf(false) }
    // Newest drama first, as download managers list them.
    val groups = snapshot.items.groupBy { it.seriesId }.entries
        .sortedByDescending { (_, items) -> items.maxOf { it.addedAt } }.associate { it.key to it.value }
    val current = openSeries?.takeIf { it in groups }
    // Ids on screen: dramas in the list, episodes inside a drama. Selections of what has gone are dropped.
    val visibleIds = if (current == null) groups.keys.toList() else groups[current].orEmpty().map { it.episodeId }
    val chosen = selected.filter { it in visibleIds }
    LaunchedEffect(visibleIds.isEmpty()) { if (visibleIds.isEmpty()) editing = false }
    fun leaveEditing() { editing = false; selected = emptyList() }
    BackHandler(enabled = editing || current != null) {
        if (editing) leaveEditing() else openSeries = null
    }
    val navClearance = LocalNavClearance.current
    Column(Modifier.fillMaxSize().testTag("offline_downloads_screen")) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { if (editing) leaveEditing() else if (current != null) openSeries = null else onBack() },
                modifier = Modifier.testTag("offline_downloads_back")) {
                Icon(AppIcons.ArrowBack, if (current != null) "返回已下载" else "返回", tint = Ink)
            }
            Text(current?.let { snapshot.series[it]?.title?.ifBlank { null } ?: "未命名短剧" } ?: "已下载",
                color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            if (visibleIds.isNotEmpty()) TextButton(onClick = { if (editing) leaveEditing() else editing = true },
                modifier = Modifier.testTag("offline_edit")) { Text(if (editing) "完成" else "编辑", color = AccentInk) }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = if (editing) 16.dp else 28.dp + navClearance),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (downloads == null) return@Column
            if (current == null) {
                OfflineSummaryCard(snapshot.items, snapshot, downloads)
                if (groups.isEmpty()) {
                    Text("还没有下载的剧集。在播放页点标题栏的下载按钮，可以下载本集、之后的剧集、整部剧，或自选剧集。",
                        color = Muted, fontSize = 13.sp, lineHeight = 20.sp,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp).testTag("offline_downloads_empty"))
                }
                groups.forEach { (seriesId, items) ->
                    OfflineSeriesCard(snapshot.series[seriesId], items, editing, seriesId in chosen) {
                        if (editing) selected = if (seriesId in selected) selected - seriesId else selected + seriesId
                        else openSeries = seriesId
                    }
                }
            } else {
                val items = groups[current].orEmpty().sortedBy { it.episodeIndex }
                if (!editing) OfflineBulkActions(items, downloads)
                val shape = RoundedCornerShape(22.dp)
                Surface(shape = shape, color = CardSurface, modifier = Modifier.fillMaxWidth().border(1.dp, Line, shape)) {
                    Column {
                        items.forEachIndexed { i, item ->
                            if (i > 0) HorizontalDivider(color = Line.copy(alpha = 0.55f), modifier = Modifier.padding(horizontal = 16.dp))
                            OfflineEpisodeRow(item, downloads, editing, item.episodeId in chosen,
                                onToggle = {
                                    selected = if (item.episodeId in selected) selected - item.episodeId else selected + item.episodeId
                                },
                                onPlay = { onPlay(current, item.episodeId) })
                        }
                    }
                }
            }
            if (!editing) Text("下载的剧集只保存在本应用内，用于离线播放；「清理缓存」不会删除它们。默认只在 Wi-Fi 下载，省电模式下暂停；暂停或中断后从已下载的位置继续。",
                color = Muted, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(horizontal = 4.dp))
        }
        if (editing) {
            Surface(color = CardSurface, modifier = Modifier.fillMaxWidth().border(1.dp, Line)) {
                Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp, top = 6.dp, bottom = 6.dp + navClearance),
                    verticalAlignment = Alignment.CenterVertically) {
                    val all = chosen.size == visibleIds.size && visibleIds.isNotEmpty()
                    TextButton(onClick = { selected = if (all) emptyList() else visibleIds }, modifier = Modifier.testTag("offline_select_all")) {
                        Text(if (all) "取消全选" else "全选", color = Ink)
                    }
                    Spacer(Modifier.weight(1f))
                    Surface(shape = CircleShape, color = if (chosen.isNotEmpty()) Orange else Cream,
                        modifier = Modifier.clip(CircleShape).testTag("offline_delete_selected")
                            .clickable(enabled = chosen.isNotEmpty()) { confirmDelete = true }) {
                        Text(if (chosen.isEmpty()) "删除" else "删除（${chosen.size}）",
                            color = if (chosen.isNotEmpty()) OnOrange else Muted, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 9.dp))
                    }
                }
            }
        }
    }
    if (confirmDelete && downloads != null) {
        val episodes = if (current == null) snapshot.items.count { it.seriesId in chosen } else chosen.size
        AlertDialog(
            modifier = Modifier.testTag("offline_delete_confirm"),
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除下载") },
            text = {
                Text(if (current == null) "删除所选 ${chosen.size} 部剧的 $episodes 集下载？已下载的文件和未完成的部分都会删除。"
                    else "删除所选 $episodes 集？已下载的文件和未完成的部分都会删除。", fontSize = 14.sp)
            },
            confirmButton = {
                TextButton(onClick = {
                    if (current == null) downloads.removeSeries(chosen) else downloads.remove(chosen)
                    confirmDelete = false
                    leaveEditing()
                }, modifier = Modifier.testTag("offline_delete_confirm_ok")) { Text("删除", color = Orange) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun OfflineSummaryCard(items: List<OfflineItem>, snapshot: OfflineSnapshot, downloads: OfflineDownloads) {
    val shape = RoundedCornerShape(22.dp)
    val saved = items.count { it.state == OfflineState.DONE }
    val active = items.count { it.active }
    val stopped = items.count { it.state == OfflineState.PAUSED || it.state == OfflineState.FAILED }
    val speed = items.firstOrNull { it.state == OfflineState.DOWNLOADING }?.speed ?: 0
    Surface(shape = shape, color = CardSurface, modifier = Modifier.fillMaxWidth().border(1.dp, Line, shape)) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("已下载 $saved 集 · ${CacheStorage.formatBytes(snapshot.savedBytes)}", color = Ink, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(when {
                        active > 0 && speed > 0 -> "$active 集下载中 · ${formatSpeed(speed)}"
                        active > 0 -> "$active 集等待下载"
                        stopped > 0 -> "$stopped 集已暂停或失败"
                        else -> "没有进行中的下载"
                    }, color = Muted, fontSize = 12.sp, maxLines = 1)
                }
                if (active > 0) PillAction("全部暂停", "offline_pause_all") { downloads.pauseAll() }
                else if (stopped > 0) PillAction("全部开始", "offline_resume_all") { downloads.resumeAll() }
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
private fun OfflineBulkActions(items: List<OfflineItem>, downloads: OfflineDownloads) {
    val active = items.filter { it.active }.map { it.episodeId }
    val stopped = items.filter { it.state == OfflineState.PAUSED || it.state == OfflineState.FAILED }.map { it.episodeId }
    if (active.isEmpty() && stopped.isEmpty()) return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (active.isNotEmpty()) PillAction("暂停本剧", "offline_series_pause") { downloads.pause(active) }
        if (stopped.isNotEmpty()) PillAction("开始本剧", "offline_series_resume") { downloads.resume(stopped) }
    }
}

@Composable
private fun OfflineSeriesCard(series: OfflineSeries?, items: List<OfflineItem>, editing: Boolean, checked: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val done = items.filter { it.state == OfflineState.DONE }
    val running = items.firstOrNull { it.state == OfflineState.DOWNLOADING }
    val pending = items.count { it.active }
    val paused = items.count { it.state == OfflineState.PAUSED }
    val failed = items.count { it.state == OfflineState.FAILED }
    val title = series?.title?.ifBlank { null } ?: "未命名短剧"
    Surface(shape = shape, color = CardSurface,
        modifier = Modifier.fillMaxWidth().border(1.dp, if (checked) Orange else Line, shape).clip(shape).clickable(onClick = onClick)
            .testTag("offline_series_${items.first().seriesId}")) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (editing) SelectionMark(checked)
            Cover(series?.cover.orEmpty(), title, Modifier.width(54.dp).aspectRatio(DramaPosterRatio).clip(RoundedCornerShape(10.dp)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        "${done.size} 集 · ${CacheStorage.formatBytes(done.sumOf { it.bytes })}",
                        if (pending > 0) "$pending 集待下载" else null,
                        if (paused > 0) "$paused 集已暂停" else null,
                        if (failed > 0) "$failed 集失败" else null,
                    ).joinToString(" · "),
                    color = if (failed > 0) Orange else Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                if (running != null) {
                    ProgressLine(running.percent)
                    Text("正在下载第 ${running.episodeIndex} 集 · ${running.percent}%" +
                        if (running.speed > 0) " · ${formatSpeed(running.speed)}" else "", color = Muted, fontSize = 11.sp, maxLines = 1)
                }
            }
            if (!editing) Icon(AppIcons.ChevronRight, null, Modifier.size(18.dp), tint = Muted)
        }
    }
}

/** A finished episode plays on tap; the others show progress and offer pause / resume / retry. */
@Composable
private fun OfflineEpisodeRow(item: OfflineItem, downloads: OfflineDownloads, editing: Boolean, checked: Boolean,
                              onToggle: () -> Unit, onPlay: () -> Unit) {
    val playable = item.state == OfflineState.DONE
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = editing || playable, onClickLabel = if (editing) "选择" else "播放", onClick = if (editing) onToggle else onPlay)
            .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp).testTag("offline_episode_${item.episodeId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (editing) SelectionMark(checked)
        else Icon(if (playable) AppIcons.PlayFilled else AppIcons.Download, null, Modifier.size(18.dp), tint = if (playable) AccentInk else Muted)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(item.episodeTitle.takeIf { it.isNotBlank() && it != item.episodeIndex.toString() }?.let { "第 ${item.episodeIndex} 集 · $it" }
                ?: "第 ${item.episodeIndex} 集", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if ((item.state == OfflineState.DOWNLOADING || item.state == OfflineState.PAUSED) && item.total > 0) ProgressLine(item.percent)
            Text(offlineStatus(item), color = if (item.state == OfflineState.FAILED) Orange else Muted,
                fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (!editing) when (item.state) {
            OfflineState.DOWNLOADING, OfflineState.QUEUED, OfflineState.WAITING ->
                PillAction("暂停", "offline_pause_${item.episodeId}") { downloads.pause(listOf(item.episodeId)) }
            OfflineState.PAUSED -> PillAction("继续", "offline_resume_${item.episodeId}") { downloads.resume(listOf(item.episodeId)) }
            OfflineState.FAILED -> PillAction("重试", "offline_retry_${item.episodeId}") { downloads.retry(item.episodeId) }
            OfflineState.DONE -> Unit
        }
    }
}

internal fun offlineStatus(item: OfflineItem): String = when (item.state) {
    OfflineState.DONE -> "已下载 · ${CacheStorage.formatBytes(item.bytes)}"
    OfflineState.DOWNLOADING -> if (item.total > 0)
        "${item.percent}% · ${CacheStorage.formatBytes(item.done)} / ${CacheStorage.formatBytes(item.total)}" +
            if (item.speed > 0) " · ${formatSpeed(item.speed)}" else ""
        else "正在获取片源"
    OfflineState.QUEUED -> if (item.done > 0) "排队中 · 已下载 ${CacheStorage.formatBytes(item.done)}" else "排队中"
    OfflineState.WAITING -> item.message.ifBlank { "等待中" }
    OfflineState.PAUSED -> if (item.total > 0) "已暂停 · ${item.percent}%" else if (item.done > 0) "已暂停 · 已下载 ${CacheStorage.formatBytes(item.done)}" else "已暂停"
    OfflineState.FAILED -> item.message.ifBlank { "下载失败" }
}

internal fun formatSpeed(bytesPerSecond: Long): String = "${CacheStorage.formatBytes(bytesPerSecond)}/s"

/** A plain bar: no animation, so a progress update draws one frame and nothing more. */
@Composable
private fun ProgressLine(percent: Int) {
    Box(Modifier.fillMaxWidth().height(4.dp).clip(CircleShape).background(Cream)) {
        Box(Modifier.fillMaxWidth(percent.coerceIn(0, 100) / 100f).fillMaxHeight().background(Orange))
    }
}

@Composable
private fun SelectionMark(checked: Boolean) {
    Box(
        Modifier.size(22.dp).clip(CircleShape).background(if (checked) Orange else Color.Transparent)
            .border(1.5.dp, if (checked) Orange else Muted, CircleShape)
            .semantics { contentDescription = if (checked) "已选择" else "未选择" },
        contentAlignment = Alignment.Center,
    ) {
        if (checked) Icon(AppIcons.Check, null, Modifier.size(15.dp), tint = OnOrange)
    }
}

@Composable
private fun PillAction(label: String, tag: String, onClick: () -> Unit) {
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
                snapshot.items.count { it.active })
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


/**
 * 选择剧集: a grid of the drama's episodes. Saved ones carry a check and queued ones a dot; the rest can be picked and
 * downloaded together. It follows the queue only while open.
 */
@Composable
internal fun OfflineEpisodePicker(detail: DramaDetail, onDismiss: () -> Unit, onDownload: (List<String>) -> Unit) {
    val snapshot = OfflineDownloads.sharedOrNull()?.state?.collectAsStateWithLifecycle()?.value ?: OfflineSnapshot()
    val states = remember(snapshot.items) { snapshot.items.associate { it.episodeId to it.state } }
    var picked by rememberSaveable(detail.id) { mutableStateOf(listOf<String>()) }
    val available = detail.episodes.filter { states[it.id] == null || states[it.id] == OfflineState.FAILED || states[it.id] == OfflineState.PAUSED }
        .map { it.id }
    AlertDialog(
        modifier = Modifier.testTag("offline_picker"),
        onDismissRequest = onDismiss,
        title = { Text("选择要下载的剧集") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("✓ 已下载  · 下载中或排队", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    val all = available.isNotEmpty() && picked.containsAll(available)
                    TextButton(onClick = { picked = if (all) emptyList() else available }, enabled = available.isNotEmpty(),
                        modifier = Modifier.testTag("offline_picker_all")) { Text(if (all) "取消全选" else "全选") }
                }
                androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                    columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(6),
                    modifier = Modifier.fillMaxWidth().height(260.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(detail.episodes.size, key = { detail.episodes[it].id }) { i ->
                        val episode = detail.episodes[i]
                        val state = states[episode.id]
                        val selectable = episode.id in available
                        val isPicked = episode.id in picked
                        Box(
                            Modifier.aspectRatio(1f).clip(RoundedCornerShape(8.dp))
                                .background(if (isPicked) Orange else Cream)
                                .clickable(enabled = selectable) { picked = if (isPicked) picked - episode.id else picked + episode.id }
                                .testTag("offline_picker_${episode.id}"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("${episode.index}", fontSize = 13.sp, fontWeight = FontWeight.Medium,
                                color = when { isPicked -> OnOrange; selectable -> Ink; else -> Muted })
                            when {
                                state == OfflineState.DONE -> Icon(AppIcons.Check, "已下载",
                                    Modifier.align(Alignment.TopEnd).padding(2.dp).size(11.dp), tint = AccentInk)
                                state != null && state != OfflineState.FAILED && state != OfflineState.PAUSED ->
                                    Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(5.dp).clip(CircleShape).background(AccentInk))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDownload(picked); onDismiss() }, enabled = picked.isNotEmpty(),
                modifier = Modifier.testTag("offline_picker_download")) {
                Text(if (picked.isEmpty()) "下载" else "下载 ${picked.size} 集")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
