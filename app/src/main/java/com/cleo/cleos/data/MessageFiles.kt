package com.cleo.cleos.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A file the person sent in the chat. [file] is a name inside [FileStore]'s directory.
 *
 * [text] is what the TA is shown of it, already trimmed to a readable length; null when
 * this kind of file cannot be read (a picture, an archive, an unknown binary). The
 * original is kept either way, so the card can say how big it is and the name it had.
 */
@Serializable
data class MessageFile(
    val file: String,
    val name: String,
    val size: Long,
    val mime: String? = null,
    val text: String? = null,
    /** True when [text] is only the beginning of a longer file. */
    val truncated: Boolean = false,
)

object MessageFiles {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(files: List<MessageFile>): String? = if (files.isEmpty()) null else json.encodeToString(files)

    fun decode(raw: String?): List<MessageFile> =
        if (raw.isNullOrBlank()) emptyList() else runCatching { json.decodeFromString<List<MessageFile>>(raw) }.getOrDefault(emptyList())

    /** "12.3 KB" — what the card under a message shows. */
    fun size(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    }
}
