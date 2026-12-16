package webasto.protocol

import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The device end of the spec: accepts a frame only at the expected offset, ACKs every window/2 bytes and at the end,
// NAKs a gap (once per expected offset), then sends DONE. dropFrames lists arrival numbers (from 0) that get lost.
private class FakeBulkDevice(val total: Int, val window: Int, val dropFrames: Set<Int> = emptySet(), val badCrc: Boolean = false) {
    val received = java.io.ByteArrayOutputStream()
    val notes = ArrayDeque<ByteArray>()
    private val crc = CRC32()
    private var sinceAck = 0
    private var arrivals = 0
    private var lastNak = -1L

    val expected: Int get() = received.size()

    private fun u32(x: Long) = ByteArray(4) { (x ushr (8 * it)).toByte() }

    fun receive(frame: ByteArray) {
        if (arrivals++ in dropFrames) return
        val offset = (u32At(frame, 0))
        if (offset != expected.toLong()) {
            if (lastNak != expected.toLong()) {
                lastNak = expected.toLong()
                notes.add(byteArrayOf(Bulk.NOTE_NAK.toByte()) + u32(expected.toLong()))
            }
            return
        }
        val n = frame.size - Bulk.HEADER
        received.write(frame, Bulk.HEADER, n)
        crc.update(frame, Bulk.HEADER, n)
        sinceAck += n
        if (sinceAck >= window / 2 || expected == total) {
            sinceAck = 0
            val c = if (badCrc) crc.value xor 1 else crc.value
            notes.add(byteArrayOf(Bulk.NOTE_ACK.toByte()) + u32(expected.toLong()) + u32(c))
        }
        if (expected == total) notes.add(byteArrayOf(Bulk.NOTE_DONE.toByte()) + u32(total.toLong()) + u32(1234) + u32(0))
    }

    private fun u32At(b: ByteArray, o: Int): Long = (0 until 4).sumOf { (b[o + it].toLong() and 0xFF) shl (8 * it) }
}

// Runs the sender against the device. Notes reach the sender after every `lag` frames, or at once when the window is
// full. Returns the number of frames written.
private fun drive(s: BulkSender, d: FakeBulkDevice, lag: Int = 1, maxFrames: Int = 100_000, onFrame: (BulkSender) -> Unit = {}): Int {
    var frames = 0
    var sinceDeliver = 0
    while (!s.finished && s.failure == null) {
        val f = s.nextFrame()
        if (f != null) {
            d.receive(f)
            frames++
            onFrame(s)
            check(frames < maxFrames) { "runaway" }
            if (++sinceDeliver < lag) continue
        } else check(d.notes.isNotEmpty()) { "stalled at sent=${s.sent} acked=${s.acked}" }
        sinceDeliver = 0
        while (d.notes.isNotEmpty()) s.onNote(assertNotNull(parseBulkNote(d.notes.removeFirst())))
    }
    return frames
}

class BulkTest {
    @Test
    fun constantsAndCommandEncoders() {
        assertEquals("7e5a0009-4b1d-4c5e-9a3f-2f6d0c1b8a10", Proto.BULK_UUID)
        assertEquals(0x38, Proto.OP_BULK)
        // [op][id][sub 1][mode][total u32 LE][window u16 LE]; 262144 = 0x00040000, 4096 = 0x1000
        assertEquals("38050100" + "00000400" + "0010", hex(Commands.bulkTest(5, Bulk.MODE_SINK, 262144, 4096)))
        assertEquals("38ff0101" + "ffffffff" + "ffff", hex(Commands.bulkTest(255, Bulk.MODE_FLASH, 0xFFFFFFFFL, 65535)))
        assertEquals("380900", hex(Commands.bulkAbort(9)))
        assertFailsWith<IllegalArgumentException> { Commands.bulkTest(0, 0, 10, 10) }
        assertFailsWith<IllegalArgumentException> { Commands.bulkTest(1, 2, 10, 10) }
        assertFailsWith<IllegalArgumentException> { Commands.bulkTest(1, 0, 0, 10) }
        assertFailsWith<IllegalArgumentException> { Commands.bulkTest(1, 0, 10, 0) }
        assertFailsWith<IllegalArgumentException> { Commands.bulkTest(1, 0, 10, 65536) }
    }

    @Test
    fun frameIsOffsetThenPayload() {
        val data = byteArrayOf(9, 8, 7, 6, 5)
        assertEquals("04030201" + "070605", hex(Bulk.frame(0x01020304, data, 2, 3)))
        assertEquals(Bulk.HEADER + 3, Bulk.frame(0, data, 0, 3).size)
        assertEquals(244, Bulk.maxPayload(251))
        assertEquals(16, Bulk.maxPayload(23))
    }

