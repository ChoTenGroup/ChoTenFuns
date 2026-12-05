package io.github.zzzyyylllty.chotenfun.cargo

import java.util.concurrent.ConcurrentHashMap

/** Last observed CT and stop reason; bounded by loaded-node lifetime. */
internal object CargoRuntimeStatus {
    private data class Entry(val ticks: Long, val lastTick: Long, val reason: String)
    private val entries = ConcurrentHashMap<CargoNodeKey, Entry>()

    fun tick(key: CargoNodeKey) {
        entries.compute(key) { _, old -> Entry((old?.ticks ?: 0) + 1, System.nanoTime(), "已执行本轮逻辑") }
    }
    fun reason(key: CargoNodeKey, reason: String) {
        entries.computeIfPresent(key) { _, old -> old.copy(reason = reason) }
    }
    fun describe(key: CargoNodeKey): String {
        val e = entries[key] ?: return "尚未收到物流 CT（纯交互节点无需 CT）"
        val age = ((System.nanoTime() - e.lastTick) / 1_000_000).coerceAtLeast(0)
        return "${e.ticks} 轮，距上轮 ${age}ms；${e.reason}"
    }
    fun remove(key: CargoNodeKey) { entries.remove(key) }
}
