package io.github.zzzyyylllty.chotenfun.machine

/**
 * 机器运行状态 (需求规格的七态)。
 */
enum class MachineStatus(val key: String) {
    /** 空闲 */
    IDLE("idle"),
    /** 运行 */
    RUNNING("running"),
    /** 缺能量 */
    NO_POWER("no_power"),
    /** 缺输入 */
    NO_INPUT("no_input"),
    /** 输出满 */
    OUTPUT_FULL("output_full"),
    /** 堵塞 (副产物/容器满导致无法继续) */
    BLOCKED("blocked"),
    /** 错误 */
    ERROR("error");

    companion object {
        fun parse(value: String?): MachineStatus? =
            value?.trim()?.lowercase()?.let { v -> values().firstOrNull { it.key == v || it.name.equals(v, ignoreCase = true) } }
    }
}

/** 红石控制模式。 */
enum class RedstoneMode(val key: String) {
    /** 忽略红石 */
    IGNORE("ignore"),
    /** 有红石信号时运行 */
    ON("on"),
    /** 无红石信号时运行 */
    OFF("off");

    fun next(): RedstoneMode = when (this) {
        IGNORE -> ON
        ON -> OFF
        OFF -> IGNORE
    }

    companion object {
        fun parse(value: String?): RedstoneMode =
            value?.trim()?.lowercase()?.let { v -> values().firstOrNull { it.key == v || it.name.equals(v, ignoreCase = true) } }
                ?: IGNORE
    }
}

/** 一个进行中的加工任务快照 (持久化单位)。 */
data class MachineJob(
    /** 配方 ID */
    val recipeId: String,
    /** 已进行的 tick 数 */
    var progress: Long = 0L,
    /** 总 tick 数 (启动时快照, 升级变化不影响进行中的任务) */
    val totalTicks: Long,
    /** 每 tick 能量消耗 (启动时快照) */
    val energyPerTick: Long,
    /**
     * 每 tick 的生产预算 (物品产出数量, 允许小数如 0.5)。
     *
     * 标准机器 = 1.0 (每 tick 推进一格进度); 材料生成器 / 可变耗能机器按数据
     * 声明产出速率, 完成时按已累计的预算发放产物。0 或负数 = 按 1.0 处理。
     * 启动时快照, 任务进行中改配置不影响当前任务。
     */
    val productionPerTick: Double = 1.0,
) {
    val progressRatio: Double
        get() = if (totalTicks <= 0) 0.0 else (progress.toDouble() / totalTicks).coerceIn(0.0, 1.0)

    /** 每 tick 生产速率 (0 或负数视为 1, 兼容旧持久化数据)。 */
    val productionRate: Double get() = if (productionPerTick <= 0.0) 1.0 else productionPerTick
}

/**
 * 一个进行中的燃料燃烧快照 (标准发电机 / 可变发电机, 持久化单位)。
 *
 * @property fuelKey 燃料物品 key (规范化)
 * @property remainingTicks 剩余燃烧 tick
 * @property totalTicks 本次燃烧总时长 (进度条分母)
 * @property generationPerTick 本 tick 发电量 (启动时快照; 可变发电机按燃料取值)
 * @property output 燃烧结束后的产出 (可选)
 * @property outputAmount 产出数量
 * @property byproduct 燃烧结束后的副产物 (可选)
 * @property byproductAmount 副产物数量
 */
data class MachineBurn(
    val fuelKey: String,
    var remainingTicks: Long,
    val totalTicks: Long,
    val generationPerTick: Long,
    val output: String? = null,
    val outputAmount: Int = 1,
    val byproduct: String? = null,
    val byproductAmount: Int = 1,
) {
    val progressRatio: Double
        get() = if (totalTicks <= 0) 0.0 else (1.0 - remainingTicks.toDouble() / totalTicks).coerceIn(0.0, 1.0)

    val isActive: Boolean get() = remainingTicks > 0L
}

/**
 * 机器实例运行时数据。全部主线程访问 (调度器保证), 无需加锁。
 * 持久化经 [MachineCodec] 转换为 NBT。
 *
 * @property storedEnergy 机器内部缓存电力 (B)
 * @property job 进行中的任务; null = 无任务
 * @property pendingOutput 已完成待输出槽的成品 (槽满时滞留)
 * @property pendingByproduct 已完成待入副产物槽的副产物
 * @property paused 玩家手动暂停
 * @property redstoneMode 红石控制模式
 * @property status 最近一次处理后的状态 (供 UI/比较器展示)
 * @property idleTicks 连续空闲 tick 数 (空闲自动关闭用)
 * @property off 空闲自动关闭后的休眠标记 (浅度: 有交互/电网变化即唤醒)
 * @property burn 进行中的燃料燃烧 (发电机); null = 未燃烧
 * @property generationPerTick 本 tick 实际发电量 (供 UI/命令展示, 累积计算前的瞬时值)
 */
class MachineState {
    var storedEnergy: Long = 0L
    var job: MachineJob? = null
    /** 任务完成后的成品产出 (开工时记录, 完工时转入待输出) */
    var recipeOutput: PendingItem? = null
    var recipeByproduct: PendingItem? = null
    /** 已完成待输出槽的成品 (槽满时滞留) */
    var pendingOutput: PendingItem? = null
    var pendingByproduct: PendingItem? = null
    var paused: Boolean = false
    var redstoneMode: RedstoneMode = RedstoneMode.IGNORE
    var autoOutput: Boolean = false
    var status: MachineStatus = MachineStatus.IDLE
    var idleTicks: Long = 0L
    var off: Boolean = false
    /** 最近一次状态变化的世界 tick (事件/UI 用) */
    var lastStatusChangeTick: Long = 0L
    /** 输入槽内容签名; 变化时配方匹配缓存失效 */
    var inputSignature: Long = -1L
    /** 进行中的燃料燃烧 (发电机) */
    var burn: MachineBurn? = null
    /** 本 tick 发电量 (B/tick); 0 = 未发电 */
    var generationPerTick: Long = 0L
    /** 本 tick 实际注入电网的能量 (累积统计用) */
    var generatedTotal: Long = 0L
    /** 待产出的累积生产预算小数余量 (材料生成器等非整数产出速率) */
    var productionBuffer: Double = 0.0
}
