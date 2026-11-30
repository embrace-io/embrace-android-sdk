package io.embrace.android.embracesdk.internal.session.persistence.journal

import java.io.ByteArrayOutputStream

/**
 * The bytes of a state journal file.
 *
 * A file starts with [HEADER]: four bytes that mark it as a journal and one byte of [FORMAT_VERSION]. Each record then
 * follows as a four byte big-endian length and that many bytes of payload. A payload starts with one byte naming its
 * kind. Whole numbers are unsigned LEB128, times are zigzag LEB128, text is its UTF-8 length then its bytes, and a
 * boolean is one byte.
 */
object JournalCodec {

    /**
     * The format this SDK writes.
     */
    const val FORMAT_VERSION: Int = 1

    /**
     * The formats this SDK reads: its own and the one before it, of which there is none yet.
     */
    val READABLE_VERSIONS: Set<Int> = setOf(FORMAT_VERSION)

    private val MAGIC = byteArrayOf('S'.code.toByte(), 'J'.code.toByte(), 'N'.code.toByte(), 'L'.code.toByte())

    internal const val LENGTH_BYTES = 4

    private const val KIND_OPEN: Int = 1
    private const val KIND_CHANGE: Int = 2
    private const val KIND_LIMIT: Int = 3
    private const val KIND_CLOSE: Int = 4
    private const val KIND_STOP: Int = 5

    val HEADER: ByteArray = MAGIC + byteArrayOf(FORMAT_VERSION.toByte())

    /**
     * The bytes a stop record takes, which a writer keeps free under the file's size limit.
     */
    val STOP_RECORD_SIZE: Int = encode(JournalRecord.Stop).size

