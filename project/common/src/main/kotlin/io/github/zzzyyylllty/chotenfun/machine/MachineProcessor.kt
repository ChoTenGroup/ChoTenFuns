package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.logger.warningS

/**
 * 机器进程系统 (状态机 + 进度 + 能量结算)。
 *
 * [step] 是纯逻辑推进函数: 输入机器实例与当前 tick, 就地修改状态并返回
 * 结果报告; 不触碰 Bukkit API (由 [MachineAccess]/[MachineEnvironment]
 * 抽象隔离), 可在单元测试中直接驱动。
 *
 * 机器类型 (plan/电力机器.md) 通过 [MachineType] 描述, 类型独有的逻辑由
 * [MachineTypeRegistry] 上的 [MachineTypeHandler] 承担; 本类的通用流程
 * 负责所有类型共有的部分 (定义校验/暂停/红石/休眠/电网供电/燃料/配方)。
 *
 * 每 tick 优先级:
 *   1. 定义缺失 -> ERROR
 *   2. 手动暂停 -> IDLE(暂停)
 *   3. 红石模式不满足 -> BLOCKED(红石)
 *   4. 休眠中 (空闲自动关闭) -> 直接跳过
 *   5. 用电器: 缓存快充 (受 max-draw 限制)
 *   6. 类型处理器 (太阳能采光等) -> 可接管本 tick
 *   7. 发电机: 燃料驱动 (燃烧 -> 发电入网 -> 燃尽产出)
 *   8. 有任务 -> 结算能量 -> 推进进度 -> 完工产出暂存
 *   9. 待输出 -> 尝试入槽; 成品满 -> OUTPUT_FULL, 副产物满 -> BLOCKED
 *  10. 无任务 -> 匹配配方 (输入签名缓存) -> 开工 / NO_INPUT
 *  11. 空闲 -> 待机消耗 -> 空闲超时自动关闭
 */
object MachineProcessor {

    /**
     * 自动输出钩子 (可插拔; 物流模块在 ENABLE 时安装 [io.github.zzzyyylllty.chotenfun.cargo.MachineAutoOutputBridge])。
     * 输入机器与滞留产物, 返回送不出去的剩余部分 (null = 全部送出)。
     * 默认无钩子 = 自动输出开关无效 (滞留只进槽)。
     */
    @Volatile
    var autoOutputHook: ((machine: MachineInstance, item: PendingItem) -> PendingItem?)? = null

    /** 单步处理结果 (供调度器统计与事件触发)。 */
    data class StepResult(
        val previous: MachineStatus,
        val current: MachineStatus,
        /** 本步从电网抽取的能量 */
        val gridDrawn: Long = 0L,
        /** 本步注入电网的能量 (发电机) */
        val gridGained: Long = 0L,
        /** 是否完成了任务 (产出进入待输出) */
        val jobCompleted: Boolean = false,
        /** 是否开始了新任务 */
        val jobStarted: Boolean = false,
        /** 本次落槽的成品 (完工入槽成功时) */
        val deliveredOutput: PendingItem? = null,
        val deliveredByproduct: PendingItem? = null,
    ) {
        val statusChanged: Boolean get() = previous != current
    }

