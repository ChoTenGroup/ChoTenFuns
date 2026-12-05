package io.github.zzzyyylllty.chotenfun.cargo

/** Bukkit-independent transaction core, shared by crafting and whole-stack destruction. */
internal data class CraftAmount(val key: String, val amount: Int) {
    init { require(key.isNotBlank() && amount > 0) }
}

internal class CraftSource(
    val snapshot: () -> Map<String, Int>,
    val extract: (String, Int) -> Pair<String, Int>?,
    val refund: (String, Int) -> Int,
)

internal object CargoCraftTransaction {
    /**
     * Capacity must be planned before calling this method. Nothing is published until all
     * ingredients and payment are secured. A short extraction refunds the exact keys actually
     * removed, including from sided/output-only inventories; it never withdraws arbitrary output
     * as a rollback. emergencyRefund must retain/drop any amount that a source cannot accept.
     * All callbacks run synchronously on the server thread.
     */
    fun execute(
        ingredients: List<CraftAmount>,
        sources: List<CraftSource>,
        pay: () -> Boolean = { true },
        emergencyRefund: (String, Int) -> Unit,
        commit: () -> Unit,
    ): Boolean {
        val required = ingredients.groupBy { it.key }.mapValues { (_, rows) -> rows.sumOf { it.amount.toLong() } }
        if (required.isEmpty() || required.values.any { it > Int.MAX_VALUE }) return false
        val snapshots = sources.map { it.snapshot() }
        if (required.any { (key, n) -> snapshots.sumOf { (it[key] ?: 0).toLong() } < n }) return false
        val gathered = mutableListOf<Pair<CraftSource, Pair<String, Int>>>()
        fun rollback(): Boolean {
            for ((source, got) in gathered.asReversed()) {
                val returned = source.refund(got.first, got.second).coerceIn(0, got.second)
                if (returned < got.second) emergencyRefund(got.first, got.second - returned)
            }
            return false
        }
        for ((key, count) in required) {
            var left = count.toInt()
            for (source in sources) {
                while (left > 0) {
                    val got = source.extract(key, left) ?: break
                    if (got.second <= 0) break
                    gathered += source to got
                    if (got.first != key || got.second > left) return rollback()
                    left -= got.second
                }
                if (left == 0) break
            }
            if (left > 0) return rollback()
        }
        if (!pay()) return rollback()
        commit()
        return true
    }

    /** Pure packing plan: failure returns null without touching the supplied slots. */
    fun pack(
        slots: List<CraftAmount?>,
        products: List<CraftAmount>,
        maxStack: (String) -> Int,
        allowedSlots: (Int) -> List<Int> = { slots.indices.toList() },
    ): List<CraftAmount?>? {
        val result = slots.toMutableList()
        for ((productIndex, product) in products.withIndex()) {
            var left = product.amount
            val max = maxStack(product.key)
            if (max <= 0) return null
            val indices = allowedSlots(productIndex).distinct().filter { it in result.indices }
            // Merge first, then allocate empties. Primary and container returns share the same plan.
            for (i in indices.sortedBy { if (result[it] == null) 1 else 0 }) {
                val cur = result[i]
                if (cur != null && cur.key != product.key) continue
                val put = minOf(left, (max - (cur?.amount ?: 0)).coerceAtLeast(0))
                if (put > 0) result[i] = CraftAmount(product.key, (cur?.amount ?: 0) + put)
                left -= put
                if (left == 0) break
            }
            if (left > 0) return null
        }
        return result
    }
}
