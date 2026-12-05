package io.github.zzzyyylllty.chotenfun.power

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * 电网能量池。按 [PowerNetworkSnapshot.identity] 维护一张可充放能量的池表:
 *
 *  - 发电机 (generationRate > 0) 每 tick 向池中注入能量
 *  - 电容 (energyCapacity) 与活跃中枢的基础容量决定池的上限
 *  - 耗电器 (机器) 按需抽取; 池内不足时只能取到剩余部分
 *
 * 池只在网络 [PowerNetworkStatus.ACTIVE] 时充能/取能。identity 在拓扑不变时稳定,
 * 网络拆分/合并会换 identity, 旧池的存量只移交给共享成员节点的后继网络;
 * 没有后继 (区块卸载断网) 时冻结保留, 不跨到无关网络。
 *
 * 线程安全: 所有方法可在任意线程调用 (拓扑 apply 与机器 tick 都在主线程,
 * 预留锁以便未来异步计算)。数据纯内存, 不持久化 —— 电网池是瞬时缓冲,
 * 重启后由发电机组重新充满, 机器自身缓存不受影响。
 */
class PowerGridEnergyManager {

    data class GridPool(
        val stored: Long,
        val capacity: Long,
        val generationPerTick: Long
    )

    private val lock = ReentrantReadWriteLock()
    private val pools = HashMap<String, Pool>()
    private var hubBaseCapacity: Long = 0L

    /** 由主类在启动/reload 时同步中枢基础容量设置。 */
    fun setHubBaseCapacity(capacity: Long) {
        lock.write {
            hubBaseCapacity = capacity.coerceAtLeast(0L)
            // 容量变化即时生效: 下一轮 sync 会夹紧存量。
        }
    }

    fun hubBaseCapacity(): Long = lock.read { hubBaseCapacity }

    /**
     * 按最新拓扑推进所有池 (发电入池、按容量夹紧), 并处理已消失的网络。
     * 在主线程由定时任务调用。
     *
     * [elapsedTicks] 为距上次调用经过的 MC tick 数。发电量按
     * `generationPerTick * elapsedTicks / REFERENCE_TICKS` 结算 (余数按池累计),
     * 因此修改 `power.recompute-period` 不再成倍改变发电速率; 默认周期 20 时
     * 与旧版 "每周期 + 一次 generationPerTick" 的数值完全一致。
     */
    fun tick(networks: List<PowerNetworkSnapshot>, elapsedTicks: Long = REFERENCE_TICKS) {
        val elapsed = elapsedTicks.coerceAtLeast(0L)
        lock.write {
            // HashSet 用于 O(1) 存活检测, 避免每个孤儿都对 live 列表做线性扫描
            val liveIds = HashSet<String>(networks.size * 2)
            for (n in networks) liveIds.add(n.identity)

            // 本轮未被任何网络认领的池 -> 孤儿。连同上轮冻结下来的孤儿一起结算。
            for ((identity, pool) in pools.entries.filter { it.key !in liveIds }) {
                pools.remove(identity)
                if (pool.stored > 0L) frozen.addLast(Orphan(pool.stored, pool.members))
            }
            // 冻结表上限: 超出时丢弃最早的孤儿 (纯运行时缓冲, 重启本就清空),
            // 防止节点被永久拆除后孤儿永远无人认领、列表无限增长。
            while (frozen.size > MAX_FROZEN_ORPHANS) frozen.removeFirst()

            // sortedBy 一次性快照排序, 供两处循环共用 (避免重复排序分配)
            val ordered = networks.sortedBy { it.identity }

            for (network in ordered) {
                val capacity = network.capacitorCapacity
                val pool = pools.getOrPut(network.identity) { Pool(0L, capacity) }
                pool.capacity = capacity
                pool.status = network.status
                pool.generationPerTick = network.generationPerTick
                pool.members = network.nodes
                // 非活跃: 冻结 (不清零, 恢复后能量回来)
                if (network.status != PowerNetworkStatus.ACTIVE) continue
                // 容量收缩 (拆电容): 立即夹紧存量; 未满时继续充能
                if (pool.stored > capacity) {
                    pool.stored = capacity
                } else if (pool.stored < capacity) {
                    pool.stored = minOf(capacity, pool.stored + pool.generate(network.generationPerTick, elapsed))
                }
            }

            // 孤儿存量只补给与它**共享成员节点**的活跃网络 (合并/拆分的后继),
            // 按 identity 顺序装满一个再轮到下一个, 不丢也不复制。
            // 找不到后继 (整片区块卸载, 节点全部注销) 时冻结保留, 等同一批节点
            // 重新组网后再归还 —— 不会被"传送"进无关的电网 (别的玩家/世界)。
            if (frozen.isNotEmpty()) {
                // 任意状态网络覆盖的节点: 用于判断孤儿是否"仍有人认领" (非活跃后继也算,
                // 等它恢复活跃再归还), 完全无人认领的孤儿累计闲置时长, 超时丢弃。
                val claimedNodes = HashSet<PowerNodeKey>()
                for (network in networks) claimedNodes.addAll(network.nodes)
                // 节点 -> 全部包含它的活跃网络 (一对多: 不能只记最后一个, 否则拆分
                // 时只有一个后继能承接, 装不下的部分永远冻结 = 能量丢失)
                val activeByNode = HashMap<PowerNodeKey, MutableList<PowerNetworkSnapshot>>()
                for (network in ordered) {
                    if (network.status != PowerNetworkStatus.ACTIVE) continue
                    for (node in network.nodes) activeByNode.getOrPut(node) { ArrayList(1) }.add(network)
                }
                val iterator = frozen.iterator()
                while (iterator.hasNext()) {
                    val orphan = iterator.next()
                    // 保持按 identity 排序的后继顺序; 只有一个后继时无需排序分配
                    val successorSet = orphan.members.flatMapTo(LinkedHashSet()) { activeByNode[it].orEmpty() }
                    val successors: Collection<PowerNetworkSnapshot> =
                        if (successorSet.size > 1) successorSet.sortedBy { it.identity } else successorSet
                    for (successor in successors) {
                        if (orphan.stored <= 0L) break
                        val target = pools[successor.identity] ?: continue
                        val room = target.capacity - target.stored
                        if (room <= 0L) continue
                        val added = minOf(room, orphan.stored)
                        target.stored += added
                        orphan.stored -= added
                    }
                    if (orphan.stored <= 0L) {
                        iterator.remove()
                        continue
                    }
                    if (orphan.members.any { it in claimedNodes }) {
                        orphan.idleTicks = 0L
                    } else {
                        orphan.idleTicks += elapsed
                        // 成员节点长期不再出现 (方块已拆除/世界删除): 放弃这份存量
                        if (orphan.idleTicks >= MAX_ORPHAN_IDLE_TICKS) iterator.remove()
                    }
                }
            }
        }
    }

