package dev.rufinwear.relay

import dev.rufinwear.protocol.Command
import dev.rufinwear.protocol.LyricsState
import dev.rufinwear.protocol.Mode
import dev.rufinwear.protocol.Node
import dev.rufinwear.protocol.Peer
import dev.rufinwear.protocol.Playable
import dev.rufinwear.protocol.Playback
import dev.rufinwear.protocol.Problem
import dev.rufinwear.protocol.Repeat
import dev.rufinwear.protocol.Reply
import dev.rufinwear.protocol.Request
import dev.rufinwear.protocol.Row
import dev.rufinwear.protocol.State
import dev.rufinwear.protocol.Status
import dev.rufinwear.protocol.Wire
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Drives a running Rufin that has some albums, and another one paired to it over Rufin Connect. It changes what
 * they play. Set RUFIN_LIVE_URL and RUFIN_LIVE_TOKEN, and RUFIN_LIVE_PEER_URL and RUFIN_LIVE_PEER_TOKEN.
 */
class LiveRelayTest {
    private class Store(override val address: String, override var signIn: SignIn?) : SignInStore
    private object Headless : Host {
        override val volume: PhoneVolume? = null
        override val rufinInstalled = true
        override fun wake() = Unit
        override fun release() = Unit
        override fun shrink(image: ByteArray, size: Int): ByteArray? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var relay: Relay
    private lateinit var client: RufinClient
    private val url = System.getenv("RUFIN_LIVE_URL")

    private fun connect(prefix: String) =
        RufinClient(Store(System.getenv("${prefix}_URL").orEmpty(), SignIn.Token(System.getenv("${prefix}_TOKEN").orEmpty())))

    @Before fun open() {
        assumeTrue("RUFIN_LIVE_URL is not set", url != null)
        client = connect("RUFIN_LIVE")
        relay = Relay(client, Headless, scope)
    }

    @After fun close() { if (url != null) relay.close(); scope.cancel() }

    /** As the watch gets it: through the wire format, and within what one message holds. */
    private suspend fun ask(request: Request): Reply {
        val bytes = Wire.encode(relay.handle(Wire.request(Wire.encode(request))))
        assertTrue("${bytes.size} bytes", bytes.size <= Wire.MAX_REPLY + 100)
        return Wire.reply(bytes)
    }

    private suspend fun state() = (ask(Request.Watch()) as Reply.Current).state
    private suspend fun rows(node: Node, query: String = "") = (ask(Request.Browse(node, query = query)) as Reply.Page).rows
    private suspend fun done(request: Request) = assertEquals(Reply.Done, ask(request))

    /** Long-polls, as the watch does, until the state is as expected. */
    private suspend fun until(what: String, expected: (State) -> Boolean): State {
        var last = state()
        try {
            withTimeout(12.seconds) { while (!expected(last)) last = (ask(Request.Watch(last.revision, 2_000)) as Reply.Current).state }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError("$what: $last") }
        return last
    }
    private suspend fun untilPlaying(what: String, expected: (Playback) -> Boolean) = until(what) { expected(it.playback) }.playback

    /** Auto DJ would lengthen every short queue. */
    private fun live(test: suspend () -> Unit) = runBlocking { relay.handle(Request.Do(Command.AutoDj(false))); test() }

