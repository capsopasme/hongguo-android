package com.hongguo.android

import com.hongguo.api.service.Stream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class OfflineScope { EPISODE, FOLLOWING, SERIES }

enum class OfflineState { QUEUED, WAITING, DOWNLOADING, DONE, FAILED }

/** One episode saved for in-app offline playback. The file is app-private and is never exported. */
data class OfflineItem(
    val seriesId: String,
    val episodeId: String,
    val episodeIndex: Int,
    val episodeTitle: String,
    val quality: String,
    val state: OfflineState = OfflineState.QUEUED,
    val bytes: Long = 0,
    val done: Long = 0,
    val total: Long = 0,
    val message: String = "",
    val addedAt: Long = 0,
)

/** Enough of the drama to open it and pick downloaded episodes without the network. */
data class OfflineSeries(
    val id: String,
    val title: String,
    val cover: String,
    val summary: String,
    val episodes: List<Episode>,
)

fun OfflineSeries.toDetail() = DramaDetail(id, title, cover, summary, episodes)
fun OfflineSeries.toCard() = DramaCard(id, title, cover, episodes.size, summary)

data class OfflineSnapshot(
    val items: List<OfflineItem> = emptyList(),
    val series: Map<String, OfflineSeries> = emptyMap(),
    val allowMetered: Boolean = false,
) {
    val savedBytes: Long get() = items.filter { it.state == OfflineState.DONE }.sumOf { it.bytes }
    fun isSaved(episodeId: String) = items.any { it.episodeId == episodeId && it.state == OfflineState.DONE }
    fun stateOf(episodeId: String): OfflineState? = items.firstOrNull { it.episodeId == episodeId }?.state
}

/**
 * Process-wide offline queue. One episode at a time, on one IO thread, and only while [conditions] allow it
 * (by default: unmetered network, not in battery saver). Progress reaches the UI at most every 1% / 500 ms and the
 * index is written only on state changes, so a running download costs no extra wakeups or disk writes.
 */
