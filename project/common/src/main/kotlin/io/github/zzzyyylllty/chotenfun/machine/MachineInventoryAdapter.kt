package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.item.ItemKeys
import org.bukkit.Material
import org.bukkit.inventory.ItemStack

/**
 * Bukkit Inventory 上的 [MachineAccess] 实现。
 * 库存本体由 [MachineBlockEntityController] 持有。
 */
class MachineInventoryAdapter(
    internal val controller: MachineBlockEntityController
) : MachineAccess {

    private fun inv() = controller.inventory()

    override fun itemKey(index: Int): String? {
        val stack = inv().getItem(index) ?: return null
        return MachineItemKeys.keyOf(stack)
    }

    override fun itemAmount(index: Int): Int {
        val stack = inv().getItem(index) ?: return 0
        return if (stack.type.isAir) 0 else stack.amount
    }

    override fun consume(index: Int, amount: Int): Boolean {
        if (amount <= 0) return true
        val stack = inv().getItem(index) ?: return false
        if (stack.type.isAir || stack.amount < amount) return false
        val left = stack.amount - amount
        if (left <= 0) inv().setItem(index, null)
        else stack.amount = left
        return true
    }

    override fun insert(index: Int, key: String, amount: Int): Int {
        if (amount <= 0) return 0  // 防止负数/零数量写入
        var remaining = amount
        val existing = inv().getItem(index)
        if (existing != null && !existing.type.isAir) {
            val existingKey = MachineItemKeys.keyOf(existing)
            if (existingKey != null && MachineSlot.normalizeKey(existingKey) == MachineSlot.normalizeKey(key)) {
                val room = existing.maxStackSize - existing.amount
                if (room > 0) {
                    val move = minOf(room, remaining)
                    existing.amount += move
                    remaining -= move
                }
                // 同 key: 无论是否放满, 槽位仍被占用, 不能用 setItem 覆盖
                return remaining.coerceAtLeast(0)
            } else {
                return remaining // 槽被异种物品占用
            }
        }
        if (remaining > 0) {
            // 槽位为空, 新建堆叠
            val stack = MachineItemKeys.build(key, remaining) ?: return remaining
            val move = minOf(stack.maxStackSize, remaining)
            stack.amount = move
            inv().setItem(index, stack)
            remaining -= move
        }
        return remaining.coerceAtLeast(0)
    }

    override fun maxStackOf(key: String): Int = ItemKeys.maxStackOf(key)

    override fun signature(slotIndexes: List<Int>): Long {
        var hash = 1125899906842597L
        for (index in slotIndexes) {
            val key = itemKey(index)
            val amount = itemAmount(index)
            hash = hash * 31 + index
            hash = hash * 31 + (key?.hashCode() ?: 0)
            hash = hash * 31 + amount
        }
        return hash
    }

    companion object {
        /** 破坏机器时掉落全部槽内物品。 */
        fun dropAll(machine: MachineInstance, world: org.bukkit.World, pos: net.momirealms.craftengine.core.world.BlockPos) {
            val controller = (machine.access as? MachineInventoryAdapter)?.controller ?: return
            val inv = controller.inventory()
            val location = org.bukkit.Location(world, pos.x() + 0.5, pos.y() + 0.5, pos.z() + 0.5)
            for (index in 0 until inv.size) {
                val stack = inv.getItem(index)
                if (stack != null && !stack.type.isAir && stack.amount > 0) {
                    world.dropItemNaturally(location, stack)
                    inv.setItem(index, null)
                }
            }
        }
    }
}