    fun step(machine: MachineInstance, tick: Long): StepResult {
        val def = machine.definition
        val previous = machine.state.status
        if (def == null) {
            // 定义被删 (reload 移除): 冻结任务进度并报错 (任务保留, 定义恢复后可继续), 不丢玩家物品。
            return transition(machine, MachineStatus.ERROR, tick, previous)
        }
        val slots = machine.slotMap
        val type = def.type
        val state = machine.state
        state.generationPerTick = 0L

        // 1. 手动暂停
        if (state.paused) {
            return transition(machine, MachineStatus.IDLE, tick, previous)
        }

        // 2. 红石控制
        if (state.redstoneMode != RedstoneMode.IGNORE) {
            val powered = machine.environment.isRedstonePowered(machine.key) ?: false
            val allowed = if (state.redstoneMode == RedstoneMode.ON) powered else !powered
            if (!allowed) return transition(machine, MachineStatus.BLOCKED, tick, previous)
        }

        // 3. 休眠中的机器 (空闲自动关闭): 本 tick 跳过全部逻辑
        if (state.off) {
            return StepResult(previous, state.status)
        }

        var gridDrawn = 0L

        // 本 tick 电网抽取预算 (缓存快充/任务补差/待机三处共享, 不超 max-draw)
        var drawBudget = def.maxDrawPerTick

        // 3.5 缓存快充: 电网有富余时优先充满内部缓存 (受 max-draw 限制,
        //     让机器在电网短暂断供时也能靠缓存继续运行)。
        //     发电机不从电网取电充电 (否则会"发电自己充自己", 无限循环)。
        //
        // 先无条件夹紧: energyCapacity 来自定义注册表, 会随 reload 变化
        // (改配置调小容量 / 换定义)。若只在"未满"分支里夹紧, 容量调小后
        // 上方 `storedEnergy < energyCapacity` 直接为 false, 整个分支被跳过,
        // 缓存会永久停在旧上限之上 —— UI 能量条与比较器算出 >100%。
        if (state.storedEnergy > def.energyCapacity) {
            state.storedEnergy = def.energyCapacity
        }
        if (type.isConsumer && state.storedEnergy < def.energyCapacity && drawBudget > 0) {
            val want = minOf(drawBudget, def.energyCapacity - state.storedEnergy)
            val drawn = machine.environment.drawFromGrid(machine.key, want)
            gridDrawn += drawn
            drawBudget -= drawn
            state.storedEnergy = (state.storedEnergy + drawn).coerceAtMost(def.energyCapacity)
        }

        val context = MachineStepContext(
            machine = machine,
            definition = def,
            type = type,
            tick = tick,
            previous = previous,
            gridDrawn = gridDrawn,
            drawBudget = drawBudget,
            productionRemaining = Int.MAX_VALUE,
        )

        // 3.8 类型处理器 (太阳能采光等)。处理器可以直接接管本 tick 的状态。
        for (handler in MachineTypeRegistry.handlersOf(type)) {
            val handled = runCatching { handler.step(context) }
                .onFailure { warningS("[ChoTenFuns] Machine type handler '${handler.key}' failed for $machine: $it") }
                .getOrNull()
            if (handled != null) return handled.copy(gridGained = context.gridGained)
        }

        gridDrawn = context.gridDrawn
        drawBudget = context.drawBudget

        // 3.9 发电机的燃料驱动 (标准发电机 / 可变发电机) + 太阳能发电
        var jobCompleted = false
        var jobStarted = false
        if (type.isGenerator) {
            // 每 tick 先尝试落槽燃尽产物 (不改状态、不拦截燃烧): 燃料持续供应时
            // driveGenerator 每 tick 都接管, 只在"无燃料"分支落槽会让产物永远滞留。
            if (state.pendingOutput != null || state.pendingByproduct != null) {
                deliverQuietly(machine, slots)
            }

            // 太阳能发电处理（在燃料处理之前，因为太阳能不需要燃料）
            if (type.isSolar) {
                val solarResult = driveSolarGenerator(machine, def, tick, previous, context)
                if (solarResult != null) {
                    state.generationPerTick = context.generationPerTick
                    return solarResult.copy(gridDrawn = gridDrawn, gridGained = context.gridGained)
                }
            }

            val burnResult = driveGenerator(machine, def, slots, tick, previous, context)
            if (burnResult != null) {
                // 燃烧推进 / 缺燃料 / 无燃料配置都直接给出本 tick 的结论
                state.generationPerTick = context.generationPerTick
                return burnResult.copy(gridDrawn = gridDrawn, gridGained = context.gridGained)
            }
            // 有产出待落槽时继续走通用输出流程
            if (state.pendingOutput != null || state.pendingByproduct != null) {
                val deliverResult = deliverPending(machine, def, slots, tick, previous, gridDrawn)
                if (deliverResult != null) {
                    state.generationPerTick = context.generationPerTick
                    return deliverResult.copy(gridGained = context.gridGained)
                }
            }
            // 发电机本身没有"加工配方", 发电即产出
            state.generationPerTick = context.generationPerTick
            return StepResult(previous, state.status, gridDrawn, context.gridGained)
        }

        // 4. 进行中的任务
        val job = state.job
        if (job != null) {
            val recipe = MachineRecipeManager.byId(job.recipeId)
            if (recipe == null) {
                // 配方被删: 冻结任务 (进度保留), 配置恢复后可继续
                return transition(machine, MachineStatus.ERROR, tick, previous)
            }
            // 可变耗能机器/材料生成器: 每 tick 消耗由配方或定义动态决定
            if (job.energyPerTick > 0) {
                var need = job.energyPerTick
                if (need > 0 && drawBudget > 0 && state.storedEnergy < need) {
                    val want = minOf(drawBudget, need - state.storedEnergy)
                    val drawn = machine.environment.drawFromGrid(machine.key, want)
                    gridDrawn += drawn
                    drawBudget -= drawn
                    state.storedEnergy = (state.storedEnergy + drawn).coerceAtMost(def.energyCapacity)
                }
                if (state.storedEnergy < need) {
                    // 电量不足: 进度保留, 等待供电
                    return StepResult(previous, transitionStatus(machine, MachineStatus.NO_POWER, tick), gridDrawn)
                }
                state.storedEnergy -= need
            }
            // 产出速率: productionPerTick 允许小数 (如 0.5 个/tick)。
            // 小数部分无法在整数世界里"每 tick 半个", 因此攒进 productionBuffer,
            // 攒够 1 个才计入本 tick 的产出预算。
            state.productionBuffer += recipe.productionPerTick
            // 统一累积取整: 整数速率结果不变 (buffer 恒为 0);
            // >=1 的小数速率 (如 2.5) 保留分数部分, 不再每 tick 截断丢弃。
            val perTick = state.productionBuffer.toInt()
            state.productionBuffer -= perTick
            job.progress = (job.progress + 1L).coerceAtMost(job.totalTicks)
            if (job.progress >= job.totalTicks) {
                state.job = null
                MachineEvents.recordCompletedRecipe(job.recipeId)
                // 产出快照缺失 (老存档/异常) 时从配方兜底重建;
                // 数量按累计生产预算结算 (标准机器 = 声明数量 × 1 tick 进度)
                val produced = recipe.outputAmount * (perTick.coerceAtLeast(1))
                val out = state.recipeOutput ?: PendingItem(recipe.output, produced)
                val by = state.recipeByproduct
                    ?: recipe.byproduct?.let { PendingItem(it, recipe.byproductAmount * perTick.coerceAtLeast(1)) }
                // 合并而非覆盖: 上一台/上一次完工的产物可能还没落槽
                // (输出槽满时 pendingOutput 会一直挂着), 直接赋值会把它们吞掉。
                state.pendingOutput = mergePending(state.pendingOutput, out)
                state.pendingByproduct = by?.let { mergePending(state.pendingByproduct, it) }
                state.recipeOutput = null
                state.recipeByproduct = null
                state.productionBuffer = 0.0
                // 完工即返回: 产出留在待输出队列, 由下一个 tick 走落槽流程。
                // (同一 tick 直接落槽会改变既有语义: 进度条结束的那一 tick
                //  产物已经进槽, 外部按"完工 -> 下 tick 入槽"观察会全部错位。)
                return StepResult(
                    previous = previous,
                    current = transitionStatus(machine, MachineStatus.IDLE, tick),
                    gridDrawn = gridDrawn,
                    gridGained = context.gridGained,
                    jobCompleted = true,
                )
            } else {
                return StepResult(previous, transitionStatus(machine, MachineStatus.RUNNING, tick), gridDrawn, jobCompleted = false)
            }
        }

        // 5. 待输出落槽
        val deliver = deliverPending(machine, def, slots, tick, previous, gridDrawn)
        if (deliver != null) {
            return deliver.copy(jobCompleted = jobCompleted, jobStarted = jobStarted, gridGained = context.gridGained)
        }

        // 6. 无任务 -> 匹配配方 -> 开工
        val inputSlots = slots.byRole(SlotRole.INPUT)
        val catalystSlots = slots.byRole(SlotRole.CATALYST)
        val signature = machine.access.signature(inputSlots.map { it.index } + catalystSlots.map { it.index })
        val recipe: MachineRecipe?
        if (signature == state.inputSignature) {
            // 命中异步预热的签名结果: 不再重算 (但调试需要知道"命中的是哪条")
            recipe = machine.asyncRecipe?.takeIf { it.first == signature }?.second
                ?: matchTracked(machine, inputSlots, catalystSlots, def.type.recipeOptional)
        } else {
            state.inputSignature = signature
            machine.asyncRecipe = null
            recipe = matchTracked(machine, inputSlots, catalystSlots, def.type.recipeOptional)
        }
        if (recipe == null) {
            // 有输入但无配方 -> NO_INPUT; 完全空转 -> IDLE
            val baseStatus = if (inputSlots.any { machine.access.itemAmount(it.index) > 0 }) {
                MachineStatus.NO_INPUT
            } else {
                MachineStatus.IDLE
            }
            val idle = idlePhase(machine, def, tick, previous, gridDrawn, drawBudget, baseStatus)
            return idle.copy(gridGained = context.gridGained)
        }
        // 输出空间预检 (放不下就别开工, 避免输入被吞)
        val outSlots = slots.byRole(SlotRole.OUTPUT)
        val bySlots = slots.byRole(SlotRole.BYPRODUCT)
        if (outSlots.isNotEmpty() && !hasRoom(machine, outSlots, recipe.output, recipe.outputAmount)) {
            val idle = idlePhase(machine, def, tick, previous, gridDrawn, drawBudget, MachineStatus.OUTPUT_FULL)
            return idle.copy(gridGained = context.gridGained)
        }
        if (recipe.byproduct != null && (bySlots.isNotEmpty() || outSlots.isNotEmpty()) &&
            !hasRoom(machine, bySlots + outSlots, recipe.byproduct, recipe.byproductAmount)
        ) {
            val idle = idlePhase(machine, def, tick, previous, gridDrawn, drawBudget, MachineStatus.BLOCKED)
            return idle.copy(gridGained = context.gridGained)
        }
        // 消耗输入 (无输入配方跳过)
        // 记录已消耗的物品, 供输出空间再校验失败时退款。
        val consumed = mutableListOf<Pair<String, Int>>()
        if (recipe.inputs.isNotEmpty()) {
            for (item in recipe.inputs) {
                if (!consumeFromSlots(machine, inputSlots, item.normalized, item.amount)) {
                    // 异步匹配与库存不同步 (玩家刚好取走): 退还已扣物品, 让签名失效并等下一 tick
                    for ((k, a) in consumed) insertIntoSlots(machine, inputSlots, PendingItem(k, a))
                    state.inputSignature = -1L
                    val idle = idlePhase(machine, def, tick, previous, gridDrawn, drawBudget, MachineStatus.NO_INPUT)
                    return idle.copy(gridGained = context.gridGained)
                }
                consumed += item.normalized to item.amount
            }
        }
        // 输出空间再校验: 预检通过后到消耗完成之间输出槽可能被其他逻辑填满
        // 若此时放不下, 把已扣原料退回并等下一 tick (防止原料被吞)
        if (outSlots.isNotEmpty() && !hasRoom(machine, outSlots, recipe.output, recipe.outputAmount)) {
            for ((k, a) in consumed) insertIntoSlots(machine, inputSlots, PendingItem(k, a))
            val idle = idlePhase(machine, def, tick, previous, gridDrawn, drawBudget, MachineStatus.OUTPUT_FULL)
            return idle.copy(gridGained = context.gridGained)
        }
        if (recipe.byproduct != null && (bySlots.isNotEmpty() || outSlots.isNotEmpty()) &&
            !hasRoom(machine, bySlots + outSlots, recipe.byproduct, recipe.byproductAmount)
        ) {
            for ((k, a) in consumed) insertIntoSlots(machine, inputSlots, PendingItem(k, a))
            val idle = idlePhase(machine, def, tick, previous, gridDrawn, drawBudget, MachineStatus.BLOCKED)
            return idle.copy(gridGained = context.gridGained)
        }
        state.job = MachineJob(
            recipeId = recipe.id,
            progress = 0L,
            totalTicks = recipe.durationTicks,
            energyPerTick = if (def.type.consumesEnergy) recipe.energyPerTick else 0L,
            productionPerTick = recipe.productionPerTick,  // 保留小数精度 (如 0.5/tick)
        )
        state.recipeOutput = PendingItem(recipe.output, recipe.outputAmount)
        state.recipeByproduct = recipe.byproduct?.let { PendingItem(it, recipe.byproductAmount) }
        state.idleTicks = 0L
        jobStarted = true
        val started = transitionStatus(machine, MachineStatus.RUNNING, tick)
        return StepResult(previous, started, gridDrawn, jobCompleted = jobCompleted, jobStarted = jobStarted)
    }

