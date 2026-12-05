package io.github.zzzyyylllty.chotenfun.machine

import taboolib.common.platform.function.submit
import taboolib.common.platform.service.PlatformExecutor
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 机器调度器 (进程系统的运行时引擎)。
 *
 * ## ChoTen tick (机器运算周期)
 *
 * 机器不按 MC tick 运算, 而是按 **ChoTen tick** 周期推进: 每 [interval] 个
 * MC tick 一轮 (config: `machine.ctick-interval`, 默认 10)。配方 duration /
 * idle-timeout / idle-drain / max-draw 等以"机器 tick"为单位的字段均按
 * ChoTen tick 计 (1 ChoTen tick = interval 个 MC 游戏刻)。
 *
 * **每世界独立任务**: 各世界独立计数、独立队列与预算 —— 一个世界机器再多
 * 也不拖慢其他世界的节拍; 状态分布/队列统计按世界聚合。
 *
 * ## 为什么不用 submit(period = interval)
 *
 * TabooLib/Bukkit 的 `period` 定时器按固定周期重复投递任务: 上一轮还没跑完,
 * 下一轮已经在异步线程池的另一个线程上并发开始 (库存与状态竞态)。因此这里
 * 用 **主线程心跳 (period = 1, 仅做计数与到期判定) + 每世界运行锁**:
 *
 *  - 心跳每 MC tick 推进各世界计数并检查到期 (`elapsed >= (ctick+1) * interval`);
 *  - 到期且上一轮已跑完 (busy 可获取) -> 立即在本心跳内跑完这一轮 ChoTen tick;
 *  - 上一轮还没跑完 (busy 被占) -> 本心跳跳过, **ChoTen tick 顺延到跑完后的
 *    下一个心跳** (超时则在跑完后立刻接着跑, 永不并发重叠);
 *  - 运行锁保证同一世界的 ChoTen tick 严格串行。
 */
object MachineScheduler {

    /** ChoTen tick 周期 (MC tick); config: machine.ctick-interval, 默认 10 */
    @Volatile
    var interval: Long = 10L
        private set

    /** 每 ChoTen tick 每世界处理预算 (config: machine.tick-budget, 默认 256) */
    @Volatile
    var budget: Int = 256
        private set

    /** 是否异步预热配方匹配 */
    @Volatile
    var asyncMatch: Boolean = true
        private set

    /** 全局暂停 (管理命令/调试用) */
    @Volatile
    var paused: Boolean = false
        private set

    private val running = AtomicBoolean(false)

    /** 主线程心跳任务句柄 (stop/reload 时必须取消, 否则旧闭包叠加 -> 重复心跳)。 */
    @Volatile
    private var task: PlatformExecutor.PlatformTask? = null

    /** 队列/幂等集合共用的全局锁 (排队机器数量级小, 一把锁足够)。 */
    private val lock = Any()

    /** 每世界调度状态 (心跳在主线程, 注册路径可能并发 -> ConcurrentHashMap)。 */
    private class WorldState {
        /** 自任务创建起流逝的 MC tick 数 */
        val elapsed = AtomicLong(0L)
        /** 已完成的 ChoTen tick 轮次 */
        val ctick = AtomicLong(0L)
        /** 本世界 ChoTen tick 是否正在运行 (运行锁) */
        val busy = AtomicBoolean(false)
        /** 上一轮处理台数 (统计) */
        @Volatile
        var lastProcessed: Int = 0
        /** 上一轮结束时的队列积压 (统计) */
        @Volatile
        var lastQueueSize: Int = 0
        /** 待处理队列 (主线程访问) */
        val queue = ArrayDeque<MachineInstance>()
        /** 幂等集合 (与 queue 同 [MachineScheduler.lock]) */
        val queued = HashSet<MachineInstance>()
    }

    private val worlds = ConcurrentHashMap<String, WorldState>()

    /**
     * 调度世代号: 每次 [start] 自增。
     *
     * 异步预热闭包在提交时记录当时的世代, 回填前比对 —— 不匹配说明期间发生过
     * reload (组件/定义已换), 结果必须丢弃, 否则旧定义算出的配方会被写进
     * 新定义下的机器。
     */
    @Volatile
    private var epoch: Int = 0


    // 全局统计 (调试命令读): 所有世界上轮之和
    @Volatile
    var lastProcessed: Int = 0
        private set
    @Volatile
    var lastQueueSize: Int = 0
        private set

    fun configure(budgetTicks: Int, asyncMatchEnabled: Boolean, ctickInterval: Long = interval) {
        budget = budgetTicks.coerceAtLeast(1)
        asyncMatch = asyncMatchEnabled
        interval = ctickInterval.coerceAtLeast(1L)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        // 世代自增: 让 reload 前提交的异步预热结果失效 (见 maybeWarmRecipe)
        epoch++
        // 主线程心跳 (每 MC tick, 只做计数/到期判定, 与机器运算量无关)。
        task = submit(period = 1) {
            if (!running.get()) return@submit
            heartbeat()
        }
    }

