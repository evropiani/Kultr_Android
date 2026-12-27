package app.kultr.core.connect

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** What a code is for: linking a device of one's own, sharing music with somebody else's for a while, or signing a new device in. */
enum class CodeKind(val letters: Int, internal val salt: String) {
    LINK(12, "kultr/code/1"), VISIT(8, "kultr/visit-code/1"), LOGIN(10, "kultr/login-code/1"),
}

/** A code that was typed in or scanned. Its length says what it is for. */
data class TypedCode(val kind: CodeKind, val code: String)

/**
 * The locks behind Konnekt. Everything the devices tell each other is
 * encrypted here before the messenger gets it, with keys it never sees. The
 * same in Kultr on the web and for iOS: docs/KONNEKT.md in the Kultr
 * repository has the details, connect-vectors.json in the tests the values
 * all of them have to arrive at.
 */
object ConnectCrypto {
    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(random::nextBytes)

    fun base64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** Null when [text] isn't base64url. */
    fun bytes(text: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull()

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // An empty salt means as many zeros as the hash is long.
        mac.init(SecretKeySpec(if (key.isEmpty()) ByteArray(32) else key, "HmacSHA256"))
        parts.forEach(mac::update)
        return mac.doFinal()
    }

    /** HKDF-SHA256, 32 bytes. */
    fun hkdf(secret: ByteArray, info: String, salt: ByteArray = ByteArray(0)): ByteArray =
        hmac(hmac(salt, secret), info.toByteArray(), byteArrayOf(1))

    /** The room a group meets in, worked out from its secret. */
    fun roomOf(secret: ByteArray): String = base64url(hkdf(secret, "kultr/room/1"))

    /** A new name for one connection: what was said to an old one is void. */
    fun newSession(): String = base64url(randomBytes(9))

    private const val NONCE = 12

