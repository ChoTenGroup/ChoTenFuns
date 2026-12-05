package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.logger.warningS

/**
 * 机器能量角色 (plan/电力机器.md):
 *
 *  - CONSUMER: 用电器, 从电网/内部缓存取电
 *  - GENERATOR: 发电机, 向所在电网注入能量
 */
enum class MachineEnergyRole(val key: String) {
    CONSUMER("consumer"),
    GENERATOR("generator");

    companion object {
        fun parse(value: String?): MachineEnergyRole? =
            value?.trim()?.lowercase()?.let { v -> values().firstOrNull { it.key == v } }
    }
}

/** 机器类型在消耗/发电之外的特殊标记 (可组合)。 */
enum class MachineTrait(val key: String) {
    /** 太阳能: 采光受世界与上方遮挡限制 */
    SOLAR("solar");

    companion object {
        fun parse(value: String?): MachineTrait? =
            value?.trim()?.lowercase()?.let { v -> values().firstOrNull { it.key == v } }
    }
}

/**
 * 机器类型。内置 6 种对应 plan/电力机器.md 的机器分类, 同时支持运行时注册新类型。
 *
 * 处理器 (handler) 通过 [MachineTypeRegistry.registerHandler] 挂到类型上,
 * 负责该类型独有的运行逻辑 (如发电机的燃烧、太阳能的采光)。
 *
 * 动态注册新类型:
 * ```kotlin
 * val reactor = MachineType.of(
 *     id = "reactor", energyRole = MachineEnergyRole.GENERATOR,
 *     // ... 逐字段覆盖默认值 (见 MachineType.of)
 * )
 * MachineTypeRegistry.register(reactor)
 * MachineTypeRegistry.registerHandler("reactor", MyReactorHandler)
 * ```
 * 各类型的 [fallback] 决定没有处理器时的兜底状态。
 */