    /**
     * 发电机燃料驱动 (标准发电机 / 可变发电机)。
     *
     * 返回非 null 表示"本 tick 的结论已定, 不要再走用电器流程":
     *  - 正在燃烧 -> 推进燃烧, 按类型发电量注入电网
     *  - 无燃料 / 燃烧结束 -> 从燃料槽点火 (消耗燃料)
     *  - 燃尽产出 -> 送入待输出队列
     */
    private fun driveGenerator(
        machine: MachineInstance,
        def: MachineDefinition,
        slots: SlotMap,
        tick: Long,
        previous: MachineStatus,
        context: MachineStepContext,
    ): StepResult? {
        val state = machine.state
        var burn = state.burn

        // 燃烧推进
        if (burn != null && burn.isActive) {
            burn.remainingTicks -= 1L
            val generated = burn.generationPerTick
            state.generationPerTick = generated
            if (generated > 0L) {
                // 记账口径是"本 tick 的标称发电量"(燃烧速率), 与电网是否吃得下无关;
                // 实际入池量由 PowerGridEnergy.deposit 按容量夹紧并返回。
                // 电网已满的情况已在点火时拦下 (见下方 canAcceptGeneration), 所以
                // 这里不会再出现"烧了油却一直存不进去"的持续浪费。
                machine.environment.generateToGrid(machine.key, generated)
                context.generate(generated)
            }
            if (burn.remainingTicks <= 0L) {
                // 燃尽: 产出 (输出槽 + 副产物槽)
                burn.output?.let { out ->
                    val item = PendingItem(out, burn.outputAmount)
                    state.pendingOutput = mergePending(state.pendingOutput, item)
                }
                burn.byproduct?.let { by ->
                    val item = PendingItem(by, burn.byproductAmount)
                    state.pendingByproduct = mergePending(state.pendingByproduct, item)
                }
                state.burn = null
                MachineEvents.recordBurnFinished(machine, burn.fuelKey)
            }
            state.idleTicks = 0L
            return StepResult(
                previous = previous,
                current = transitionStatus(machine, MachineStatus.RUNNING, tick),
                gridDrawn = context.gridDrawn,
                gridGained = context.gridGained,
            )
        }

        // 燃料槽点火: 找到可烧的燃料 (slots 由调用方传入, 避免重复锁获取)
        val fuelSlots = slots.byRole(SlotRole.FUEL)
        // 没有燃料可点: 交给调用方处理待输出落槽 (返回 null = 不接管本 tick)。
        // 待输出已由调用方 :144-150 先行落槽, 这里不必重复判定。
        if (fuelSlots.isEmpty() && def.fuels.isEmpty()) return null
        if (fuelSlots.isEmpty()) {
            // 没有燃料槽 = 无法点火 (配置问题): 但要先让燃尽产出落槽,
            // 否则玩家看到 BLOCKED 却永远拿不到产物。
            if (state.pendingOutput != null || state.pendingByproduct != null) return null
            return StepResult(previous, transitionStatus(machine, MachineStatus.BLOCKED, tick), context.gridDrawn)
        }
        if (def.fuels.isEmpty()) {
            // 没有燃料表: 无法点火 (数据包只配了发电量却没有燃料)。状态沿用
            // "燃料槽有东西但烧不了" = NO_INPUT, 空槽 = IDLE。
            // 同样: 有待输出时先返回 null 让落槽流程跑完。
            if (state.pendingOutput != null || state.pendingByproduct != null) return null
            val hasItems = fuelSlots.any { machine.access.itemAmount(it.index) > 0 }
            val base = if (hasItems) MachineStatus.NO_INPUT else MachineStatus.IDLE
            val idle = idlePhase(machine, def, tick, previous, context.gridDrawn, context.drawBudget, base)
            return StepResult(previous, idle.current, context.gridDrawn)
        }
        for (slot in fuelSlots) {
            val key = machine.access.itemKey(slot.index) ?: continue
            if (machine.access.itemAmount(slot.index) <= 0) continue
            val fuel = def.fuelFor(key) ?: continue
            // 滞留产物与本燃料的燃尽产物种类不同则先不点火 (等落槽):
            // 待输出队列只能存一种物品, 合并不了的新产物会被丢弃。
            if (!pendingCompatible(state.pendingOutput, fuel.output) ||
                !pendingCompatible(state.pendingByproduct, fuel.byproduct)
            ) continue
            val perTick = fuel.generationOr(def.defaultGenerationPerTick())
            // 电网满/未接网时不要点火: 燃料一旦 consume 就没了, 而 deposit 会截断
            // 到 0 可用空间 -> 电能凭空消失、玩家白烧燃料。先探一次可容纳量,
            // 放不下就保持"有燃料但点不着"的状态等下一 tick (状态沿用 NO_INPUT 语义)。
            if (perTick > 0L && !machine.environment.canAcceptGeneration(machine.key)) continue
            if (!machine.access.consume(slot.index, 1)) continue
            val duration = if (fuel.burnTicks > 0L) fuel.burnTicks else 1L
            state.burn = MachineBurn(
                fuelKey = fuel.normalized,
                remainingTicks = duration,
                totalTicks = duration,
                generationPerTick = perTick,
                output = fuel.output,
                outputAmount = fuel.outputAmount,
                byproduct = fuel.byproduct,
                byproductAmount = fuel.byproductAmount,
            )
            state.idleTicks = 0L
            MachineEvents.recordBurnStarted(machine, fuel.normalized, duration, perTick)
            return StepResult(
                previous = previous,
                current = transitionStatus(machine, MachineStatus.RUNNING, tick),
                gridDrawn = context.gridDrawn,
                gridGained = context.gridGained,
            )
        }

        // 槽里有物品但没有一个是燃料 -> NO_INPUT; 燃料槽空 -> IDLE
        // 有待输出时先让落槽流程跑完 (返回 null)。
        if (state.pendingOutput != null || state.pendingByproduct != null) return null
        val hasItems = fuelSlots.any { machine.access.itemAmount(it.index) > 0 }
        val base = if (hasItems) MachineStatus.NO_INPUT else MachineStatus.IDLE
        val idle = idlePhase(machine, def, tick, previous, context.gridDrawn, context.drawBudget, base)
        return StepResult(previous, idle.current, context.gridDrawn, idle.gridGained)
    }