    /**
     * 从指定电网池抽取至多 [amount] 能量, 返回实际抽到的量。
     * 电网不存在 / 非活跃 / 池空时返回 0。
     */
    fun draw(identity: String, amount: Long): Long {
        if (amount <= 0L) return 0L
        lock.write {
            val pool = pools[identity] ?: return 0L
            if (pool.status != PowerNetworkStatus.ACTIVE) return 0L
            val taken = minOf(pool.stored, amount)
            if (taken > 0L) pool.stored -= taken
            return taken
        }
    }

    /**
     * 向指定电网池注入至多 [amount] 能量, 返回实际注入的量 (受容量上限约束)。
     *
     * 供机器发电机使用: 与 [tick] 的拓扑驱动发电不同, 这里的注入来自具体方块的
     * 燃烧/光照逻辑, 每 ctick 调用一次。电网不存在 / 非活跃时返回 0 ——
     * 机器必须真的接入一个活跃电网, 否则发出的电无处可去。
     */
    fun deposit(identity: String, amount: Long): Long {
        if (amount <= 0L) return 0L
        lock.write {
            val pool = pools[identity] ?: return 0L
            if (pool.status != PowerNetworkStatus.ACTIVE) return 0L
            val room = pool.capacity - pool.stored
            if (room <= 0L) return 0L
            val added = minOf(room, amount)
            pool.stored += added
            return added
        }
    }

    /** 查询电网池状态 (不存在返回 null)。 */
    fun pool(identity: String): GridPool? = lock.read {
        pools[identity]?.let { GridPool(it.stored, it.capacity, it.generationPerTick) }
    }

    /**
     * 电网池还能收下多少能量 (只读, 不写入)。
     *
     * 点火/燃烧类发电机在**消耗燃料之前**用它做一次判定: 容量已满 (或电网不存在 /
     * 非活跃) 时应当继续等, 而不是先把燃料烧掉再让 [deposit] 静默截断成 0。
     */
    fun freeCapacity(identity: String): Long = lock.read {
        val pool = pools[identity] ?: return@read 0L
        if (pool.status != PowerNetworkStatus.ACTIVE) return@read 0L
        (pool.capacity - pool.stored).coerceAtLeast(0L)
    }

    /** 电网池剩余能量。 */
    fun stored(identity: String): Long = lock.read { pools[identity]?.stored ?: 0L }

    fun clear() = lock.write {
        pools.clear()
        frozen.clear()
    }

    /** 已脱离任何网络、等待原成员节点重新组网的冻结存量。 */
    private class Orphan(var stored: Long, val members: Set<PowerNodeKey>) {
        /** 连续无任何网络认领其成员节点的累计 MC tick 数。 */
        var idleTicks: Long = 0L
    }

    private val frozen = ArrayDeque<Orphan>()

    private class Pool(
        var stored: Long,
        var capacity: Long,
        /** 上次 tick 记录的网络状态; [draw]/[deposit] 只对活跃电网放行。 */
        var status: PowerNetworkStatus = PowerNetworkStatus.ACTIVE,
        /** 上次 tick 记录的拓扑聚合发电速率 (供 [pool] 查询展示)。 */
        var generationPerTick: Long = 0L,
        /** 上次 tick 时的成员节点 (孤儿结算时用来寻找后继网络)。 */
        var members: Set<PowerNodeKey> = emptySet(),
        /** 发电结算的余数 (单位: generation * tick), 避免整除丢失小额发电。 */
        var generationRemainder: Long = 0L,
    ) {
        fun generate(rate: Long, elapsed: Long): Long {
            if (rate <= 0L || elapsed <= 0L) return 0L
            val total = rate * elapsed + generationRemainder
            generationRemainder = total % REFERENCE_TICKS
            return total / REFERENCE_TICKS
        }
    }

    companion object {
        /** 发电结算基准: generationPerTick 视为每 20 MC tick 的发电量 (与旧版默认周期一致)。 */
        const val REFERENCE_TICKS: Long = 20L

        /** 冻结孤儿数量上限 (超出丢弃最早的)。 */
        const val MAX_FROZEN_ORPHANS: Int = 1024

        /** 孤儿无人认领的最长保留时间: 30 分钟 (MC tick)。 */
        const val MAX_ORPHAN_IDLE_TICKS: Long = 20L * 60L * 30L
    }
}
