package io.github.zzzyyylllty.chotenfun.menu

import taboolib.library.configuration.ConfigurationSection

/**
 * 一个菜单定义的完整数据 (纯数据, 平台无关)。
 *
 * 一个菜单文件 = 一个 [MenuDefinition]:
 *
 * ```yaml
 * # menus/guide/main.yml
 * menu:
 *   id: guide_main
 *   type: chest
 *   rows: 6
 *   title: "<#6fb3b0>物品图鉴 <#6d6d76>- <#e4e4e8>分类"
 *   items:            # 本菜单及其子菜单可引用的自定义物品
 *     border: {...}
 *   layout: [...]
 *   slots: {...}
 *   sub-menus:        # 同一文件里嵌套的其他界面 (共享 items)
 *     category: {...}
 * ```
 *
 * 也允许"根节点是菜单"的简写:
 *
 * ```yaml
 * id: shop_main
 * title: "商店"
 * layout: [...]
 * ```
 *
 * @property id 菜单 id (全局唯一; 由 `id` 字段或 `menus/<相对路径>` 推导)
 * @property type 容器类型: `chest` / `storable-chest` / `hopper` / `anvil` / `pageable-chest`
 * @property rows 行数 (1-6; `chest` 省略时取布局行数)
 * @property title 标题 (MiniMessage/legacy)
 * @property items 自定义菜单物品 (id -> 模板)
 * @property defaults 默认图标模板名 (`border` / `next-page` / ... -> items 里的 id)
 * @property actions 角色级默认动作 (`close` / `back` / `next-page` ... -> 动作)
 * @property layout 布局与槽位声明
 * @property subMenus 同文件嵌套的子菜单 (id 为相对 id, 拼接父 id 组成全名)
 * @property children 子菜单全名 -> 定义 (由解析器填充)
 * @property enabled 是否启用
 * @property permission 打开所需权限 (为空不校验; 仅供宿主代码参考)
 * @property sounds 事件音效 (`open` / `click` / `close`)
 * @property source 来源描述 (文件相对路径 + 子节点名), 仅用于日志
 */
