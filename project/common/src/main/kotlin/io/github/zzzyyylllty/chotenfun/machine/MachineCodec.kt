package io.github.zzzyyylllty.chotenfun.machine

/**
 * 机器状态 <-> 中性 Map 编解码 (持久化 - 实现顺序第 8 步)。
 *
 * CE BlockEntity 的 NBT 适配器把 CompoundTag 摊平成 Map 后交到这里,
 * 因此本文件不依赖任何 NBT/Bukkit 类型, 可直接单元测试。
 *
 * Map 结构:
 *   energy: Long        内部缓存电力
 *   paused: Boolean
 *   redstone: String    RedstoneMode key
 *   auto-output: Boolean
 *   status: String      MachineStatus key (仅调试用, 恢复后重算)
 *   idle-ticks: Long
 *   off: Boolean
 *   job: { recipe, progress, total, per-tick, output{key,amount}, byproduct{key,amount} }?
 *   pending-output: {key,amount}?
 *   pending-byproduct: {key,amount}?
 *   production: Double  产能缓冲 (可变耗能/材料生成器的部分进度)
 *   generation: Long    上一 tick 的实际发电量 (仅展示, 恢复后重算)
 *   generated: Long     累计发电量
 *   burn: { fuel, remaining, total, generation, output{...}?, byproduct{...}? }?
 */
object MachineCodec {

    private const val K_ENERGY = "energy"
    private const val K_PAUSED = "paused"
    private const val K_REDSTONE = "redstone"
    private const val K_AUTO = "auto-output"
    private const val K_STATUS = "status"
    private const val K_IDLE = "idle-ticks"
    private const val K_OFF = "off"
    private const val K_JOB = "job"
    private const val K_RECIPE = "recipe"
    private const val K_PROGRESS = "progress"
    private const val K_TOTAL = "total"
    private const val K_PER_TICK = "per-tick"
    private const val K_PRODUCTION_PER_TICK = "production-per-tick"
    private const val K_JOB_OUTPUT = "output"
    private const val K_JOB_BYPRODUCT = "byproduct"
    private const val K_PENDING_OUT = "pending-output"
    private const val K_PENDING_BY = "pending-byproduct"
    private const val K_PRODUCTION = "production"
    private const val K_GENERATION = "generation"
    private const val K_GENERATED = "generated"
    private const val K_BURN = "burn"
    private const val K_FUEL = "fuel"
    private const val K_REMAINING = "remaining"
    private const val K_BURN_GENERATION = "generation"
    private const val K_BURN_OUTPUT = "output"
    private const val K_BURN_BYPRODUCT = "byproduct"
    private const val K_KEY = "key"
    private const val K_AMOUNT = "amount"

    /**
     * 运行时状态指纹: 用来判断"是否需要落盘"。
     *
     * 只覆盖会写进 NBT 且会随 tick 变化的字段 (能量/任务/燃烧/待输出/生产缓冲),
     * 用 [serialize] 的字符串形式做便宜的比较 —— 比每 ctick 无条件标记区块脏
     * 友好得多, 也比逐字段手写比较不容易漏字段。
     */
    fun persistSignature(state: MachineState): Long {
        val map = serialize(state)
        // 只取"会变"的部分: status/off/paused 等开关量也纳入, 它们同样要落盘
        var h = 1125899906842597L
        for ((k, v) in map) {
            h = 31 * h + k.hashCode()
            h = 31 * h + (v?.hashCode() ?: 0)
        }
        return h
    }

    fun serialize(state: MachineState): Map<String, Any> {
        val map = LinkedHashMap<String, Any>()
        map[K_ENERGY] = state.storedEnergy
        map[K_PAUSED] = state.paused
        map[K_REDSTONE] = state.redstoneMode.key
        map[K_AUTO] = state.autoOutput
        map[K_STATUS] = state.status.key
        map[K_IDLE] = state.idleTicks
        map[K_OFF] = state.off
        map[K_PRODUCTION] = state.productionBuffer
        map[K_GENERATION] = state.generationPerTick
        map[K_GENERATED] = state.generatedTotal
        state.job?.let { job ->
            val jobMap = LinkedHashMap<String, Any>()
            jobMap[K_RECIPE] = job.recipeId
            jobMap[K_PROGRESS] = job.progress
            jobMap[K_TOTAL] = job.totalTicks
            jobMap[K_PER_TICK] = job.energyPerTick
            jobMap[K_PRODUCTION_PER_TICK] = job.productionPerTick
            // 开工时承诺的产物快照 (完工时转入待输出); 不落盘会导致
            // "区块卸载 -> 恢复 -> 完工" 时原料已扣却没有产出。
            state.recipeOutput?.let { jobMap[K_JOB_OUTPUT] = itemToMap(it) }
            state.recipeByproduct?.let { jobMap[K_JOB_BYPRODUCT] = itemToMap(it) }
            map[K_JOB] = jobMap
        }
        state.burn?.let { burn ->
            val burnMap = LinkedHashMap<String, Any>()
            burnMap[K_FUEL] = burn.fuelKey
            burnMap[K_REMAINING] = burn.remainingTicks
            burnMap[K_TOTAL] = burn.totalTicks
            burnMap[K_BURN_GENERATION] = burn.generationPerTick
            burn.output?.let { burnMap[K_BURN_OUTPUT] = itemToMap(PendingItem(it, burn.outputAmount)) }
            burn.byproduct?.let { burnMap[K_BURN_BYPRODUCT] = itemToMap(PendingItem(it, burn.byproductAmount)) }
            map[K_BURN] = burnMap
        }
        state.pendingOutput?.let { map[K_PENDING_OUT] = itemToMap(it) }
        state.pendingByproduct?.let { map[K_PENDING_BY] = itemToMap(it) }
        return map
    }