    @Test
    fun notificationsParse() {
        val ack = assertIs<BulkNote.Ack>(parseBulkNote(unhex("01" + "00000400" + "78563412")))
        assertEquals(262144L, ack.offset)
        assertEquals(0x12345678L, ack.crc)
        val nak = assertIs<BulkNote.Nak>(parseBulkNote(unhex("02" + "ffffffff")))
        assertEquals(0xFFFFFFFFL, nak.expected)
        val done = assertIs<BulkNote.Done>(parseBulkNote(unhex("03" + "00000400" + "e8030000" + "0a000000")))
        assertEquals(262144L, done.bytes)
        assertEquals(1000L, done.rxMs)
        assertEquals(10L, done.flashMs)
        assertNull(parseBulkNote(ByteArray(0)))
        assertNull(parseBulkNote(unhex("0100000000")))
        assertNull(parseBulkNote(unhex("020000")))
        assertNull(parseBulkNote(unhex("0300000000")))
        assertNull(parseBulkNote(unhex("09" + "00000000")))
    }

    @Test
    fun payloadIsDeterministicAndCrcIsIeee() {
        val a = Bulk.payload(1000)
        assertContentEquals(a, Bulk.payload(1000))
        assertNotEquals(hex(a), hex(Bulk.payload(1000, seed = 2)))
        assertTrue(a.toSet().size > 200, "looks random")
        assertEquals(0xCBF43926L, Bulk.crc("123456789".toByteArray()))
        assertEquals(Bulk.crc(a, 10), CRC32().also { it.update(a, 0, 10) }.value)
    }

    @Test
    fun anImagePayloadStartsWithTheMagicByte() {
        val img = Bulk.payload(1000, image = true)
        assertEquals(0xE9, img[0].toInt() and 0xFF)
        assertContentEquals(img.copyOfRange(1, 1000), Bulk.payload(1000).copyOfRange(1, 1000))
    }

    @Test
    fun restartResendsFromTheLastAck() {
        val data = Bulk.payload(5000)
        val s = BulkSender(data, 1000, 250)
        while (s.nextFrame() != null) Unit
        s.onNote(BulkNote.Ack(500, Bulk.crc(data, 500)))
        s.restart()
        assertEquals(500, s.sent)
        assertEquals(0, s.naks)
        assertNotNull(s.nextFrame())
    }

    @Test
    fun cleanTransferCompletesWithCrcOk() {
        val data = Bulk.payload(10_000)
        val s = BulkSender(data, window = 2048, frame = 240)
        val d = FakeBulkDevice(data.size, 2048)
        drive(s, d)
        assertTrue(s.finished)
        assertEquals(BulkCrc.OK, s.crc)
        assertEquals(0, s.naks)
        assertEquals(data.size, s.sent)
        assertEquals(1000L + 234, s.done!!.rxMs)
        assertContentEquals(data, d.received.toByteArray())
        assertNull(s.nextFrame())
    }

    @Test
    fun lastFrameIsShorterAndNothingGoesOutAfterTheEnd() {
        val data = Bulk.payload(1000)
        val s = BulkSender(data, window = 4096, frame = 300)
        val sizes = mutableListOf<Int>()
        while (true) sizes.add((s.nextFrame() ?: break).size - Bulk.HEADER)
        assertEquals(listOf(300, 300, 300, 100), sizes)
        assertEquals(1000, s.sent)
    }

    @Test
    fun windowLimitsTheBytesInFlight() {
        val data = Bulk.payload(50_000)
        val s = BulkSender(data, window = 1000, frame = 240)
        // No notification arrives: frames go out while sent - acked < 1000, so the last one may cross the window.
        var n = 0
        while (s.nextFrame() != null) n++
        assertEquals(5, n)
        assertEquals(1200, s.sent)
        assertTrue(s.sent - s.acked >= 1000)
        // A late ACK opens the window again.
        val crc = Bulk.crc(data, 720)
        s.onNote(BulkNote.Ack(720, crc))
        assertEquals(720, s.acked)
        assertNotNull(s.nextFrame())
    }

    @Test
    fun theWindowHoldsOverAWholeTransferWithLateAcks() {
        val data = Bulk.payload(100_000)
        val s = BulkSender(data, window = 2048, frame = 240)
        val d = FakeBulkDevice(data.size, 2048)
        var worst = 0
        drive(s, d, lag = 100_000) { worst = maxOf(worst, s.sent - s.acked) }
        assertTrue(s.finished)
        assertTrue(worst < 2048 + 240, "in flight $worst")
        assertEquals(BulkCrc.OK, s.crc)
        assertContentEquals(data, d.received.toByteArray())
    }

    @Test
    fun aGapIsNakedAndTheSenderResumesFromTheExpectedOffset() {
        val data = Bulk.payload(60_000)
        val s = BulkSender(data, window = 8192, frame = 240)
        val d = FakeBulkDevice(data.size, 8192, dropFrames = setOf(7, 90))
        drive(s, d, lag = 20)
        assertTrue(s.finished)
        assertTrue(s.naks >= 2, "naks ${s.naks}")
        assertTrue(s.resent > 0)
        assertEquals(BulkCrc.OK, s.crc)
        assertContentEquals(data, d.received.toByteArray())
    }

