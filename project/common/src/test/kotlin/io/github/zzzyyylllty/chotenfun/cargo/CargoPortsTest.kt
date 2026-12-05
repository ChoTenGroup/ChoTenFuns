package io.github.zzzyyylllty.chotenfun.cargo

import org.bukkit.Material
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Run the production transfer loop against real inventory contracts without a running server. */
class CargoPortsTest {
    private class Stack(private val material: Material, private var quantity: Int) : ItemStack() {
        override fun getType() = material
        override fun getAmount() = quantity
        override fun setAmount(amount: Int) { quantity = amount }
        override fun getMaxStackSize() = 64
        override fun isSimilar(stack: ItemStack?) = stack?.type == material
        public override fun clone(): ItemStack = Stack(material, quantity)
    }
    private class Memory {
        val items = arrayOfNulls<ItemStack>(54)
        val inv = Proxy.newProxyInstance(Inventory::class.java.classLoader, arrayOf(Inventory::class.java)) { proxy, method, args ->
            when (method.name) {
                "getItem" -> items[args!![0] as Int]
                "setItem" -> { items[args!![0] as Int] = args[1] as ItemStack?; null }
                "getSize", "getMaxStackSize" -> if (method.name == "getSize") 54 else 64
                "equals" -> proxy === args!![0]
                "hashCode" -> System.identityHashCode(proxy)
                "getLocation" -> null
                else -> error("Unexpected inventory operation: " + method.name)
            }
        } as Inventory
        fun port(out: List<Int>, into: List<Int>) = CargoPort(inv, out, { into })
        fun count() = items.sumOf { it?.amount ?: 0 }
    }
    private val key = CargoNodeKey("world", 0, 64, 0)
    private fun move(src: CargoPort, dst: CargoPort, amount: Int, restriction: String = "all", read: SlotSelection = SlotSelection(), write: SlotSelection = SlotSelection()) =
        transferSlots(key, src, dst, amount, 0, read, write, restriction)

    @Test fun `two source and target slots share one budget and conserve items`() {
        val a = Memory(); val b = Memory()
        a.items[0] = Stack(Material.STONE, 64); a.items[1] = Stack(Material.STONE, 64)
        assertEquals(100, move(a.port(listOf(0, 1), emptyList()), b.port(emptyList(), listOf(2, 3)), 100))
        assertEquals(128, a.count() + b.count())
        assertEquals(64, b.items[2]?.amount)
        assertEquals(36, b.items[3]?.amount)
    }
    @Test fun `full target leaves source unchanged`() {
        val a = Memory(); val b = Memory()
        a.items[0] = Stack(Material.STONE, 31); b.items[0] = Stack(Material.STONE, 64)
        assertEquals(0, move(a.port(listOf(0), emptyList()), b.port(emptyList(), listOf(0)), 64))
        assertEquals(31, a.count())
    }
    @Test fun `reverse order and slot limit select only the last source slot`() {
        val a = Memory(); val b = Memory()
        a.items[0] = Stack(Material.STONE, 10); a.items[1] = Stack(Material.DIRT, 11)
        assertEquals(11, move(a.port(listOf(0,1), emptyList()), b.port(emptyList(), listOf(0)), 64, read = SlotSelection(1, "reverse")))
        assertEquals(Material.DIRT, b.items[0]?.type)
        assertEquals(10, a.count())
    }
    @Test fun `first restriction cannot write more than one destination slot`() {
        val a = Memory(); val b = Memory()
        a.items[0] = Stack(Material.STONE, 64); b.items[0] = Stack(Material.STONE, 60)
        assertEquals(4, move(a.port(listOf(0), emptyList()), b.port(emptyList(), listOf(0,1)), 64, "first"))
        assertEquals(null, b.items[1])
        assertEquals(124, a.count() + b.count())
    }
    @Test fun `self transfer does not move or consume budget`() {
        val a = Memory(); a.items[0] = Stack(Material.STONE, 64)
        assertEquals(0, move(a.port(listOf(0), emptyList()), a.port(emptyList(), listOf(1)), 64))
        assertEquals(64, a.count())
    }
    @Test fun `empty destination limitation and random selection respect bounds`() {
        val a = Memory(); val b = Memory()
        a.items[0] = Stack(Material.STONE, 64)
        assertEquals(0, move(a.port(listOf(0), emptyList()), b.port(emptyList(), listOf(1)), 64, "nonempty"))
        assertTrue(SlotSelection(2, "random").select(listOf(1,2,3)).let { it.size == 2 && it.distinct().size == 2 })
    }
    @Test fun `source input scope checks each readable region instead of an unrelated output probe`() {
        val a = Memory(); val b = Memory()
        a.items[0] = Stack(Material.STONE, 5)
        a.items[3] = Stack(Material.DIRT, 9)
        val source = CargoPort(a.inv, listOf(0), { emptyList() }, inputGroup = { stack ->
            if (stack.type == Material.DIRT) listOf(3) else listOf(0)
        })
        assertEquals(9, transferSlots(key, source, b.port(emptyList(), listOf(0)), 9, 0,
            SlotSelection(1, "reverse"), SlotSelection(), "all", sourceScope = "inputs"))
        assertEquals(Material.DIRT, b.items[0]?.type)
        assertEquals(5, a.count())
    }

    @Test fun `unloaded buffer returns no inventory and cannot expose saved items`() {
        val a = Memory()
        var online = true
        val storage = CargoBufferStorage("detached", a.port(listOf(0), listOf(1))) { online }
        assertTrue(storage.isOnline())
        online = false
        assertEquals(null, storage.backingInventory())
        assertEquals(emptyMap(), storage.snapshot())
        assertEquals(null, storage.extract(null, 64))
        assertEquals(0, storage.insert("material:stone", 64))
        assertEquals(0, storage.refundInsert("material:stone", 64))
    }

    @Test fun `limited unit exposes only first matching input and keeps readable region independent`() {
        val a = Memory()
        val full = Stack(Material.STONE, 64)
        a.items[0] = full
        a.items[1] = Stack(Material.STONE, 10)
        val storage = CargoUnitStorage({ a.inv }, CargoUnitVariant(limited = true))
        assertEquals(listOf(0), storage.insertionSlots(full))
        assertEquals(54, storage.inputSlots().count())
        assertEquals(54, storage.outputSlots().count())
        val layered = CargoUnitStorage({ a.inv }, CargoUnitVariant(layered = true, limited = true))
        assertEquals(listOf(27), layered.insertionSlots(full, layered.outputSlots()))
    }

}
