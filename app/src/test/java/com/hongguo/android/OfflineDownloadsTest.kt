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
        save: (File, String, Stream.VideoTrack, Stream.Progress) -> String = { folder, id, _, progress ->
            progress.update("downloading", 50, 100)
            val out = Stream.offlineFile(folder.toPath(), id).toFile()
            out.writeBytes(ByteArray(100))
            out.path
        },
    ) = OfflineDownloads(dir, reason, { _, _, _ -> fetches.incrementAndGet(); track() }, { it.message ?: "失败" }, save)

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
        val downloads = manager(save = { folder, id, _, _ ->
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
        val downloads = manager(reason = { if (online) null else "等待网络" }, fetches = fetches, save = { _, _, _, _ ->
            online = false
            throw IOException("连接中断")
        })
        downloads.enqueue(detail, episodes, "")
        val deadline = System.currentTimeMillis() + 5_000
        while (downloads.state.value.items.any { it.state != OfflineState.WAITING } && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(List(3) { OfflineState.WAITING }, downloads.state.value.items.map { it.state })
        assertEquals("only the episode in flight was attempted", 1, fetches.get())
    }

    @Test fun removingTheActiveDownloadCancelsItAndLeavesNoFile() {
        val entered = CountDownLatch(1)
        val downloads = manager(save = { _, _, _, _ ->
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
