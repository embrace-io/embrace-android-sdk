package io.embrace.android.embracesdk.internal.session.persistence.state

import okio.ByteString
import java.io.IOException

/**
 * What one read of a file of protobuf fields gives: a whole frame, or the reason there is none.
 */
internal sealed class ProtoFrame {

    /**
     * The file ends where a frame would begin.
     */
    object End : ProtoFrame()

    /**
     * The file ends inside a frame, as it does when a process dies mid-write.
     */
    object CutShort : ProtoFrame()

    /**
     * The bytes are not ones the protobuf format allows, so where the frame ends cannot be known.
     */
    object Malformed : ProtoFrame()

    /**
     * The frame would end past the limit on the file's size.
     */
    object PastLimit : ProtoFrame()

    /**
     * Reading the file failed for a reason other than its end.
     */
    class Failed(val cause: IOException) : ProtoFrame()

    class Varint(val fieldNumber: Int, val value: Long) : ProtoFrame()

    class Record(val fieldNumber: Int, val bytes: ByteString) : ProtoFrame()

    /**
     * A length-delimited frame larger than a record may be. Its bytes were passed over, not read.
     */
    class Oversized(val fieldNumber: Int) : ProtoFrame()

    /**
     * A whole frame of a fixed width, which holds nothing this reader looks at.
     */
    class Fixed(val fieldNumber: Int) : ProtoFrame()
}
