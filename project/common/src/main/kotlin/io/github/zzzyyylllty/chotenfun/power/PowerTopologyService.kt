package io.github.zzzyyylllty.chotenfun.power

import taboolib.common.platform.function.submit
import taboolib.common.platform.function.submitAsync
import java.util.concurrent.atomic.AtomicBoolean

/** Bridges the synchronous CE callbacks and asynchronous pure graph calculation. */
class PowerTopologyService(
    val manager: PowerNetworkManager = PowerNetworkManager(),
    private val periodTicks: Long = 20L,
    /** 电网能量池; 拓扑应用成功后按最新网络推进充放能。为 null 时不结算能量。 */
    private val gridEnergy: PowerGridEnergyManager? = null
) {
    private val calculationRunning = AtomicBoolean(false)
    @Volatile
    private var running = false
    private var task: taboolib.common.platform.service.PlatformExecutor.PlatformTask? = null

    fun start() {
        if (running) return
        running = true
        PowerNodeBridge.manager = manager
        manager.markAllDirty()
        task = submit(period = periodTicks.coerceAtLeast(1L)) {
            scheduleRecompute()
        }
    }

    /**
     * 停止服务。[clearEnergy] 只在插件真正 DISABLE 时为 true: reload 改
     * recompute-period / power.enabled 会重建服务, 但电网池是跨 reload 共享的,
     * 那时清空会让所有电网存量归零。
     */
    fun stop(clearEnergy: Boolean = false) {
        running = false
        task?.cancel()
        task = null
        if (PowerNodeBridge.manager === manager) {
            PowerNodeBridge.manager = null
        }
        if (clearEnergy) gridEnergy?.clear()
        manager.clear()
    }

    fun scheduleRecompute() {
        if (!running || !manager.hasDirtyNodes()) {
            // 没有拓扑变化也要推进能量池 (发电机持续发电)。
            gridEnergy?.tick(manager.networks(), periodTicks)
        } else {
            // The flag stays held until the main thread has applied (or restored) the
            // result, so at most one calculation is ever in flight.
            if (!calculationRunning.compareAndSet(false, true)) {
                gridEnergy?.tick(manager.networks(), periodTicks)
                return
            }
            val snapshot = manager.snapshotIfDirty()
            if (snapshot == null) {
                calculationRunning.set(false)
                gridEnergy?.tick(manager.networks(), periodTicks)
            } else {
                // 异步重算这一轮也要结算发电, 否则拓扑变动期间发电整期丢失
                gridEnergy?.tick(manager.networks(), periodTicks)
                submitAsync {
                    try {
                        val result = manager.calculate(snapshot)
                        submit {
                            try {
                                if (running) {
                                    if (!manager.apply(result)) manager.markAllDirty()
                                } else {
                                    manager.restoreDirty(snapshot)
                                }
                            } finally {
                                calculationRunning.set(false)
                            }
                        }
                    } catch (throwable: Throwable) {
                        submit {
                            try {
                                manager.restoreDirty(snapshot)
                            } finally {
                                calculationRunning.set(false)
                            }
                        }
                        throw throwable
                    }
                }
            }
        }
        // 物流拓扑: 节点增删标脏后按同一节拍重算 (并查集, 纯内存, 主线程直算)。
        // 物流异常不能杀死电力循环, 因此独立捕获。
        try {
            if (io.github.zzzyyylllty.chotenfun.cargo.CargoScheduler.consumeDirty()) {
                io.github.zzzyyylllty.chotenfun.cargo.CargoNetworkManager.recompute()
            }
        } catch (t: Throwable) {
            taboolib.common.platform.function.warning("[ChoTenFuns] Cargo recompute failed: ${t.message}")
        }
    }
}
