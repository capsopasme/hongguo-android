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
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class OfflineScope { EPISODE, FOLLOWING, SERIES }

enum class OfflineState { QUEUED, WAITING, DOWNLOADING, PAUSED, DONE, FAILED }

/** One episode saved for in-app offline playback. The file is app-private and is never exported. */
data class OfflineItem(
    val seriesId: String,
    val episodeId: String,
    val episodeIndex: Int,
    val episodeTitle: String,
    val quality: String,
    val state: OfflineState = OfflineState.QUEUED,
    val bytes: Long = 0,
    /** Bytes saved so far (kept across pauses and restarts) and the episode's size once known. */
    val done: Long = 0,
    val total: Long = 0,
    val message: String = "",
    val addedAt: Long = 0,
    /** Bytes per second while downloading; not persisted. */
    val speed: Long = 0,
) {
    val active: Boolean get() = state == OfflineState.QUEUED || state == OfflineState.WAITING || state == OfflineState.DOWNLOADING
    val percent: Int get() = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
}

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
 * (by default: unmetered network, not in battery saver). An unfinished episode keeps its verified prefix, so a pause,
 * a lost network or a killed process resumes where it stopped. Progress and speed reach the UI at most once a second
 * and the index is written only on state changes, so a running download costs no extra wakeups or disk writes.
 */
