package dev.rufinwear.relay

import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Wire
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WireTest {
    @Test fun `a full page of long rows fits one message`() {
        val uri = "rufin:source/track/" + "x".repeat(180)
        val rows = List(60) { Row("t$it:$uri", "T".repeat(80), "A".repeat(80), "u:$uri", play = Playable.Page(Node.Playlist(5), anchor = uri), uri = uri) }
        val bytes = Wire.encode(Reply.Page(rows, true))
        assertTrue("${bytes.size}", bytes.size < Wire.MAX_REPLY)
        assertEquals(rows, (Wire.reply(bytes) as Reply.Page).rows)
    }

    @Test fun `a long list is packed, and reads as the plain one does`() {
        val page = Reply.Page(List(50) { Row("t$it", "Song $it", "The same artist", "u:rufin:source/track/$it") }, true)
        val packed = Wire.pack(page)
        assertTrue("${packed.size}", packed.size < Wire.encode(page).size / 4)
        assertEquals(page, Wire.reply(packed))
        assertEquals(page, Wire.reply(Wire.encode(page)))
    }

    @Test fun `what is short or a picture is sent as it is`() {
        assertArrayEquals(Wire.encode(Reply.Done), Wire.pack(Reply.Done))
        val picture = Reply.Image(ByteArray(5_000))
        assertArrayEquals(Wire.encode(picture), Wire.pack(picture))
    }

    @Test fun `a packed reply that broke on its way is told as one that can't be read`() {
        val packed = Wire.pack(Reply.Page(List(50) { Row("t$it", "Song $it") }, true))
        assertThrows(SerializationException::class.java) { Wire.reply(packed.copyOf(packed.size / 2)) }
    }
}