class OfflineDownloads(
    private val dir: File,
    /** Returns null when downloading may proceed now, otherwise the reason it waits. */
    private val conditions: (allowMetered: Boolean) -> String?,
    private val fetch: (episodeId: String, quality: String, seriesId: String) -> Stream.VideoTrack,
    private val describe: (Throwable) -> String,
    private val save: (File, String, Stream.VideoTrack, Stream.Progress) -> String =
        { folder, id, track, progress -> Stream.saveOffline(folder.toPath(), id, track, progress) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<OfflineSnapshot> = mutable.asStateFlow()
    private var worker: Job? = null
    private var activeId: String? = null

    /** A playable offline file for this episode, or null. Cheap: one stat call. */
    fun pathFor(episodeId: String): String? {
        if (!state.value.isSaved(episodeId)) return null
        return runCatching { Stream.offlinePath(dir.toPath(), episodeId) }.getOrNull()
    }

    fun seriesFor(seriesId: String): OfflineSeries? = state.value.series[seriesId]

    fun enqueue(detail: DramaDetail, episodes: List<Episode>, quality: String) {
        if (episodes.isEmpty()) return
        synchronized(lock) {
            val current = mutable.value
            val known = current.items.associateBy { it.episodeId }
            val added = episodes.filter { episode ->
                val existing = known[episode.id]
                existing == null || existing.state == OfflineState.FAILED
            }
            if (added.isEmpty()) return
            val ids = added.map { it.id }.toSet()
            val now = clock()
            val items = current.items.filterNot { it.episodeId in ids } + added.map {
                OfflineItem(detail.id, it.id, it.index, it.title, quality, addedAt = now)
            }
            val series = current.series + (detail.id to OfflineSeries(detail.id, detail.title, detail.cover, detail.summary, detail.episodes))
            commit(current.copy(items = items, series = series))
        }
        kick()
    }

    fun retry(episodeId: String) {
        synchronized(lock) {
            val current = mutable.value
            commit(current.copy(items = current.items.map {
                if (it.episodeId == episodeId && it.state == OfflineState.FAILED) it.copy(state = OfflineState.QUEUED, message = "") else it
            }))
        }
        kick()
    }

    fun setAllowMetered(allow: Boolean) {
        synchronized(lock) { commit(mutable.value.copy(allowMetered = allow)) }
        kick()
    }

    /** Removes the entry and its file; cancels it first if it is the one downloading. */
    fun remove(episodeId: String) {
        val cancel: Job?
        synchronized(lock) {
            val current = mutable.value
            val items = current.items.filterNot { it.episodeId == episodeId }
            val seriesIds = items.map { it.seriesId }.toSet()
            commit(current.copy(items = items, series = current.series.filterKeys { it in seriesIds }))
            cancel = if (activeId == episodeId) worker else null
        }
        if (cancel != null) {
            cancel.cancel()
            scope.launch {
                cancel.join()
                Stream.deleteOffline(dir.toPath(), episodeId)
                kick()
            }
        } else {
            runCatching { Stream.deleteOffline(dir.toPath(), episodeId) }
        }
    }

    /** Starts the queue when it has work and is idle. Safe to call often (app start, foreground, screen open). */
    fun kick() {
        synchronized(lock) {
            // isCompleted, not isActive: a worker still unwinding a cancel must finish before another one starts.
            if (worker?.isCompleted == false) return
            if (mutable.value.items.none { it.state == OfflineState.QUEUED || it.state == OfflineState.WAITING }) return
            worker = scope.launch { drain() }
        }
    }

    private suspend fun drain() {
        while (true) {
            val next: OfflineItem
            // System service calls stay outside the lock, so the UI never waits on them.
            val reason = conditions(mutable.value.allowMetered)
            synchronized(lock) {
                val current = mutable.value
                // Clearing [worker] under the lock before returning lets a kick() racing with this exit start afresh.
                val pending = current.items.firstOrNull { it.state == OfflineState.QUEUED || it.state == OfflineState.WAITING }
                    ?: run { worker = null; return }
                if (reason != null) {
                    commit(current.copy(items = current.items.map {
                        if (it.state == OfflineState.QUEUED || it.state == OfflineState.WAITING) it.copy(state = OfflineState.WAITING, message = reason) else it
                    }))
                    worker = null
                    return
                }
                next = pending.copy(state = OfflineState.DOWNLOADING, message = "", done = 0, total = 0)
                activeId = next.episodeId
                replace(next, persist = true)
            }
            try {
                val path = runInterruptible { download(next) }
                val bytes = File(path).length()
                synchronized(lock) { replace(next.copy(state = OfflineState.DONE, bytes = bytes, done = bytes, total = bytes), persist = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Lost the network (or Wi-Fi) mid-episode: wait for it again instead of failing every queued episode.
                val waitReason = conditions(mutable.value.allowMetered)
                synchronized(lock) {
                    replace(if (waitReason != null) next.copy(state = OfflineState.WAITING, message = waitReason, done = 0, total = 0)
                        else next.copy(state = OfflineState.FAILED, message = describe(error)), persist = true)
                }
            } finally {
                synchronized(lock) { if (activeId == next.episodeId) activeId = null }
            }
        }
    }

    private fun download(item: OfflineItem): String {
        dir.mkdirs()
        Stream.offlinePath(dir.toPath(), item.episodeId)?.let { return it }
        val track = fetch(item.episodeId, item.quality, item.seriesId)
        var lastAt = 0L
        var lastPermille = -1L
        val progress = object : Stream.Progress {
            override fun update(stage: String, done: Long, total: Long) {
                if (stage != "downloading" || total <= 0) return
                val permille = done * 100 / total
                val now = clock()
                if (permille == lastPermille || (now - lastAt < 500 && done < total)) return
                lastAt = now
                lastPermille = permille
                synchronized(lock) {
                    mutable.value.items.firstOrNull { it.episodeId == item.episodeId }?.let {
                        replace(it.copy(done = done, total = total), persist = false)
                    }
                }
            }
            override fun isCancelled(): Boolean = Thread.currentThread().isInterrupted
        }
        return save(dir, item.episodeId, track, progress)
    }

    /** Must hold [lock]. Entries removed meanwhile stay removed. */
    private fun replace(item: OfflineItem, persist: Boolean) {
        val current = mutable.value
        if (current.items.none { it.episodeId == item.episodeId }) return
        val next = current.copy(items = current.items.map { if (it.episodeId == item.episodeId) item else it })
        if (persist) commit(next) else mutable.value = next
    }

    /** Must hold [lock]. */
    private fun commit(next: OfflineSnapshot) {
        mutable.value = next
        runCatching {
            dir.mkdirs()
            val temp = File(dir, "index.json.tmp")
            temp.writeText(OfflineIndex.encode(next))
            Files.move(temp.toPath(), File(dir, "index.json").toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    private fun load(): OfflineSnapshot {
        val decoded = runCatching { OfflineIndex.decode(File(dir, "index.json").readText()) }.getOrDefault(OfflineSnapshot())
        // A download cut off by process death starts over; finished entries whose file is gone are dropped.
        val items = decoded.items.mapNotNull { item ->
            when (item.state) {
                OfflineState.DOWNLOADING -> item.copy(state = OfflineState.QUEUED, done = 0, total = 0)
                OfflineState.DONE -> item.takeIf { runCatching { Stream.offlinePath(dir.toPath(), it.episodeId) }.getOrNull() != null }
                else -> item
            }
        }
        val seriesIds = items.map { it.seriesId }.toSet()
        return decoded.copy(items = items, series = decoded.series.filterKeys { it in seriesIds })
    }

    companion object {
        @Volatile private var shared: OfflineDownloads? = null
        fun install(instance: OfflineDownloads) { shared = instance }
        fun sharedOrNull(): OfflineDownloads? = shared
    }
}

internal object OfflineIndex {
    fun encode(snapshot: OfflineSnapshot): String {
        val items = JSONArray()
        for (item in snapshot.items) items.put(JSONObject()
            .put("series", item.seriesId).put("episode", item.episodeId).put("index", item.episodeIndex)
            .put("title", item.episodeTitle).put("quality", item.quality).put("state", item.state.name)
            .put("bytes", item.bytes).put("message", item.message).put("added", item.addedAt))
        val series = JSONArray()
        for (entry in snapshot.series.values) {
            val episodes = JSONArray()
            for (episode in entry.episodes) episodes.put(JSONObject().put("id", episode.id).put("index", episode.index).put("title", episode.title))
            series.put(JSONObject().put("id", entry.id).put("title", entry.title).put("cover", entry.cover)
                .put("summary", entry.summary).put("episodes", episodes))
        }
        return JSONObject().put("version", 1).put("allowMetered", snapshot.allowMetered)
            .put("items", items).put("series", series).toString()
    }

    fun decode(text: String): OfflineSnapshot {
        val root = JSONObject(text)
        val items = root.optJSONArray("items") ?: JSONArray()
        val series = root.optJSONArray("series") ?: JSONArray()
        val idPattern = Regex("[0-9]{1,30}")
        val decodedItems = (0 until items.length()).mapNotNull { i ->
            val o = items.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("episode")
            if (!id.matches(idPattern)) return@mapNotNull null
            OfflineItem(
                seriesId = o.optString("series"), episodeId = id, episodeIndex = o.optInt("index"),
                episodeTitle = o.optString("title"), quality = o.optString("quality"),
                state = runCatching { OfflineState.valueOf(o.optString("state")) }.getOrDefault(OfflineState.QUEUED),
                bytes = o.optLong("bytes"), message = o.optString("message"), addedAt = o.optLong("added"),
            )
        }.distinctBy { it.episodeId }
        val decodedSeries = (0 until series.length()).mapNotNull { i ->
            val o = series.optJSONObject(i) ?: return@mapNotNull null
            val episodes = o.optJSONArray("episodes") ?: JSONArray()
            OfflineSeries(o.optString("id"), o.optString("title"), o.optString("cover"), o.optString("summary"),
                (0 until episodes.length()).mapNotNull { j ->
                    val e = episodes.optJSONObject(j) ?: return@mapNotNull null
                    Episode(e.optString("id"), e.optInt("index"), e.optString("title"))
                })
        }.associateBy { it.id }
        return OfflineSnapshot(decodedItems, decodedSeries, root.optBoolean("allowMetered", false))
    }
}