class OfflineDownloads(
    private val dir: File,
    /** Returns null when downloading may proceed now, otherwise the reason it waits. */
    private val conditions: (allowMetered: Boolean) -> String?,
    private val fetch: (episodeId: String, quality: String, seriesId: String) -> Stream.VideoTrack,
    private val describe: (Throwable) -> String,
    private val save: (File, String, Stream.VideoTrack, Stream.Progress, Stream.ReaderSink) -> String =
        { folder, id, track, progress, sink -> Stream.saveOffline(folder.toPath(), id, track, progress, sink) },
    private val clock: () -> Long = System::currentTimeMillis,
    /** Free space below which a download does not start. */
    private val minFreeBytes: Long = 200L * 1024 * 1024,
) {
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow(load())
    val state: StateFlow<OfflineSnapshot> = mutable.asStateFlow()
    private var worker: Job? = null
    private var activeId: String? = null
    @Volatile private var activeReader: Closeable? = null

    /** A playable offline file for this episode, or null. Cheap: one stat call. */
    fun pathFor(episodeId: String): String? {
        if (!state.value.isSaved(episodeId)) return null
        return runCatching { Stream.offlinePath(dir.toPath(), episodeId) }.getOrNull()
    }

    fun seriesFor(seriesId: String): OfflineSeries? = state.value.series[seriesId]

    /** Queues new episodes; ones already saved or downloading are left alone, paused or failed ones start again. */
    fun enqueue(detail: DramaDetail, episodes: List<Episode>, quality: String) {
        if (episodes.isEmpty()) return
        synchronized(lock) {
            val current = mutable.value
            val known = current.items.associateBy { it.episodeId }
            val restart = episodes.mapNotNull { known[it.id] }
                .filter { it.state == OfflineState.PAUSED || it.state == OfflineState.FAILED }.map { it.episodeId }.toSet()
            val added = episodes.filter { it.id !in known }.distinctBy { it.id }
            if (added.isEmpty() && restart.isEmpty()) return
            val now = clock()
            val items = current.items.map {
                if (it.episodeId in restart) it.copy(state = OfflineState.QUEUED, message = "") else it
            } + added.map { OfflineItem(detail.id, it.id, it.index, it.title, quality, addedAt = now) }
            val series = current.series + (detail.id to OfflineSeries(detail.id, detail.title, detail.cover, detail.summary, detail.episodes))
            commit(current.copy(items = items, series = series))
        }
        kick()
    }

    fun retry(episodeId: String) = resume(listOf(episodeId))

    /** Paused or failed episodes go back to the queue. */
    fun resume(episodeIds: Collection<String>) {
        val ids = episodeIds.toSet()
        synchronized(lock) {
            val current = mutable.value
            commit(current.copy(items = current.items.map {
                if (it.episodeId in ids && (it.state == OfflineState.PAUSED || it.state == OfflineState.FAILED))
                    it.copy(state = OfflineState.QUEUED, message = "") else it
            }))
        }
        kick()
    }

    fun resumeAll() = resume(state.value.items.map { it.episodeId })

    /** Queued, waiting or downloading episodes stop and keep what they saved; the one in flight closes its socket now. */
    fun pause(episodeIds: Collection<String>) {
        val ids = episodeIds.toSet()
        synchronized(lock) {
            val current = mutable.value
            commit(current.copy(items = current.items.map {
                if (it.episodeId in ids && it.active) it.copy(state = OfflineState.PAUSED, speed = 0, message = "") else it
            }))
        }
        // Once the one in flight has stopped, show exactly what its part file holds.
        stopActiveIf({ it in ids }) {
            synchronized(lock) {
                for (item in mutable.value.items) if (item.episodeId in ids && item.state == OfflineState.PAUSED) {
                    val saved = runCatching { Stream.offlinePartBytes(dir.toPath(), item.episodeId) }.getOrDefault(item.done)
                    if (saved != item.done) replace(item.copy(done = saved), persist = true)
                }
            }
        }
    }

    fun pauseAll() = pause(state.value.items.map { it.episodeId })

    fun setAllowMetered(allow: Boolean) {
        synchronized(lock) { commit(mutable.value.copy(allowMetered = allow)) }
        kick()
    }

    fun remove(episodeId: String) = remove(listOf(episodeId))

    /** Removes the entries with their files (finished or partial), stopping the one in flight first if it is among them. */
    fun remove(episodeIds: Collection<String>) {
        val ids = episodeIds.toSet()
        if (ids.isEmpty()) return
        synchronized(lock) {
            val current = mutable.value
            val items = current.items.filterNot { it.episodeId in ids }
            val seriesIds = items.map { it.seriesId }.toSet()
            commit(current.copy(items = items, series = current.series.filterKeys { it in seriesIds }))
        }
        stopActiveIf({ it in ids }) {
            for (id in ids) runCatching { Stream.deleteOffline(dir.toPath(), id) }
        }
    }

    /** Removes every episode of these dramas. */
    fun removeSeries(seriesIds: Collection<String>) {
        val series = seriesIds.toSet()
        remove(state.value.items.filter { it.seriesId in series }.map { it.episodeId })
    }

    /**
     * Stops the download in flight when [matches] its episode, then runs [after] and restarts the queue. Closing the
     * reader unblocks a socket read at once; it runs off the caller's thread, which may be the UI.
     */
    private fun stopActiveIf(matches: (String) -> Boolean, after: () -> Unit) {
        val job: Job?
        val reader: Closeable?
        synchronized(lock) {
            val id = activeId
            if (id != null && matches(id)) { job = worker; reader = activeReader } else { job = null; reader = null }
        }
        scope.launch {
            if (job != null) {
                runCatching { reader?.close() }
                job.cancel()
                job.join()
            }
            after()
            kick()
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
                    val waiting = current.copy(items = current.items.map {
                        if (it.state == OfflineState.QUEUED || it.state == OfflineState.WAITING) it.copy(state = OfflineState.WAITING, message = reason) else it
                    })
                    // Network events can re-check often; only a real change reaches the UI and the disk.
                    if (waiting != current) commit(waiting)
                    worker = null
                    return
                }
                next = pending.copy(state = OfflineState.DOWNLOADING, message = "", speed = 0)
                activeId = next.episodeId
                replace(next, persist = true)
            }
            try {
                val path = runInterruptible { download(next) }
                val bytes = File(path).length()
                synchronized(lock) {
                    replace(next.copy(state = OfflineState.DONE, bytes = bytes, done = bytes, total = bytes, speed = 0), persist = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A pause or removal closed the reader: its own state change already stands.
                val stopped = synchronized(lock) { mutable.value.items.firstOrNull { it.episodeId == next.episodeId }?.state != OfflineState.DOWNLOADING }
                if (!stopped) {
                    // Lost the network (or Wi-Fi) mid-episode: wait for it again instead of failing every queued episode.
                    val waitReason = conditions(mutable.value.allowMetered)
                    val saved = runCatching { Stream.offlinePartBytes(dir.toPath(), next.episodeId) }.getOrDefault(0)
                    synchronized(lock) {
                        val now = mutable.value.items.firstOrNull { it.episodeId == next.episodeId } ?: next
                        replace(if (waitReason != null) now.copy(state = OfflineState.WAITING, message = waitReason, done = saved, speed = 0)
                            else now.copy(state = OfflineState.FAILED, message = describe(error), done = saved, speed = 0), persist = true)
                    }
                }
            } finally {
                synchronized(lock) {
                    if (activeId == next.episodeId) activeId = null
                    activeReader = null
                }
            }
        }
    }

    private fun download(item: OfflineItem): String {
        dir.mkdirs()
        Stream.offlinePath(dir.toPath(), item.episodeId)?.let { return it }
        if (dir.usableSpace in 1 until minFreeBytes) throw IOException("手机存储空间不足，清理后再试")
        val track = fetch(item.episodeId, item.quality, item.seriesId)
        var lastAt = -1L
        var lastDone = 0L
        var speed = 0L
        val progress = object : Stream.Progress {
            override fun update(stage: String, done: Long, total: Long) {
                if (stage != "downloading" || total <= 0) return
                val now = clock()
                if (lastAt < 0) { lastAt = now; lastDone = done; publish(done, total, 0); return }
                if (now - lastAt < 1000 && done < total) return
                val instant = if (now > lastAt) (done - lastDone).coerceAtLeast(0) * 1000 / (now - lastAt) else 0
                speed = if (speed == 0L) instant else (speed * 6 + instant * 4) / 10
                lastAt = now
                lastDone = done
                publish(done, total, speed)
            }
            private fun publish(done: Long, total: Long, speed: Long) = synchronized(lock) {
                mutable.value.items.firstOrNull { it.episodeId == item.episodeId && it.state == OfflineState.DOWNLOADING }?.let {
                    replace(it.copy(done = done, total = total, speed = speed), persist = false)
                }
            }
            override fun isCancelled(): Boolean = Thread.currentThread().isInterrupted
        }
        return save(dir, item.episodeId, track, progress) { reader -> activeReader = reader }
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
        // A download cut off by process death goes back to the queue and resumes from its saved part; finished
        // entries whose file is gone are dropped.
        val items = decoded.items.mapNotNull { item ->
            when (item.state) {
                OfflineState.DONE -> item.takeIf { runCatching { Stream.offlinePath(dir.toPath(), it.episodeId) }.getOrNull() != null }
                else -> {
                    val saved = runCatching { Stream.offlinePartBytes(dir.toPath(), item.episodeId) }.getOrDefault(0)
                    item.copy(state = if (item.state == OfflineState.DOWNLOADING) OfflineState.QUEUED else item.state,
                        done = saved, total = if (saved > 0) item.total else 0)
                }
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
            .put("bytes", item.bytes).put("done", item.done).put("total", item.total)
            .put("message", item.message).put("added", item.addedAt))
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
                bytes = o.optLong("bytes"), done = o.optLong("done"), total = o.optLong("total"),
                message = o.optString("message"), addedAt = o.optLong("added"),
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
