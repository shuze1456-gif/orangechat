/*
 * 橘瓣 OrangeChat
 * 衍生自 RikkaHub (https://github.com/rikkahub/rikkahub)，原作者 RE
 * 本项目基于 GNU AGPL v3 开源，详见根目录 LICENSE 文件
 */

package me.rerere.rikkahub.data.datastore.migration

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.JsonInstant

private const val TAG = "SettingsJsonMigrator"

/**
 * 对备份文件中的 settings.json 应用与 DataStore migration 相同的迁移逻辑。
 *
 * DataStore migration 作用于分散的 key-value 存储，而备份文件中的 settings.json
 * 是整个 [me.rerere.rikkahub.data.datastore.Settings] 对象的序列化结果。
 * 此工具类负责在反序列化前对旧格式的 JSON 执行等价的迁移操作。
 */
object SettingsJsonMigrator {

    /**
     * 对 settings JSON 字符串依次应用所有版本的迁移。
     * 若发生异常则返回原始 JSON，不中断恢复流程。
     */
    fun migrate(settingsJson: String): String {
        return runCatching {
            val root = JsonInstant.parseToJsonElement(settingsJson).jsonObject.toMutableMap()

            // V0: 兼容旧版 RikkaHub/OpenAI 提供商类型名。
            // 旧备份使用 "chatgpt"，当前版本对应的类型名为 "openai"。
            root["providers"]?.let { element ->
                val providers = element as? JsonArray ?: return@let
                root["providers"] = JsonArray(providers.map { provider ->
                    val obj = provider as? JsonObject ?: return@map provider
                    if (obj["type"]?.jsonPrimitive?.content == "chatgpt") {
                        JsonObject(obj.toMutableMap().apply {
                            put("type", JsonPrimitive("openai"))
                        })
                    } else {
                        provider
                    }
                })
            }

            // V1: 修复 mcpServers 中全限定类名的 type 字段
            root["mcpServers"]?.let { element ->
                val migrated = migrateMcpServersJson(JsonInstant.encodeToString(element))
                root["mcpServers"] = JsonInstant.parseToJsonElement(migrated)
            }

            // V2: 修复 assistants 中 UIMessagePart 的 type 字段
            root["assistants"]?.let { element ->
                val migrated = migrateAssistantsJson(JsonInstant.encodeToString(element))
                root["assistants"] = JsonInstant.parseToJsonElement(migrated)
            }

            // V2.1: 丢弃当前版本无法识别的旧版本地工具选项。
            // 例如旧备份中的 "screen_time" 已被移除；保留它会导致整个设置恢复失败。
            val supportedLocalToolTypes = setOf(
                "javascript_engine",
                "time_info",
                "clipboard",
                "tts",
                "request_voice_call",
                "ask_user",
                "sms",
                "calendar",
                "web_fetch",
                "list_zip_contents",
                "check_token_usage",
                "allow_skip_reply",
                "workflows",
                "screen_automation",
                "ssh",
            )
            root["assistants"]?.let { element ->
                val assistants = element as? JsonArray ?: return@let
                root["assistants"] = JsonArray(assistants.map { assistant ->
                    val obj = assistant as? JsonObject ?: return@map assistant
                    val localTools = obj["localTools"] as? JsonArray ?: return@map assistant
                    JsonObject(obj.toMutableMap().apply {
                        put("localTools", JsonArray(localTools.filter { tool ->
                            val type = (tool as? JsonObject)
                                ?.get("type")
                                ?.jsonPrimitive
                                ?.content
                            type in supportedLocalToolTypes
                        }))
                    })
                })
            }

            // V3: 将 assistants 中内嵌的 quickMessages 提取为全局 quickMessages
            root["assistants"]?.let { element ->
                val (migratedAssistants, extractedQuickMessages) =
                    migrateAssistantsQuickMessages(JsonInstant.encodeToString(element))
                root["assistants"] = JsonInstant.parseToJsonElement(migratedAssistants)

                if (extractedQuickMessages.isNotEmpty()) {
                    val existing = root["quickMessages"]
                    val existingArray = existing?.let {
                        runCatching { JsonInstant.parseToJsonElement(JsonInstant.encodeToString(it)) as? JsonArray }.getOrNull()
                    } ?: JsonArray(emptyList())
                    val existingIds = existingArray.mapNotNull {
                        (it as? JsonObject)?.get("id")?.toString()?.trim('"')
                    }.toSet()
                    val merged = JsonArray(
                        existingArray + extractedQuickMessages.filter { e ->
                            val id = (e as? JsonObject)?.get("id")?.toString()?.trim('"')
                            id != null && id !in existingIds
                        }
                    )
                    root["quickMessages"] = merged
                }
            }

            JsonInstant.encodeToString(JsonObject(root))
        }.onFailure {
            Log.e(TAG, "migrate: Failed to migrate settings JSON, using original", it)
        }.getOrDefault(settingsJson)
    }
}
