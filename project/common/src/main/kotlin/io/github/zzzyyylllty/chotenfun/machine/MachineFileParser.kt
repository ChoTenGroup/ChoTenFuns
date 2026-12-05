package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.logger.warningS
import taboolib.library.configuration.ConfigurationSection
import java.io.File

/**
 * 机器 YML **纯解析器** (与 [MachineFileLoader] 配对):
 *
 * 只依赖 TabooLib 的 [ConfigurationSection] 数据结构, 完全不触碰 Bukkit /
 * TabooLib 平台服务, 因此:
 *  - 服务器端由 [MachineFileLoader] 复用 (注册 + 日志走平台);
 *  - 单元测试可直接解析字符串/文件做离线断言。
 *
 * 解析失败的条目返回 null / 跳过 (由调用方决定记日志)。
 */
object MachineFileParser {

    // ------------------------------------------------------------------ //
    // 机器定义
    // ------------------------------------------------------------------ //

    /**
     * 解析一台机器定义。
     *
     * 用电/发电的区分由 [type] 的能量角色决定: 发电机走
     * [MachineDefinition.generator] 语义 (`max-draw` 固定 0, `capacity` 默认 0),
     * 其余走 [MachineDefinition.consumer] 语义。
     */
    fun parseMachine(id: String, section: ConfigurationSection): MachineDefinition {
        val name = section.getString("name") ?: "<#9a9aa2>$id"
        // 兼容连字符写法 (material-generator) 与历史 id (dynamic_fuel -> dynamic)
        val typeId = section.getString("type")
            ?.trim()?.lowercase()?.replace('-', '_')
            ?.let { if (it == "dynamic_fuel") MachineType.DYNAMIC_FUEL.id else it }
        val type = MachineTypeRegistry.resolve(typeId, "machine '$id'")
        val group = section.getString("group") ?: ""
        val autoOutput = section.getBoolean("auto-output", false)
        val comparatorFill = section.getString("comparator-fill") ?: "energy"

        val energyCapacity = energyLong(section, "capacity", "energy-capacity")
        val maxDraw = energyLong(section, "max-draw", "max-draw-per-tick")
        val idleDrain = energyLong(section, "idle-drain") ?: 0L
        val idleTimeout = energyLong(section, "idle-timeout") ?: 0L
        // 兼容 per-tick / generation / generation-per-tick 写法
        val generationPerTick = generationLong(section, "per-tick", "generation", "generation-per-tick") ?: 0L
        val generationMultiplier = generationDouble(section, "multiplier", "generation-multiplier") ?: 1.0

        val ui = parseUi(section.getConfigurationSection("ui"))
        val slots = parseSlots(section.getList("slots"))
        val solar = parseSolar(section.getConfigurationSection("solar")
            ?: section.getConfigurationSection("energy.solar"))
        val fuels = parseFuels(section.get("fuels"))

        return if (type.isGenerator) {
            MachineDefinition.generator(
                id = id,
                name = name,
                type = type,
                group = group,
                energyCapacity = energyCapacity ?: 0L,
                comparatorFill = comparatorFill,
                autoOutput = autoOutput,
                generationPerTick = generationPerTick,
                generationMultiplier = generationMultiplier,
                solar = solar,
                fuels = fuels,
                slots = slots,
                ui = ui,
            )
        } else {
            MachineDefinition.consumer(
                id = id,
                name = name,
                type = type,
                group = group,
                energyCapacity = energyCapacity ?: 10_000L,
                maxDrawPerTick = maxDraw ?: type.defaultMaxDrawPerTick,
                idleDrain = idleDrain,
                idleTimeout = idleTimeout,
                comparatorFill = comparatorFill,
                autoOutput = autoOutput,
                slots = slots,
                ui = ui,
            )
        }
    }

    /** 读取 `energy.<key>` (兼容顶层平铺写法, 如 `max-draw` 顶层; 支持别名)。 */
    private fun energyLong(section: ConfigurationSection, vararg keys: String): Long? {
        val energy = section.getConfigurationSection("energy")
        for (key in keys) {
            when {
                energy?.contains(key) == true -> return energy.getLong(key)
                section.contains(key) -> return section.getLong(key)
            }
        }
        return null
    }

