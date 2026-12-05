package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.menu.MenuDefinition
import io.github.zzzyyylllty.chotenfun.menu.MenuSlotRole

/** 通用菜单提供外观; 机器布局决定位置, 显式 ui.menu 才覆盖布局。 */
internal object MachineMenuLayout {

    fun usesMenuLayout(def: MachineDefinition): Boolean = !def.ui.menuId.isNullOrBlank()

    const val ROWS = 6
    const val SIZE = ROWS * 9

    fun iconSlot(
        def: MachineDefinition,
        slots: SlotMap,
        menu: MenuDefinition?,
        role: MenuSlotRole,
        char: Char?,
    ): Int? {
        // null 表示该机器显式禁用此图标。
        if (char == null) return null
        val configured = if (usesMenuLayout(def)) menu?.firstSlotOfRole(role)?.takeIf { it >= 0 } else null
        val index = configured ?: slots.charToSlot[char] ?: return null
        // 展示图标不得覆盖真实库存, 否则物品不可见且无法取出。
        return index.takeIf { it in 0 until SIZE && !slots.isKnownSlot(it) }
    }
}
