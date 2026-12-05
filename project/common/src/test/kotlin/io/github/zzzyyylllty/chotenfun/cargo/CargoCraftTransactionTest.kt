package io.github.zzzyyylllty.chotenfun.cargo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CargoCraftTransactionTest {
    private class Source(val items: MutableMap<String, Int>, var extractLimit: Int = Int.MAX_VALUE, val refundLimit: Int = Int.MAX_VALUE) {
        var extracted = 0
        fun source() = CraftSource({ items.toMap() }, { key, want ->
            val n = minOf(items[key] ?: 0, want, (extractLimit - extracted).coerceAtLeast(0))
            if (n == 0) null else {
                items[key] = (items[key] ?: 0) - n
                extracted += n
                key to n
            }
        }, { key, n ->
            val put = minOf(n, refundLimit)
            items[key] = (items[key] ?: 0) + put
            put
        })
    }

    @Test fun `short snapshot does not touch any ingredients`() {
        val source = Source(mutableMapOf("iron" to 63))
        var committed = false
        assertFalse(CargoCraftTransaction.execute(listOf(CraftAmount("iron", 64)), listOf(source.source()),
            emergencyRefund = { _, _ -> error("unexpected refund") }, commit = { committed = true }))
        assertEquals(63, source.items["iron"])
        assertEquals(0, source.extracted)
        assertFalse(committed)
    }

    @Test fun `mid gather failure refunds all earlier keys and exact sources`() {
        val a = Source(mutableMapOf("iron" to 32))
        val b = Source(mutableMapOf("iron" to 32, "wood" to 1), extractLimit = 32)
        assertFalse(CargoCraftTransaction.execute(listOf(CraftAmount("iron", 64), CraftAmount("wood", 1)),
            listOf(a.source(), b.source()), emergencyRefund = { _, _ -> error("unexpected overflow") }, commit = { error("must not publish") }))
        assertEquals(32, a.items["iron"])
        assertEquals(32, b.items["iron"])
        assertEquals(1, b.items["wood"])
    }

    @Test fun `payment failure returns all materials and never publishes`() {
        val source = Source(mutableMapOf("milk" to 3, "wheat" to 3))
        assertFalse(CargoCraftTransaction.execute(listOf(CraftAmount("milk", 3), CraftAmount("wheat", 3)),
            listOf(source.source()), pay = { false }, emergencyRefund = { _, _ -> error("unexpected") }, commit = { error("must not publish") }))
        assertEquals(mapOf("milk" to 3, "wheat" to 3), source.items)
    }

    @Test fun `refund overflow is retained through emergency callback`() {
        val source = Source(mutableMapOf("iron" to 64), refundLimit = 0)
        var retained = 0
        assertFalse(CargoCraftTransaction.execute(listOf(CraftAmount("iron", 64)), listOf(source.source()),
            pay = { false }, emergencyRefund = { k, n -> assertEquals("iron", k); retained += n }, commit = {}))
        assertEquals(64, retained + (source.items["iron"] ?: 0))
    }

    @Test fun `duplicate ingredient rows are combined across storages once`() {
        val a = Source(mutableMapOf("iron" to 2))
        val b = Source(mutableMapOf("iron" to 1))
        var committed = 0
        assertTrue(CargoCraftTransaction.execute(List(3) { CraftAmount("iron", 1) }, listOf(a.source(), b.source()),
            emergencyRefund = { _, _ -> error("unexpected") }, commit = { committed++ }))
        assertEquals(1, committed)
        assertEquals(0, a.items["iron"])
        assertEquals(0, b.items["iron"])
    }

    @Test fun `container returns must all fit before primary output is published`() {
        val before = listOf<CraftAmount?>(null, CraftAmount("stone", 64))
        assertNull(CargoCraftTransaction.pack(before, listOf(CraftAmount("cake", 1), CraftAmount("bucket", 3)), { 64 }))
        assertEquals(listOf(null, CraftAmount("stone", 64)), before)
        val packed = CargoCraftTransaction.pack(listOf(null, null), listOf(CraftAmount("cake", 1), CraftAmount("bucket", 3)), { 64 })
        assertEquals(listOf(CraftAmount("cake", 1), CraftAmount("bucket", 3)), packed)
    }

    @Test fun `reserve primary stops at one full stack while buckets have separate capacity`() {
        val products = listOf(CraftAmount("result", 4), CraftAmount("bucket", 1))
        fun pack(n: Int) = CargoCraftTransaction.pack(listOf(CraftAmount("result", n), null), products, { 64 },
            { i -> if (i == 0) listOf(0) else listOf(1) })
        assertNotNull(pack(60))
        assertNull(pack(61))
        assertNull(pack(64))
    }

    @Test fun `whole stack destruction gathers across endpoints or destroys nothing`() {
        val a = Source(mutableMapOf("waste" to 40))
        val b = Source(mutableMapOf("waste" to 23))
        val ingredients = listOf(CraftAmount("waste", 64))
        assertFalse(CargoCraftTransaction.execute(ingredients, listOf(a.source(), b.source()), emergencyRefund = { _, _ -> error("unexpected") }, commit = {}))
        b.items["waste"] = 24
        assertTrue(CargoCraftTransaction.execute(ingredients, listOf(a.source(), b.source()), emergencyRefund = { _, _ -> error("unexpected") }, commit = {}))
        assertEquals(0, (a.items["waste"] ?: 0) + (b.items["waste"] ?: 0))
    }
}