    fun stop() {
        running.set(false)
        // 取消心跳任务: 只翻 running 标志的话, reload (shutdown -> start) 会
        // 在旧任务之外再 armed 一个新任务, 每次 reload 多一份心跳。
        task?.cancel()
        task = null
        // 注意: **不能** worlds.clear()。
        //
        // 重新入队的唯一来源是 CE 方块实体的 ticker (见 handleResult 的注释),
        // 而 ticker 对 off/paused 机器会在 MachineBlockBehavior.onTick 直接
        // return, 根本走不到 enqueue。若在这里丢弃 worlds, 那些持着 job /
        // pendingOutput 但已 off 的机器就再无入队机会 —— 库存与在制任务永久静默
        // 停摆 (reload 后必须手动敲一下才会恢复)。保留队列是幂等安全的:
        // enqueue 用 queued 集合去重, start() 之后心跳继续处理即可。
        // 真正 DISABLE 时由 [shutdown] 负责丢弃。
    }

    /**
     * 主线程心跳: 每 MC tick 调用。推进各世界计数, 到期则互斥运行该世界的
     * ChoTen tick。
     */
    fun heartbeat() {
        for ((worldId, ws) in worlds) {
            ws.elapsed.incrementAndGet()
            // 上一轮还没跑完 -> 顺延 ( ChoTen tick 在跑完后的下一个心跳接续)
            if (!ws.busy.compareAndSet(false, true)) continue
            val due = ws.elapsed.get() >= (ws.ctick.get() + 1) * interval
            if (!due) {
                ws.busy.set(false)
                continue
            }
            try {
                runWorldTick(worldId, ws)
                ws.ctick.incrementAndGet()
            } finally {
                ws.busy.set(false)
            }
        }
    }

    /** 运行一个世界的 ChoTen tick (调用方持有 busy 锁与 due 判定)。 */
    private fun runWorldTick(worldId: String, ws: WorldState) {
        val t = ws.ctick.get() + 1
        if (paused) {
            // 全局暂停: 保留队列不处理 (统计归零, 与旧语义一致)
            ws.lastProcessed = 0
            ws.lastQueueSize = ws.queued.size
        } else {
            val batch = takeBatch(ws)
            var processed = 0
            for (machine in batch) {
                // 已注销 (方块被破坏/区块卸载) 的实例可能还留在队列里: 跳过,
                // 否则它还会再跑一轮 step (从电网取电、改孤儿库存、对已销毁的
                // 区块调 persistHook)。
                if (MachineRegistry.get(machine.key) !== machine) continue
                val result = process(machine, t)
                processed++
                handleResult(machine, result, t)
                // 状态真的变化了才请求落盘 (库存/在制任务/燃烧进度都只存在
                // 自定义 NBT 里, 不改方块状态 -> CE 不会自己标脏)。
                runCatching { machine.persistIfChanged() }
            }
            ws.lastProcessed = processed
            ws.lastQueueSize = synchronized(lock) { ws.queued.size }
        }
        // 聚合全局统计
        var sumProcessed = 0
        var sumQueued = 0
        for ((_, w) in worlds) {
            sumProcessed += w.lastProcessed
            sumQueued += w.lastQueueSize
        }
        lastProcessed = sumProcessed
        lastQueueSize = sumQueued
        // 回收空世界: 队列清空且注册表内已无该世界的机器 (全部卸载/破坏) 时移除
        // WorldState, 否则 worlds 只增不减。只在一轮 tick 跑完后检查 (热路径零开销)。
        synchronized(lock) {
            if (ws.queue.isEmpty() && !MachineRegistry.anyInWorld(worldId)) {
                worlds.remove(worldId, ws)
            }
        }
    }

    /** 取本 ChoTen tick 预算内的机器 (轮询公平: 余量留到下一轮)。 */
    private fun takeBatch(ws: WorldState): List<MachineInstance> {
        synchronized(lock) {
            if (ws.queue.isEmpty()) return emptyList()
            val n = minOf(budget, ws.queue.size)
            val batch = ArrayList<MachineInstance>(n)
            repeat(n) {
                val machine = ws.queue.removeFirst()
                ws.queued.remove(machine)
                batch.add(machine)
            }
            return batch
        }
    }

