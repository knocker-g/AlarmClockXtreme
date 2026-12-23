package com.sysadmindoc.alarmclock.service

import android.content.ContentResolver
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

internal interface AlarmPlaybackPlayer {
    fun setVolume(left: Float, right: Float)
    fun durationMs(): Long
    fun seekTo(positionMs: Long)
    fun stopAndRelease()
    fun isReleased(): Boolean = false
}

internal fun randomRingtoneStartOffsetMs(durationMs: Long, randomUnit: Double): Long {
    if (durationMs < 30_000L) return 0L
    val latestStart = (durationMs - 15_000L).coerceAtLeast(0L)
    return (latestStart * randomUnit.coerceIn(0.0, 1.0)).toLong()
}

internal fun alarmPlaybackGain(
    callMuted: Boolean,
    challengeDuckingActive: Boolean,
    challengeDuckPercent: Int,
    rampGain: Float,
    alarmVolume: Int
): Float {
    if (callMuted) return 0f
    val duckGain = if (challengeDuckingActive) {
        challengeDuckPercent.coerceIn(10, 80) / 100f
    } else 1f
    val baseGain = (rampGain.coerceIn(0f, 1f) * duckGain).coerceIn(0f, 1f)
    return baseGain * (alarmVolume.coerceIn(0, 100) / 100f)
}

/**
 * True unless the user chose "None" as the system alarm sound. The first media scan registers the default
 * sound (alarm_alert_set = "1"), so an empty value before that means it does not exist yet.
 */
internal fun isBuiltInAlarmToneAllowed(resolver: ContentResolver): Boolean =
    !Settings.System.getString(resolver, Settings.System.ALARM_ALERT).isNullOrEmpty() ||
        Settings.System.getString(resolver, "alarm_alert_set") != "1"

/** release() can block for up to three seconds waiting for the audio thread; the sound itself stops at once. */
internal fun releaseToneAsync(tone: ToneGenerator) {
    Thread({ runCatching { tone.release() } }, "alarm-tone-release").start()
}

private object PlaybackMainThread {
    private val handler = Handler(Looper.getMainLooper())

    fun run(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            handler.post(block)
        }
    }

    fun runBlocking(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }

        val result = AtomicReference<Result<Unit>>()
        val latch = CountDownLatch(1)
        handler.post {
            result.set(runCatching(block))
            latch.countDown()
        }
        latch.await()
        result.get().getOrThrow()
    }

    fun <T> callBlocking(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }

        val result = AtomicReference<Result<T>>()
        val latch = CountDownLatch(1)
        handler.post {
            result.set(runCatching(block))
            latch.countDown()
        }
        latch.await()
        return result.get().getOrThrow()
    }
}

internal fun <T> callOnPlaybackMainThread(block: () -> T): T {
    return PlaybackMainThread.callBlocking(block)
}

internal class MediaPlayerAlarmPlaybackPlayer(
    private val player: MediaPlayer
) : AlarmPlaybackPlayer {
    private val released = AtomicBoolean(false)

    override fun setVolume(left: Float, right: Float) {
        if (released.get()) return
        player.setVolume(left, right)
    }

    override fun durationMs(): Long {
        if (released.get()) return 0L
        return runCatching { player.duration.toLong() }.getOrDefault(0L)
    }

    override fun seekTo(positionMs: Long) {
        if (released.get()) return
        player.seekTo(positionMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
    }

    override fun stopAndRelease() {
        if (released.compareAndSet(false, true)) {
            try {
                if (player.isPlaying) {
                    player.stop()
                }
            } catch (_: Exception) {
                // Some platform players throw when queried after an async error.
            } finally {
                try {
                    player.release()
                } catch (_: Exception) {}
            }
        }
    }

    override fun isReleased(): Boolean = released.get()
}

/** Last resort when no alarm sound can be opened: a synthesized tone that needs no file or provider. */
internal class ToneAlarmPlaybackPlayer(
    private val toneFactory: (volumePercent: Int) -> ToneGenerator = { ToneGenerator(AudioManager.STREAM_ALARM, it) }
) : AlarmPlaybackPlayer {
    private var tone: ToneGenerator? = null
    private var volumePercent = 0
    private var released = false

    /** A ToneGenerator has a fixed volume, so a new gain replaces it. Zero gain is silence. */
    @Synchronized
    override fun setVolume(left: Float, right: Float) {
        val percent = (maxOf(left, right).coerceIn(0f, 1f) * ToneGenerator.MAX_VOLUME).roundToInt()
        if (released || percent == volumePercent) return
        tone?.let(::releaseToneAsync)
        tone = null
        volumePercent = percent
        if (percent > 0) {
            tone = toneFactory(percent).also { check(it.startTone(ToneGenerator.TONE_SUP_BUSY)) { "Tone did not start" } }
        }
    }

    override fun durationMs(): Long = 0L

    override fun seekTo(positionMs: Long) = Unit

    @Synchronized
    override fun stopAndRelease() {
        released = true
        tone?.let(::releaseToneAsync)
        tone = null
    }

    @Synchronized
    override fun isReleased(): Boolean = released
}

internal class Media3AlarmPlaybackPlayer(
    private val player: ExoPlayer
) : AlarmPlaybackPlayer {
    private val released = AtomicBoolean(false)

    override fun setVolume(left: Float, right: Float) {
        if (released.get()) return
        PlaybackMainThread.run {
            player.volume = minOf(left, right).coerceIn(0f, 1f)
        }
    }

    override fun durationMs(): Long {
        if (released.get()) return 0L
        return callOnPlaybackMainThread { runCatching { player.duration.coerceAtLeast(0L) }.getOrDefault(0L) }
    }

    override fun seekTo(positionMs: Long) {
        if (released.get()) return
        PlaybackMainThread.run {
            player.seekTo(positionMs.coerceAtLeast(0L))
        }
    }

    override fun stopAndRelease() {
        if (released.compareAndSet(false, true)) {
            PlaybackMainThread.runBlocking {
                try {
                    player.stop()
                } catch (_: Exception) {
                } finally {
                    try {
                        player.release()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    override fun isReleased(): Boolean = released.get()
}