    /**
     * Whether [bytes] start with the mark of a journal.
     */
    fun hasMagic(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size && (MAGIC.indices).all { bytes[it] == MAGIC[it] }

    /**
     * The version a journal file starting with [bytes] says it has.
     */
    fun versionOf(bytes: ByteArray): Int = bytes[MAGIC.size].toInt() and 0xFF

    /**
     * Encodes [record] with its length in front.
     */
    fun encode(record: JournalRecord): ByteArray {
        val payload = Writer()
        when (record) {
            is JournalRecord.Open -> {
                payload.byte(KIND_OPEN)
                payload.time(record.startTimeMs)
                payload.uvarint(record.initialSeq)
                payload.uvarint(record.values.size.toLong())
                record.values.forEach { payload.value(it) }
                payload.uvarint(record.notInSessionCounts.size.toLong())
                record.notInSessionCounts.forEach {
                    payload.text(it.name)
                    payload.uvarint(it.count.toLong())
                }
            }

            is JournalRecord.Change -> {
                payload.byte(KIND_CHANGE)
                payload.uvarint(record.seq)
                payload.time(record.timeMs)
                payload.text(record.name)
                payload.text(record.value)
                payload.bool(record.generated)
                payload.uvarint(record.attributes.size.toLong())
                record.attributes.forEach {
                    payload.text(it.key)
                    payload.text(it.value)
                }
            }

            is JournalRecord.LimitReached -> {
                payload.byte(KIND_LIMIT)
                payload.bool(record.stateName != null)
                record.stateName?.let(payload::text)
                payload.uvarint(record.limit.toLong())
                payload.uvarint(record.seq)
                payload.time(record.timeMs)
            }

            is JournalRecord.Close -> {
                payload.byte(KIND_CLOSE)
                payload.uvarint(record.lastSeq)
                payload.uvarint(record.refusedTotal.toLong())
                payload.bool(record.globalLimit != null)
                record.globalLimit?.let { payload.uvarint(it.toLong()) }
                payload.uvarint(record.states.size.toLong())
                record.states.forEach { state ->
                    payload.text(state.name)
                    payload.uvarint(state.refused.toLong())
                    payload.uvarint(state.drops.toLong())
                    payload.bool(state.ownLimit != null)
                    state.ownLimit?.let { payload.uvarint(it.toLong()) }
                    val final = state.finalValue
                    payload.bool(final != null)
                    if (final != null) {
                        payload.value(final)
                        payload.uvarint(state.finalSeq ?: 0)
                    }
                }
            }

            JournalRecord.Stop -> payload.byte(KIND_STOP)
        }
        val body = payload.toByteArray()
        val out = ByteArray(LENGTH_BYTES + body.size)
        val len = body.size
        out[0] = (len ushr 24).toByte()
        out[1] = (len ushr 16).toByte()
        out[2] = (len ushr 8).toByte()
        out[3] = len.toByte()
        System.arraycopy(body, 0, out, LENGTH_BYTES, body.size)
        return out
    }

    /**
     * Reads the length in front of the record at [offset] of [bytes].
     */
    fun lengthAt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    /**
     * Decodes the payload of [length] bytes at [offset] of [bytes], throwing [JournalDecodeException] if it is not a
     * record this SDK knows.
     */
    fun decode(bytes: ByteArray, offset: Int, length: Int): JournalRecord {
        val r = Reader(bytes, offset, offset + length)
        val record = when (val kind = r.byte()) {
            KIND_OPEN -> {
                val start = r.time()
                val initialSeq = r.seq()
                val values = List(r.count()) { r.value() }
                val counts = List(r.count()) { JournalCount(r.text(), r.int()) }
                JournalRecord.Open(start, initialSeq, values, counts)
            }

            KIND_CHANGE -> {
                val seq = r.seq()
                val time = r.time()
                val name = r.text()
                val value = r.text()
                val generated = r.bool()
                val attrs = List(r.count()) { JournalAttribute(r.text(), r.text()) }
                JournalRecord.Change(seq, time, name, value, generated, attrs)
            }

            KIND_LIMIT -> {
                val name = if (r.bool()) r.text() else null
                JournalRecord.LimitReached(name, r.int(), r.seq(), r.time())
            }

            KIND_CLOSE -> {
                val lastSeq = r.seq()
                val refused = r.int()
                val global = if (r.bool()) r.int() else null
                val states = List(r.count()) {
                    val name = r.text()
                    val stateRefused = r.int()
                    val drops = r.int()
                    val ownLimit = if (r.bool()) r.int() else null
                    var finalValue: JournalValue? = null
                    var finalSeq: Long? = null
                    if (r.bool()) {
                        finalValue = r.value()
                        finalSeq = r.seq()
                    }
                    ClosedState(name, stateRefused, drops, ownLimit, finalValue, finalSeq)
                }
                JournalRecord.Close(lastSeq, refused, global, states)
            }

            KIND_STOP -> JournalRecord.Stop
            else -> throw JournalDecodeException("Unknown record kind $kind")
        }
        if (!r.atEnd()) {
            throw JournalDecodeException("Record has trailing bytes")
        }
        return record
    }

    private class Writer {
        private val out = ByteArrayOutputStream(64)

        fun byte(value: Int) = out.write(value)

        fun bool(value: Boolean) = out.write(if (value) 1 else 0)

        fun uvarint(value: Long) {
            var v = value.coerceAtLeast(0)
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        fun time(value: Long) = uvarint((value shl 1) xor (value shr 63))

        fun text(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            uvarint(bytes.size.toLong())
            out.write(bytes)
        }

        fun value(value: JournalValue) {
            text(value.name)
            text(value.value)
            bool(value.generated)
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class Reader(private val bytes: ByteArray, private var pos: Int, private val end: Int) {

        fun atEnd(): Boolean = pos == end

        fun byte(): Int {
            if (pos >= end) {
                throw JournalDecodeException("Record ends early")
            }
            return bytes[pos++].toInt() and 0xFF
        }

        fun bool(): Boolean = when (byte()) {
            0 -> false
            1 -> true
            else -> throw JournalDecodeException("Not a boolean")
        }

        fun uvarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = byte()
                // the tenth byte holds the top bit of a long alone, so anything more is past the range of one
                if (shift == MAX_SHIFT && b > 1) {
                    throw JournalDecodeException("Number too long")
                }
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) {
                    return result
                }
                shift += 7
                if (shift > MAX_SHIFT) {
                    throw JournalDecodeException("Number too long")
                }
            }
        }

        /**
         * A sequence number, which is never negative.
         */
        fun seq(): Long {
            val value = uvarint()
            if (value < 0) {
                throw JournalDecodeException("Number out of range")
            }
            return value
        }

        fun int(): Int {
            val value = uvarint()
            if (value < 0 || value > Int.MAX_VALUE) {
                throw JournalDecodeException("Count too large")
            }
            return value.toInt()
        }

        fun count(): Int {
            val value = int()
            if (value > end - pos) {
                throw JournalDecodeException("Count exceeds record")
            }
            return value
        }

        fun time(): Long {
            val v = uvarint()
            return (v ushr 1) xor -(v and 1)
        }

        fun text(): String {
            val len = int()
            if (len > end - pos) {
                throw JournalDecodeException("Text exceeds record")
            }
            val s = String(bytes, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        fun value(): JournalValue = JournalValue(text(), text(), bool())

        private companion object {
            const val MAX_SHIFT = 63
        }
    }
}

class JournalDecodeException(message: String) : Exception(message)
