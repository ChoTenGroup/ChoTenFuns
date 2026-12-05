package io.github.zzzyyylllty.chotenfun.cargo

/** All controls are outside the real buffer mapping; switching tabs never touches stored items. */
internal object TransportMenuLayout {
    val directionSlots = mapOf("up" to 10, "north" to 12, "west" to 20,
        "facing" to 21, "east" to 22, "down" to 28, "south" to 30)
    private val optionSlots = listOf(14, 15, 16, 23, 24, 25, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43)
    val templateSlots = (36..44).toList()
    val inputSlots = (9..17).toList()
    val outputSlots = (27..35).toList()
    val footerSlots = setOf(45, 46, 49, 53)

    fun options(ids: List<String>): Map<Int, String> {
        val remaining = ids.filterNot { it in directionSlots }
        require(remaining.size <= optionSlots.size) { "Too many transport options" }
        return buildMap {
            ids.filter { it in directionSlots }.forEach { put(directionSlots.getValue(it), it) }
            remaining.forEachIndexed { i, id -> put(optionSlots[i], id) }
        }
    }

    fun bufferSlot(rawSlot: Int, size: Int): Int? = when {
        rawSlot in inputSlots -> inputSlots.indexOf(rawSlot).takeIf { it < size }
        size == 18 && rawSlot in outputSlots -> outputSlots.indexOf(rawSlot) + 9
        else -> null
    }
}