    /**
     * 太阳能发电处理：根据采光系数计算发电量并推送到电网。
     * 返回 null 表示不接管本 tick（例如电网已满无法接受发电）。
     */
    private fun driveSolarGenerator(
        machine: MachineInstance,
        def: MachineDefinition,
        tick: Long,
        previous: MachineStatus,
        context: MachineStepContext,
    ): StepResult? {
        val state = machine.state
        val solarConfig = def.solarConfig

        // 获取采光系数（0.0 ~ 1.0），null 表示环境不提供采光信息，默认为 1.0
        val solarFactor = machine.environment.solarFactor(machine.key) ?: 1.0

        // 计算实际发电量：基础发电量 × 采光系数
        val baseGeneration = def.defaultGenerationPerTick()
        val actualGeneration = (baseGeneration * solarFactor * def.generationMultiplier).toLong().coerceAtLeast(0L)

        // 如果发电量为 0（夜晚或完全遮挡），进入 IDLE 状态
        if (actualGeneration <= 0L) {
            state.generationPerTick = 0L
            val idle = idlePhase(machine, def, tick, previous, context.gridDrawn, context.drawBudget, MachineStatus.IDLE)
            return StepResult(previous, idle.current, context.gridDrawn, idle.gridGained)
        }

        // 检查电网是否能接受发电
        if (!machine.environment.canAcceptGeneration(machine.key)) {
            state.generationPerTick = 0L
            return StepResult(previous, transitionStatus(machine, MachineStatus.BLOCKED, tick), context.gridDrawn)
        }

        // 推送能量到电网
        machine.environment.generateToGrid(machine.key, actualGeneration)
        context.generate(actualGeneration)
        state.generationPerTick = actualGeneration
        state.idleTicks = 0L

        return StepResult(
            previous = previous,
            current = transitionStatus(machine, MachineStatus.RUNNING, tick),
            gridDrawn = context.gridDrawn,
            gridGained = context.gridGained,
        )
    }

