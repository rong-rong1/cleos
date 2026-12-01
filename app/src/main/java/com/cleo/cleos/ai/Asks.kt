package com.cleo.cleos.ai

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * One question the TA asked with choices (ask_user), as the chat card shows it. The card is for
 * the person only — the model never sees it again; whichever option they tap goes to the model
 * as their next message, like any other thing they typed.
 */
@Serializable
data class AskRecord(val question: String, val options: List<String>)

internal object Asks {
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(a: AskRecord): String = json.encodeToString(a)

    fun decode(raw: String): AskRecord? = runCatching { json.decodeFromString<AskRecord>(raw) }.getOrNull()
}
