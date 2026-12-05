package io.github.zzzyyylllty.chotenfun.menu

import io.github.zzzyyylllty.chotenfun.logger.infoS
import io.github.zzzyyylllty.chotenfun.logger.warningS
import taboolib.common.platform.function.getDataFolder
import taboolib.common.platform.function.releaseResourceFolder
import taboolib.module.configuration.Configuration
import java.io.File

/**
 * 菜单 YML 文件注册器 (与 `MachineFileLoader` / `CargoFileLoader` 同构)。
 *
 * 扫描 `dataFolder/menus/` 下全部 `*.yml` / `*.yaml` (**支持任意层级文件夹嵌套**),
 * 每个文件可声明一个或多个菜单 (见 [MenuFileParser])。
 *
 * 菜单 id 推导顺序:
 *  1. 文件里显式写的 `id:` 字段 (最高优先)
 *  2. `menu:` 单菜单写法 -> 用文件名 (`menus/guide/main.yml` -> `guide_main`)
 *  3. `menus:`/多段写法 -> 段名 (`menus:` 下的 key)
 *  4. `sub-menus:` 展开 -> `<父id>_<子名>`
 *
 * reload 语义: 全量重读; 上一轮从文件加载、本轮已消失的 id 会被**注销**
 * (删文件 = 删菜单)。API 注册的菜单不受影响, 但与文件同 id 时文件覆盖 API。
 */
object MenuFileLoader {

    /** 菜单配置目录名 (dataFolder 下)。 */
    const val DIR_NAME = "menus"

    private fun warn(message: String): Result<Unit> = runCatching { warningS(message) }

    /** loadDefault/load 的互斥锁 (保证 unregister + register + fileMenuIds 更新原子化)。 */
    private val loadLock = Any()

    /** 上一轮从文件加载的菜单 id (用于 reload 差量注销)。 */
    @Volatile
    private var fileMenuIds: Set<String> = emptySet()

    /**
     * 从默认目录 (`dataFolder/menus/`) 加载菜单。
     *
     * 目录不存在时先从插件 jar 释放内置示例 (保持目录结构), 随后递归扫描。
     * @return 注册的菜单数量
     */
    fun loadDefault(): Int {
        val dir = File(getDataFolder(), DIR_NAME)
        if (!dir.exists()) {
            runCatching { releaseResourceFolder(DIR_NAME, false) }
                .onFailure { warn("Failed to release default menu files: ${it.message}") }
        }
        if (!dir.isDirectory) {
            warn("Menu directory '${dir.absolutePath}' missing - no menus loaded from files")
            return 0
        }
        return load(dir)
    }

    /**
     * 递归扫描 [dir] 下全部 yml 文件并注册。
     *
     * 先解析完全部文件再统一注册, 因此跨文件的 `menu: <id>` 跳转顺序无关。
     */
    fun load(dir: File): Int = synchronized(loadLock) {
        val files = dir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in setOf("yml", "yaml") }
            .sortedBy { it.relativeTo(dir).path }
            .toList()

        val menus = LinkedHashMap<String, MenuDefinition>()
        for (file in files) {
            parseFile(file, dir).forEach { (id, def) -> menus[id] = def }
        }

        // 注销上一轮文件注册、本轮已消失的菜单 (删文件/删节点即删菜单)。
        // 差量注销 + 注册 + fileMenuIds 更新都在锁内, 避免并发 reload 时
        // 出现"先注销后又被旧集合补注册"的中间态。
        (fileMenuIds - menus.keys).forEach { MenuRegistry.unregister(it) }
        menus.values.forEach { MenuRegistry.register(it) }
        fileMenuIds = menus.keys.toSet()

        infoS("Loaded ${menus.size} menus from ${files.size} file(s) in '${dir.name}/'")
        menus.size
    }

    /**
     * 解析单个菜单文件。
     *
     * @param baseDir 扫描根目录 (仅用于日志里的相对路径), 可为 null
     * @return 菜单全名 -> 定义; 解析失败的条目跳过并告警
     */
    fun parseFile(file: File, baseDir: File? = null): Map<String, MenuDefinition> {
        val relative = baseDir?.let { runCatching { file.relativeTo(it).path }.getOrNull() } ?: file.name
        val label = relative.replace('\\', '/')
        val config = runCatching { Configuration.loadFromFile(file) }.getOrElse {
            warn("Failed to parse menu file '$label': ${it.message}")
            return emptyMap()
        }
        // 用"相对路径去扩展名 + 斜杠转下划线"作为默认 id, 保证不同文件夹下的
        // 同名文件 (guide/main.yml 与 shop/main.yml) 不会互相覆盖。
        val defaultId = MenuDefinition.normalizeId(
            relative.removeSuffix(".yml").removeSuffix(".yaml")
        )
        return MenuFileParser.parseFile(config, label) { nodeName ->
            if (nodeName == "menu") defaultId else MenuDefinition.normalizeId("${defaultId}_$nodeName")
        }
    }
}
