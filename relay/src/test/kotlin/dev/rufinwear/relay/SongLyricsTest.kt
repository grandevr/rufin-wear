package dev.rufinwear.relay

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Test

/** The words of songs that are plain files, and Plex's form of them. */
class SongLyricsTest {
    private fun file(name: String) = javaClass.getResourceAsStream("/lyrics/$name")!!.readBytes()

    @Test fun `lyrics are read from the tags of every common kind of file`() {
        for (kind in listOf("flac", "mp3", "m4a", "ogg", "opus"))
            assertEquals(kind, listOf(1000L to "Jedna", 2500L to "Dvě"), lrc(tagLyrics(ByteArrayInputStream(file("song.$kind"))).orEmpty()).map { it.startMs to it.text })
    }

    @Test fun `files without lyrics or broken off have none`() {
        assertEquals(null, tagLyrics(ByteArrayInputStream(file("bare.flac"))))
        assertEquals(null, tagLyrics(ByteArrayInputStream("RIFF____WAVEfmt ".toByteArray())))
        for (kind in listOf("flac", "mp3", "m4a", "ogg", "opus")) file("song.$kind").let { whole ->
            for (size in 0..minOf(whole.size, 600) step 7) tagLyrics(ByteArrayInputStream(whole, 0, size))
        }
    }

    @Test fun `Plex's lyrics keep their times`() {
        val lines = plexLyrics("""<?xml version="1.0"?><MediaContainer><Lyrics timed="1"><Line><Span startOffset="250" text="Hello "/><Span text="w&amp;rld"/></Line><Line startOffset="700" text="Next"/></Lyrics></MediaContainer>""")
        assertEquals(listOf(250L to "Hello w&rld", 700L to "Next"), lines?.map { it.startMs to it.text })
        assertEquals(null, plexLyrics("not xml"))
    }
}