    internal fun encrypt(value: ByteArray, key: ByteArray, context: String, nonce: ByteArray = randomBytes(NONCE)): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(context.toByteArray())
        return nonce + cipher.doFinal(value)
    }

    /** Throws when [sealed] was not made with this key for this [context]. */
    internal fun decrypt(sealed: ByteArray, key: ByteArray, context: String): ByteArray {
        if (sealed.size < NONCE + 16) throw GeneralSecurityException("Too short to be a message")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed, 0, NONCE))
        cipher.updateAAD(context.toByteArray())
        return cipher.doFinal(sealed, NONCE, sealed.size - NONCE)
    }

    // ------------------------------------------------------ letting one in --

    /** A P-256 pair for one session, or for one box. */
    fun newKeys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /** The public half as it travels: 65 bytes, uncompressed. */
    fun publicText(keys: KeyPair): String = base64url(publicBytes(keys.public as ECPublicKey))

    private fun publicBytes(key: ECPublicKey): ByteArray = byteArrayOf(4) + fixed(key.w.affineX) + fixed(key.w.affineY)

    /** Exactly 32 bytes: BigInteger drops leading zeros and may add one for the sign. */
    private fun fixed(number: BigInteger): ByteArray {
        val bytes = number.toByteArray()
        return ByteArray(32).also { out ->
            val from = maxOf(0, bytes.size - 32)
            bytes.copyInto(out, 32 - (bytes.size - from), from)
        }
    }

    private val curve: ECParameterSpec by lazy { (newKeys().public as ECPublicKey).params }

    private fun publicKey(bytes: ByteArray): ECPublicKey {
        if (bytes.size != 65 || bytes[0] != 4.toByte()) throw InvalidKeyException("Not a public key")
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        // A point that isn't on the curve could give away the private key it is used with.
        val p = (curve.curve.field as ECFieldFp).p
        val right = x.pow(3).add(curve.curve.a.multiply(x)).add(curve.curve.b).mod(p)
        if (x >= p || y >= p || y.pow(2).mod(p) != right) throw InvalidKeyException("Not a point on the curve")
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), curve)) as ECPublicKey
    }

    private fun agreed(mine: KeyPair, theirs: ByteArray): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(mine.private)
        agreement.doPhase(publicKey(theirs), true)
        return agreement.generateSecret()
    }

    /** The key two devices share: [asker] and [giver] are their public halves, in that order on both sides. */
    private fun sharedKey(mine: KeyPair, theirs: ByteArray, asker: ByteArray, giver: ByteArray): ByteArray =
        hkdf(agreed(mine, theirs), "kultr/allow/1", salt = asker + giver)

    /**
     * The secret of a visit: what two devices share once one has typed the
     * code the other shows. Both put in a key of their own ([guest] knocked,
     * [host] shows the code), so knowing the code later on doesn't open what
     * they say. Throws when [theirs] is no key.
     */
    fun visitSecret(mine: KeyPair, theirs: String, guest: String, host: String, door: ByteArray): ByteArray =
        codeSecret(mine, theirs, typed = guest, shown = host, door, "kultr/visit/1")

    /**
     * What a signed-in device and a new one share once the new one's code was
     * typed in: made like a visit's secret, but only ever used for one box
     * with a login in it.
     */
    fun loginSecret(mine: KeyPair, theirs: String, giver: String, taker: String, door: ByteArray): ByteArray =
        codeSecret(mine, theirs, typed = giver, shown = taker, door, "kultr/login/1")

    private fun codeSecret(mine: KeyPair, theirs: String, typed: String, shown: String, door: ByteArray, info: String): ByteArray {
        fun raw(text: String) = bytes(text) ?: throw InvalidKeyException("Not a public key")
        return hkdf(agreed(mine, raw(theirs)), info, salt = raw(typed) + raw(shown) + door)
    }

    fun sealLogin(login: ByteArray, secret: ByteArray, room: String, nonce: ByteArray = randomBytes(NONCE)): String =
        base64url(encrypt(login, secret, "login:$room", nonce))

    /** What was sealed, or null when it was not made with this secret. */
    fun openLogin(box: String, secret: ByteArray, room: String): ByteArray? = try {
        bytes(box)?.let { decrypt(it, secret, "login:$room") }
    } catch (_: GeneralSecurityException) {
        null
    }

    class Box(val pub: String, val box: String)

    /** Something only the device [id] with the public key [asker] can open. */
    fun boxFor(id: String, asker: String, value: ByteArray): Box {
        val theirs = bytes(asker) ?: throw InvalidKeyException("Not a public key")
        val mine = newKeys()
        val pub = publicBytes(mine.public as ECPublicKey)
        val key = sharedKey(mine, theirs, asker = theirs, giver = pub)
        return Box(base64url(pub), base64url(encrypt(value, key, "allow:$id")))
    }

    /** Throws when it isn't meant for [mine]. */
    fun openBox(id: String, mine: KeyPair, giver: String, box: String): ByteArray {
        val theirs = bytes(giver) ?: throw InvalidKeyException("Not a public key")
        val sealed = bytes(box) ?: throw GeneralSecurityException("Not a box")
        val key = sharedKey(mine, theirs, asker = publicBytes(mine.public as ECPublicKey), giver = theirs)
        return decrypt(sealed, key, "allow:$id")
    }

    private const val CHECK = "kultr/check/2"

    /**
     * What a device says before anything else when it asks to be let in: it
     * ties the device to its key and to [r] (16 random bytes) without showing
     * them.
     */
    fun commitment(pub: String, r: ByteArray): String = base64url(sha256((bytes(pub) ?: ByteArray(0)) + r))

    /**
     * The group's answer to it. Only a device that has the group's [secret]
     * can work it out, and only for this while ([step]), so nobody can collect
     * answers beforehand. The same on every device of the group.
     */
    fun checkAnswer(secret: ByteArray, q: String, step: Long): ByteArray =
        hkdf(secret, CHECK, salt = (bytes(q) ?: ByteArray(0)) + ByteBuffer.allocate(8).putLong(step).array())

    /**
     * Six digits both screens show, so you can see it is the same device.
     * When the asking device had to settle on its key it couldn't know the
     * answer, and the answer was given before the key was shown: nobody in
     * between gets to try keys until the number fits.
     */
    fun checkNumber(q: String, r: ByteArray, answer: ByteArray): String {
        val digest = sha256(CHECK.toByteArray() + (bytes(q) ?: ByteArray(0)) + r + answer)
        val number = (ByteBuffer.wrap(digest).int.toLong() and 0xffffffffL) % 1_000_000
        return number.toString().padStart(6, '0')
    }

    /** 123 456 */
    fun showNumber(number: String): String = number.chunked(3).joinToString(" ")

    // --------------------------------------------------------------- codes --

    /** Letters and digits that can't be mistaken for one another. */
    const val CODE_ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"

    /** 32 letters: five bits of each byte, every letter equally likely. */
    fun newCode(kind: CodeKind = CodeKind.LINK): String =
        randomBytes(kind.letters).map { CODE_ALPHABET[it.toInt() and 31] }.joinToString("")

    /** K7QM-2XPD-9FTA, and K7QM2-XPD9F for one that signs in. */
    fun showCode(code: String): String = code.chunked(if (code.length == CodeKind.LOGIN.letters) 5 else 4).joinToString("-")

    /** A QR code or a link holds an address with the code at its end. */
    private val address = Regex("(?:#konnekt=|^kultr://(?:konnekt|login)/)([^&/?#]+)", RegexOption.IGNORE_CASE)

    /** What was typed or scanned, as a code, or null when it isn't one yet. */
    fun readCode(typed: String): TypedCode? {
        val code = (address.find(typed.trim())?.groupValues?.get(1) ?: typed).uppercase().filterNot { it.isWhitespace() || it == '-' }
        if (code.any { it !in CODE_ALPHABET }) return null
        return CodeKind.entries.firstOrNull { it.letters == code.length }?.let { TypedCode(it, code) }
    }

    /** What a visit's QR code says: a phone's camera opens Kultr in the browser with it, Kultr's own scanner reads the code. */
    fun addressOfCode(code: String): String = "https://evropiani.com/KultrWeb/#konnekt=$code"

    /** What the QR code of a device that wants to be signed in says: the camera opens Kultr with it. */
    fun addressOfLoginCode(code: String): String = "kultr://login/$code"

    class Link(val room: String, val key: ByteArray)

    /** The room a code opens and its key. Slow on purpose, so codes can't be tried out in bulk. */
    fun linkOfCode(code: String, kind: CodeKind = CodeKind.LINK): Link {
        val spec = PBEKeySpec(code.toCharArray(), kind.salt.toByteArray(), 300_000, 512)
        val bits = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Link(base64url(bits.copyOfRange(0, 32)), bits.copyOfRange(32, 64))
    }
}