    fun deserialize(data: Map<String, Any>, into: MachineState) {
        into.storedEnergy = asLong(data[K_ENERGY])
        into.paused = asBool(data[K_PAUSED])
        into.redstoneMode = RedstoneMode.parse(data[K_REDSTONE]?.toString())
        into.autoOutput = asBool(data[K_AUTO])
        into.status = MachineStatus.parse(data[K_STATUS]?.toString()) ?: MachineStatus.IDLE
        into.idleTicks = asLong(data[K_IDLE])
        into.off = asBool(data[K_OFF])
        into.productionBuffer = asDouble(data[K_PRODUCTION])
        into.generationPerTick = asLong(data[K_GENERATION]).coerceAtLeast(0L)
        into.generatedTotal = asLong(data[K_GENERATED]).coerceAtLeast(0L)
        into.job = (data[K_JOB] as? Map<*, *>)?.let { jobMap ->
            val recipeId = jobMap[K_RECIPE]?.toString() ?: return@let null
            val progress = asLong(jobMap[K_PROGRESS])
            val total = asLong(jobMap[K_TOTAL]).coerceAtLeast(1L)
            val perTick = asLong(jobMap[K_PER_TICK]).coerceAtLeast(0L)
            // 产物快照 (旧存档可能缺失: 完工时按配方回查兜底)
            into.recipeOutput = (jobMap[K_JOB_OUTPUT] as? Map<*, *>)?.let { itemFromMap(it) }
            into.recipeByproduct = (jobMap[K_JOB_BYPRODUCT] as? Map<*, *>)?.let { itemFromMap(it) }
            MachineJob(
                recipeId = recipeId,
                progress = progress.coerceIn(0L, total),
                totalTicks = total,
                energyPerTick = perTick,
                // 旧存档无此字段: 按 1.0 处理 (等价于"每 tick 产出 1 份")
                productionPerTick = asDouble(jobMap[K_PRODUCTION_PER_TICK]).let { if (it <= 0.0) 1.0 else it },
            )
        }
        into.burn = (data[K_BURN] as? Map<*, *>)?.let { burnMap ->
            val fuel = burnMap[K_FUEL]?.toString() ?: return@let null
            val remaining = asLong(burnMap[K_REMAINING])
            val total = asLong(burnMap[K_TOTAL]).coerceAtLeast(1L)
            if (remaining <= 0L) return@let null
            MachineBurn(
                fuelKey = fuel,
                remainingTicks = remaining.coerceAtMost(total),
                totalTicks = total,
                generationPerTick = asLong(burnMap[K_BURN_GENERATION]).coerceAtLeast(0L),
            )
        }
        // 燃料承诺的产物 (旧存档无此字段 -> null)
        (data[K_BURN] as? Map<*, *>)?.let { burnMap ->
            val burn = into.burn
            if (burn != null) {
                val out = (burnMap[K_BURN_OUTPUT] as? Map<*, *>)?.let { itemFromMap(it) }
                val by = (burnMap[K_BURN_BYPRODUCT] as? Map<*, *>)?.let { itemFromMap(it) }
                if (out != null || by != null) {
                    into.burn = burn.copy(
                        output = out?.key,
                        outputAmount = out?.amount ?: 1,
                        byproduct = by?.key,
                        byproductAmount = by?.amount ?: 1,
                    )
                }
            }
        }
        into.pendingOutput = (data[K_PENDING_OUT] as? Map<*, *>)?.let { itemFromMap(it) }
        into.pendingByproduct = (data[K_PENDING_BY] as? Map<*, *>)?.let { itemFromMap(it) }
    }

    private fun itemToMap(item: PendingItem): Map<String, Any> = linkedMapOf(
        K_KEY to item.key,
        K_AMOUNT to item.amount,
    )

    private fun itemFromMap(map: Map<*, *>): PendingItem? {
        val key = map[K_KEY]?.toString() ?: return null
        val amount = asLong(map[K_AMOUNT]).toInt().coerceAtLeast(1)
        return PendingItem(key, amount)
    }

    private fun asLong(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun asDouble(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull() ?: 0.0
        else -> 0.0
    }

    private fun asBool(v: Any?): Boolean = when (v) {
        is Boolean -> v
        is String -> v.equals("true", ignoreCase = true)
        else -> false
    }
}
