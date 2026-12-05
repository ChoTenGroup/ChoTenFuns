package io.github.zzzyyylllty.chotenfun.util

import taboolib.module.configuration.Configuration
import taboolib.library.configuration.ConfigurationSection
import java.io.File
import io.github.zzzyyylllty.chotenfun.util.minimessage.legacyToMiniMessage
import taboolib.common.platform.function.warning

/**
 * Lore格式模板管理器
 * 从 loreformat 文件夹加载预定义的lore模板
 */
object LoreFormatManager {

    private val lock = Any()
    private val templates = mutableMapOf<String, LoreTemplate>()

    /**
     * 加载所有loreformat文件夹中的模板
     */
    fun loadTemplates(resourceDir: File) {
        val loaded = linkedMapOf<String, LoreTemplate>()

        val loreformatDir = File(resourceDir, "loreformat")
        if (loreformatDir.exists() && loreformatDir.isDirectory) {
            loreformatDir.listFiles()?.filter { it.extension.lowercase() in setOf("yml", "yaml") }?.forEach { file ->
                try {
                    val config = Configuration.loadFromFile(file)
                    for (key in config.getKeys(false)) {
                        val templateSection = config.getConfigurationSection(key)
                        if (templateSection != null) {
                            val template = parseTemplate(key, templateSection)
                            val fullKey = "${file.nameWithoutExtension}.$key"
                            // 同 key 跨文件覆盖不再是静默行为: 直接 key 与带文件前缀的 key
                            // 各自查重, 让图鉴里"模板被别的文件顶掉"这种配置笔误可见。
                            if (loaded.containsKey(key)) {
                                warning("[ChoTenFuns] Duplicate lore template key '$key' in ${file.name}: overwrites an earlier definition")
                            }
                            if (loaded.containsKey(fullKey)) {
                                warning("[ChoTenFuns] Duplicate lore template key '$fullKey' in ${file.name}: overwrites an earlier definition")
                            }
                            loaded[fullKey] = template
                            loaded[key] = template // 也可以直接通过key访问（如果没有冲突）
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }
        // Build fully off to the side, then swap: a reload on an async thread
        // must not leave readers seeing a half-cleared template map.
        synchronized(lock) {
            templates.clear()
            templates.putAll(loaded)
        }
    }

    /**
     * 解析模板配置
     */
    private fun parseTemplate(name: String, config: ConfigurationSection): LoreTemplate {
        val description = (config.getString("description") ?: "").legacyToMiniMessage()
        val lines = config.getStringList("lines").map { it.legacyToMiniMessage() }
        return LoreTemplate(name, description, lines)
    }

    /**
     * 获取模板
     * @param format 格式名称，可以是 "common.basic" 或 "basic"（如果无冲突）
     */
    fun getTemplate(format: String): LoreTemplate? {
        synchronized(lock) {
            return templates[format] ?: templates.values.firstOrNull { it.name == format }
        }
    }

    /**
     * 获取模板的lore行
     */
    fun getLoreLines(format: String): List<String>? {
        return getTemplate(format)?.lines
    }

    /**
     * 检查模板是否存在
     */
    fun hasTemplate(format: String): Boolean {
        return getTemplate(format) != null
    }
}

/**
 * Lore模板数据类
 */
data class LoreTemplate(
    val name: String,
    val description: String,
    val lines: List<String>
)