package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.item.ItemTagMatcher

/**
 * 机器 UI 配置 (布局/标题/图标样式)。
 *
 * 布局为 9 列字符行, 字符含义见 [charRoles], 具体过滤表见 [charFilters]。
 */
data class MachineUiConfig(
    val rows: Int = 6,
    val title: String = "<#6d6d76>机器 <#6fb3b0>%machine%",
    /** 布局字符行 (每行 ≤9 字符, 从第 rowOffset 行开始映射) */
    val layout: List<String> = listOf(
        "#########",
        "#I###O###",
        "#I#X#O###",
        "#F#S#E###",
        "#########",
        "#########",
    ),
    /** 布局字符 -> 槽位角色 */
    val charRoles: Map<Char, SlotRole> = mapOf(
        'I' to SlotRole.INPUT,
        'O' to SlotRole.OUTPUT,
        'F' to SlotRole.FUEL,
        'E' to SlotRole.ENERGY,
        'C' to SlotRole.CATALYST,
        'P' to SlotRole.BYPRODUCT,
        'V' to SlotRole.CONTAINER,
        'D' to SlotRole.DISPLAY,
        'L' to SlotRole.LOCKED,
        'U' to SlotRole.UPGRADE,
    ),
    /** 布局字符 -> 过滤 (物品描述列表) */
    val charFilters: Map<Char, List<String>> = emptyMap(),
    /** 布局首行对应的库存行 (0 基) */
    val rowOffset: Int = 0,
    /** 进度显示字符 (进度图标槽, 不放入物品) */
    val progressChar: Char? = 'X',
    /** 能量条字符 (能量图标槽) */
    val energyChar: Char? = 'W',
    /** 状态图标字符 */
    val statusChar: Char? = 'S',
    /** 信息面板字符 */
    val infoChar: Char? = 'N',
    /** 暂停/继续按钮字符 */
    val pauseButtonChar: Char? = 'K',
    /** 红石模式切换按钮字符 */
    val redstoneButtonChar: Char? = 'R',
    /** 自动输出开关按钮字符 */
    val autoOutputButtonChar: Char? = 'A',
    /**
     * 该机器使用的菜单 id (`menus/` 下的定义)。
     *
     * 留空 = 使用全局 `machine` 菜单外观, 图标位置由本机布局决定。
     * 显式指定时采用该菜单的图标位置, 例如 `menu: machine_solar`。
     */
    val menuId: String? = null,
)

/**
 * 一份发电机燃料配置 (标准发电机 / 可变发电机)。
 *
 * 物品 key 与配方一样支持 `material:*` / `chotenfuns:*`, 也可以用物品标签
 * (`#tag`) —— 见 [MachineSlot.normalizeKey]。
 *
 * @property burnTicks 燃烧总时长 (tick)
 * @property generationPerTick 每 tick 发电量 (B); 未声明时回退到机器的默认发电量
 * @property output 燃烧结束后产出到输出槽的物品 (可选)
 * @property outputAmount 产出数量
 * @property byproduct 燃烧结束后产出到副产物槽的物品 (可选)
 * @property byproductAmount 副产物数量
 */