    @Test fun `an album plays from its page and answers the transport`() = live {
        val album = rows(Node.Albums).first { it.title == "Harbour Lights" }
        done(Request.Play(Playable.Page(album.open!!)))
        done(Request.Do(Command.Shuffle(false)))
        val tracks = rows(album.open!!)
        assertEquals(listOf("Slow Tide", "Lantern Row", "Salt & Copper", "Night Ferry"), tracks.map(Row::title))
        done(Request.Play(tracks[1].play!!))
        val playing = untilPlaying("the second track plays") { it.title == "Lantern Row" && it.status == Status.Playing }
        assertEquals(1, playing.queuePosition)
        assertEquals(180_000, playing.durationMs)
        done(Request.Do(Command.PlayPause)); untilPlaying("paused") { it.status == Status.Paused }
        done(Request.Do(Command.PlayPause)); untilPlaying("playing") { it.status == Status.Playing }
        done(Request.Do(Command.Next)); untilPlaying("next") { it.title == "Salt & Copper" }
        done(Request.Do(Command.SeekBy(30_000))); untilPlaying("seeked") { it.positionMs in 29_000..40_000 }
        done(Request.Do(Command.SetRepeat(Repeat.All))); untilPlaying("repeat") { it.repeat == Repeat.All }
        done(Request.Do(Command.SetRepeat(Repeat.Off))); untilPlaying("repeat off") { it.repeat == Repeat.Off }
        done(Request.Do(Command.Volume(0.35f))); untilPlaying("volume") { it.volume == 0.35f }
        done(Request.Do(Command.Sleep(15))); untilPlaying("sleep timer") { it.sleeping }
        done(Request.Do(Command.Sleep(0))); untilPlaying("no sleep timer") { !it.sleeping }
        val on = !state().playback.favorite
        done(Request.Do(Command.Favorite(playing.uri!!.replace("02.flac", "03.flac"), on))); untilPlaying("favorite") { it.favorite == on }
    }

    @Test fun `the position moves on without a new revision`() = live {
        done(Request.Play(Playable.Page(Node.Songs)))
        val before = until("plays") { it.playback.status == Status.Playing && it.playback.positionMs > 500 }
        delay(3_000)
        val after = state()
        assertEquals(before.revision, after.revision)
        assertTrue("${before.playback.positionMs} to ${after.playback.positionMs}", after.playback.positionMs - before.playback.positionMs in 2_500..4_500)
    }

    @Test fun `every page of the library lists, opens and plays`() = live {
        for (node in listOf(Node.Playlists(), Node.SmartPlaylists(), Node.Albums, Node.Artists, Node.Songs, Node.Genres, Node.Home, Node.Radio)) {
            val rows = rows(node)
            assertTrue("$node is empty", rows.isNotEmpty())
            assertEquals("$node repeats a key", rows.size, rows.map(Row::key).toSet().size)
            assertTrue("$node has a row without a title", rows.all { it.title.isNotEmpty() })
        }
        val playlist = rows(Node.Playlists()).first()
        val entries = rows(playlist.open!!)
        done(Request.Play(entries[1].play!!)); untilPlaying("the playlist's second entry") { it.title == entries[1].title && it.queueTotal == entries.size }
        val artist = rows(Node.Artists).first { it.title == "Ondřej Malý" }
        assertEquals(listOf("Zimní zahrada"), rows(artist.open!!).map(Row::title))
        done(Request.Play(artist.play!!)); untilPlaying("the artist plays") { it.artist == "Ondřej Malý" && it.queueTotal == 3 }
        val genre = rows(Node.Genres).first()
        assertEquals(10, rows(genre.open!!).size)
        done(Request.Play(genre.play!!)); untilPlaying("the genre plays") { it.queueTotal == 10 }
        val mix = rows(Node.Home).first { it.play is Playable.Mix }
        done(Request.Play(mix.play!!)); untilPlaying("the mix plays") { it.status == Status.Playing }
    }

    @Test fun `a long list comes in pages and narrows by a filter`() = live {
        val first = ask(Request.Browse(Node.Songs, 0, 4)) as Reply.Page
        val last = ask(Request.Browse(Node.Songs, 8, 4)) as Reply.Page
        assertTrue(first.more); assertEquals(4, first.rows.size)
        assertEquals(false, last.more); assertEquals(2, last.rows.size)
        val filtered = rows(Node.Songs, "row")
        assertEquals(listOf("Lantern Row"), filtered.map(Row::title))
        done(Request.Play(filtered.single().play!!)); untilPlaying("the filtered song") { it.title == "Lantern Row" }
    }

    @Test fun `search finds, and a song can be queued next and jumped to`() = live {
        val album = rows(Node.Albums).first { it.title == "Rooms Without Doors" }
        done(Request.Do(Command.Shuffle(false)))
        done(Request.Play(album.play!!)); untilPlaying("the album") { it.title == "Hallway" && it.queueTotal == 3 }
        val found = rows(Node.Search, "tide")
        val song = found.first { it.title == "Slow Tide" }
        done(Request.Play(Playable.Track(song.uri!!), Mode.Next)); untilPlaying("queued") { it.queueTotal == 4 && it.title == "Hallway" }
        val queue = ask(Request.Queue()) as Reply.QueueRows
        assertEquals("Slow Tide", queue.rows[queue.current!! + 1 - queue.first].title)
        done(Request.Do(Command.Jump(3))); untilPlaying("jumped") { it.queuePosition == 3 }
        assertTrue(rows(Node.Search, "zimn").any { it.open is Node.Album })
    }