    /** 待输出 [current] 能否与产出 [key] 合并 (无滞留 / 无产出 / 同种物品)。 */
    private fun pendingCompatible(current: PendingItem?, key: String?): Boolean =
        current == null || key == null ||
            MachineSlot.normalizeKey(current.key) == MachineSlot.normalizeKey(key)

    /** 只落槽、不改机器状态 (发电机燃烧期间用)。 */
    private fun deliverQuietly(machine: MachineInstance, slots: SlotMap) {
        val state = machine.state
        if (state.pendingOutput != null) {
            deliver(machine, slots.byRole(SlotRole.OUTPUT), { state.pendingOutput }, { state.pendingOutput = it })
        }
        if (state.pendingByproduct != null) {
            deliver(
                machine, slots.byRole(SlotRole.BYPRODUCT) + slots.byRole(SlotRole.OUTPUT),
                { state.pendingByproduct }, { state.pendingByproduct = it },
            )
        }
    }

    /**
     * 待输出队列合并 (同 key 叠加, 避免燃尽产出被覆盖丢失)。
     *
     * 不同 key 的情况由调用方提前拦截 (发电机见 [pendingCompatible] 点火判定;
     * 加工机有滞留产物时不会开新任务), 这里的告警分支只作兜底。
     */
    private fun mergePending(current: PendingItem?, item: PendingItem): PendingItem {
        // 防止累积量溢出 (待输出通道堵死后每 tick 叠加)
        if (item.amount <= 0) return current ?: item
        val existing = current ?: return item
        return if (MachineSlot.normalizeKey(existing.key) == MachineSlot.normalizeKey(item.key)) {
            val merged = existing.amount.toLong() + item.amount.toLong()
            PendingItem(existing.key, merged.coerceAtMost(100_000L).toInt())
        } else {
            // 不同 key: 保留原来的 (不能被覆盖), 新的并到队列尾 (用分隔符不可行, 只保留一种)
            // 实际配置里副产物 key 固定, 不同 key 说明燃料表混用了多种产出 —— 记一条告警。
            warningS(
                "[ChoTenFuns] Machine pending output overflow: '${item.key}' dropped in favour of '${existing.key}'."
                    + " Use the same output item across fuels, or add output slots."
            )
            existing
        }
    }

