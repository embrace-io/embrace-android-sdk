package io.embrace.android.embracesdk.internal.logs.attachments

/**
 * Enumerates the states where an attachment could not be added to a log record.
 */
enum class AttachmentErrorCode(val value: String) {
    AttachmentTooLarge("ATTACHMENT_TOO_LARGE"),
    OverMaxAttachments("OVER_MAX_ATTACHMENTS"),
    Unknown("UNKNOWN"),
}