    /**
     * 处理一台机器 (主线程)。供本调度器与外部 (例如异步预热回填后的
     * 强制推进) 调用。
     */
    fun process(machine: MachineInstance, tick: Long): MachineProcessor.StepResult {
        return try {
            val result = MachineProcessor.step(machine, tick)
            io.github.zzzyyylllty.chotenfun.debug.DebugCore.tickSteps.incrementAndGet()
            if (io.github.zzzyyylllty.chotenfun.debug.DebugCore.tracing) {
                io.github.zzzyyylllty.chotenfun.debug.DebugCore.trace(
                    "tick ${machine.machineId}@${machine.key.x},${machine.key.y},${machine.key.z} " +
                        "${result.previous.key}->${result.current.key} draw=${result.gridDrawn} gain=${result.gridGained}" +
                        (if (result.jobStarted) " started" else "") +
                        (if (result.jobCompleted) " completed" else "")
                )
            }
            // 被 /ctfdebug mark 盯住的方块: 每 ChoTen tick 画一圈粒子
            if (io.github.zzzyyylllty.chotenfun.debug.DebugState.isMarked(machine.key)) {
                io.github.zzzyyylllty.chotenfun.debug.DebugState.emit(
                    io.github.zzzyyylllty.chotenfun.debug.DebugState.worldOf(machine.key.worldId),
                    machine.key.x, machine.key.y, machine.key.z,
                )
            }
            // 输入签名变化且机器空闲时, 提交异步预热
            maybeWarmRecipe(machine)
            result
        } catch (t: Throwable) {
            // 单台机器异常不拖垮整个调度循环; 休眠该机器避免每轮重复抛出刷日志,
            // 交互/命令唤醒后给逻辑一次自愈机会。
            io.github.zzzyyylllty.chotenfun.logger.warningS("Machine tick failed for ${machine}, parking it: ${t}")
            io.github.zzzyyylllty.chotenfun.debug.DebugCore.trace(
                "TICK-FAIL ${machine.machineId}@${machine.key.x},${machine.key.y},${machine.key.z}: " +
                    "${t.javaClass.simpleName}: ${t.message}"
            )
            machine.state.status = MachineStatus.ERROR
            machine.state.off = true
            MachineProcessor.StepResult(MachineStatus.ERROR, MachineStatus.ERROR)
        }
    }

    private fun handleResult(machine: MachineInstance, result: MachineProcessor.StepResult, tick: Long) {
        if (result.jobCompleted) {
            MachineEvents.fireComplete(machine, result)
        }
        if (result.jobStarted) {
            MachineEvents.fireStart(machine)
        }
        if (result.statusChanged) {
            MachineEvents.fireStatusChange(machine, result.previous, result.current)
        }
        // 重入队由 CE ticker 负责 (区块加载期间每 MC tick 入队一次, 按世界分桶);
        // 这里不回填, 避免"调度器处理一次 + ticker 再入队一次"的双倍速率。
    }

    /** CE ticker / 交互回调: 把机器加入其所在世界的待处理队列 (幂等)。 */
    fun enqueue(machine: MachineInstance) {
        if (!running.get()) return
        val ws = worlds.computeIfAbsent(machine.key.worldId) { WorldState() }
        synchronized(lock) {
            if (ws.queued.add(machine)) ws.queue.addLast(machine)
        }
    }

    /** 休眠机器被唤醒后重新入队。 */
    fun wakeAndEnqueue(machine: MachineInstance) {
        MachineProcessor.wake(machine)
        enqueue(machine)
    }

