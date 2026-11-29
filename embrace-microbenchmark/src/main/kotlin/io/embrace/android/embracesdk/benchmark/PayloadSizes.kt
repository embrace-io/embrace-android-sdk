package io.embrace.android.embracesdk.benchmark

import io.embrace.android.embracesdk.internal.payload.Envelope
import io.embrace.android.embracesdk.internal.payload.SessionPartPayload
import io.embrace.android.embracesdk.internal.serialization.EmbraceSerializer
import kotlinx.serialization.SerializationStrategy
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * What a payload weighs: its JSON as the SDK serializes it, and that JSON gzipped.
 */
internal data class PayloadBytes(val json: Long, val gzip: Long) {
    operator fun minus(other: PayloadBytes): PayloadBytes = PayloadBytes(json - other.json, gzip - other.gzip)
}

/**
 * The JSON of [value] as the SDK serializes it, and its size gzipped.
 */
internal fun <T> bytesOfJson(value: T, serializer: SerializationStrategy<T>): PayloadBytes {
    val json = ByteArrayOutputStream().also { EmbraceSerializer().toJson(value, serializer, it) }.toByteArray()
    return PayloadBytes(json.size.toLong(), gzippedSize(json))
}

internal fun bytesOf(envelope: Envelope<SessionPartPayload>): PayloadBytes =
    bytesOfJson(envelope, Envelope.sessionEnvelopeSerializer)

internal fun gzippedSize(bytes: ByteArray): Long {
    val compressed = ByteArrayOutputStream()
    GZIPOutputStream(compressed).use { it.write(bytes) }
    return compressed.size().toLong()
}

/**
 * The bytes the files directly in [folder] hold.
 */
internal fun folderBytes(folder: File): Long = checkNotNull(folder.listFiles()).filter { it.isFile }.sumOf { it.length() }