data class MenuDefinition(
    val id: String,
    val type: String = TYPE_CHEST,
    val rows: Int = 0,
    val title: String = "<#6d6d76>%menu%",
    val items: Map<String, MenuItemTemplate> = emptyMap(),
    val defaults: Map<String, String> = emptyMap(),
    val actions: Map<MenuSlotRole, MenuAction> = emptyMap(),
    val layout: MenuLayout = MenuLayout(),
    val subMenus: Map<String, MenuDefinition> = emptyMap(),
    val children: Map<String, MenuDefinition> = emptyMap(),
    val enabled: Boolean = true,
    val permission: String? = null,
    val sounds: Map<String, String> = emptyMap(),
    val source: String = "",
    /** 进度条/能量条字符数 (null = 未声明, 由调用方决定默认值)。 */
    val barLength: Int? = null,
    /** 其余未识别的顶层键 (供宿主读取自定义选项, 如 `status.<状态>.status-name`)。
     *  存为纯 Map 树 (不持有父 ConfigurationSection 引用, 避免 YAML 树常驻内存)。 */
    val options: Map<String, Any>? = null,
) {

    /** 按点路径读取自定义选项 (如 `status.idle.status-name`), 不存在返回 null。 */
    fun option(path: String): Any? {
        var node: Any? = options ?: return null
        for (part in path.split('.')) {
            @Suppress("UNCHECKED_CAST")
            node = (node as? Map<String, Any?>)?.get(part) ?: return null
        }
        return node
    }

    /** 按点路径读取字符串自定义选项 (空串视为 null)。 */
    fun optionString(path: String): String? =
        option(path)?.toString()?.takeIf { it.isNotEmpty() }

    /** 最终行数: 显式 rows 优先, 否则按布局推导, 再夹到 1..6。 */
    val resolvedRows: Int
        get() = (if (rows > 0) rows else layout.requiredRows()).coerceIn(1, 6)

    /** 全部格子 (布局展开 + 手工覆盖)。 */
    val slots: List<MenuSlot>
        get() = layout.resolveSlots()

    /** 某个角色占用的全部槽位 (行优先)。 */
    fun slotsOfRole(role: MenuSlotRole): List<Int> = slots.filter { it.role == role }.map { it.index }

    /** 某角色的第一个槽位 (-1 = 该菜单没有这个角色)。 */
    fun firstSlotOfRole(role: MenuSlotRole): Int = slots.firstOrNull { it.role == role }?.index ?: -1

    /** 某个角色的第一份槽位声明。 */
    fun firstDeclOfRole(role: MenuSlotRole): MenuSlot? = slots.firstOrNull { it.role == role }

    /** 静态图标 + 交互都落在这个格子集合里 (用于点击锁定)。 */
    val decoratedIndexes: Set<Int>
        get() = slots.filter { it.role != MenuSlotRole.EMPTY }.map { it.index }.toSet()

    /** 查找自定义物品模板 (先本菜单, 再子菜单继承方)。 */
    fun itemTemplate(name: String?): MenuItemTemplate? {
        if (name.isNullOrBlank()) return null
        return items[name]
    }

    /** 角色对应的默认动作 (没有则 null)。 */
    fun defaultAction(role: MenuSlotRole): MenuAction? = actions[role]

    companion object {
        const val TYPE_CHEST = "chest"
        const val TYPE_STORABLE_CHEST = "storable-chest"
        const val TYPE_HOPPER = "hopper"
        const val TYPE_ANVIL = "anvil"
        const val TYPE_PAGEABLE_CHEST = "pageable-chest"

        /** 规范化菜单 id: 小写, 空格/斜杠 -> `_`。 */
        fun normalizeId(raw: String): String =
            raw.trim().lowercase().replace('\\', '/').replace('/', '_').replace(' ', '_')

        /**
         * 解析一个菜单定义。
         *
         * @param id 菜单 id (默认取 `id` 字段)
         * @param section 菜单段 (根节点或 `menu:`/`sub-menus:` 子节点)
         * @param source 来源描述 (日志用)
         * @param parentItems 父菜单的 `items` 表 (子菜单继承)
         * @param parentId 父菜单 id (子菜单全名 = `<parentId>_<id>`, 如需分别引用)
         */
        fun parse(
            id: String,
            section: ConfigurationSection,
            source: String = "",
            parentItems: Map<String, MenuItemTemplate> = emptyMap(),
            parentId: String? = null,
        ): MenuDefinition {
            val localItems = LinkedHashMap(parentItems)
            section.getConfigurationSection("items")?.let { itemsSection ->
                for (key in itemsSection.getKeys(false)) {
                    val sub = itemsSection.getConfigurationSection(key) ?: continue
                    MenuItemTemplate.parse(key, sub)?.let { localItems[key] = it }
                }
            }

            val defaults = LinkedHashMap<String, String>()
            section.getConfigurationSection("defaults")?.let { defaultsSection ->
                for (key in defaultsSection.getKeys(false)) {
                    defaultsSection.getString(key)?.takeIf { it.isNotBlank() }?.let { defaults[key] = it }
                }
            }

            val actions = LinkedHashMap<MenuSlotRole, MenuAction>()
            section.getConfigurationSection("actions")?.let { actionsSection ->
                for (key in actionsSection.getKeys(false)) {
                    val role = MenuSlotRole.parse(key) ?: continue
                    val raw = actionsSection.get(key) ?: continue
                    when (raw) {
                        is String -> MenuLayout.parseActionList(listOf(raw))?.let { actions[role] = it }
                        is List<*> -> MenuLayout.parseActionList(raw.mapNotNull { it?.toString() })
                            ?.let { actions[role] = it }
                        is ConfigurationSection -> MenuLayout.parseActionSection(raw)?.let { actions[role] = it }
                        is Map<*, *> -> MenuLayout.parseActionValue(raw)?.let { actions[role] = it }
                        else -> Unit
                    }
                }
            }

            val sounds = LinkedHashMap<String, String>()
            section.getConfigurationSection("sounds")?.let { soundsSection ->
                for (key in soundsSection.getKeys(false)) {
                    soundsSection.getString(key)?.takeIf { it.isNotBlank() }?.let { sounds[key] = it }
                }
            }

            val layout = MenuLayout.parse(section)

            val subMenus = LinkedHashMap<String, MenuDefinition>()
            section.getConfigurationSection("sub-menus")?.let { subSection ->
                for (key in subSection.getKeys(false)) {
                    val sub = subSection.getConfigurationSection(key) ?: continue
                    subMenus[key] = parse(
                        id = key,
                        section = sub,
                        source = "$source#sub-menus.$key",
                        parentItems = localItems,
                        parentId = id,
                    )
                }
            }
            section.getConfigurationSection("submenus")?.let { subSection ->
                for (key in subSection.getKeys(false)) {
                    if (subMenus.containsKey(key)) continue
                    val sub = subSection.getConfigurationSection(key) ?: continue
                    subMenus[key] = parse(
                        id = key,
                        section = sub,
                        source = "$source#submenus.$key",
                        parentItems = localItems,
                        parentId = id,
                    )
                }
            }

            val type = (section.getString("type") ?: section.getString("menu-type") ?: TYPE_CHEST)
                .trim().lowercase().replace('_', '-')

            val declaredId = (section.getString("id") ?: section.getString("menu-id"))
                ?.takeIf { it.isNotBlank() }?.let { normalizeId(it) }
                ?: normalizeId(id)

            return MenuDefinition(
                id = declaredId,
                type = type,
                rows = section.getInt("rows", section.getInt("size", 0) / 9),
                title = section.getString("title") ?: "<#6d6d76>%menu%",
                items = localItems,
                defaults = defaults,
                actions = actions,
                layout = layout,
                subMenus = subMenus,
                enabled = section.getBoolean("enabled", true),
                permission = section.getString("permission")?.takeIf { it.isNotBlank() },
                sounds = sounds,
                source = source,
                barLength = (section.getString("bar-length") ?: section.getString("bar_length"))
                    ?.trim()?.toIntOrNull(),
                // 把顶层键复制成纯 Map 树, 切断对父 ConfigurationSection 的引用
                options = sectionToMap(section).takeIf { it.isNotEmpty() },
            )
        }

        /**
         * 把 ConfigurationSection 递归转为纯 Map<String, Any>,
         * 切断对底层 YAML 树 (及其父节点) 的所有引用。
         */
        private fun sectionToMap(section: ConfigurationSection): Map<String, Any> {
            val out = LinkedHashMap<String, Any>()
            for ((k, v) in section.getValues(false)) {
                when (v) {
                    is ConfigurationSection -> out[k] = sectionToMap(v)
                    else -> if (v != null) out[k] = deepCopyValue(v)
                }
            }
            return out
        }

        /**
         * 递归拷贝任意值: Map 树逐层重建, List 逐项拷贝, 其余直接使用 (不可变标量)。
         */
        @Suppress("UNCHECKED_CAST")
        private fun deepCopyValue(v: Any): Any = when (v) {
            is Map<*, *> -> {
                val out = LinkedHashMap<String, Any>()
                for ((mk, mv) in v as Map<*, *>) {
                    if (mk != null && mv != null) out[mk.toString()] = deepCopyValue(mv)
                }
                out
            }
            is List<*> -> v.mapNotNull { if (it != null) deepCopyValue(it) else null }
            else -> v
        }
    }
}