    @Test
    fun aNakBelowTheLastAckIsFatal() {
        val data = Bulk.payload(5000)
        val s = BulkSender(data, window = 4096, frame = 240)
        repeat(10) { s.nextFrame() }
        s.onNote(BulkNote.Ack(1200, Bulk.crc(data, 1200)))
        s.onNote(BulkNote.Nak(480))
        assertEquals(BulkFailure.PROTOCOL, s.failure)
        assertNull(s.nextFrame())
    }

    @Test
    fun aWrongCrcFailsTheRun() {
        val data = Bulk.payload(10_000)
        val s = BulkSender(data, window = 2048, frame = 240)
        drive(s, FakeBulkDevice(data.size, 2048, badCrc = true))
        assertEquals(BulkFailure.CRC, s.failure)
        assertEquals(BulkCrc.BAD, s.crc)
        assertTrue(!s.finished)
    }

    @Test
    fun impossibleNotificationsAreProtocolErrors() {
        val data = Bulk.payload(1000)
        val a = BulkSender(data, 1000, 100)
        a.onNote(BulkNote.Ack(1001, 0))
        assertEquals(BulkFailure.PROTOCOL, a.failure)
        val b = BulkSender(data, 1000, 100)
        b.onNote(BulkNote.Done(999, 1, 0))
        assertEquals(BulkFailure.PROTOCOL, b.failure)
        val c = BulkSender(data, 1000, 100)
        c.onNote(BulkNote.Nak(5000))
        assertEquals(BulkFailure.PROTOCOL, c.failure)
        // The first failure stays.
        c.fail(BulkFailure.TIMEOUT)
        assertEquals(BulkFailure.PROTOCOL, c.failure)
    }

    @Test
    fun doneWithoutTheFinalAckLeavesTheCrcUnchecked() {
        val data = Bulk.payload(1000)
        val s = BulkSender(data, 4096, 500)
        while (s.nextFrame() != null) Unit
        s.onNote(BulkNote.Done(1000, 5, 0))
        assertTrue(s.finished)
        assertEquals(BulkCrc.NONE, s.crc)
        s.onNote(BulkNote.Ack(1000, Bulk.crc(data)))
        assertEquals(BulkCrc.OK, s.crc)
    }

    @Test
    fun anAckBeyondWhatWasSentAfterAResumeMovesTheSenderForward() {
        val data = Bulk.payload(5000)
        val s = BulkSender(data, 4096, 500)
        repeat(4) { s.nextFrame() }
        s.onNote(BulkNote.Nak(500))
        assertEquals(500, s.sent)
        s.onNote(BulkNote.Ack(1500, Bulk.crc(data, 1500)))
        assertEquals(1500, s.sent)
        assertEquals(1500, s.acked)
    }

    @Test
    fun quickMatrixHasFourRuns() {
        val q = BulkMatrix.quick()
        assertEquals(4, q.size)
        assertEquals(listOf(247, 247, 512, 512), q.map { it.mtu })
        assertEquals(listOf(4096, 16384, 4096, 16384), q.map { it.window })
        assertTrue(q.all { it.frame == it.mtu - 7 && it.highPriority && it.mode == Bulk.MODE_SINK && it.total == 262144 })
        assertEquals(q, BulkMatrix.of(null))
        assertEquals(q, BulkMatrix.of("nonsense"))
    }

    @Test
    fun fullMatrixSkipsImpossibleCombinations() {
        val f = BulkMatrix.full()
        // 23: frame 16 only, sink only: 3 windows x 2 priorities. 247 and 512: 2 frames x 3 x 2 x 2 modes.
        assertEquals(6 + 24 + 24, f.size)
        assertEquals(f.size, f.toSet().size)
        assertTrue(f.all { it.frame <= it.mtu - 7 })
        assertTrue(f.none { it.mode == Bulk.MODE_FLASH && it.mtu == 23 })
        assertTrue(f.any { it.mode == Bulk.MODE_FLASH && it.mtu == 512 })
        assertEquals(f.map { it.mtu }.sorted(), f.map { it.mtu })
        assertEquals(f, BulkMatrix.of("full"))
    }

    @Test
    fun theResultLineCarriesTheFieldsOfTheSpec() {
        val p = BulkParams(247, 240, 16384, highPriority = true, mode = 0)
        val r = BulkResult(p, 240, 247, 262144, 20_000, 19_000, 0, 2, BulkCrc.OK, null)
        assertEquals("BULKTEST mtu=247 frame=240 window=16384 prio=high mode=0 total=262144 kbps=13.1 rxMs=19000 flashMs=0 naks=2 crc=ok neg=247", bulkLine(r))
        val bad = BulkResult.failed(p.copy(highPriority = false), BulkFailure.TIMEOUT)
        assertEquals("BULKTEST mtu=247 frame=240 window=16384 prio=balanced mode=0 total=262144 kbps=0.0 rxMs=0 flashMs=0 naks=0 crc=none neg=0 err=timeout", bulkLine(bad))
        assertTrue(!bad.ok && r.ok)
    }
}
