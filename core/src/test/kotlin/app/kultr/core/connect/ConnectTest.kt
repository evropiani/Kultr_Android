package app.kultr.core.connect

import app.kultr.core.api.Playlist
import app.kultr.core.api.Song
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Play on device's locks and messages. connect-vectors.json is the same file
 * as tests/connect-vectors.json in the Kultr repository: web, iOS and Android
 * all have to arrive at these values, or they couldn't read each other.
 */
class ConnectTest {
    private val vectors: JsonObject by lazy {
        Json.parseToJsonElement(javaClass.getResource("/connect-vectors.json")!!.readText()).jsonObject
    }

    private fun vector(name: String): String = vectors.getValue(name).jsonPrimitive.content

    /** The bytes the vectors are made from: nothing secret, just the same everywhere. */
    private fun seed(name: String): ByteArray = ConnectCrypto.sha256("kultr test $name".toByteArray())

    private fun keys(name: String, pub: String): KeyPair {
        val params = (ConnectCrypto.newKeys().public as ECPublicKey).params
        val bytes = ConnectCrypto.bytes(pub)!!
        val point = ECPoint(BigInteger(1, bytes.copyOfRange(1, 33)), BigInteger(1, bytes.copyOfRange(33, 65)))
        val factory = KeyFactory.getInstance("EC")
        return KeyPair(factory.generatePublic(ECPublicKeySpec(point, params)), factory.generatePrivate(ECPrivateKeySpec(BigInteger(1, seed(name)), params)))
    }

    @Test
    fun locksAreTheSameEverywhere() {
        assertEquals(vector("room"), ConnectCrypto.roomOf(seed("group")))
        val group = ConnectLock.group(seed("group"))
        val link = ConnectLock.link(vector("room"), seed("link"))
        val message = vectors.getValue("message").toString()
        val nonce = seed("nonce").copyOf(12)
        assertEquals(vector("sealed"), group.seal(message, nonce))
        assertEquals(vector("linkSealed"), link.seal(message, nonce))
        assertEquals(message, group.open(vector("sealed")))
        assertEquals(ConnectMessage("watch", s = "session", n = 1, on = true), group.read(vector("sealed")))
        // The other lock, another group and a changed message stay shut.
        assertNull(link.open(vector("sealed")))
        assertNull(ConnectLock.group(seed("other")).open(vector("sealed")))
        assertNull(group.open(vector("sealed").dropLast(2) + "AA"))
        assertNull(group.open("g"))
    }

    @Test
    fun boxesOpenOnlyForTheOneTheyAreFor() {
        val asker = keys("asker", vector("askerPub"))
        assertEquals(vector("askerPub"), ConnectCrypto.publicText(asker))
        val opened = ConnectCrypto.openBox("device-1", asker, vector("giverPub"), vector("box"))
        assertEquals(vectors.getValue("boxed"), Json.parseToJsonElement(String(opened)))

        val mine = ConnectCrypto.newKeys()
        val box = ConnectCrypto.boxFor("me", ConnectCrypto.publicText(mine), "hello".toByteArray())
        assertEquals("hello", String(ConnectCrypto.openBox("me", mine, box.pub, box.box)))
        assertFailsWith<GeneralSecurityException> { ConnectCrypto.openBox("another", mine, box.pub, box.box) }
        assertFailsWith<GeneralSecurityException> { ConnectCrypto.openBox("me", ConnectCrypto.newKeys(), box.pub, box.box) }
        // A point that isn't on the curve is refused.
        val off = ConnectCrypto.bytes(vector("giverPub"))!!.also { it[64] = (it[64] + 1).toByte() }
        assertFailsWith<GeneralSecurityException> { ConnectCrypto.openBox("device-1", asker, ConnectCrypto.base64url(off), vector("box")) }
    }

    @Test
    fun numbersNobodyCanChoose() {
        val r = ConnectCrypto.bytes(vector("r"))!!
        val step = vectors.getValue("step").jsonPrimitive.long
        assertEquals(vector("question"), ConnectCrypto.commitment(vector("askerPub"), r))
        val answer = ConnectCrypto.checkAnswer(seed("group"), vector("question"), step)
        assertEquals(vector("answer"), ConnectCrypto.base64url(answer))
        assertEquals(vector("number"), ConnectCrypto.checkNumber(vector("question"), r, answer))
        assertEquals("749 310", ConnectCrypto.showNumber(vector("number")))
        // Another group, another time and another key give something else.
        assertNotEquals(vector("answer"), ConnectCrypto.base64url(ConnectCrypto.checkAnswer(seed("other"), vector("question"), step)))
        assertNotEquals(vector("answer"), ConnectCrypto.base64url(ConnectCrypto.checkAnswer(seed("group"), vector("question"), step + 1)))
        assertNotEquals(vector("question"), ConnectCrypto.commitment(vector("giverPub"), r))
    }