    /**
     * 待输出落槽。返回 null 表示"没有待输出, 继续后续流程";
     * 否则返回本 tick 的结果 (成品满 -> OUTPUT_FULL, 副产物满 -> BLOCKED)。
     */
    private fun deliverPending(
        machine: MachineInstance,
        def: MachineDefinition,
        slots: SlotMap,
        tick: Long,
        previous: MachineStatus,
        gridDrawn: Long,
    ): StepResult? {
        val state = machine.state
        if (state.pendingOutput == null && state.pendingByproduct == null) return null

        val outSlots = slots.byRole(SlotRole.OUTPUT)
        val bySlots = slots.byRole(SlotRole.BYPRODUCT)
        if (state.pendingOutput != null) {
            val full = deliver(machine, outSlots, { state.pendingOutput }, { state.pendingOutput = it })
            if (full) {
                return StepResult(previous, transitionStatus(machine, MachineStatus.OUTPUT_FULL, tick), gridDrawn)
            }
        }
        if (state.pendingByproduct != null) {
            val full = deliver(machine, bySlots + outSlots, { state.pendingByproduct }, { state.pendingByproduct = it })
            if (full) {
                return StepResult(previous, transitionStatus(machine, MachineStatus.BLOCKED, tick), gridDrawn)
            }
        }
        return StepResult(previous, state.status, gridDrawn)
    }

