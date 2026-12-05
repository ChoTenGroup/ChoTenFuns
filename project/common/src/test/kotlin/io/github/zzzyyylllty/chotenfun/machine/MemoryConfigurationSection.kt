package io.github.zzzyyylllty.chotenfun.machine

import taboolib.library.configuration.ConfigurationSection
import taboolib.module.configuration.Type
import org.yaml.snakeyaml.Yaml
import java.io.File

/**
 * 测试专用的内存 [ConfigurationSection]: 用 SnakeYAML 把 yml 解析成
 * `Map<String, Any?>`, 再以 TabooLib 的 ConfigurationSection 接口对外提供。
 *
 * 为什么需要它: TabooLib 的 [taboolib.module.configuration.Configuration]
 * 实现 (ConfigSection/ConfigFile) 依赖**重定位后**的 nightconfig
 * (`com.electronwill.nightconfig_3_6_7`, 只在服务器运行时由 TabooLib 下载),
 * 单元测试离线环境拿不到, 因此这里自己实现一个只读的 Map 后端。
 *
 * 只实现了 [io.github.zzzyyylllty.chotenfun.machine.MachineFileParser] 用到的
 * 读取方法 (get / contains / getKeys / getConfigurationSection / getValues);
 * 写方法与注释方法抛 [UnsupportedOperationException]。
 */
