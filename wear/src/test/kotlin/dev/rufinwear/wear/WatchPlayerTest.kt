package dev.rufinwear.wear

import android.app.AlarmManager
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.flac.FlacExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ogg.OggExtractor
import androidx.media3.session.MediaSessionService
import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.protocol.Status
import java.io.File
import java.io.FileInputStream
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The watch's own player with its service, playing songs whose files are gone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = App::class)
class WatchPlayerTest {
    private val app = RuntimeEnvironment.getApplication() as App
    private val service = Robolectric.buildService(PlaybackService::class.java)
    private val player by lazy { SessionPlayer(app, app.saved) }
    private val songs = listOf("one", "two", "three").map { SavedSong(it, "Song $it", "Ada Vale", bytes = 1) }

    @Before fun open() {
        val name = ComponentName(app, PlaybackService::class.java)
        val binder = service.create().get().onBind(Intent(MediaSessionService.SERVICE_INTERFACE).setComponent(name))
        shadowOf(app).setComponentNameAndServiceForBindService(name, binder)
    }
    @After fun close() { service.destroy() }

    private fun until(what: String, expected: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!expected()) {
            assertTrue("$what: ${player.playback.value}", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10)); Thread.sleep(5)
        }
    }
    private val now get() = player.playback.value?.playback

    @Test fun `songs that can't be played are passed over, and a repeated queue of them comes to rest`() {
        player.play(songs, 0, false)
        player.command(Command.SetRepeat(Repeat.All))
        until("it tried all three") { now?.queuePosition == 2 && now?.status == Status.Paused }
        repeat(50) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)); Thread.sleep(5) }
        assertEquals("it stays there", 2, now?.queuePosition)
        assertEquals(Status.Paused, now?.status)
    }

    @Test fun `every kind of song file has something that reads it`() {
        val songs = File("../relay/src/test/resources/lyrics")
        for ((name, reader) in mapOf("song.flac" to FlacExtractor::class, "song.ogg" to OggExtractor::class, "song.opus" to OggExtractor::class, "song.m4a" to Mp4Extractor::class))
            assertEquals(name, reader, songReaders().firstOrNull {
                val file = FileInputStream(File(songs, name))
                file.use { open -> it.sniff(DefaultExtractorInput({ to, at, size -> open.read(to, at, size) }, 0, File(songs, name).length())) }
            }?.underlyingImplementation?.let { it::class })
    }

    @Test fun `the sleep timer wakes the watch, and can be turned off`() {
        player.play(songs, 0, false)
        until("it has the songs") { now?.queueTotal == 3 }
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val before = SystemClock.elapsedRealtime()
        player.command(Command.Sleep(30))
        until("it is set") { now?.sleeping == true }
        val alarm = alarms.scheduledAlarms.single()
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
        assertTrue(alarm.triggerAtMs - before in 1_800_000..1_801_000)
        player.command(Command.Sleep(0))
        until("it is off") { now?.sleeping == false }
        assertTrue(alarms.scheduledAlarms.isEmpty())
        player.command(Command.Sleep(30))
        until("it is set again") { now?.sleeping == true }
        alarms.fireAlarm(alarms.scheduledAlarms.single())
        until("it went off") { now?.sleeping == false }
        assertFalse(now?.status == Status.Playing)
    }
}
