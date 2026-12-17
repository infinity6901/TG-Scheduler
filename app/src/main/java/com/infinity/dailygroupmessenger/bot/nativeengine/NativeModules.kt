package com.infinity.dailygroupmessenger.bot.nativeengine

import com.infinity.dailygroupmessenger.bot.model.BotConfig
import com.infinity.dailygroupmessenger.bot.model.CleanCopyConfig
import com.infinity.dailygroupmessenger.bot.model.JoinApproverConfig
import com.infinity.dailygroupmessenger.bot.model.KeywordResponderConfig
import com.infinity.dailygroupmessenger.bot.model.NativeModuleType
import com.infinity.dailygroupmessenger.bot.model.QueuePosterConfig
import com.infinity.dailygroupmessenger.bot.nativeengine.modules.CleanCopyModule
import com.infinity.dailygroupmessenger.bot.nativeengine.modules.JoinApproverModule
import com.infinity.dailygroupmessenger.bot.nativeengine.modules.KeywordResponderModule
import com.infinity.dailygroupmessenger.bot.nativeengine.modules.QueuePosterModule
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.io.File

/** Builds a [NativeBotModule] from a stored [BotConfig]. */
object NativeModules {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    fun create(config: BotConfig, workDir: File): NativeBotModule? = when (config.nativeModule) {
        NativeModuleType.JOIN_APPROVER ->
            JoinApproverModule(decode(config.moduleConfigJson, JoinApproverConfig()), workDir)
        NativeModuleType.CLEAN_COPY ->
            CleanCopyModule(decode(config.moduleConfigJson, CleanCopyConfig()))
        NativeModuleType.QUEUE_POSTER ->
            QueuePosterModule(decode(config.moduleConfigJson, QueuePosterConfig()), workDir)
        NativeModuleType.KEYWORD_RESPONDER ->
            KeywordResponderModule(decode(config.moduleConfigJson, KeywordResponderConfig()))
        null -> null
    }

    /** Serializes a typed module config into `BotConfig.moduleConfigJson`. */
    fun <T> encode(serializer: KSerializer<T>, value: T): String = json.encodeToString(serializer, value)

    /** Decodes a typed module config, falling back to defaults when the JSON is blank or invalid. */
    fun <T> decodeOr(raw: String, serializer: KSerializer<T>, fallback: T): T = runCatching {
        if (raw.isBlank()) fallback else json.decodeFromString(serializer, raw)
    }.getOrDefault(fallback)

    private inline fun <reified T> decode(raw: String, fallback: T): T = runCatching {
        json.decodeFromString(serializer<T>(), raw)
    }.getOrDefault(fallback)
}