    /**
     * 空闲阶段: 待机消耗 -> 状态归位 -> 空闲超时自动关闭。
     */
    private fun idlePhase(
        machine: MachineInstance,
        def: MachineDefinition,
        tick: Long,
        previous: MachineStatus,
        gridDrawn: Long,
        drawBudget: Long,
        baseStatus: MachineStatus = MachineStatus.IDLE,
    ): StepResult {
        val state = machine.state
        var drawn = gridDrawn
        var budget = drawBudget
        // 状态优先级: "输出堵住" 属于结构性阻塞, 与供电视否无关 —— 必须在扣
        // 待机电量之前判定。否则未接电(或电量耗尽)时会被 NO_POWER 抢先覆盖,
        // 玩家看到的是"没电"而不是"产物堵住了", 排查方向完全错。
        val blocking = when {
            state.pendingOutput != null -> MachineStatus.OUTPUT_FULL
            state.pendingByproduct != null -> MachineStatus.BLOCKED
            baseStatus != MachineStatus.IDLE -> baseStatus
            else -> null
        }
        if (blocking != null) {
            return StepResult(previous, transitionStatus(machine, blocking, tick), drawn, gridGained = 0L)
        }
        if (def.idleDrain > 0L) {
            // 先用剩余预算把待机消耗补上 (不能把缓存扣成负数 —— 早前 max-draw: 0
            // 的实现会在预算为 0 时直接扣款, 缓存一路跌到负数)
            if (budget > 0L && state.storedEnergy < def.idleDrain) {
                val want = minOf(budget, def.idleDrain - state.storedEnergy)
                val got = machine.environment.drawFromGrid(machine.key, want)
                drawn += got
                budget -= got
                state.storedEnergy = (state.storedEnergy + got).coerceAtMost(def.energyCapacity)
            }
            if (state.storedEnergy < def.idleDrain) {
                return StepResult(previous, transitionStatus(machine, MachineStatus.NO_POWER, tick), drawn)
            }
            state.storedEnergy -= def.idleDrain
        }
        val status = when {
            state.pendingOutput != null -> MachineStatus.OUTPUT_FULL
            state.pendingByproduct != null -> MachineStatus.BLOCKED
            baseStatus != MachineStatus.IDLE -> baseStatus
            else -> MachineStatus.IDLE
        }
        val current = transitionStatus(machine, status, tick)
        state.idleTicks += 1L
        if (def.idleTimeout > 0L && state.idleTicks >= def.idleTimeout) {
            state.off = true
        }
        return StepResult(previous, current, drawn)
    }
    /** 把待输出物品插入槽位组; 返回 true 表示仍有剩余 (没送完)。 */
    private fun deliver(
        machine: MachineInstance,
        slots: List<MachineSlot>,
        getter: () -> PendingItem?,
        setter: (PendingItem?) -> Unit,
    ): Boolean {
        val pending = getter() ?: return false
        // 防御负数/溢出: 待输出数量必须是 0..Int.MAX 的正数才参与落槽
        var remaining = pending.amount.coerceIn(0, 100_000)
        for (slot in slots) {
            if (remaining <= 0) break
            remaining = machine.access.insert(slot.index, pending.key, remaining)
        }
        // 仍有剩余且开启了自动输出: 交给物流模块 (返回未送出的部分)
        if (remaining > 0 && machine.state.autoOutput) {
            val leftover = autoOutputHook?.invoke(machine, PendingItem(pending.key, remaining))
            // 钩子返回 null = 全部送出; 无钩子时保持剩余 (开关无效)
            remaining = if (autoOutputHook == null) remaining else (leftover?.amount ?: 0)
        }
        setter(if (remaining > 0) PendingItem(pending.key, remaining) else null)
        return remaining > 0
    }

