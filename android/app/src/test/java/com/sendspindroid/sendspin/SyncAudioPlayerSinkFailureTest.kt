package com.sendspindroid.sendspin

import com.sendspindroid.sendspin.audio.AudioSink
import com.sendspindroid.sendspin.audio.FakeAudioSink
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A track whose writes fail for good, as AudioTrack's do with
 * ERROR_DEAD_OBJECT, is replaced by the playback loop. Drives the loop one
 * iteration at a time, as SyncAudioPlayerLoopTest does.
 */
class SyncAudioPlayerSinkFailureTest {

    private class FailingSink(val fake: FakeAudioSink = FakeAudioSink()) : AudioSink by fake {
        var dead = false
        override fun write(buffer: ByteArray, offset: Int, size: Int): Int =
            if (dead) ERROR_DEAD_OBJECT else fake.write(buffer, offset, size)
    }

    private val now = AtomicLong(1_000_000_000L)
    private val nowUs: Long get() = now.get() / 1000

    private val timeFilter = SendspinTimeFilter().apply {
        addMeasurement(0L, 1_000L, 1L)
        addMeasurement(0L, 1_000L, 2L)
    }

    /** Every track asked for, and when. */
    private val sinks = mutableListOf<FailingSink>()
    private val attemptsAtUs = mutableListOf<Long>()
    private var refuse = false
    private var onCreate: () -> Unit = {}

    private val player = SyncAudioPlayer(
        timeFilter = timeFilter,
        sampleRate = 48_000,
        channels = 2,
        bitDepth = 16,
        nowNs = { now.get() },
        sinkFactory = { _, _, _, _ ->
            attemptsAtUs += nowUs
            check(!refuse) { "Cannot create AudioTrack" }
            onCreate()
            FailingSink().also { sinks += it }
        },
    ).apply {
        initialize()
        // start() needs a Looper; the test runs the loop itself.
        field<AtomicBoolean>("isPlaying").set(true)
    }

    private val stepMethod = SyncAudioPlayer::class.java.getDeclaredMethod("playbackLoopStep")
        .apply { isAccessible = true }

    /** Run the loop for [ms], one iteration every 10 ms. */
    private fun run(ms: Long) = repeat((ms / 10).toInt()) {
        now.addAndGet(10_000_000L)
        stepMethod.invoke(player)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> SyncAudioPlayer.field(name: String): T =
        SyncAudioPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    private fun queue(fromUs: Long, chunks: Int) = repeat(chunks) {
        player.queueChunk(fromUs + it * CHUNK_US, ByteArray(CHUNK_FRAMES * 4) { 1 })
    }

    /** Bytes of queued audio, as against silence, written to this track. */
    private fun FailingSink.audioBytes() =
        fake.writes.filter { it.snapshotFirstBytes[0] == 1.toByte() }.sumOf { it.size }

    @Test
    fun `a track that fails is released and playback goes on with a new one`() {
        queue(nowUs + 500_000, chunks = 200)
        run(1_000)
        assertTrue("playing before the failure", sinks[0].audioBytes() > 0)

        sinks[0].dead = true
        run(2_000)

        assertEquals("one replacement", 2, sinks.size)
        assertEquals(1, sinks[0].fake.releaseCallCount.get())
        assertTrue(sinks[1].fake.playCallCount.get() > 0)
        assertTrue("the queued audio plays on the new track", sinks[1].audioBytes() > 0)
    }

    @Test
    fun `an idle track that fails is replaced as well`() {
        run(100)
        sinks[0].dead = true
        run(100)

        assertEquals(2, sinks.size)
        assertTrue(sinks[1].fake.totalBytesWritten.get() > 0)
    }

    @Test
    fun `while no new track can be had it is tried again once a second and the queue is kept`() {
        queue(nowUs + 10_000_000, chunks = 100)
        run(100)
        val queued = player.field<AtomicLong>("totalQueuedSamples").get()
        attemptsAtUs.clear()

        sinks[0].dead = true
        refuse = true
        run(5_000)

        assertEquals(5, attemptsAtUs.size)
        assertTrue(attemptsAtUs.zipWithNext().all { (a, b) -> b - a >= 1_000_000L })
        assertEquals(queued, player.field<AtomicLong>("totalQueuedSamples").get())

        refuse = false
        run(1_100)

        assertEquals(2, sinks.size)
        assertTrue(sinks[1].fake.totalBytesWritten.get() > 0)
    }

    @Test
    fun `the new track is muted as the old one was, a change meanwhile included`() {
        player.setVolume(0.5f)
        run(100)
        sinks[0].dead = true
        onCreate = { player.setMuted(SyncAudioPlayer.MuteReason.PLAYER, true) }
        run(100)

        assertEquals(0f, sinks[1].fake.volume)
        player.setMuted(SyncAudioPlayer.MuteReason.PLAYER, false)
        assertEquals(0.5f, sinks[1].fake.volume)
    }

    @Test
    fun `a track created while the player is released is released too`() {
        run(100)
        sinks[0].dead = true
        onCreate = { player.release() }
        run(100)

        assertEquals(listOf(1, 1), sinks.map { it.fake.releaseCallCount.get() })
    }

    private companion object {
        const val ERROR_DEAD_OBJECT = -6
        const val CHUNK_FRAMES = 960
        const val CHUNK_US = 20_000L
    }
}
