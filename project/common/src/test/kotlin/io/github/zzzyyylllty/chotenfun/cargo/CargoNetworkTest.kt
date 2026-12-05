package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.power.PowerNodeKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 物流网络/单元变体/传输计费纯逻辑测试 (不触 Bukkit; storage 用内存实现)。
 */
class CargoNetworkTest {

    private class MemStorage(
        override val id: String,
        private val slots: MutableList<Pair<String, Int>?> = MutableList(9) { null },
        private val online: Boolean = true,
    ) : CargoStorage {
        override fun isOnline(): Boolean = online
        override fun insert(key: String, amount: Int): Int {
            if (!online) return 0
            var remaining = amount
            for (i in slots.indices) {
                if (remaining <= 0) break
                val cur = slots[i] ?: continue
                if (cur.first != key) continue
                val room = 64 - cur.second
                if (room <= 0) continue
                val put = minOf(room, remaining)
                slots[i] = key to (cur.second + put)
                remaining -= put
            }
            for (i in slots.indices) {
                if (remaining <= 0) break
                val cur = slots[i]
                if (cur != null && cur.second > 0) continue
                val put = minOf(64, remaining)
                slots[i] = key to put
                remaining -= put
            }
            return amount - remaining
        }

        override fun extract(filter: String?, amount: Int): Pair<String, Int>? {
            if (!online) return null
            for (i in slots.indices) {
                val cur = slots[i] ?: continue
                if (cur.second <= 0) continue
                if (filter != null && cur.first != filter) continue
                val take = minOf(cur.second, amount)
                slots[i] = cur.first to (cur.second - take)
                if (slots[i]!!.second <= 0) slots[i] = null
                return cur.first to take
            }
            return null
        }

        fun total(key: String): Int = slots.filterNotNull().filter { it.first == key }.sumOf { it.second }
    }

    @Test
    fun `recompute groups nodes into networks by distance`() {
        CargoNetworkManager.clear()
        // 网络A: hub(8) + unit(8) 相距 5 -> 同网; 网络B: hub 相距 100 -> 独立
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 0, 0, 0), CargoNodeType.HUB, 8))
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 5, 0, 0), CargoNodeType.UNIT, 8))
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 100, 0, 0), CargoNodeType.HUB, 8))
        val count = CargoNetworkManager.recompute()
        assertEquals(2, count)
        val netA = CargoNetworkManager.network(CargoNodeKey("w", 5, 0, 0))!!
        assertTrue(netA.isUsable)
        assertEquals(2, netA.nodeCount)
        val netB = CargoNetworkManager.network(CargoNodeKey("w", 100, 0, 0))!!
        assertTrue(netB.isUsable)
        assertEquals(1, netB.nodeCount)
        // 注销中枢 -> 网络A冻结 (missing_hub)
        CargoNetworkManager.unregister(CargoNodeKey("w", 0, 0, 0))
        CargoNetworkManager.recompute()
        val netA2 = CargoNetworkManager.network(CargoNodeKey("w", 5, 0, 0))!!
        assertFalse(netA2.isUsable)
        assertEquals("missing_hub", netA2.reason)
    }

    @Test
    fun `bridge extends connectivity`() {
        CargoNetworkManager.clear()
        // hub(4) -- 桥(4) -- unit(4): 相邻两段各 4 格, 桥接力
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 0, 0, 0), CargoNodeType.HUB, 4))
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 4, 0, 0), CargoNodeType.BRIDGE, 4))
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 8, 0, 0), CargoNodeType.UNIT, 4))
        CargoNetworkManager.recompute()
        assertEquals(1, CargoNetworkManager.networkCount)
        val net = CargoNetworkManager.network(CargoNodeKey("w", 8, 0, 0))!!
        assertEquals(3, net.nodeCount)
    }

    @Test
    fun `hub conflict freezes network`() {
        CargoNetworkManager.clear()
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 0, 0, 0), CargoNodeType.HUB, 8))
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 3, 0, 0), CargoNodeType.HUB, 8))
        CargoNetworkManager.register(CargoNode(CargoNodeKey("w", 5, 0, 0), CargoNodeType.UNIT, 8))
        CargoNetworkManager.recompute()
        val net = CargoNetworkManager.network(CargoNodeKey("w", 5, 0, 0))!!
        assertFalse(net.isUsable)
        assertEquals("hub_conflict", net.reason)
    }

    @Test
    fun `unit variant parse`() {
        assertEquals(CargoUnitVariant(false, false, false), CargoUnitVariant.parse(null))
        assertEquals(CargoUnitVariant(true, false, false), CargoUnitVariant.parse("layered"))
        assertEquals(CargoUnitVariant(true, true, true), CargoUnitVariant.parse("layered_limited_stacked"))
        assertEquals(CargoUnitVariant(false, false, true), CargoUnitVariant.parse("stacked"))
    }

    @Test
    fun `node type parse`() {
        assertEquals(CargoNodeType.HUB, CargoNodeType.parse("hub"))
        assertEquals(CargoNodeType.BRIDGE, CargoNodeType.parse("connector"))
        assertEquals(CargoNodeType.UNIT, CargoNodeType.parse("storage"))
        assertNull(CargoNodeType.parse("unknown_thing"))
    }

    @Test
    fun `dirty flag round trip`() {
        CargoScheduler.resetForTest()
        assertFalse(CargoScheduler.consumeDirty())
        CargoScheduler.markDirty()
        assertTrue(CargoScheduler.consumeDirty())
        assertFalse(CargoScheduler.consumeDirty())
    }

    /**
     * 回归: 目标只收下一部分时, 剩余物品必须退回来源而不是凭空消失。
     * (旧实现忽略 insert 返回值, 退不回的部分被静默销毁。)
     */
    @Test
    fun `move refunds items the destination rejects`() {
        val from = MemStorage("from")
        val to = MemStorage("to", MutableList(9) { "x" to 64 }) // 满, 且不同 key -> 全部拒收
        from.insert("material:iron_ingot", 10)
        val moved = CargoTransfer.move(from, to, "material:iron_ingot", 10, 0L, CargoNodeKey("w", 0, 0, 0))
        assertEquals(0, moved, "destination must reject everything")
        assertEquals(10, from.total("material:iron_ingot"), "all 10 must be refunded to source")
    }

    /** 回归: refundInsert 默认等同 insert (非分区端点行为不变)。 */
    @Test
    fun `refundInsert defaults to insert`() {
        val s = MemStorage("s")
        assertEquals(7, s.refundInsert("material:stone", 7))
        assertEquals(7, s.total("material:stone"))
    }

    /** 回归: 默认 transportable 放行 (纯 key 语义保持不变)。 */
    @Test
    fun `transportable defaults to true`() {
        assertTrue(MemStorage("s").transportable("material:stone"))
    }
    @Test fun `unregister immediately invalidates captured network before next heartbeat`() {
        CargoNetworkManager.clear()
        val hub = CargoNodeKey("w", 0, 0, 0)
        val unit = CargoNodeKey("w", 1, 0, 0)
        CargoNetworkManager.register(CargoNode(hub, CargoNodeType.HUB, 8))
        CargoNetworkManager.register(CargoNode(unit, CargoNodeType.UNIT, 8, storage = MemStorage("unit")))
        CargoNetworkManager.recompute()
        val captured = CargoNetworkManager.network(unit)!!
        assertTrue(captured.isUsable)
        CargoNetworkManager.unregister(hub)
        assertFalse(captured.isUsable)
        assertTrue(captured.storages().isEmpty())
        assertNull(CargoNetworkManager.network(unit))
    }

}
