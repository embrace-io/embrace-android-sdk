package io.embrace.android.embracesdk.internal.state.journal

import io.embrace.android.embracesdk.internal.state.StateValue
import java.io.ByteArrayOutputStream

/**
 * The journal's file format.
 *
 * A file is a header (four magic bytes then the format version as one byte) followed by records. Each record is its body's
 * length as an unsigned varint, then the body: a type byte and the record's fields. Whole numbers are zig-zag varints and text
 * is a varint byte count followed by UTF-8. A file is only ever appended to, so the cost of writing a record does not depend on
 * what came before it.
 */
object JournalCodec {

    const val FORMAT_VERSION: Int = 1
    val MAGIC: ByteArray = byteArrayOf('E'.code.toByte(), 'S'.code.toByte(), 'J'.code.toByte(), 'L'.code.toByte())
    val HEADER: ByteArray = MAGIC + byteArrayOf(FORMAT_VERSION.toByte())

    internal const val TYPE_OPEN: Int = 1
    internal const val TYPE_CHANGE: Int = 2
    internal const val TYPE_LIMIT: Int = 3
    internal const val TYPE_CLOSE: Int = 4
    internal const val TYPE_STOP: Int = 5

    /** The framed size of a stop record, which the writer keeps room for under the file's size limit. */
    val STOP_RECORD_SIZE: Int = encode(StopRecord).size

    /**
     * Encodes [record] with its length prefix.
     */
    fun encode(record: JournalRecord): ByteArray {
        val body = Out()
        when (record) {
            is OpenRecord -> {
                body.byte(TYPE_OPEN)
                body.long(record.seq)
                body.long(record.partStartMs)
                body.int(record.values.size)
                record.values.forEach { (name, value) ->
                    body.text(name)
                    body.value(value)
                }
                body.int(record.notInSession.size)
                record.notInSession.forEach { (name, count) ->
                    body.text(name)
                    body.int(count)
                }
            }

            is ChangeRecord -> {
                body.byte(TYPE_CHANGE)
                body.long(record.seq)
                body.long(record.timeMs)
                body.text(record.name)
                body.value(record.value)
                body.int(record.attributes.size)
                record.attributes.forEach { (key, value) ->
                    body.text(key)
                    body.text(value)
                }
            }

            is LimitRecord -> {
                body.byte(TYPE_LIMIT)
                body.optionalText(record.name)
                body.int(record.limit)
                body.long(record.seq)
                body.long(record.timeMs)
            }

            is CloseRecord -> {
                body.byte(TYPE_CLOSE)
                body.long(record.lastSeq)
                body.int(record.refusedTotal)
                body.int(record.globalLimit ?: -1)
                body.int(record.states.size)
                record.states.forEach { state ->
                    body.text(state.name)
                    body.int(state.refused)
                    body.int(state.dropped)
                    body.int(state.ownLimit ?: -1)
                    val finalValue = state.finalValue
                    if (finalValue == null) {
                        body.byte(0)
                    } else {
                        body.byte(1)
                        body.value(finalValue)
                    }
                    body.long(state.finalSeq ?: -1)
                }
            }

            StopRecord -> body.byte(TYPE_STOP)
        }
        val bodyBytes = body.toByteArray()
        val framed = Out()
        framed.unsigned(bodyBytes.size.toLong())
        framed.raw(bodyBytes)
        return framed.toByteArray()
    }

    /**
     * Decodes one record body (without its length prefix). Throws [JournalFormatException] if the bytes are not a record.
     */
    fun decodeBody(bytes: ByteArray): JournalRecord {
        val input = In(bytes)
        val record = when (val type = input.byte()) {
            TYPE_OPEN -> {
                val seq = input.long()
                val start = input.long()
                val values = List(input.count()) { input.text() to input.value() }
                val notInSession = List(input.count()) { input.text() to input.int() }
                OpenRecord(seq, start, values, notInSession)
            }

            TYPE_CHANGE -> {
                val seq = input.long()
                val time = input.long()
                val name = input.text()
                val value = input.value()
                val attrs = List(input.count()) { input.text() to input.text() }
                ChangeRecord(seq, time, name, value, attrs)
            }

            TYPE_LIMIT -> LimitRecord(input.optionalText(), input.int(), input.long(), input.long())

            TYPE_CLOSE -> {
                val lastSeq = input.long()
                val refused = input.int()
                val globalLimit = input.int().takeIf { it >= 0 }
                val states = List(input.count()) {
                    val name = input.text()
                    val refusedCount = input.int()
                    val dropped = input.int()
                    val ownLimit = input.int().takeIf { it >= 0 }
                    val finalValue = if (input.byte() == 1) input.value() else null
                    val finalSeq = input.long().takeIf { it >= 0 }
                    ClosedState(name, refusedCount, dropped, ownLimit, finalValue, finalSeq)
                }
                CloseRecord(lastSeq, refused, states, globalLimit)
            }

            TYPE_STOP -> StopRecord
            else -> throw JournalFormatException("unknown record type $type")
        }
        if (!input.atEnd()) {
            throw JournalFormatException("trailing bytes in record")
        }
        return record
    }

    private class Out {
        private val buf = ByteArrayOutputStream()

        fun byte(value: Int) = buf.write(value)

        fun raw(bytes: ByteArray) = buf.write(bytes, 0, bytes.size)

        fun unsigned(value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                buf.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            buf.write(v.toInt())
        }

        fun long(value: Long) = unsigned((value shl 1) xor (value shr 63))

        fun int(value: Int) = long(value.toLong())

        fun text(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            unsigned(bytes.size.toLong())
            raw(bytes)
        }

        fun optionalText(value: String?) {
            if (value == null) {
                byte(0)
            } else {
                byte(1)
                text(value)
            }
        }

        fun value(value: StateValue) {
            byte(if (value.generated) 1 else 0)
            text(value.text)
        }

        fun toByteArray(): ByteArray = buf.toByteArray()
    }

    private class In(private val bytes: ByteArray) {
        private var pos = 0

        fun atEnd() = pos == bytes.size

        fun byte(): Int {
            if (pos >= bytes.size) {
                throw JournalFormatException("record ended early")
            }
            return bytes[pos++].toInt() and 0xFF
        }

        fun unsigned(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (shift > 63) {
                    throw JournalFormatException("varint too long")
                }
                val b = byte()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) {
                    return result
                }
                shift += 7
            }
        }

        fun long(): Long {
            val raw = unsigned()
            return (raw ushr 1) xor -(raw and 1)
        }

        fun int(): Int {
            val v = long()
            if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) {
                throw JournalFormatException("number out of range")
            }
            return v.toInt()
        }

        fun count(): Int {
            val v = int()
            if (v < 0 || v > bytes.size) {
                throw JournalFormatException("bad count")
            }
            return v
        }

        fun text(): String {
            val len = unsigned()
            if (len < 0 || len > bytes.size - pos) {
                throw JournalFormatException("text runs past the record")
            }
            val s = String(bytes, pos, len.toInt(), Charsets.UTF_8)
            pos += len.toInt()
            return s
        }

        fun optionalText(): String? = if (byte() == 1) text() else null

        fun value(): StateValue {
            val generated = when (byte()) {
                0 -> false
                1 -> true
                else -> throw JournalFormatException("bad value flag")
            }
            return StateValue.of(text(), generated)
        }
    }
}

class JournalFormatException(message: String) : Exception(message)