class MemoryConfigurationSection(
    name: String = "",
    parent: ConfigurationSection? = null,
    private val data: MutableMap<String, Any?> = LinkedHashMap(),
) : ConfigurationSection {

    override var name: String = name
    override val parent: ConfigurationSection? = parent
    override val type: Type = Type.YAML
    override val primitiveConfig: Any get() = data

    companion object {
        /** 从 yml 文件构建。 */
        fun fromFile(file: File): MemoryConfigurationSection {
            val root = file.inputStream().use { Yaml().load<Any?>(it) }
            @Suppress("UNCHECKED_CAST")
            val map = (normalizeKeys(root) as? Map<String, Any?>) ?: LinkedHashMap()
            return MemoryConfigurationSection(name = file.name, data = LinkedHashMap(map))
        }

        /** 从 Map 构建 (嵌套 Map 递归包装)。 */
        fun fromMap(map: Map<String, Any?>, name: String = ""): MemoryConfigurationSection {
            @Suppress("UNCHECKED_CAST")
            val normalized = normalizeKeys(map) as Map<String, Any?>
            return MemoryConfigurationSection(name = name, data = LinkedHashMap(normalized))
        }

        /**
         * SnakeYAML 会把 `53:` 这类键解析成 Integer, 而真实的 TabooLib / Bukkit
         * [ConfigurationSection] 的键一律是 String。这里递归规范化, 避免
         * `getKeys` / `getValues` 迭代时 Integer -> String 强转崩溃。
         */
        private fun normalizeKeys(value: Any?): Any? = when (value) {
            is Map<*, *> -> LinkedHashMap<String, Any?>().apply {
                for ((k, v) in value) {
                    if (k != null) put(k.toString(), normalizeKeys(v))
                }
            }
            is List<*> -> value.map { normalizeKeys(it) }
            else -> value
        }
    }

    // ------------------------------------------------------------- //
    // 基础
    // ------------------------------------------------------------- //



    override fun getKeys(deep: Boolean): Set<String> {
        if (!deep) return data.keys.toSet()
        val out = LinkedHashSet<String>()
        fun walk(prefix: String, map: Map<String, Any?>) {
            for ((k, v) in map) {
                val path = if (prefix.isEmpty()) k else "$prefix.$k"
                out += path
                @Suppress("UNCHECKED_CAST")
                if (v is Map<*, *>) walk(path, v as Map<String, Any?>)
            }
        }
        walk("", data)
        return out
    }

    override fun contains(path: String): Boolean = resolve(path) != null
    override fun isSet(path: String): Boolean = contains(path)

    /** 支持 `a.b.c` 点路径 (兼容 `energy.solar` 这类嵌套访问)。 */
    private fun resolve(path: String): Any? {
        if (!path.contains('.')) return data[path]
        var node: Any? = data
        for (part in path.split('.')) {
            @Suppress("UNCHECKED_CAST")
            node = (node as? Map<String, Any?>)?.get(part) ?: return null
        }
        return node
    }

    override fun get(path: String): Any? = resolve(path)
    override fun get(path: String, def: Any?): Any? = resolve(path) ?: def

    // ------------------------------------------------------------- //
    // 类型化读取
    // ------------------------------------------------------------- //

    override fun getString(path: String): String? = resolve(path)?.toString()
    override fun getString(path: String, def: String?): String? = getString(path) ?: def
    override fun isString(path: String): Boolean = resolve(path) is String

    override fun getInt(path: String): Int = toNumber(path)?.toInt() ?: 0
    override fun getInt(path: String, def: Int): Int = toNumber(path)?.toInt() ?: def
    override fun isInt(path: String): Boolean = resolve(path) is Int

    override fun getBoolean(path: String): Boolean = resolve(path) as? Boolean ?: false
    override fun getBoolean(path: String, def: Boolean): Boolean = resolve(path) as? Boolean ?: def
    override fun isBoolean(path: String): Boolean = resolve(path) is Boolean

    override fun getDouble(path: String): Double = toNumber(path)?.toDouble() ?: 0.0
    override fun getDouble(path: String, def: Double): Double = toNumber(path)?.toDouble() ?: def
    override fun isDouble(path: String): Boolean = resolve(path) is Double || resolve(path) is Float

    override fun getLong(path: String): Long = toNumber(path)?.toLong() ?: 0L
    override fun getLong(path: String, def: Long): Long = toNumber(path)?.toLong() ?: def
    override fun isLong(path: String): Boolean = resolve(path) is Long

    private fun toNumber(path: String): Number? = resolve(path) as? Number

    @Suppress("UNCHECKED_CAST")
    override fun getList(path: String): List<*>? = resolve(path) as? List<*>
    override fun getList(path: String, def: List<*>?): List<*>? = getList(path) ?: def
    override fun isList(path: String): Boolean = resolve(path) is List<*>

    override fun getStringList(path: String): List<String> =
        getList(path)?.mapNotNull { it?.toString() } ?: emptyList()
    override fun getIntegerList(path: String): List<Int> =
        getList(path)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList()
    override fun getBooleanList(path: String): List<Boolean> =
        getList(path)?.mapNotNull { it as? Boolean } ?: emptyList()
    override fun getDoubleList(path: String): List<Double> =
        getList(path)?.mapNotNull { (it as? Number)?.toDouble() } ?: emptyList()
    override fun getFloatList(path: String): List<Float> =
        getList(path)?.mapNotNull { (it as? Number)?.toFloat() } ?: emptyList()
    override fun getLongList(path: String): List<Long> =
        getList(path)?.mapNotNull { (it as? Number)?.toLong() } ?: emptyList()
    override fun getByteList(path: String): List<Byte> =
        getList(path)?.mapNotNull { (it as? Number)?.toByte() } ?: emptyList()
    override fun getCharacterList(path: String): List<Char> =
        getList(path)?.mapNotNull { it?.toString()?.firstOrNull() } ?: emptyList()
    override fun getShortList(path: String): List<Short> =
        getList(path)?.mapNotNull { (it as? Number)?.toShort() } ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    override fun getMapList(path: String): List<Map<*, *>> =
        getList(path)?.mapNotNull { it as? Map<*, *> } ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    override fun getConfigurationSection(path: String): ConfigurationSection? {
        val map = resolve(path) as? Map<String, Any?> ?: return null
        val childName = path.substringAfterLast('.')
        return MemoryConfigurationSection(name = childName, parent = this, data = LinkedHashMap(map))
    }

    override fun isConfigurationSection(path: String): Boolean = resolve(path) is Map<*, *>

    @Suppress("UNCHECKED_CAST")
    override fun getValues(deep: Boolean): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        if (!deep) {
            for ((k, v) in data) {
                out[k] = when (v) {
                    is Map<*, *> -> MemoryConfigurationSection(name = k, parent = this,
                        data = LinkedHashMap(v as Map<String, Any?>))
                    else -> v
                } ?: continue
            }
            return out
        }
        fun walk(prefix: String, map: Map<String, Any?>) {
            for ((k, v) in map) {
                val path = if (prefix.isEmpty()) k else "$prefix.$k"
                @Suppress("UNCHECKED_CAST")
                if (v is Map<*, *>) walk(path, v as Map<String, Any?>) else if (v != null) out[path] = v
            }
        }
        walk("", data)
        return out
    }

    override fun toMap(): Map<String, Any> = LinkedHashMap(data.mapValues { it.value ?: "" })

    // ------------------------------------------------------------- //
    // 未实现 (测试只读)
    // ------------------------------------------------------------- //

    override fun set(path: String, value: Any?): Unit = throw UnsupportedOperationException("read-only test section")
    override fun createSection(path: String): ConfigurationSection = throw UnsupportedOperationException()
    override fun clear(): Unit = throw UnsupportedOperationException()
    override fun getComment(path: String): String? = null
    override fun getComments(path: String): List<String> = emptyList()
    override fun setComment(path: String, comment: String?): Unit = throw UnsupportedOperationException()
    override fun setComments(path: String, comments: List<String>): Unit = throw UnsupportedOperationException()
    override fun addComments(path: String, comments: List<String>): Unit = throw UnsupportedOperationException()
    override fun <T : Enum<T>> getEnum(path: String, type: Class<T>): T? =
        getString(path)?.let { raw -> runCatching { java.lang.Enum.valueOf(type, raw.uppercase()) }.getOrNull() }
    override fun <T : Enum<T>> getEnumList(path: String, type: Class<T>): List<T> =
        getStringList(path).mapNotNull { raw -> runCatching { java.lang.Enum.valueOf(type, raw.uppercase()) }.getOrNull() }
}