    @Test
    fun theDoorIsntRushed() {
        val keeper = Doorkeeper()
        val start = Doorkeeper.stepAt(1_780_000_000_000) * 600_000
        repeat(Doorkeeper.QUESTIONS) { assertTrue(keeper.hears("q$it", start + it)) }
        assertFalse(keeper.hears("one more", start + 1_000))
        assertTrue(keeper.hears("q3", start + 1_000), "asking the same again is free")
        assertTrue(keeper.hears("one more", start + 600_500), "after a while there is room again")
        val step = Doorkeeper.stepAt(start)
        assertTrue(Doorkeeper.timely(step, start + 600_000) && Doorkeeper.timely(step, start - 1))
        assertFalse(Doorkeeper.timely(step, start + 1_200_000) || Doorkeeper.timely(step, start - 600_001))
    }

    @Test
    fun codes() {
        val link = ConnectCrypto.linkOfCode(vector("code"))
        assertEquals(vector("codeRoom"), link.room)
        assertEquals(vector("codeLinkKey"), ConnectCrypto.base64url(link.key))
        val code = ConnectCrypto.newCode()
        assertEquals(code, ConnectCrypto.readCode(" " + ConnectCrypto.showCode(code).lowercase()))
        assertNull(ConnectCrypto.readCode("K7QM-2XPD-9FT"))
        assertNull(ConnectCrypto.readCode("K7QM-2XPD-9FT0"))
    }

    @Test
    fun publicKeysAreAlways65Bytes() {
        repeat(300) { assertEquals(65, ConnectCrypto.bytes(ConnectCrypto.publicText(ConnectCrypto.newKeys()))!!.size) }
    }

    @Test
    fun messagesReadLikeTheOthersWriteThem() {
        val state = """{"k":"state","s":"a","n":3,"p":"playing","i":2,"total":9,"pos":1200,"dur":200000.5,"vol":80,"shuffle":false,"karousel":true,"repeat":"all","src":"","song":{"id":"x","t":"T","d":200.4,"new":1},"later":[]}"""
        val read = assertNotNull(ConnectMessage.read(state))
        assertEquals(1200.0, read.pos)
        assertEquals(200, read.song!!.toSong().duration)
        assertNotNull(ConnectMessage.read(state.replace(Regex("\"song\":\\{.*?\\}"), "\"song\":null")))
        assertNull(ConnectMessage.read(state.replace("\"pos\":1200,", "")))
        assertNull(ConnectMessage.read("""{"k":"cmd","s":"a","n":1,"to":"b","c":1}"""))
        assertNull(ConnectMessage.read("nonsense"))
        assertEquals("""{"k":"cmd","s":"a","n":2,"do":"next"}""", ConnectMessage.order("next").copy(s = "a", n = 2).toJson())
    }

    @Test
    fun songsAreFoundInAnotherLibrary() = runTest {
        val here = listOf(
            Song("1", title = "Meridian", artist = "Lumen Atlas", album = "Live", duration = 300),
            Song("2", title = "Meridian", artist = "Lumen Atlas", album = "Northern Glass", duration = 208),
            Song("3", title = "Other", artist = "Someone", duration = 100),
        )
        val byId = here.associateBy { it.id }
        suspend fun find(ref: SongRef, same: Boolean = false) = ConnectProtocol.findSongs(listOf(ref), same, byId) { here }.single()?.id
        assertEquals("2", find(SongRef("9", "meridian ", "LUMEN  Atlas", "Northern Glass")))
        assertEquals("1", find(SongRef("9", "Meridian", "Lumen Atlas", d = 290.0)))
        // The same id means nothing in another library, unless the title agrees.
        assertNull(find(SongRef("3", "Meridian", "Nobody")))
        assertEquals("3", find(SongRef("3", "Meridian"), same = true))
        assertEquals("77", find(SongRef("77", "New"), same = true))
        assertEquals("r", find(SongRef("r", "Radio", st = "https://radio.example/stream")))
    }

    @Test
    fun longQueuesTravelInPart() {
        assertEquals(0 until 500, ConnectProtocol.windowOf(500, 499))
        assertEquals(150 until 650, ConnectProtocol.windowOf(1000, 200))
        assertEquals(500 until 1000, ConnectProtocol.windowOf(1000, 990))
        assertEquals(3, ConnectProtocol.placeOf("b", 2, listOf("b", "a", "a", "b")))
        assertNull(ConnectProtocol.placeOf("c", 0, listOf("a")))
    }

    @Test
    fun theLinkIsTheOldestOfTheAccountsOwn() {
        fun playlist(id: String, created: String, key: String, owner: String = "Me") =
            Playlist(id, "Kultr devices", ServerLink.commentFor(vector("room"), seed(key)), owner, created = created)
        val links = ServerLink.allIn(
            listOf(
                playlist("new", "2026-12-02", "a"),
                playlist("old", "2026-12-01", "b"),
                playlist("not mine", "2026-11-01", "c", owner = "someone"),
                Playlist("p", "Road trip", "kultr-link:2:later"),
            ),
            "me",
        )
        assertEquals(listOf("old", "new"), links.map { it.playlistId })
        assertContentEquals(seed("b"), links[0].key)
        assertTrue(links[0].room == vector("room"))
    }
}