    @Test fun `songs in the queue are taken out and moved, only where the watch saw them`() = live {
        done(Request.Do(Command.Shuffle(false)))
        done(Request.Play(rows(Node.Albums).first { it.title == "Harbour Lights" }.play!!)); untilPlaying("the album") { it.title == "Slow Tide" && it.queueTotal == 4 }
        suspend fun queue() = (ask(Request.Queue()) as Reply.QueueRows).rows
        suspend fun titles() = queue().map(Row::title)
        // An earlier queue may look the same from the player: four songs, on this one.
        withTimeout(10_000) { while (titles() != listOf("Slow Tide", "Lantern Row", "Salt & Copper", "Night Ferry")) delay(100) }
        val uris = queue().associate { it.title to it.uri!! }
        // One right after another, each by what the one before left.
        done(Request.Do(Command.QueueMove(3, uris["Night Ferry"]!!, 2)))
        done(Request.Do(Command.QueueMove(2, uris["Night Ferry"]!!, 1)))
        assertEquals(listOf("Slow Tide", "Night Ferry", "Lantern Row", "Salt & Copper"), titles())
        done(Request.Do(Command.QueueMove(1, uris["Night Ferry"]!!, 3)))
        assertEquals(listOf("Slow Tide", "Lantern Row", "Night Ferry", "Salt & Copper"), titles())
        done(Request.Do(Command.QueueMove(1, uris["Lantern Row"]!!, null)))
        assertEquals(listOf("Slow Tide", "Night Ferry", "Salt & Copper", "Lantern Row"), titles())
        done(Request.Do(Command.QueueRemove(1, uris["Night Ferry"]!!)))
        assertEquals(listOf("Slow Tide", "Salt & Copper", "Lantern Row"), titles())
        assertTrue("another song is there now", ask(Request.Do(Command.QueueRemove(1, uris["Night Ferry"]!!))) is Reply.Failed)
        assertEquals(3, titles().size)
        untilPlaying("the same song plays on") { it.title == "Slow Tide" && it.status == Status.Playing && it.queuePosition == 0 && it.queueTotal == 3 }
        done(Request.Do(Command.Shuffle(true))); untilPlaying("shuffled") { it.shuffle }
        val mixed = queue(); val at = state().playback.queuePosition!!
        val moved = mixed.indices.last { it != at }
        done(Request.Do(Command.QueueRemove(moved, mixed[moved].uri!!)))
        assertEquals(mixed.map(Row::title) - mixed[moved].title, titles())
        done(Request.Do(Command.Shuffle(false)))
    }

    @Test fun `a song is added to a playlist once`() = live {
        val name = "Test ${System.nanoTime()}"
        client.post("/api/playlists", buildJsonObject { put("name", name); put("source", null as String?); put("uris", kotlinx.serialization.json.JsonArray(emptyList())) })
        val song = rows(Node.Search, "tide").first { it.title == "Slow Tide" }.uri!!
        val lists = rows(Node.AddTo(song))
        val list = lists.first { it.title == name }.open as Node.Playlist
        assertEquals(listOf(name), rows(Node.AddTo(song), name).map(Row::title))
        assertEquals(Reply.Added(1), ask(Request.AddToPlaylist(list.id, song)))
        assertEquals(Reply.Added(0), ask(Request.AddToPlaylist(list.id, song)))
        assertEquals(listOf("Slow Tide"), rows(list).map(Row::title))
    }

    @Test fun `what was played last comes from Rufin`() = live {
        // Rufin counts a song once half of it was heard, too long to wait for here.
        val played = client.get("/api/history", "limit" to 1).list("tracks").firstOrNull()?.text("title")
        assumeTrue("This Rufin has not played a song for long enough yet", played != null)
        assertEquals(played, rows(Node.Recent).first().title)
        val recent = ask(Request.Browse(Node.Recent, limit = 3)) as Reply.Page
        assertTrue(recent.rows.size in 1..3); assertTrue(recent.rows.all { it.play != null && it.art != null })
    }