    private fun transition(
        machine: MachineInstance,
        status: MachineStatus,
        tick: Long,
        previous: MachineStatus,
    ): StepResult {
        val current = transitionStatus(machine, status, tick)
        return StepResult(previous, current)
    }

    /** 状态变化时才写回 (事件/UI 依赖变化时刻)。 */
    private fun transitionStatus(machine: MachineInstance, status: MachineStatus, tick: Long): MachineStatus {
        val state = machine.state
        if (state.status != status) {
            state.status = status
            state.lastStatusChangeTick = tick
        }
        return status
    }

    /** 输出槽组是否放得下 [amount] 个 [key] (堆叠上限与库存实现一致)。 */
    fun hasRoom(machine: MachineInstance, slots: List<MachineSlot>, key: String, amount: Int): Boolean {
        var room = 0L
        val normalized = MachineSlot.normalizeKey(key)
        for (slot in slots) {
            val currentKey = machine.access.itemKey(slot.index)
            if (currentKey == null) {
                room += machine.access.maxStackOf(key).coerceIn(1, 64)
            } else if (MachineSlot.normalizeKey(currentKey) == normalized) {
                val max = machine.access.maxStackOf(key).coerceIn(1, 64)
                room += (max - machine.access.itemAmount(slot.index)).coerceAtLeast(0)
            }
            if (room >= amount) return true
        }
        return room >= amount
    }

    /** 从槽位组扣除物品 (先统计后扣除, 保证完整扣除或完全不变)。 */
    fun consumeFromSlots(machine: MachineInstance, slots: List<MachineSlot>, key: String, amount: Int): Boolean {
        val normalized = MachineSlot.normalizeKey(key)
        var available = 0
        for (slot in slots) {
            val slotKey = machine.access.itemKey(slot.index) ?: continue
            if (MachineSlot.normalizeKey(slotKey) != normalized) continue
            available += machine.access.itemAmount(slot.index)
            if (available >= amount) break
        }
        if (available < amount) return false
        var remaining = amount
        for (slot in slots) {
            if (remaining <= 0) break
            val slotKey = machine.access.itemKey(slot.index) ?: continue
            if (MachineSlot.normalizeKey(slotKey) != normalized) continue
            val take = minOf(remaining, machine.access.itemAmount(slot.index))
            if (machine.access.consume(slot.index, take)) remaining -= take
        }
        return remaining == 0
    }

    /** 插入物品到槽位组, 返回未放入的剩余数量。 */
    fun insertIntoSlots(machine: MachineInstance, slots: List<MachineSlot>, item: PendingItem): Int {
        var remaining = item.amount
        for (slot in slots) {
            if (remaining <= 0) break
            remaining = machine.access.insert(slot.index, item.key, remaining)
        }
        return remaining.coerceAtLeast(0)
    }

    /**
     * 配方匹配 + 调试计数/追踪。
     *
     * 匹配是"机器不工作"最高频的根因, 因此这条路径始终计入计数器
     * ([io.github.zzzyyylllty.chotenfun.debug.DebugCore.recipeMatches]),
     * 追踪文字只在 `tracing` 打开时构造。
     */
    private fun matchTracked(
        machine: MachineInstance,
        inputSlots: List<MachineSlot>,
        catalystSlots: List<MachineSlot>,
        allowInputFree: Boolean,
    ): MachineRecipe? {
        val matched = MachineRecipeManager.match(
            machine.machineId, inputSlots, catalystSlots,
            machine.access::itemKey, machine.access::itemAmount, allowInputFree,
        )
        val debug = io.github.zzzyyylllty.chotenfun.debug.DebugCore
        debug.recipeMatches.incrementAndGet()
        if (matched != null) debug.recipeHits.incrementAndGet()
        if (debug.tracing) {
            debug.trace(
                "match ${machine.machineId}: ${matched?.id ?: "<无>"} " +
                    "(输入 ${inputSlots.joinToString(",") { "${it.index}=${machine.access.itemKey(it.index)}x${machine.access.itemAmount(it.index)}" }})"
            )
        }
        return matched
    }

    /** 唤醒休眠机器 (交互/电网变化调用)。 */
    fun wake(machine: MachineInstance) {
        machine.state.off = false
        machine.state.idleTicks = 0L
    }
}

/**
 * 默认发电量 (可变发电机按定义系数折算)。菜单占位符等外部调用点用这个顶层函数。
 */
internal fun MachineDefinition.defaultGenerationPerTick(): Long =
    (generationPerTick * generationMultiplier).toLong().coerceAtLeast(0L)