/**
 * One of a room's two locks: `g` is the group's own talk, and `l` is how a
 * device that isn't in the group yet asks to be let in.
 */
class ConnectLock private constructor(private val kind: Char, val room: String, private val key: ByteArray) {
    private val context = "$kind:$room"

    /** Whether [message] was locked with this kind of lock. */
    fun fits(message: String): Boolean = message.startsWith(kind)

    fun seal(plain: String, nonce: ByteArray = ConnectCrypto.randomBytes(12)): String =
        kind + ConnectCrypto.base64url(ConnectCrypto.encrypt(plain.toByteArray(), key, context, nonce))

    /** What was sealed, or null when it was not made with this key. */
    fun open(message: String): String? {
        if (!fits(message)) return null
        val sealed = ConnectCrypto.bytes(message.substring(1)) ?: return null
        return try {
            String(ConnectCrypto.decrypt(sealed, key, context))
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    fun seal(message: ConnectMessage): String = seal(message.toJson())

    /** A message from another device, or null when it isn't one this Kultr understands. */
    fun read(sealed: String): ConnectMessage? = open(sealed)?.let(ConnectMessage::read)

    companion object {
        fun group(secret: ByteArray) = ConnectLock('g', ConnectCrypto.roomOf(secret), ConnectCrypto.hkdf(secret, "kultr/messages/1"))

        fun link(room: String, key: ByteArray) = ConnectLock('l', room, ConnectCrypto.hkdf(key, "kultr/link/1"))
    }
}