    /** 若输入签名与上次预热不一致, 异步预热配方匹配 (结果同步回填)。 */
    private fun maybeWarmRecipe(machine: MachineInstance) {
        if (!asyncMatch) return
        if (machine.state.job != null) return
        // 休眠/暂停机器不会有交互引起的输入变化 (输入槽只被玩家/物流改动,
        // 两者都会先 wake), 跳过预热省掉每 ctick 的 NBT 签名读取。
        if (machine.state.off || machine.state.paused) return
        val slots = machine.slotMap
        if (slots.byRole(SlotRole.INPUT).isEmpty()) return
        // 复用 step 阶段 6 刚刷新的库存签名 (未变化则原本就相等, 变化则刚被赋值),
        // 不再重复做一次全槽 NBT 签名读取。提前退出的路径 (红石阻挡等) 签名可能
        // 略滞后, 但异步结果回填后主线程仍会按新鲜签名校验, 不会误用。
        val signature = machine.state.inputSignature
        if (signature == -1L) return // step 标记的竞态失效值; 下轮重新匹配
        // 与上次预热的签名比较 (不是 state.inputSignature 的旧值语义 —— 那个被
        // step 每轮更新, 拿它比较会让预热永不触发)。
        if (signature == machine.lastWarmSignature) return
        if (machine.asyncRecipe?.first == signature) {
            machine.lastWarmSignature = signature
            return
        }
        machine.lastWarmSignature = signature
        // 复制输入快照 (异步线程不得触碰库存)
        val inputSnap = slots.byRole(SlotRole.INPUT).map { Triple(it, machine.access.itemKey(it.index), machine.access.itemAmount(it.index)) }
        val catalystSnap = slots.byRole(SlotRole.CATALYST).map { Triple(it, machine.access.itemKey(it.index), machine.access.itemAmount(it.index)) }
        // 世代号: reload (stop/start) 后旧闭包可能还在跑, 它手里的 machineId
        // 指向的是**旧定义**。回填时若世代已变, 结果作废 —— 否则会把旧配方的
        // 匹配结果写进新定义下的机器 (产出/耗材全错)。
        val generation = epoch
        submit(async = true) {
            // 提交到线程池到真正执行之间世代可能已变, 执行前先快速判定一次
            if (generation != epoch) return@submit
            val keyOf = { index: Int ->
                (inputSnap + catalystSnap).firstOrNull { it.first.index == index }?.second
            }
            val amountOf = { index: Int ->
                (inputSnap + catalystSnap).firstOrNull { it.first.index == index }?.third ?: 0
            }
            val matched = MachineRecipeManager.match(
                machine.machineId,
                inputSnap.map { it.first },
                catalystSnap.map { it.first },
                keyOf,
                amountOf
            )
            // 回到主线程回填: 世代判定与写入都在主线程完成, reload (同在主线程)
            // 不可能插进"判定通过 -> 写入"之间, 旧定义的结果不会漏进新机器。
            submit {
                if (generation != epoch) return@submit
                // 结果回填 (带签名; 主线程 step 时验证签名一致才使用)
                machine.asyncRecipe = signature to matched
            }
        }
    }

    /** 全局暂停/恢复。 */
    fun setPaused(value: Boolean) {
        paused = value
    }

    /**
     * 调试用: 清空全部世界的待处理队列, 返回被清空的世界数。
     *
     * 幂等集合与队列一并清空 —— 只清队列会让 `queued` 残留, 之后
     * 入队判定为"已在队列中"而永远不再入队 (机器静默停摆)。
     */
    fun clearQueues(): Int {
        synchronized(lock) {
            val touched = worlds.values.count { it.queue.isNotEmpty() || it.queued.isNotEmpty() }
            for (ws in worlds.values) {
                ws.queue.clear()
                ws.queued.clear()
                ws.lastProcessed = 0
                ws.lastQueueSize = 0
            }
            lastProcessed = 0
            lastQueueSize = 0
            return touched
        }
    }

    /** 调试用: 每个世界的队列/幂等集合大小 (队列, 幂等集合)。 */
    fun queueSizes(): Map<String, Pair<Int, Int>> = synchronized(lock) {
        worlds.mapValues { it.value.queue.size to it.value.queued.size }
    }

    /** 调试用: 某世界的排队机器 (按入队顺序)。 */
    fun queuedMachines(worldId: String): List<MachineInstance> = synchronized(lock) {
        worlds[worldId]?.queue?.toList().orEmpty()
    }

    /** 全部已注册世界 id (调试统计用)。 */
    fun worldIds(): Set<String> = worlds.keys.toSet()

    fun isRunning(): Boolean = running.get()

    /** 全局 ChoTen tick 轮次 (所有世界之和, 供命令显示)。 */
    fun worldTick(): Long = worlds.values.sumOf { it.ctick.get() }

    /** 指定世界的 ChoTen tick 轮次。 */
    fun worldTick(worldId: String): Long = worlds[worldId]?.ctick?.get() ?: 0L

    /** 指定世界的 ChoTen tick 是否正在运行 (诊断用)。 */
    fun isWorldBusy(worldId: String): Boolean = worlds[worldId]?.busy?.get() ?: false

    /**
     * 测试/调试: 立即运行一轮 ChoTen tick (所有已注册世界, 忽略 elapsed
     * 到期判定)。生产路径走 [heartbeat]。
     */
    fun tick() {
        for ((worldId, ws) in worlds) {
            if (!ws.busy.compareAndSet(false, true)) continue
            try {
                runWorldTick(worldId, ws)
                ws.ctick.incrementAndGet()
            } finally {
                ws.busy.set(false)
            }
        }
    }

    /** 供测试: 重置内部状态。 */
    fun resetForTest() {
        running.set(false)
        runCatching { task?.cancel() }
        task = null
        synchronized(lock) { worlds.clear() }
        paused = false
        lastProcessed = 0
        lastQueueSize = 0
    }

    /** 供主类 DISABLE 调用: 停心跳并丢弃运行时状态 (此后不再 start)。 */
    fun shutdown() {
        stop()
        synchronized(lock) { worlds.clear() }
        paused = false
        lastProcessed = 0
        lastQueueSize = 0
    }
}