data class MachineFuel(
    val key: String,
    val burnTicks: Long,
    val generationPerTick: Long = -1L,
    val output: String? = null,
    val outputAmount: Int = 1,
    val byproduct: String? = null,
    val byproductAmount: Int = 1,
) {
    val normalized: String = MachineSlot.normalizeKey(key)

    /** 该燃料生效的发电量 (未声明时用 [fallback])。 */
    fun generationOr(fallback: Long): Long = if (generationPerTick >= 0L) generationPerTick else fallback

    companion object {
        /** 解析燃料表: 支持 `物品: 时长` 简写与完整 map 形式。 */
        fun parse(raw: Map<*, *>): MachineFuel? {
            val key = (raw["item"] ?: raw["id"] ?: raw["fuel"])?.toString()?.trim()
            if (key.isNullOrEmpty()) return null
            val burn = ((raw["burn"] ?: raw["burn-ticks"] ?: raw["duration"]) as? Number)?.toLong() ?: 0L
            if (burn <= 0L) return null
            val generation = ((raw["generation"] ?: raw["generation-per-tick"] ?: raw["power"]) as? Number)?.toLong() ?: -1L
            val output = (raw["output"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val byproduct = (raw["byproduct"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            return MachineFuel(
                key = key,
                burnTicks = burn,
                generationPerTick = generation,
                output = output,
                outputAmount = ((raw["output-amount"]) as? Number)?.toInt()?.coerceAtLeast(1) ?: 1,
                byproduct = byproduct,
                byproductAmount = ((raw["byproduct-amount"]) as? Number)?.toInt()?.coerceAtLeast(1) ?: 1,
            )
        }
    }
}

/**
 * 太阳能发电机的采光配置 (plan/电力机器.md: "支持配置根据不同世界/亮度制作的不同发电量")。
 *
 * 最终采光系数 = 世界系数 × (白天 1.0 / 夜晚 [nightFactor])，再乘定义的世界亮度系数
 * (取机器上方天空亮度, 上限 1.0; 实现在 [MachineEnvironment.solarFactor])。
 * 因此 `base` 只在"正午、无遮挡、世界系数 1.0"时全额输出。
 *
 * @property base 全采光时的每 tick 发电量 (B); ≤0 时回退到定义的 generationPerTick
 * @property nightFactor 夜晚系数 (0.0 = 夜间不发电)
 * @property worldFactors 按 **Bukkit 世界名** 覆盖的系数 (如 `world` / `world_nether` /
 * `world_the_end`; 小写匹配, 支持 "*" 通配)
 */
data class SolarConfig(
    val base: Long = -1L,
    val nightFactor: Double = 0.0,
    val worldFactors: Map<String, Double> = emptyMap(),
) {
    /** 该世界下的采光系数 (只含世界配置, 不含昼夜/亮度)。 */
    fun worldFactor(worldId: String): Double {
        if (worldFactors.isEmpty()) return 1.0
        val key = worldId.lowercase()
        worldFactors[key]?.let { return it }
        // 兼容命名空间写法: world <-> minecraft:world 互查
        val short = key.substringAfterLast(':')
        worldFactors[short]?.let { return it }
        if (short != key) {
            worldFactors.entries.firstOrNull { it.key.substringAfterLast(':') == short }?.let { return it.value }
        }
        worldFactors["*"]?.let { return it }
        return 1.0
    }

    /** 该世界的基准发电量 (未配置 base 时回退 [fallback])。 */
    fun baseFor(worldId: String, fallback: Long): Long = if (base >= 0L) base else fallback
}

/**
 * 机器定义 (注册表条目)。由代码构造并注册
 * (内置机器见 `io.github.zzzyyylllty.chotenfun.content.ChoTenContent`):
 *
 * ```kotlin
 * MachineApi.registerMachine(
 *     MachineDefinition.consumer(
 *         id = "electric_furnace",
 *         name = "<#c2a06a>电炉",
 *         type = MachineType.STANDARD,
 *         energyCapacity = 5000,
 *         maxDrawPerTick = 40,
 *         idleDrain = 1,
 *         idleTimeout = 1200,
 *         ui = MachineUiConfig(
 *             rows = 3,
 *             title = "<#c2a06a>电炉",
 *             layout = listOf("#########", "#I#X#O#WS", "#####N#KR"),
 *             charFilters = mapOf('I' to listOf("material:iron_ore")),
 *         ),
 *     )
 * )
 * ```
 *
 * @property name 展示名 (MiniMessage)
 * @property type 机器类型 (plan/电力机器.md 的机器分类)
 * @property group 配方分组 (配方通过 machineType 关联到该 id)
 * @property energyCapacity 内部缓存上限
 * @property maxDrawPerTick 每 tick 最大从电网取电
 * @property idleDrain 待机时每 tick 消耗
 * @property idleTimeout 空闲自动关闭阈值 (tick), 0 = 不自动关闭
 * @property comparatorFill 比较器输出所用的填充比例来源 (energy=缓存电力, output=输出槽)
 * @property generationPerTick 发电机每 tick 发电量 (B)
 * @property generationMultiplier 可变发电机: 发电量系数
 * @property solar 太阳能配置; null = 使用 generationPerTick 作为全采光发电量
 * @property fuels 燃料表 (标准/可变发电机)
 * @property slots 显式槽位 (与 [ui] 的布局字符合并, 显式声明优先)
 * @property ui 菜单布局与图标配置
 */
data class MachineDefinition(
    val id: String,
    val name: String,
    val type: MachineType = MachineType.DEFAULT,
    val group: String = "",
    val energyCapacity: Long = 10_000L,
    val maxDrawPerTick: Long = 100L,
    val idleDrain: Long = 0L,
    val idleTimeout: Long = 0L,
    val comparatorFill: String = "energy",
    val autoOutputAllowed: Boolean = false,
    val generationPerTick: Long = 0L,
    val generationMultiplier: Double = 1.0,
    val solar: SolarConfig? = null,
    val fuels: List<MachineFuel> = emptyList(),
    val slots: List<MachineSlot> = emptyList(),
    val ui: MachineUiConfig = MachineUiConfig(),
) {
    val groupId: String get() = group.ifBlank { id }

    /**
     * 太阳能配置。只有太阳能类型会用到; 其它类型即使写了 `energy.solar`
     * 也不生效 (避免误配置让普通机器"看天吃饭")。
     */
    val solarConfig: SolarConfig? get() = if (type.isSolar) solar else null

    /** 该定义是否消费能量 (用电器且类型允许)。 */
    val consumesEnergy: Boolean get() = type.isConsumer && type.consumesEnergy

    /**
     * 按燃料物品查找燃料配置 (支持物品标签)。
     *
     * [ItemTagMatcher.matches] 的签名是 `(itemKey, tagKey)`: 第一个参数必须是
     * **真实物品 key**, 第二个才是 `#tag`。这里 `itemKey` 来自盘里实际物品
     * (经 [MachineSlot.normalizeKey] 只做前缀改写, `#` 开头的输入保留), 所以
     * `fuelFor("material:coal")` 能命中 `#minecraft:coals` 这种标签条目。
     */
    fun fuelFor(itemKey: String?): MachineFuel? {
        if (itemKey == null) return null
        val normalized = MachineSlot.normalizeKey(itemKey)
        // 调用方传进来的若本身是标签串, 它不是一件"物品", 无从匹配
        if (normalized.startsWith("#")) return null
        return fuels.firstOrNull { it.normalized == normalized }
            ?: fuels.firstOrNull { it.normalized.startsWith("#") && ItemTagMatcher.matches(normalized, it.normalized) }
    }

    companion object {

        /**
         * 便捷构造: 只关心"耗电加工"的机器 (电炉/粉碎机一类)。
         *
         * 内部缓存与取电上限走默认值, 需要精细控制时直接用构造函数。
         */
        fun consumer(
            id: String,
            name: String,
            type: MachineType = MachineType.STANDARD,
            group: String = "",
            energyCapacity: Long = 10_000L,
            maxDrawPerTick: Long = type.defaultMaxDrawPerTick,
            idleDrain: Long = 0L,
            idleTimeout: Long = 0L,
            comparatorFill: String = "energy",
            autoOutput: Boolean = false,
            slots: List<MachineSlot> = emptyList(),
            ui: MachineUiConfig = MachineUiConfig(),
        ): MachineDefinition = MachineDefinition(
            id = id,
            name = name,
            type = type,
            group = group,
            energyCapacity = energyCapacity,
            maxDrawPerTick = maxDrawPerTick,
            idleDrain = idleDrain,
            idleTimeout = idleTimeout,
            comparatorFill = comparatorFill,
            autoOutputAllowed = autoOutput,
            slots = slots,
            ui = ui,
        )

        /**
         * 便捷构造: 发电机。
         *
         * [maxDrawPerTick] 默认 0 —— 发电机不主动从电网取电 (这是定义默认值
         * 100 的反面, 忘记覆盖会让发电机悄悄变成用电器)。
         */
        fun generator(
            id: String,
            name: String,
            type: MachineType = MachineType.FUEL,
            group: String = "",
            energyCapacity: Long = 0L,
            comparatorFill: String = "energy",
            autoOutput: Boolean = false,
            generationPerTick: Long = 0L,
            generationMultiplier: Double = 1.0,
            solar: SolarConfig? = null,
            fuels: List<MachineFuel> = emptyList(),
            slots: List<MachineSlot> = emptyList(),
            ui: MachineUiConfig = MachineUiConfig(),
        ): MachineDefinition = MachineDefinition(
            id = id,
            name = name,
            type = type,
            group = group,
            energyCapacity = energyCapacity,
            maxDrawPerTick = 0L,
            comparatorFill = comparatorFill,
            autoOutputAllowed = autoOutput,
            generationPerTick = generationPerTick,
            generationMultiplier = generationMultiplier,
            solar = solar,
            fuels = fuels,
            slots = slots,
            ui = ui,
        )
    }
}

/**
 * 机器定义注册表 (机器定义注册表 - 实现顺序第 1 步)。
 */
object MachineDefinitionRegistry {

    private val lock = Any()
    private val definitions = LinkedHashMap<String, MachineDefinition>()

    /** 定义 id -> 槽位表缓存 (slotMap 是热路径: 每 tick step 与菜单刷新都会读)。 */
    private val slotMapCache = HashMap<String, SlotMap>()

    val all: List<MachineDefinition>
        get() = synchronized(lock) { definitions.values.toList() }

    /**
     * [all] 的函数形式。
     *
     * 命令 DSL (taboolib) 内 `registry.all` 会被 kotlin.collections 的同名扩展
     * (Array.all / CharSequence.all) 参与重载解析, 报 "receiver type mismatch";
     * 显式方法名可绕开该冲突。
     */
    fun definitions(): List<MachineDefinition> = all

    val size: Int get() = synchronized(lock) { definitions.size }

    fun get(id: String): MachineDefinition? = synchronized(lock) { definitions[id] }

    /** 兼容带/不带命名空间 (chotenfun:xxx / xxx) 的查找。 */
    fun find(id: String): MachineDefinition? =
        get(id) ?: get(id.substringAfter(':'))

    fun register(definition: MachineDefinition) {
        synchronized(lock) {
            definitions[definition.id] = definition
            slotMapCache.remove(definition.id)
        }
    }

    fun clear() = synchronized(lock) {
        definitions.clear()
        slotMapCache.clear()
    }

    /**
     * 注销一台机器 (如文件注册的内容在 reload 时被删除: 删文件 = 删机器);
     * 不存在时返回 false。
     */
    fun unregister(id: String): Boolean = synchronized(lock) {
        val removed = definitions.remove(id) ?: return@synchronized false
        slotMapCache.remove(removed.id)
        true
    }

    /**
     * 由定义构建槽位表: 显式 slots + UI 布局字符合并
     * (显式声明优先, 布局字符补充)。
     * 结果按定义 id 缓存 (register/clear 时失效); 定义视为不可变内容。
     */
    fun slotMap(definition: MachineDefinition): SlotMap =
        synchronized(lock) {
            slotMapCache.getOrPut(definition.id) { buildSlotMap(definition) }
        }

    private fun buildSlotMap(definition: MachineDefinition): SlotMap {
        val fromLayout = SlotMap.fromLayout(
            rows = definition.ui.layout,
            charRoles = definition.ui.charRoles,
            charFilters = definition.ui.charFilters,
            rowOffset = definition.ui.rowOffset,
        )
        val merged = HashMap<Int, MachineSlot>()
        merged.putAll(fromLayout.slots.associateBy { it.index })
        for (slot in definition.slots) merged[slot.index] = slot
        val charToSlot = HashMap(fromLayout.charToSlot)
        // 显式槽位也可能带字符信息: 以 index 反查
        return SlotMap.of(merged.values.toList(), charToSlot)
    }
}
