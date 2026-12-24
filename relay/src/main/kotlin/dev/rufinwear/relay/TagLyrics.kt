package dev.rufinwear.relay

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/** The lyrics in the tags of a song file: FLAC, MP3, MP4 or Ogg. Reads no further than the tags; null where there are none. */
internal fun tagLyrics(file: InputStream): String? = try {
    val input = DataInputStream(file.buffered())
    fun head(size: Int) = ByteArray(size).also(input::readFully)
    var start = head(4)
    var found: String? = null
    if (String(start, 0, 3, Charsets.ISO_8859_1) == "ID3") {
        input.pass(2)
        found = id3(start[3].toInt(), DataInputStream(ByteArrayInputStream(head(synchsafe(input.readInt()).coerceIn(0, LARGEST)))))
        // Some FLAC files have such a tag before their own.
        if (found == null) start = head(4)
    }
    found ?: when {
        String(start, Charsets.ISO_8859_1) == "fLaC" -> flac(input)
        String(start, Charsets.ISO_8859_1) == "OggS" -> ogg(input)
        else -> mp4(input, size = int(start) - 8L, type = String(head(4), Charsets.ISO_8859_1))
    }?.takeIf { it.isNotBlank() }
} catch (_: EOFException) { null } catch (_: IllegalArgumentException) { null } catch (_: IndexOutOfBoundsException) { null }

private const val LARGEST = 16_000_000

private fun int(bytes: ByteArray, at: Int = 0) = (bytes[at].toInt() and 255 shl 24) or (bytes[at + 1].toInt() and 255 shl 16) or (bytes[at + 2].toInt() and 255 shl 8) or (bytes[at + 3].toInt() and 255)
private fun synchsafe(value: Int) = (value and 0x7f) or (value shr 1 and 0x3f80) or (value shr 2 and 0x1fc000) or (value shr 3 and 0xfe00000)

private fun InputStream.pass(count: Long) {
    var left = count
    while (left > 0) { val passed = skip(left); if (passed <= 0) { if (read() < 0) throw EOFException(); left-- } else left -= passed }
}

/** An ID3v2 tag's USLT frame. */
private fun id3(version: Int, tag: DataInputStream): String? {
    while (version >= 3 && tag.available() > 10) {
        val name = String(ByteArray(4).also(tag::readFully), Charsets.ISO_8859_1)
        if (name[0] == '\u0000') return null
        val size = tag.readInt().let { if (version >= 4) synchsafe(it) else it }
        tag.readShort()
        require(size in 0..LARGEST)
        if (name != "USLT") { tag.pass(size.toLong()); continue }
        val frame = ByteArray(size).also(tag::readFully)
        val wide = frame[0].toInt() in 1..2
        val charset = when (frame[0].toInt()) { 1 -> Charsets.UTF_16; 2 -> Charsets.UTF_16BE; 3 -> Charsets.UTF_8; else -> Charsets.ISO_8859_1 }
        // An encoding, a language of three letters, a description up to its zero, and the words.
        var at = 4
        while (frame[at] != 0.toByte() || wide && frame[at + 1] != 0.toByte()) at += if (wide) 2 else 1
        at += if (wide) 2 else 1
        return String(frame, at, size - at, charset).trimEnd('\u0000')
    }
    return null
}

private fun flac(input: DataInputStream): String? {
    while (true) {
        val kind = input.readUnsignedByte()
        val size = input.readUnsignedShort() * 256 + input.readUnsignedByte()
        if (kind and 127 == 4) return comments(ByteArray(size).also(input::readFully))
        if (kind >= 128) return null
        input.pass(size.toLong())
    }
}

/** The second packet of Vorbis, Opus and the like holds the comments. */
private fun ogg(input: DataInputStream): String? {
    val packet = ByteArrayOutputStream()
    var ended = 0
    var first = true
    while (packet.size() < LARGEST) {
        if (!first && String(ByteArray(4).also(input::readFully), Charsets.ISO_8859_1) != "OggS") return null
        first = false
        input.pass(22)
        val sizes = List(input.readUnsignedByte()) { input.readUnsignedByte() }
        for (size in sizes) {
            val piece = ByteArray(size).also(input::readFully)
            if (ended == 1) packet.write(piece)
            if (size < 255 && ++ended == 2) return packet.toByteArray().let { comments(it.copyOfRange(if (String(it, 0, 8, Charsets.ISO_8859_1) == "OpusTags") 8 else 7, it.size)) }
        }
    }
    return null
}

private fun comments(block: ByteArray): String? {
    var at = 0
    fun number() = Integer.reverseBytes(int(block, at)).also { at += 4 }
    fun text() = number().let { size -> require(size in 0..block.size - at); String(block, at, size, Charsets.UTF_8).also { at += size } }
    text()
    val all = List(number().also { require(it in 0..block.size) }) { text() }
    return NAMES.firstNotNullOfOrNull { name -> all.firstOrNull { it.startsWith("$name=", ignoreCase = true) }?.substringAfter('=')?.takeIf(String::isNotBlank) }
}

private val NAMES = listOf("LYRICS", "SYNCEDLYRICS", "UNSYNCEDLYRICS", "UNSYNCED LYRICS")

/** Goes down moov, udta, meta and ilst to the lyrics; [size] and [type] are those of the box just begun. */
private fun mp4(input: DataInputStream, size: Long, type: String): String? {
    require(type == "ftyp")
    var left = size
    var inside = 0
    var kind = type
    while (true) {
        if (kind == PATH.getOrNull(inside)) { inside++; if (kind == "meta") input.pass(4) else if (kind == "data") return String(ByteArray((left - 8).toInt().coerceIn(0, LARGEST)).also { input.pass(8); input.readFully(it) }, Charsets.UTF_8) }
        else input.pass(left)
        val next = input.readInt().toLong() and 0xffffffffL
        kind = String(ByteArray(4).also(input::readFully), Charsets.ISO_8859_1)
        left = if (next == 1L) input.readLong() - 16 else next - 8
        require(left >= 0)
        // The audio of files that were made for streaming comes after all this, and is not worth loading for it.
        if (kind == "mdat" && left > LARGEST) return null
    }
}

private val PATH = listOf("moov", "udta", "meta", "ilst", "\u00a9lyr", "data")