    /** 读取发电字段: `generation.<key>` / `energy.<key>` / 顶层 `<key>` (兼容全名)。 */
    private fun generationLong(section: ConfigurationSection, vararg keys: String): Long? {
        val generation = section.getConfigurationSection("generation")
        val energy = section.getConfigurationSection("energy")
        for (key in keys) {
            when {
                generation?.contains(key) == true -> return generation.getLong(key)
                energy?.contains(key) == true -> return energy.getLong(key)
                section.contains(key) -> return section.getLong(key)
            }
        }
        return null
    }

    private fun generationDouble(section: ConfigurationSection, vararg keys: String): Double? {
        val generation = section.getConfigurationSection("generation")
        val energy = section.getConfigurationSection("energy")
        for (key in keys) {
            when {
                generation?.contains(key) == true -> return generation.getDouble(key)
                energy?.contains(key) == true -> return energy.getDouble(key)
                section.contains(key) -> return section.getDouble(key)
            }
        }
        return null
    }

    // ------------------------------------------------------------------ //
    // UI / 槽位
    // ------------------------------------------------------------------ //

    /**
     * 解析 `ui` 段。省略时给 [MachineUiConfig] 默认值; 机器菜单统一 6 行。
     *
     * `char-roles` / `char-filters` 的键是布局字符 (单字符字符串); 图标字符
     * (`progress-char` 等) 写空字符串 / `none` 表示禁用。
     */
    fun parseUi(ui: ConfigurationSection?): MachineUiConfig {
        val defaults = MachineUiConfig()
        if (ui == null) return defaults
        val layout = ui.getStringList("layout").takeIf { it.isNotEmpty() } ?: defaults.layout
        val rows = MachineMenuLayout.ROWS
        val charRoles = LinkedHashMap(defaults.charRoles)
        ui.getConfigurationSection("char-roles")?.let { roles ->
            for (key in roles.getKeys(false)) {
                val char = key.singleOrNull() ?: continue
                val role = SlotRole.parse(roles.getString(key)) ?: continue
                charRoles[char] = role
            }
        }
        val charFilters = LinkedHashMap<Char, List<String>>()
        ui.getConfigurationSection("char-filters")?.let { filters ->
            for (key in filters.getKeys(false)) {
                val char = key.singleOrNull() ?: continue
                charFilters[char] = filters.getStringList(key)
            }
        }
        return MachineUiConfig(
            rows = rows,
            title = ui.getString("title") ?: defaults.title,
            layout = layout,
            charRoles = charRoles,
            charFilters = charFilters,
            rowOffset = ui.getInt("row-offset", defaults.rowOffset),
            progressChar = parseChar(ui.getString("progress-char"), defaults.progressChar),
            energyChar = parseChar(ui.getString("energy-char"), defaults.energyChar),
            statusChar = parseChar(ui.getString("status-char"), defaults.statusChar),
            infoChar = parseChar(ui.getString("info-char"), defaults.infoChar),
            pauseButtonChar = parseChar(ui.getString("pause-char"), defaults.pauseButtonChar),
            redstoneButtonChar = parseChar(ui.getString("redstone-char"), defaults.redstoneButtonChar),
            autoOutputButtonChar = parseChar(ui.getString("auto-output-char"), defaults.autoOutputButtonChar),
            menuId = ui.getString("menu")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /** 图标字符: null = 保留默认; 空串/`none`/`null` = 禁用; 否则取首字符。 */
    private fun parseChar(raw: String?, fallback: Char?): Char? {
        if (raw == null) return fallback
        val s = raw.trim()
        if (s.isEmpty() || s.equals("none", true) || s.equals("null", true)) return null
        return s.first()
    }

    /** 解析显式 `slots` 列表 (`- { index: 11, role: input, filter: [...] }`)。 */
    fun parseSlots(raw: List<*>?): List<MachineSlot> {
        if (raw == null) return emptyList()
        val slots = ArrayList<MachineSlot>(raw.size)
        for (entry in raw) {
            val map = entry as? Map<*, *> ?: continue
            val index = (map["index"] as? Number)?.toInt() ?: continue
            val role = SlotRole.parse(map["role"]?.toString()) ?: SlotRole.INPUT
            val filter = (map["filter"] as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
            slots += MachineSlot(
                index = index,
                role = role,
                filter = filter,
                canInput = (map["can-input"] as? Boolean) ?: true,
                canOutput = (map["can-output"] as? Boolean) ?: true,
            )
        }
        return slots
    }

    // ------------------------------------------------------------------ //
    // 太阳能 / 燃料
    // ------------------------------------------------------------------ //

    /** 解析 `solar` (或 `energy.solar`) 段; null 段 = 无太阳能配置。 */
    fun parseSolar(solar: ConfigurationSection?): SolarConfig? {
        if (solar == null) return null
        val factors = LinkedHashMap<String, Double>()
        solar.getConfigurationSection("world-factors")?.let { worlds ->
            for (key in worlds.getKeys(false)) factors[key.lowercase()] = worlds.getDouble(key)
        }
        return SolarConfig(
            base = if (solar.contains("base")) solar.getLong("base") else -1L,
            nightFactor = solar.getDouble("night-factor", 0.0),
            worldFactors = factors,
        )
    }

    /**
     * 解析燃料表, 支持两种写法:
     *
     * ```yaml
     * fuels:                                  # 列表 (完整字段)
     *   - { item: material:coal, burn: 160, generation: 20 }
     * fuels:                                  # map 简写 (key = 物品)
     *   material:coal: 160                    #   数值 = 燃烧时长
     *   material:blaze_rod: { burn: 240, byproduct: material:blaze_powder }
     * ```
     */
    fun parseFuels(raw: Any?): List<MachineFuel> {
        val fuels = ArrayList<MachineFuel>()
        when (raw) {
            is List<*> -> for (entry in raw) {
                when (entry) {
                    is Map<*, *> -> MachineFuel.parse(entry)?.let { fuels += it }
                        ?: warn("Machine fuel entry '$entry' missing item/burn - skipped")
                    is String -> parseFuelShorthand(entry)?.let { fuels += it }
                }
            }
            is ConfigurationSection -> for (key in raw.getKeys(false)) {
                parseFuelEntry(key, raw.get(key))?.let { fuels += it }
            }
            is Map<*, *> -> for ((key, value) in raw) {
                parseFuelEntry(key.toString(), value)?.let { fuels += it }
            }
        }
        return fuels
    }

    /** 字符串简写: `"material:coal*160"` (物品*燃烧时长)。 */
    private fun parseFuelShorthand(raw: String): MachineFuel? {
        val star = raw.lastIndexOf('*')
        if (star <= 0) return null
        val burn = raw.substring(star + 1).trim().toLongOrNull() ?: return null
        if (burn <= 0L) return null
        return MachineFuel(key = raw.substring(0, star).trim(), burnTicks = burn)
    }

    /** map 简写条目: value 为数值 (燃烧时长) 或完整 map。 */
    private fun parseFuelEntry(key: String, value: Any?): MachineFuel? = when (value) {
        is Number -> MachineFuel(key = key, burnTicks = value.toLong()).takeIf { it.burnTicks > 0L }
        is Map<*, *> -> MachineFuel.parse(value + ("item" to key))
        is ConfigurationSection -> MachineFuel.parse(value.getValues(false) + ("item" to key))
        else -> null
    }

    // ------------------------------------------------------------------ //
    // 机器配方 (挂在机器节点的 `recipes` 下)
    // ------------------------------------------------------------------ //

    /**
     * 解析机器节点下的 `recipes` 段。子键是配方 id (不含机器前缀也可以,
     * 全局唯一即可); `machine` 字段可省略, 默认就是所属机器。
     */
    fun parseRecipes(
        definition: MachineDefinition,
        machineSection: ConfigurationSection,
        label: String,
    ): List<MachineRecipe> {
        val section = machineSection.getConfigurationSection("recipes") ?: return emptyList()
        val recipes = ArrayList<MachineRecipe>()
        for (id in section.getKeys(false)) {
            val raw = section.getConfigurationSection(id)
            if (raw == null) {
                warn("Machine file '$label': recipe '$id' of machine '${definition.id}' is not a section - skipped")
                continue
            }
            runCatching { parseRecipe(id, definition.id, raw) }.onFailure {
                warn("Machine file '$label': failed to parse recipe '$id' of machine '${definition.id}': ${it.message}")
            }.getOrNull()?.let { recipes += it }
        }
        return recipes
    }

    /**
     * 解析一条机器配方:
     *
     * ```yaml
     * smelt_iron:
     *   inputs: ["material:iron_ore*2"]   # 字符串 ("key*数量") 或 { item: key, amount: n }
     *   catalyst: material:blaze_rod      # 可选, 不消耗
     *   output: material:iron_ingot
     *   output-amount: 1
     *   byproduct: material:slag          # 可选
     *   duration: 100                     # tick (duration-ticks 亦可)
     *   energy: 200                       # 总耗电 (energy-cost 亦可)
     *   energy-per-tick: 5                # 可选: 每 tick 耗电覆盖
     *   production-per-tick: 1.0          # 可选
     *   priority: 0                       # 可选
     * ```
     */
    fun parseRecipe(id: String, machineType: String, section: ConfigurationSection): MachineRecipe {
        val output = section.getString("output")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("missing 'output'")
        return MachineRecipe(
            id = id,
            machineType = section.getString("machine")?.trim()?.takeIf { it.isNotEmpty() } ?: machineType,
            inputs = parseRecipeItems(section.getList("inputs")),
            catalyst = parseRecipeItem(section.get("catalyst")),
            output = output,
            outputAmount = section.getInt("output-amount", 1).coerceAtLeast(1),
            byproduct = section.getString("byproduct")?.trim()?.takeIf { it.isNotEmpty() },
            byproductAmount = section.getInt("byproduct-amount", 1).coerceAtLeast(1),
            durationTicks = firstLong(section, "duration", "duration-ticks") ?: 100L,
            energyCost = (firstLong(section, "energy", "energy-cost") ?: 0L).coerceAtLeast(0L),
            priority = section.getInt("priority", 0),
            productionPerTick = section.getDouble("production-per-tick", 1.0),
            energyPerTickOverride = firstLong(section, "energy-per-tick")?.coerceAtLeast(0L),
        )
    }

    private fun firstLong(section: ConfigurationSection, vararg keys: String): Long? {
        for (key in keys) if (section.contains(key)) return section.getLong(key)
        return null
    }

    /** 解析输入列表: 字符串 (`"key*数量"`) 或 map (`{ item: key, amount: n }`)。 */
    private fun parseRecipeItems(raw: List<*>?): List<RecipeItem> {
        if (raw == null) return emptyList()
        return raw.mapNotNull { parseRecipeItem(it) }
    }

    private fun parseRecipeItem(raw: Any?): RecipeItem? {
        return when (raw) {
            null -> null
            is String -> raw.trim().takeIf { it.isNotEmpty() }?.let { RecipeItem.parse(it) }
            is Map<*, *> -> {
                val key = (raw["item"] ?: raw["id"] ?: raw["key"])?.toString()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return null
                val amount = (raw["amount"] as? Number)?.toInt()?.coerceAtLeast(1) ?: 1
                RecipeItem(key, amount)
            }
            else -> null
        }
    }

    /** 安全告警 (见 MachineFileLoader.warn 的说明); File 参数预留给未来诊断。 */
    private fun warn(message: String): Result<Unit> = runCatching { warningS(message) }

    // File import 仅为对称性保留占位 (调用方按文件循环时传入)
    @Suppress("unused")
    private fun touch(file: File?) = file
}
