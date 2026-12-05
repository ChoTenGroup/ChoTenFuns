package io.github.zzzyyylllty.chotenfun.cargo

import taboolib.common.platform.function.submit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 物流系统运行时调度:
 *
 *  - 拓扑驱动: 独立心跳 (不依赖电力系统开关), 消费脏标记并重算网络;
 *  - 节拍: ChoTen tick 门控在节点自己的 ticker (CargoBlockEntityController),
 *    无中央扫描; 本对象只承载跨模块钩子。
 */
object CargoScheduler {

    private val dirty = AtomicBoolean(false)
    private val started = AtomicBoolean(false)

    @Volatile
    var running = false
        private set
    @Volatile
    private var task: taboolib.common.platform.service.PlatformExecutor.PlatformTask? = null

    /** 节点增删时调用 (任意线程)。 */
    fun markDirty() {
        dirty.set(true)
    }

    /** 当前是否有待重算脏标记 (只读; 统计/命令用)。 */
    fun isDirty(): Boolean = dirty.get()

    /** 拓扑节拍消费 (主线程): true = 本轮需要重算。 */
    fun consumeDirty(): Boolean = dirty.compareAndSet(true, false)

    /**
     * 启动独立拓扑心跳 (ENABLE 阶段; 与 power.enabled 解耦)。
     * @param periodTicks 主线程心跳周期 (MC tick)
     */
    fun start(periodTicks: Long = 20L) {
        // compareAndSet: 避免两个并发调用同时通过 if (running) 检查后各启动一个 task
        if (!started.compareAndSet(false, true)) return
        running = true
        task = submit(period = periodTicks.coerceAtLeast(1L)) {
            if (consumeDirty()) {
                runCatching { CargoNetworkManager.recompute() }.onFailure {
                    taboolib.common.platform.function.warning("[ChoTenFuns] Cargo topology recompute failed: ${it.message}")
                }
            }
        }
    }

    fun stop() {
        started.set(false)
        running = false
        task?.cancel()
        task = null
    }

    /** 测试: 重置。 */
    fun resetForTest() {
        dirty.set(false)
    }
}