data class MachineType(
    /** 类型 id (小写, 可带命名空间) */
    val id: String,
    /** 展示名 (MiniMessage, 可含 %type% 占位) */
    val name: String,
    /** 能量角色: 取电 / 发电 */
    val energyRole: MachineEnergyRole,
    /**
     * 定义未显式声明配方时, 该类型是否允许"无配方开工"。
     * 材料生成器 = true (只输出物品, 不消耗输入)。
     */
    val recipeOptional: Boolean = false,
    /**
     * 定义未显式声明 energy.max-draw 时的默认值。
     * 发电机 = 0 (发电机组默认不从内部缓存抽电, 见 [MachineTypeRegistry] 说明)。
     */
    val defaultMaxDrawPerTick: Long = 100L,
    /** 该类型机器的发电量是否由数据动态决定 (可变发电机) */
    val dynamicGeneration: Boolean = false,
    /** 该类型机器的发电量是否随燃烧推进而变化 (燃料发电机的燃烧过程) */
    val generationFollowsBurn: Boolean = false,
    /** 用电器: 该类型机器是否消耗能量 (可变耗能机器 = false, 只用配方动态取值) */
    val consumesEnergy: Boolean = true,
    /** 特殊标记 */
    val traits: Set<MachineTrait> = emptySet(),
    /** 兜底状态 (无处理器时使用) */
    val fallback: MachineStatus = MachineStatus.IDLE,
) {
    val key: String get() = id

    /** 是否为用电器 */
    val isConsumer: Boolean get() = energyRole == MachineEnergyRole.CONSUMER

    /** 是否为发电机 */
    val isGenerator: Boolean get() = energyRole == MachineEnergyRole.GENERATOR

    /** 是否太阳能 (采光受世界/遮挡影响) */
    val isSolar: Boolean get() = MachineTrait.SOLAR in traits

    override fun toString(): String = "MachineType($id)"

    companion object {

        /** 标准机器: 用电器, 有配方, 能量消耗按配方固定值结算。 */
        val STANDARD = MachineType(
            id = "standard",
            name = "<#9a9aa2>标准机器",
            energyRole = MachineEnergyRole.CONSUMER,
        )

        /** 可变耗能机器: 用电器, 配方匹配时即时结算动态能量。 */
        val VARIABLE = MachineType(
            id = "variable",
            name = "<#9a9aa2>可变耗能机器",
            energyRole = MachineEnergyRole.CONSUMER,
        )

        /** 材料生成器: 用电器, 只输出物品 (无配方开工)。 */
        val MATERIAL_GENERATOR = MachineType(
            id = "material_generator",
            name = "<#9a9aa2>材料生成器",
            energyRole = MachineEnergyRole.CONSUMER,
            recipeOptional = true,
        )

        /** 太阳能发电机: 发电机, 发电量取决于世界/亮度/遮挡。 */
        val SOLAR = MachineType(
            id = "solar",
            name = "<#9a9aa2>太阳能发电机",
            energyRole = MachineEnergyRole.GENERATOR,
            defaultMaxDrawPerTick = 0L,
            dynamicGeneration = true,
            traits = setOf(MachineTrait.SOLAR),
        )

        /** 标准发电机: 发电机, 燃料 → 固定发电量 (按燃料配置燃烧时长)。 */
        val FUEL = MachineType(
            id = "fuel",
            name = "<#9a9aa2>标准发电机",
            energyRole = MachineEnergyRole.GENERATOR,
            defaultMaxDrawPerTick = 0L,
            generationFollowsBurn = true,
        )

        /** 可变发电机: 发电机, 每 tick 发电量按定义与燃料动态取值。 */
        val DYNAMIC_FUEL = MachineType(
            id = "dynamic",
            name = "<#9a9aa2>可变发电机",
            energyRole = MachineEnergyRole.GENERATOR,
            defaultMaxDrawPerTick = 0L,
            dynamicGeneration = true,
            generationFollowsBurn = true,
        )

        /** 内置类型 (注册表预置, 顺序即展示顺序)。 */
        val BUILT_IN: List<MachineType> = listOf(
            STANDARD, VARIABLE, MATERIAL_GENERATOR, SOLAR, FUEL, DYNAMIC_FUEL,
        )

        /** 未显式声明 `type` 时的默认类型。 */
        val DEFAULT: MachineType get() = STANDARD

        /** 按 id 构造一个新类型 (字段默认值取自标准机器)。 */
        fun of(
            id: String,
            name: String = "<#9a9aa2>$id",
            energyRole: MachineEnergyRole = MachineEnergyRole.CONSUMER,
            recipeOptional: Boolean = false,
            defaultMaxDrawPerTick: Long = 100L,
            dynamicGeneration: Boolean = false,
            generationFollowsBurn: Boolean = false,
            consumesEnergy: Boolean = true,
            traits: Set<MachineTrait> = emptySet(),
            fallback: MachineStatus = MachineStatus.IDLE,
        ): MachineType = MachineType(
            id = id,
            name = name,
            energyRole = energyRole,
            recipeOptional = recipeOptional,
            defaultMaxDrawPerTick = defaultMaxDrawPerTick,
            dynamicGeneration = dynamicGeneration,
            generationFollowsBurn = generationFollowsBurn,
            consumesEnergy = consumesEnergy,
            traits = traits,
            fallback = fallback,
        )
    }
}

/**
 * 机器类型处理器: 类型独有的运行逻辑。
 *
 * [step] 在 [MachineProcessor] 完成基础结算 (定义校验/暂停/红石/休眠/电网供电)
 * 之后、燃料驱动与配方流程之前调用; 返回非 null 表示"本 tick 由处理器接管",
 * 处理器须自行设置状态并返回本 tick 的 [MachineProcessor.StepResult]。
 * 例如太阳能处理器在无采光时直接把机器置为 [MachineStatus.NO_POWER]。
 */
interface MachineTypeHandler {
    /** 处理器 key (日志/调试用) */
    val key: String

    fun step(context: MachineStepContext): MachineProcessor.StepResult?
}

/**
 * 一次 [MachineProcessor.step] 的上下文。处理器通过它读取定义/槽位,
 * 并用 [status] / [gridGained] / [gridDrawn] 回报本 tick 的结算结果。
 */