    @Test fun `covers come and a missing one is empty`() = live {
        val art = ask(Request.Art(rows(Node.Albums).first().art!!, 200)) as Reply.Image
        assertTrue(art.bytes.size > 1_000)
        assertEquals(0, (ask(Request.Art("u:file:///nothing.flac", 100)) as Reply.Image).bytes.size)
    }

    @Test fun `another device is controlled over Rufin Connect and its queue continues here`() = live {
        assumeTrue(System.getenv("RUFIN_LIVE_PEER_URL") != null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val other = Relay(connect("RUFIN_LIVE_PEER"), Headless, scope)
        suspend fun there() = (other.handle(Request.Watch()) as Reply.Current).state.playback
        suspend fun untilThere(what: String, expected: (Playback) -> Boolean) = withTimeout(10.seconds) {
            while (!expected(there())) delay(100)
        }.also { println("$what there") }
        val album = (other.handle(Request.Browse(Node.Albums)) as Reply.Page).rows.first { it.title == "Rooms Without Doors" }
        other.handle(Request.Do(Command.Shuffle(false)))
        assertEquals(Reply.Done, other.handle(Request.Play(album.play!!)))
        fun State.peer(): Peer = peers.single()
        until("they found each other") { it.peers.any(Peer::reachable) }
        val peer = until("the watch sees it play") { it.peer().playing && it.peer().title == "Hallway" && it.peer().artist.isNotEmpty() }.peer()
        assertTrue(peer.reachable); assertEquals("Desktop", peer.name); assertEquals("The Paper Kites Club", peer.artist)
        done(Request.Do(Command.PlayPause, peer.id)); untilThere("paused") { it.status == Status.Paused }
        until("the watch sees the pause") { !it.peer().playing }
        done(Request.Do(Command.PlayPause, peer.id)); untilThere("playing") { it.status == Status.Playing }
        done(Request.Do(Command.Next, peer.id)); untilThere("next") { it.title.startsWith("A Very Long") }
        done(Request.Do(Command.Volume(0.25f), peer.id)); untilThere("volume") { it.volume == 0.25f }
        done(Request.Do(Command.Shuffle(true), peer.id)); untilThere("shuffle") { it.shuffle }
        done(Request.Do(Command.Shuffle(false), peer.id)); untilThere("shuffle off") { !it.shuffle }
        // The phone has to be quiet for this.
        if (state().playback.status == Status.Playing) {
            assertTrue(ask(Request.Do(Command.SeekBy(20_000), peer.id)) is Reply.Failed)
            assertEquals(Status.Playing, there().status)
            done(Request.Do(Command.PlayPause)); untilPlaying("the phone is quiet") { it.status == Status.Paused }
        }
        for ((ms, times) in listOf(20_000L to 3, -20_000L to 1)) repeat(times) {
            val from = there().positionMs
            done(Request.Do(Command.SeekBy(ms), peer.id))
            untilThere("moved by $ms") { it.status == Status.Playing && it.positionMs - from in ms - 1_500..ms + 3_000 }
            assertTrue("the watch doesn't see the short pause", state().peer().playing)
        }
        repeat(8) { delay(500); assertTrue("the watch still sees it play", state().peer().playing) }
        val twice = there().positionMs
        repeat(2) { done(Request.Do(Command.SeekBy(20_000), peer.id)) }
        untilThere("moved twice in a row") { it.status == Status.Playing && it.positionMs - twice in 37_000..45_000 }
        done(Request.Do(Command.SeekBy(-600_000), peer.id)); untilThere("the start") { it.status == Status.Playing && it.positionMs < 3_000 }
        done(Request.Do(Command.PlayPause, peer.id)); untilThere("paused again") { it.status == Status.Paused }
        until("the watch sees that it paused again") { !it.peer().playing }
        val paused = there().positionMs
        done(Request.Do(Command.SeekBy(20_000), peer.id)); untilThere("moved while paused") { it.status == Status.Paused && it.positionMs - paused in 18_500..23_000 }
        done(Request.Do(Command.PlayPause, peer.id)); untilThere("plays on") { it.status == Status.Playing }
        done(Request.ContinueHere(peer.id))
        untilPlaying("its queue plays here") { it.title.startsWith("A Very Long") && it.status == Status.Playing && it.queueTotal == 3 }
        untilThere("it paused") { it.status == Status.Paused }
        other.close(); scope.cancel()
    }

    @Test fun `lyrics come with the times of their lines and words`() = live {
        val tracks = rows(rows(Node.Albums).first { it.title == "Harbour Lights" }.open!!)
        suspend fun lyrics(title: String): Reply.Lyrics {
            done(Request.Play(tracks.first { it.title == title }.play!!)); val playing = untilPlaying(title) { it.title == title }
            withTimeout(15.seconds) { while (true) { val read = ask(Request.Lyrics()) as Reply.Lyrics; if (read.state != LyricsState.Loading && read.uri == playing.uri) return@withTimeout read; delay(200) } }
            return ask(Request.Lyrics()) as Reply.Lyrics
        }
        val lines = lyrics("Slow Tide").lines
        assertEquals("Line 1 of the slow tide" to 5_000L, lines.first().run { text to startMs }); assertEquals(34, lines.count { it.text.isNotEmpty() })
        client.post("/api/preferences", buildJsonObject { put("operation", "set"); put("path", "/karaoke_mode"); put("value", true) })
        val words = lyrics("Lantern Row").lines.first()
        assertEquals("Walk down Lantern Row", words.text); assertEquals(listOf(2_000L, 3_000L, 4_000L, 5_000L), words.words.map { it.startMs })
        assertEquals("Walk down Lantern Row", words.words.joinToString("") { it.text }.trim())
        assertEquals(listOf("Salt and copper", "no times here"), lyrics("Salt & Copper").lines.map { it.text }.filter { it.isNotEmpty() })
        assertEquals(LyricsState.None, lyrics("Night Ferry").state)
    }

    @Test fun `an album plays on another device when asked, and plain picks stay as they were`() = live {
        assumeTrue("This Rufin offers no outputs", state().outputs)
        val outputs = (ask(Request.Outputs) as Reply.Outputs).outputs
        val here = outputs.first { it.kind == "local" }; done(Request.SetOutput(here))
        val album = rows(Node.Albums).first { it.title == "Rooms Without Doors" }.play!!
        done(Request.Play(album)); untilPlaying("it plays here") { it.castingTo == null && it.title == "Hallway" && it.status == Status.Playing }
        val other = rows(Node.Albums).first { it.title == "Harbour Lights" }.play!!
        done(Request.PlayOn(other, outputs.first { it.name == "Desktop" }))
        try {
            untilPlaying("it plays there") { it.castingTo == "Desktop" && it.title == "Slow Tide" && it.status == Status.Playing }
            assertEquals(LyricsState.Found, (ask(Request.Lyrics()) as Reply.Lyrics).state)
            done(Request.PlayOn(album, here)); untilPlaying("and here again") { it.castingTo == null && it.title == "Hallway" && it.status == Status.Playing }
        } finally { done(Request.SetOutput(here)) }
    }

    /** Rufin 0.22.0 has no outputs to choose from. */
    @Test fun `the phone's music moves to another device and back`() = live {
        assumeTrue("This Rufin offers no outputs", state().outputs)
        assertEquals(Reply.Done, ask(Request.Play(rows(Node.Albums).first { it.title == "Rooms Without Doors" }.play!!)))
        untilPlaying("it plays") { it.title == "Hallway" && it.status == Status.Playing }
        suspend fun outputs() = (ask(Request.Outputs) as Reply.Outputs).outputs
        val here = outputs().single { it.selected }
        val desktop = outputs().first { it.name == "Desktop" }
        done(Request.SetOutput(desktop))
        try {
            untilPlaying("it plays there") { it.castingTo == "Desktop" && it.status == Status.Playing }
            assertEquals("Desktop", outputs().single { it.selected }.name)
            done(Request.Do(Command.PlayPause)); untilPlaying("paused there") { it.status == Status.Paused }
            done(Request.Do(Command.PlayPause)); untilPlaying("playing there") { it.status == Status.Playing }
        } finally { done(Request.SetOutput(here)) }
        untilPlaying("it is back") { it.castingTo == null }
    }

    @Test fun `the phone takes over what another device plays, which keeps the sound`() = live {
        assumeTrue("This Rufin offers no outputs", state().outputs)
        val here = (ask(Request.Outputs) as Reply.Outputs).outputs.first { it.kind == "local" }
        done(Request.SetOutput(here))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val other = Relay(connect("RUFIN_LIVE_PEER"), Headless, scope)
        suspend fun there() = (other.handle(Request.Watch()) as Reply.Current).state.playback
        val album = (other.handle(Request.Browse(Node.Albums)) as Reply.Page).rows.first { it.title == "Rooms Without Doors" }
        other.handle(Request.Do(Command.AutoDj(false)))
        assertEquals(Reply.Done, other.handle(Request.Play(album.play!!)))
        withTimeout(10.seconds) { while (there().let { it.title != "Hallway" || it.status != Status.Playing || it.positionMs < 300 }) delay(50) }
        other.handle(Request.Do(Command.SeekBy(40_000)))
        withTimeout(10.seconds) { while (there().positionMs < 38_000) delay(50) }
        for (playing in listOf(true, false)) {
            if (!playing) other.handle(Request.Do(Command.PlayPause))
            val peer = until("the watch sees it") { it.peers.any { p -> p.reachable && p.playing == playing && p.title == "Hallway" } }.peers.single()
            try {
                done(Request.TakeOver(peer.id))
                val taken = untilPlaying("the phone has it") { it.castingTo == "Desktop" && it.title == "Hallway" && it.queueTotal == 3 && (it.status == Status.Playing) == playing }
                assertTrue("at its place: ${taken.positionMs}", taken.positionMs in 38_000..60_000)
                assertEquals(playing, there().status == Status.Playing)
                val from = state().playback.positionMs
                done(Request.Do(Command.SeekBy(20_000)))
                untilPlaying("it seeks") { it.positionMs - from in 18_000..24_000 }
                withTimeout(10.seconds) { while (there().positionMs - from !in 16_000..26_000) delay(100) }
                if (playing) done(Request.Do(Command.SeekBy(-20_000)))
            } finally { done(Request.SetOutput(here)) }
            untilPlaying("the phone is itself again") { it.castingTo == null }
            if (state().playback.status == Status.Playing) done(Request.Do(Command.PlayPause))
            withTimeout(10.seconds) { while (there().status == Status.Playing) delay(100) }
            if (playing) { other.handle(Request.Do(Command.PlayPause)); withTimeout(10.seconds) { while (there().status != Status.Playing) delay(100) } }
        }
        other.close(); scope.cancel()
    }

    @Test fun `quick connect signs in once its code is approved, and a removed session is told`() = live {
        val store = Store(url, null)
        val guest = RufinClient(store)
        val waiting = guest.quickConnect() as Approval.Waiting
        assertEquals(6, waiting.code.length)
        assertEquals(waiting.code, (guest.quickConnect() as Approval.Waiting).code)
        val shown = client.get("/api/controller/quick-connect/${waiting.code}")
        assertEquals("RufinWear", shown.text("name"))
        client.post("/api/controller/quick-connect/${waiting.code}", buildJsonObject { })
        assertEquals(Approval.Approved, guest.quickConnect())
        val approved = Relay(guest, Headless, scope)
        assertTrue(approved.handle(Request.Watch()) is Reply.Current)
        assertEquals(Reply.Done, approved.handle(Request.Do(Command.Shuffle(false))))
        approved.close()
        store.signIn = SignIn.Session("rufin-session-1717=gone", "gone")
        assertEquals(Reply.Failed(Problem.NotApproved), Relay(guest, Headless, scope).handle(Request.Browse(Node.Albums)))
    }

    @Test fun `a Rufin that is not there is told as such`() = live {
        val nowhere = Relay(RufinClient(Store("http://127.0.0.1:9", SignIn.Token("x"))), Headless, scope)
        assertEquals(Problem.NotRunning, (nowhere.handle(Request.Watch()) as Reply.Failed).problem)
        assertNotEquals(Reply.Done, nowhere.handle(Request.Do(Command.Next)))
    }
}
