package com.flyfish233.crypto.spake2

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.security.auth.Destroyable

/*
 * The key exchange a pairing code goes through: SPAKE2 over Edwards25519 as BoringSSL does it (crypto/curve25519/spake25519.cc),
 * which is what a watch runs. Kadb looks for it under these names; the library it names is GPL and in no repository
 * this build uses, so this takes its place.
 *
 * Its arithmetic takes a time that depends on the numbers. They are used once, for a code that is good for one minute.
 */

enum class Spake2Role { Alice, Bob }

class Spake2Context(private val role: Spake2Role, private val myName: ByteArray, private val theirName: ByteArray) : Destroyable {
    private var secret = BigInteger.ZERO
    private var passwordHash = ByteArray(0)
    private var passwordScalar = BigInteger.ZERO
    private var mine = ByteArray(0)
    private var gone = false

    fun generateMessage(password: ByteArray): ByteArray {
        check(!gone && mine.isEmpty())
        // Times the cofactor, so that a point outside of the main group adds nothing.
        secret = number(ByteArray(64).also(SecureRandom()::nextBytes)).mod(L).shiftLeft(3)
        passwordHash = sha512(password)
        // The same scalar with its low three bits clear, for the same reason.
        passwordScalar = number(passwordHash).mod(L).let { scalar -> generateSequence(scalar) { it + L }.first { it.toInt() and 7 == 0 } }
        mine = (Point.BASE * secret + (if (role == Spake2Role.Alice) M else N) * passwordScalar).encoded()
        return mine.copyOf()
    }

    /** The shared key; null when [theirs] is no point. */
    fun processMessage(theirs: ByteArray?): ByteArray? {
        check(!gone && mine.isNotEmpty())
        val point = theirs?.takeIf { it.size == 32 }?.let(Point::decoded) ?: return null
        val shared = (point + -((if (role == Spake2Role.Alice) N else M) * passwordScalar)) * secret
        val alice = role == Spake2Role.Alice
        val digest = MessageDigest.getInstance("SHA-512")
        for (part in listOf(if (alice) myName else theirName, if (alice) theirName else myName, if (alice) mine else theirs, if (alice) theirs else mine, shared.encoded(), passwordHash)) {
            digest.update(ByteArray(8) { (part.size.toLong() ushr (8 * it)).toByte() })
            digest.update(part)
        }
        return digest.digest()
    }

    override fun destroy() { gone = true; secret = BigInteger.ZERO; passwordScalar = BigInteger.ZERO; passwordHash.fill(0) }
    override fun isDestroyed() = gone

    private companion object {
        val M by lazy { Point.decoded(hex("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"))!! }
        val N by lazy { Point.decoded(hex("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"))!! }
    }
}

/** A point of x² · −1 + y² = 1 + d · x² · y², in extended coordinates. */
private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger) {
    operator fun plus(other: Point): Point {
        val a = ((y - x) * (other.y - other.x)).mod(P)
        val b = ((y + x) * (other.y + other.x)).mod(P)
        val c = (t * D2 * other.t).mod(P)
        val d = (z * other.z).shiftLeft(1).mod(P)
        val (e, f, g) = Triple(b - a, d - c, d + c)
        val h = b + a
        return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    operator fun unaryMinus() = Point(P - x, y, z, P - t)

    operator fun times(scalar: BigInteger): Point {
        var sum = ZERO
        for (bit in scalar.bitLength() - 1 downTo 0) { sum += sum; if (scalar.testBit(bit)) sum += this }
        return sum
    }

    fun encoded(): ByteArray {
        val inverse = z.modInverse(P)
        val bytes = bytes((y * inverse).mod(P))
        if ((x * inverse).mod(P).testBit(0)) bytes[31] = (bytes[31].toInt() or 0x80).toByte()
        return bytes
    }

    companion object {
        val ZERO = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
        val BASE by lazy { decoded(hex("5866666666666666666666666666666666666666666666666666666666666666"))!! }

        fun decoded(bytes: ByteArray): Point? {
            val y = number(bytes).clearBit(255).mod(P)
            val square = y * y
            val ratio = ((square - BigInteger.ONE) * (D * square + BigInteger.ONE).modInverse(P)).mod(P)
            var x = ratio.modPow((P + BigInteger.valueOf(3)).shiftRight(3), P)
            if ((x * x - ratio).mod(P).signum() != 0) x = (x * ROOT).mod(P)
            if ((x * x - ratio).mod(P).signum() != 0) return null
            if (x.testBit(0) != (bytes[31].toInt() and 0x80 != 0)) x = (P - x).mod(P)
            return Point(x, y, BigInteger.ONE, (x * y).mod(P))
        }
    }
}

private val P = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
private val L = BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
private val D = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
private val D2 = D.shiftLeft(1)
/** The square root of −1. */
private val ROOT = BigInteger.valueOf(2).modPow((P - BigInteger.ONE).shiftRight(2), P)

private fun sha512(bytes: ByteArray) = MessageDigest.getInstance("SHA-512").digest(bytes)
private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

/** Lowest byte first, as everything in Curve25519 is. */
private fun number(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())
private fun bytes(number: BigInteger) = ByteArray(32) { number.shiftRight(8 * it).toByte() }