class MachineStepContext internal constructor(
    val machine: MachineInstance,
    val definition: MachineDefinition,
    val type: MachineType,
    val tick: Long,
    /** 本 tick 开始时机器状态 */
    val previous: MachineStatus,
    /** 本 tick 从电网抽取的能量 (燃料发电前) */
    internal var gridDrawn: Long,
    /** 本 tick 共享的电网抽取预算 (max-draw) */
    internal var drawBudget: Long,
    /** 本 tick 剩余的生产预算 (job.productionPerTick 仍会被扣除的部分) */
    internal var productionRemaining: Int,
) {
    /** 本 tick 向电网注入的能量 */
    var gridGained: Long = 0L
        private set

    /**
     * 本 tick 发电量 (B/tick)。
     *
     * 可变发电机/太阳能等"动态发电量"类型用它回写: 处理器或燃料驱动算出
     * 本 tick 实际发电多少, 供 UI / 命令 / 事件展示 (与真正注入电网的量区分 ——
     * 电网已满时注入会被截断, 但发电量仍然是配置值)。
     */
    var generationPerTick: Long = 0L

    /** 是否由处理器接管本 tick 的状态 (false = 状态由 step 的主流程决定) */
    var statusOverridden: Boolean = false
        private set

    /** 处理器可选: 覆盖本 tick 的状态与消息 */
    var statusMessage: String? = null

    /** 覆盖本 tick 的状态 (接管本 tick) */
    fun status(status: MachineStatus) {
        machine.state.status = status
        machine.state.lastStatusChangeTick = tick
        statusOverridden = true
    }

    /** 报告本 tick 从电网抽取的能量 (共享 max-draw 预算) */
    fun draw(amount: Long) {
        gridDrawn += amount.coerceAtLeast(0L)
        drawBudget = (drawBudget - amount).coerceAtLeast(0L)
    }

    /** 报告本 tick 注入电网的能量 */
    fun generate(amount: Long) {
        if (amount > 0L) gridGained += amount
    }

    /** 扣减本 tick 剩余的生产预算, 返回实际扣减量 */
    fun consumeProduction(amount: Int): Int {
        val taken = minOf(amount.coerceAtLeast(0), productionRemaining)
        productionRemaining -= taken
        return taken
    }

    /** 本 tick 剩余的生产预算 */
    fun productionBudget(): Int = productionRemaining

    /** 当前内部缓存电力 */
    fun storedEnergy(): Long = machine.state.storedEnergy

    /** 增减内部缓存电力 (不越界) */
    fun addEnergy(amount: Long) {
        machine.state.storedEnergy = (machine.state.storedEnergy + amount)
            .coerceIn(0L, definition.energyCapacity)
    }

    /** 按角色取槽位 */
    fun slots(role: SlotRole): List<MachineSlot> = machine.slotMap.byRole(role)
}

/**
 * 机器类型注册表。内置 6 种类型在类初始化时预置; 允许运行时 [register] 新类型
 * 与 [registerHandler] 新处理器 (动态注册需求)。定义注册表变更后调用
 * [rebuildIndex] 刷新 类型 -> 定义 索引。
 */
object MachineTypeRegistry {

    private val lock = Any()
    private val types = LinkedHashMap<String, MachineType>()
    private val handlers = HashMap<String, MutableList<MachineTypeHandler>>()
    private val index = HashMap<String, List<MachineDefinition>>()
    private val warnedNoHandler = HashSet<String>()

    init {
        for (type in MachineType.BUILT_IN) types[type.id] = type
        registerDefaultHandlers()
    }

    /** 已注册类型 (注册顺序) */
    fun all(): List<MachineType> = synchronized(lock) { types.values.toList() }

    fun size(): Int = synchronized(lock) { types.size }

    fun get(id: String?): MachineType? {
        val key = id?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return synchronized(lock) { types[key] ?: types[key.substringAfter(':')] }
    }

    /** 解析类型; 未知类型告警一次后回退到 [MachineType.DEFAULT] (不会禁用机器)。 */
    fun resolve(id: String?, context: String): MachineType {
        if (id.isNullOrBlank()) return MachineType.DEFAULT
        val key = id.trim().lowercase()
        val found = synchronized(lock) { types[key] ?: types[key.substringAfter(':')] }
        if (found != null) return found
        val firstTime = synchronized(lock) { warnedNoHandler.add(key) }
        if (firstTime) {
            // warningS 走 taboolib 的 submitAsync, 需要 Bukkit 运行时;
            // 单元测试/早期启动阶段没有平台服务, 直接调用会抛异常。
            runCatching {
                warningS(
                    "[ChoTenFuns] Unknown machine type '$id' ($context) - falling back to '${MachineType.DEFAULT.id}'." +
                        " Register it via MachineTypeRegistry.register(type) before content load."
                )
            }
        }
        return MachineType.DEFAULT
    }

