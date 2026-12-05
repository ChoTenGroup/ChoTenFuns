package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.machine.*
import org.bukkit.Bukkit
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.Directional
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.util.UUID

internal fun CargoNodeKey.block(): Block? {
    val world = runCatching { Bukkit.getWorld(UUID.fromString(worldId)) }.getOrNull() ?: return null
    if (y !in world.minHeight until world.maxHeight || !world.isChunkLoaded(x shr 4, z shr 4)) return null
    return world.getBlockAt(x, y, z)
}

internal fun CargoNodeKey.next(face: BlockFace) = CargoNodeKey(worldId, x + face.modX, y + face.modY, z + face.modZ)

internal fun CargoNodeKey.facing(fallback: String): BlockFace {
    val block = block() ?: return BlockFace.valueOf(fallback.uppercase())
    val custom = net.momirealms.craftengine.bukkit.api.CraftEngineBlocks.getCustomBlockState(block)
    val property = custom?.getProperty<net.momirealms.craftengine.core.util.Direction>("facing")
    val face = property?.let { custom.get(it).name }
    return face?.let(BlockFace::valueOf) ?: (block.blockData as? Directional)?.facing
        ?: BlockFace.valueOf(fallback.uppercase())
}

internal data class SlotSelection(val size: Int = Int.MAX_VALUE, val order: String = "forward") {
    fun select(indices: List<Int>): List<Int> = when (order) {
        "reverse" -> indices.asReversed()
        "random" -> indices.shuffled()
        else -> indices
    }.take(size)
}

/** A real inventory with its own sided insertion and extraction rules. */
internal class CargoPort(
    val inv: Inventory,
    val outputs: List<Int>,
    val inputs: (ItemStack) -> List<Int>,
    val dirty: () -> Unit = {},
    val inputGroup: (ItemStack) -> List<Int> = inputs,
    val outputGroup: List<Int> = outputs,
    val writableOutputs: (ItemStack) -> List<Int> = { emptyList() },
) {
    companion object {
        fun at(key: CargoNodeKey): CargoPort? {
            val node = CargoNetworkManager.get(key)
            val storage = node?.storage
            if (storage != null) {
                val inv = storage.backingInventory() ?: return null
                if (storage is CargoUnitStorage) {
                    return CargoPort(inv, storage.outputSlots().toList(), { storage.insertionSlots(it) }, {
                        CargoBlockBehaviorRegistry.behaviorAt(key)?.markChanged(key)
                    }, inputGroup = { storage.inputSlots().toList() },
                        writableOutputs = { storage.insertionSlots(it, storage.outputSlots()) })
                }
                if (storage is CargoBufferStorage) return storage.port
                return vanilla(inv)
            }
            val machine = MachineRegistry.get(key)
            if (machine != null) {
                val controller = (machine.access as? MachineInventoryAdapter)?.controller ?: return null
                MachineMenus.flush(key)
                val slots = machine.slotMap.slots
                return CargoPort(controller.inventory(), slots.filter {
                    it.mayExtract() && it.role in listOf(SlotRole.OUTPUT, SlotRole.BYPRODUCT, SlotRole.CONTAINER)
                }.map { it.index }, { stack ->
                    val id = MachineItemKeys.keyOf(stack)
                    slots.filter { it.mayInsert() && it.role in listOf(SlotRole.INPUT, SlotRole.FUEL, SlotRole.CONTAINER) && it.accepts(id) }.map { it.index }
                }, {
                    controller.markDirty()
                    MachineProcessor.wake(machine)
                    MachineScheduler.enqueue(machine)
                }, { stack ->
                    slots.filter { it.mayExtract() && it.role in listOf(SlotRole.INPUT, SlotRole.FUEL, SlotRole.CONTAINER) }.map { it.index }
                }, slots.filter { it.mayExtract() && it.role in listOf(SlotRole.OUTPUT, SlotRole.BYPRODUCT, SlotRole.CONTAINER) }.map { it.index }, { stack ->
                    slots.filter { it.mayInsert() && it.role in listOf(SlotRole.OUTPUT, SlotRole.BYPRODUCT, SlotRole.CONTAINER) && it.accepts(MachineItemKeys.keyOf(stack)) }.map { it.index }
                })
            }
            val inv = VanillaContainerStorage.at(key)?.backingInventory() ?: return null
            return vanilla(inv)
        }

        private fun vanilla(inv: Inventory) = CargoPort(inv, ContainerSlots.extractSlots(inv).toList(), { stack ->
            val id = MachineItemKeys.keyOf(stack) ?: "material:" + stack.type.name.lowercase()
            ContainerSlots.insertSlots(inv, id).orEmpty()
        }, inputGroup = { when (inv) {
            is org.bukkit.inventory.FurnaceInventory -> listOf(0, 1)
            is org.bukkit.inventory.BrewerInventory -> (0..4).toList()
            else -> (0 until inv.size).toList()
        } }, writableOutputs = { stack ->
            ContainerSlots.extractSlots(inv).filter { index ->
                val holder = inv.holder
                !(holder is org.bukkit.block.ShulkerBox && stack.type.name.endsWith("SHULKER_BOX")) &&
                    !(holder is org.bukkit.block.Crafter && holder.isSlotDisabled(index))
            }
        })
    }
}

