package com.hongguo.android

import com.hongguo.api.service.Stream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OfflineDownloadsTest {
    private lateinit var dir: File
    private val episodes = listOf(Episode("101", 1, "一"), Episode("102", 2, "二"), Episode("103", 3, "三"))
    private val detail = DramaDetail("900", "测试短剧", "https://cover.invalid/c.jpg", "简介", episodes)

    @Before fun setup() { dir = Files.createTempDirectory("offline-test-").toFile() }
    @After fun cleanup() { dir.deleteRecursively() }

    private fun track() = Stream.VideoTrack().apply { url = "https://media.invalid/x.mp4" }

    private fun manager(
        reason: (Boolean) -> String? = { null },
        fetches: AtomicInteger = AtomicInteger(),
        save: (File, String, Stream.VideoTrack, Stream.Progress, Stream.ReaderSink) -> String = { folder, id, _, progress, _ ->
            progress.update("downloading", 50, 100)
            val out = Stream.offlineFile(folder.toPath(), id).toFile()
            out.writeBytes(ByteArray(100))
            out.path
        },
    ) = OfflineDownloads(dir, reason, { _, _, _ -> fetches.incrementAndGet(); track() }, { it.message ?: "失败" }, save, minFreeBytes = 0)

    private fun OfflineDownloads.awaitIdle() {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (state.value.items.none { it.state == OfflineState.QUEUED || it.state == OfflineState.DOWNLOADING }) return
            Thread.sleep(10)
        }
        throw AssertionError("queue did not settle: ${state.value.items}")
    }

    @Test fun downloadsQueuedEpisodesOneByOneAndServesTheirFiles() {
        val fetches = AtomicInteger()
        val downloads = manager(fetches = fetches)
        downloads.enqueue(detail, episodes.drop(1), "720p")
        downloads.awaitIdle()
        assertEquals(listOf(OfflineState.DONE, OfflineState.DONE), downloads.state.value.items.map { it.state })
        assertEquals(2, fetches.get())
        assertEquals(200L, downloads.state.value.savedBytes)
        assertTrue(downloads.pathFor("102")!!.endsWith("102.offline.mp4"))
        assertNull(downloads.pathFor("101"))
        assertEquals(detail.episodes, downloads.seriesFor("900")!!.toDetail().episodes)

        // Enqueueing the same episodes again does nothing: no new request.
        downloads.enqueue(detail, episodes.drop(1), "720p")
        downloads.awaitIdle()
        assertEquals(2, fetches.get())
    }

    @Test fun indexSurvivesRestartAndInterruptedDownloadsStartOver() {
        val first = manager()
        first.enqueue(detail, listOf(episodes[0]), "")
        first.awaitIdle()
        val reloaded = manager(reason = { "等待 Wi-Fi" })
        assertEquals(OfflineState.DONE, reloaded.state.value.stateOf("101"))
        assertEquals("测试短剧", reloaded.seriesFor("900")!!.title)

        // A finished entry whose file vanished is dropped on load.
        Stream.deleteOffline(dir.toPath(), "101")
        assertNull(manager(reason = { "等待 Wi-Fi" }).state.value.stateOf("101"))
    }

    @Test fun waitsForConditionsWithoutFetching() {
        val fetches = AtomicInteger()
        var reason: String? = "等待 Wi-Fi"
        val downloads = manager(reason = { allowMetered -> if (allowMetered) null else reason }, fetches = fetches)
        downloads.enqueue(detail, listOf(episodes[0]), "")
        val deadline = System.currentTimeMillis() + 5_000
        while (downloads.state.value.stateOf("101") != OfflineState.WAITING && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(OfflineState.WAITING, downloads.state.value.stateOf("101"))
        assertEquals("等待 Wi-Fi", downloads.state.value.items.single().message)
        assertEquals(0, fetches.get())

        reason = null
        downloads.kick()
        val done = System.currentTimeMillis() + 5_000
        while (downloads.state.value.stateOf("101") != OfflineState.DONE && System.currentTimeMillis() < done) Thread.sleep(10)
        assertEquals(OfflineState.DONE, downloads.state.value.stateOf("101"))
    }

    @Test fun failureIsReportedAndRetryable() {
        var fail = true
        val downloads = manager(save = { folder, id, _, _, _ ->
            if (fail) throw IOException("网络中断")
            Stream.offlineFile(folder.toPath(), id).toFile().apply { writeBytes(ByteArray(10)) }.path
        })
        downloads.enqueue(detail, listOf(episodes[0]), "")
        downloads.awaitIdle()
        assertEquals(OfflineState.FAILED, downloads.state.value.stateOf("101"))
        assertEquals("网络中断", downloads.state.value.items.single().message)
        fail = false
        downloads.retry("101")
        downloads.awaitIdle()
        assertEquals(OfflineState.DONE, downloads.state.value.stateOf("101"))
    }

    @Test fun losingTheNetworkMidDownloadWaitsInsteadOfFailingTheQueue() {
        var online = true
        val fetches = AtomicInteger()
        val downloads = manager(reason = { if (online) null else "等待网络" }, fetches = fetches, save = { _, _, _, _, _ ->
            online = false
            throw IOException("连接中断")
        })
        downloads.enqueue(detail, episodes, "")
        val deadline = System.currentTimeMillis() + 5_000
        while (downloads.state.value.items.any { it.state != OfflineState.WAITING } && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(List(3) { OfflineState.WAITING }, downloads.state.value.items.map { it.state })
        assertEquals("only the episode in flight was attempted", 1, fetches.get())
    }

    private fun OfflineDownloads.await(what: String, condition: (OfflineSnapshot) -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition(state.value)) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("$what: ${state.value.items}")
            Thread.sleep(10)
        }
    }

    /** A save that writes a partial file and blocks in a "socket read" until its reader is closed, like the real one. */
    private fun blockingSave(entered: CountDownLatch, attempts: AtomicInteger, finish: () -> Boolean):
        (File, String, Stream.VideoTrack, Stream.Progress, Stream.ReaderSink) -> String = { folder, id, _, progress, sink ->
        attempts.incrementAndGet()
        val part = Stream.offlinePartFile(folder.toPath(), id).toFile()
        if (finish()) {
            val out = Stream.offlineFile(folder.toPath(), id).toFile()
            part.delete(); out.writeBytes(ByteArray(100)); out.path
        } else {
            part.appendBytes(ByteArray(40))
            progress.update("downloading", part.length(), 100)
            val closed = CountDownLatch(1)
            sink.attach(java.io.Closeable { closed.countDown() })
            entered.countDown()
            // Not interruptible on purpose: only closing the reader ends it, as with a blocked socket read.
            while (!closed.await(50, TimeUnit.MILLISECONDS)) { }
            throw IOException("播放读取已取消")
        }
    }

    @Test fun pauseStopsTheActiveDownloadAtOnceAndResumeContinuesFromItsPart() {
        val entered = CountDownLatch(1)
        val attempts = AtomicInteger()
        var finish = false
        val downloads = manager(save = blockingSave(entered, attempts) { finish })
        downloads.enqueue(detail, listOf(episodes[0]), "")
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        downloads.pause(listOf("101"))
        downloads.await("paused") { it.stateOf("101") == OfflineState.PAUSED }
        Thread.sleep(100)
        assertEquals(OfflineState.PAUSED, downloads.state.value.stateOf("101"))
        assertEquals(40L, downloads.state.value.items.single().done)
        assertEquals("the partial file stays for resuming", 40L, Stream.offlinePartBytes(dir.toPath(), "101"))

        finish = true
        downloads.resume(listOf("101"))
        downloads.await("done after resume") { it.stateOf("101") == OfflineState.DONE }
        assertEquals(2, attempts.get())
        assertEquals(0L, Stream.offlinePartBytes(dir.toPath(), "101"))
    }

    @Test fun pauseAllAndResumeAll() {
        val entered = CountDownLatch(1)
        var finish = false
        val downloads = manager(save = blockingSave(entered, AtomicInteger()) { finish })
        downloads.enqueue(detail, episodes, "")
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        downloads.pauseAll()
        downloads.await("all paused") { s -> s.items.all { it.state == OfflineState.PAUSED } }
        Thread.sleep(100)
        assertTrue(downloads.state.value.items.all { it.state == OfflineState.PAUSED })
        finish = true
        downloads.resumeAll()
        downloads.await("all done") { s -> s.items.all { it.state == OfflineState.DONE } }
    }

    @Test fun interruptedDownloadResumesAfterRestartWithItsSavedBytes() {
        val entered = CountDownLatch(1)
        val first = manager(save = blockingSave(entered, AtomicInteger()) { false })
        first.enqueue(detail, listOf(episodes[0]), "")
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // "Process death": a new manager reads the index the first one left while it was downloading.
        val restarted = manager(reason = { "等待 Wi-Fi" })
        val item = restarted.state.value.items.single()
        assertTrue("back in the queue, not lost", item.state == OfflineState.QUEUED || item.state == OfflineState.WAITING)
        assertEquals(40L, item.done)
        first.pauseAll()
    }

    @Test fun removeSeriesDeletesEveryEpisodeAndItsFiles() {
        val downloads = manager()
        downloads.enqueue(detail, episodes, "")
        downloads.awaitIdle()
        val other = DramaDetail("901", "另一部", "", "", listOf(Episode("201", 1, "")))
        downloads.enqueue(other, other.episodes, "")
        downloads.awaitIdle()
        downloads.removeSeries(listOf("900"))
        assertEquals(listOf("201"), downloads.state.value.items.map { it.episodeId })
        assertNull(downloads.seriesFor("900"))
        Thread.sleep(150)
        assertFalse(File(dir, "101.offline.mp4").exists())
        assertTrue(File(dir, "201.offline.mp4").exists())
    }

    @Test fun refusesToStartWhenStorageIsLow() {
        val downloads = OfflineDownloads(dir, { null }, { _, _, _ -> track() }, { it.message ?: "失败" },
            { _, _, _, _, _ -> throw AssertionError("must not download") }, minFreeBytes = Long.MAX_VALUE)
        downloads.enqueue(detail, listOf(episodes[0]), "")
        downloads.await("failed") { it.stateOf("101") == OfflineState.FAILED }
        assertTrue(downloads.state.value.items.single().message.contains("存储空间不足"))
    }

    @Test fun removingTheActiveDownloadCancelsItAndLeavesNoFile() {
        val entered = CountDownLatch(1)
        val downloads = manager(save = { _, _, _, _, _ ->
            entered.countDown()
            Thread.sleep(10_000)
            throw AssertionError("should have been interrupted")
        })
        downloads.enqueue(detail, listOf(episodes[0]), "")
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        downloads.remove("101")
        assertTrue(downloads.state.value.items.isEmpty())
        assertTrue(downloads.state.value.series.isEmpty())
        Thread.sleep(100)
        assertFalse(File(dir, "101.offline.mp4").exists())
    }
}
