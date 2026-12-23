package dev.rufinwear.relay

import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.Wire
import org.junit.Assert.assertEquals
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
}