/** External endpoint backed by a transport or crafting buffer. */
internal class CargoBufferStorage(override val id: String, val port: CargoPort,
                                  private val online: () -> Boolean = { true }) : CargoStorage {
    override fun backingInventory() = port.inv.takeIf { isOnline() }
    override fun isOnline() = online()
    override fun snapshot(): Map<String, Int> = if (!isOnline()) emptyMap() else buildMap {
        for (i in port.outputs) {
            val s = port.inv.getItem(i) ?: continue
            val key = CargoTransfer.itemKeyOf(s) ?: continue
            put(key, (get(key) ?: 0) + s.amount)
        }
    }
    override fun countOf(key: String) = snapshot()[key] ?: 0
    override fun insert(key: String, amount: Int): Int {
        if (!isOnline() || amount <= 0) return 0
        val stack = CargoTransfer.buildItem(key, 1) ?: return 0
        return put(stack, amount, port.inputs(stack))
    }
    override fun refundInsert(key: String, amount: Int): Int {
        if (!isOnline() || amount <= 0) return 0
        val stack = CargoTransfer.buildItem(key, 1) ?: return 0
        return put(stack, amount, port.outputs)
    }
    private fun put(stack: ItemStack, amount: Int, indices: List<Int>): Int {
        var left = amount
        for (i in indices) {
            if (left <= 0) break
            val cur = port.inv.getItem(i)
            val room = roomFor(port.inv, cur, stack)
            val n = minOf(room, left)
            if (n <= 0) continue
            port.inv.setItem(i, stack.clone().also { it.amount = (cur?.amount ?: 0) + n })
            left -= n
        }
        if (left != amount) port.dirty()
        return amount - left
    }
    override fun extract(filter: String?, amount: Int): Pair<String, Int>? {
        if (!isOnline() || amount <= 0) return null
        for (i in port.outputs) {
            val s = port.inv.getItem(i) ?: continue
            val k = CargoTransfer.itemKeyOf(s) ?: continue
            if (filter != null && k != filter) continue
            val n = minOf(amount, s.amount)
            port.inv.setItem(i, if (s.amount == n) null else s.clone().also { it.amount -= n })
            port.dirty()
            return k to n
        }
        return null
    }
}

internal fun ItemStack.isCargoAir(): Boolean = type == org.bukkit.Material.AIR || type == org.bukkit.Material.CAVE_AIR || type == org.bukkit.Material.VOID_AIR

private fun roomFor(inv: Inventory, dest: ItemStack?, item: ItemStack): Int {
    if (dest != null && !dest.isCargoAir() && !dest.isSimilar(item)) return 0
    return (minOf(inv.maxStackSize, item.maxStackSize) - (dest?.amount ?: 0)).coerceAtLeast(0)
}

internal fun transferSlots(key: CargoNodeKey, src: CargoPort, dst: CargoPort, limit: Int, price: Long,
                           read: SlotSelection, write: SlotSelection, restriction: String, filter: String? = null,
                           sourceScope: String = "outputs", targetScope: String = "inputs"): Int {
    if (limit <= 0 || ContainerSlots.sameContainer(src.inv, dst.inv)) return 0
    var left = if (price > 0) minOf(limit.toLong(), CargoTransfer.availableEnergy(key) / price).toInt() else limit
    val initial = left
    var first: ItemStack? = null
    fun indices(port: CargoPort, scope: String, stack: ItemStack, inserting: Boolean): List<Int> {
        val input = if (inserting) port.inputs(stack) else port.inputGroup(stack)
        val output = if (inserting) port.writableOutputs(stack) else port.outputGroup
        return when (scope) {
            "inputs" -> input
            "inputs-outputs" -> (input + output).distinct()
            "outputs-inputs" -> (output + input).distinct()
            else -> output
        }
    }
    // Source scopes are readable regions; never derive them from an insertion probe.
    val readableInputs = (0 until src.inv.size).filter { index ->
        val item = src.inv.getItem(index) ?: return@filter false
        !item.isCargoAir() && index in src.inputGroup(item)
    }
    val sourceIndices = when (sourceScope) {
        "inputs" -> readableInputs
        "inputs-outputs" -> (readableInputs + src.outputGroup).distinct()
        "outputs-inputs" -> (src.outputGroup + readableInputs).distinct()
        else -> src.outputGroup
    }
    for (i in read.select(sourceIndices)) {
        if (left <= 0) break
        val s = src.inv.getItem(i)?.takeUnless { it.isCargoAir() } ?: continue
        if (filter != null && CargoTransfer.itemKeyOf(s) != filter) continue
        if (restriction == "type" && first != null && !s.isSimilar(first)) continue
        for (j in write.select(indices(dst, targetScope, s, true))) {
            val d = dst.inv.getItem(j)
            if (restriction == "nonempty" && (d == null || d.isCargoAir())) continue
            val n = minOf(left, s.amount, roomFor(dst.inv, d, s))
            if (n <= 0) continue
            if (price > 0 && CargoTransfer.drawEnergy(key, price * n) != price * n) break
            dst.inv.setItem(j, s.clone().also { it.amount = (d?.amount ?: 0) + n })
            first = s
            s.amount -= n
            src.inv.setItem(i, if (s.amount == 0) null else s)
            left -= n
            if (s.amount == 0 || left == 0 || restriction == "first") break
        }
        if (left < initial && restriction in listOf("first", "stack")) break
    }
    if (left < initial) {
        src.dirty()
        dst.dirty()
        ParticleToggle.work(key)
        io.github.zzzyyylllty.chotenfun.debug.DebugCore.transportItems.addAndGet((initial - left).toLong())
    }
    return initial - left
}