    /** 注册/覆盖类型。 */
    fun register(type: MachineType) = synchronized(lock) {
        types[type.id] = type
        index.clear()
    }

    /** 挂载类型处理器 (同 key 覆盖)。 */
    fun registerHandler(typeId: String, handler: MachineTypeHandler) = synchronized(lock) {
        val list = handlers.getOrPut(typeId.trim().lowercase()) { ArrayList(2) }
        list.removeAll { it.key == handler.key }
        list.add(handler)
    }

    /** 卸载类型处理器。 */
    fun unregisterHandler(typeId: String, handlerKey: String) = synchronized(lock) {
        handlers[typeId.trim().lowercase()]?.removeAll { it.key == handlerKey }
    }

    /** 某类型已安装的处理器 */
    fun handlersOf(type: MachineType): List<MachineTypeHandler> =
        synchronized(lock) { handlers[type.id]?.toList() ?: emptyList() }

    /** 定义索引: 某类型下已注册的机器定义 */
    fun machinesOf(type: MachineType): List<MachineDefinition> =
        synchronized(lock) { index[type.id] ?: emptyList() }

    fun machineCount(type: MachineType): Int = machinesOf(type).size

    /** 定义注册表变更后重建 类型 -> 定义 索引。 */
    fun rebuildIndex(definitions: List<MachineDefinition>) {
        synchronized(lock) {
            index.clear()
            for (definition in definitions) {
                index.getOrPut(definition.type.id) { ArrayList(4) }.let { (it as ArrayList).add(definition) }
            }
        }
    }

    /** 清空自定义类型与处理器 (单元测试用)。 */
    fun reset() {
        synchronized(lock) {
            types.clear()
            handlers.clear()
            index.clear()
            warnedNoHandler.clear()
            for (type in MachineType.BUILT_IN) types[type.id] = type
            registerDefaultHandlers()
        }
    }

    // ------------------------------------------------------------------ //

    /**
     * 内置处理器。
     *
     * 太阳能发电机: 采光由 [MachineEnvironment.solarFactor] 提供 (世界维度/昼夜/亮度/遮挡),
     * 取不到采光 (服务端未安装相应环境实现) 时按"全天候采光"回退, 避免机器无声停机。
     */
    private fun registerDefaultHandlers() {
        registerHandler(MachineType.SOLAR.id, SolarMachineHandler)
    }
}

/**
 * 太阳能处理器: 依据采光系数把发电量折算成实际注入电网的能量。
 *
 *  - 采光系数 0 -> 本 tick 无发电, 状态 [MachineStatus.BLOCKED] (被遮挡/夜间)
 *  - 采光系数 ∈ (0,1] -> 发电量 = generationPerTick × 系数
 */
object SolarMachineHandler : MachineTypeHandler {

    override val key: String = "solar"

    override fun step(context: MachineStepContext): MachineProcessor.StepResult? {
        val def = context.definition
        val factor = context.machine.environment.solarFactor(context.machine.key) ?: 1.0
        val worldName = context.machine.environment.worldName(context.machine.key.worldId)
        // 基准发电量: solar.base (该世界) 优先, 否则回退定义发电量 × 系数
        val base = def.solarConfig?.baseFor(worldName, def.generationPerTick)
            ?: def.generationPerTick
        val worldFactor = def.solarConfig?.worldFactor(worldName) ?: 1.0
        if (factor <= 0.0) {
            context.status(MachineStatus.BLOCKED)
            context.statusMessage = "no-sunlight"
            return null
        }
        val produced = (base * worldFactor * factor).toLong().coerceAtLeast(0L)
        context.generationPerTick = produced
        if (produced > 0L) {
            // 电网已满: 不记账、不注入, 明确报"存不进去"而不是假装在发电。
            if (!context.machine.environment.canAcceptGeneration(context.machine.key)) {
                context.status(MachineStatus.BLOCKED)
                context.statusMessage = "grid-full"
                return null
            }
            // 记账口径为标称发电量; 实际入池量由电网按容量夹紧
            context.machine.environment.generateToGrid(context.machine.key, produced)
            context.generate(produced)
        }
        return null
    }
}
