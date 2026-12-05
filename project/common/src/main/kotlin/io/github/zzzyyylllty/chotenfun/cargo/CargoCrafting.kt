package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.machine.MachineRecipeManager
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64

internal data class CargoCraftPlan(
    val label: String,
    val ingredients: List<CraftAmount>,
    /** First entry is always the primary result; the others include all container returns. */
    val products: List<CraftAmount>,
    val grid: List<String?> = emptyList(),
)

/** Blueprint recipes live on the item, not in a UUID -> recipe memory cache. */
object CargoBlueprints {
    private val recipeKey = NamespacedKey("chotenfuns", "cargo_blueprint_recipe")
    private val blankKey = NamespacedKey("chotenfuns", "cargo_blueprint_blank")

    fun blank(): ItemStack = cargoIcon(Material.PAPER, "空白物流蓝图").also { stack ->
        stack.itemMeta = stack.itemMeta.also { it.persistentDataContainer.set(blankKey, PersistentDataType.BYTE, 1.toByte()) }
    }

    fun isBlank(stack: ItemStack): Boolean = !stack.type.isAir &&
        !stack.itemMeta.persistentDataContainer.has(recipeKey, PersistentDataType.STRING) &&
        (stack.itemMeta.persistentDataContainer.has(blankKey, PersistentDataType.BYTE) ||
            stack.cargoToolId() in setOf("chotenfuns:cargo_blueprint", "chotenfuns:blank_blueprint"))

    internal fun encode(blank: ItemStack, plan: CargoCraftPlan): ItemStack = blank.clone().also { stack ->
        stack.amount = 1
        stack.itemMeta = stack.itemMeta.also { meta ->
            meta.persistentDataContainer.set(recipeKey, PersistentDataType.STRING, serialize(plan))
            meta.persistentDataContainer.remove(blankKey)
            meta.setDisplayName("§b已编码蓝图 · ${plan.label}")
            meta.lore = listOf("§7配方数据已保存在蓝图中", "§7放入物流自动合成机以使用")
        }
    }

    internal fun read(stack: ItemStack?): CargoCraftPlan? = stack?.itemMeta?.persistentDataContainer
        ?.get(recipeKey, PersistentDataType.STRING)?.let(::deserialize)

    internal fun serialize(plan: CargoCraftPlan): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeInt(2)
            // Exact stack64 keys may exceed DataOutput.writeUTF's 65,535-byte limit.
            fun text(value: String) {
                val encoded = value.toByteArray(Charsets.UTF_8)
                require(encoded.size <= 2_000_000)
                out.writeInt(encoded.size)
                out.write(encoded)
            }
            text(plan.label.take(1000))
            fun amounts(rows: List<CraftAmount>) {
                out.writeInt(rows.size)
                rows.forEach { text(it.key); out.writeInt(it.amount) }
            }
            amounts(plan.ingredients)
            amounts(plan.products)
            // The ingredient list is self-contained; don't duplicate huge item snapshots as
            // decorative grid data. Automated crafting does not need the original slot layout.
            out.writeInt(0)
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray())
    }

    internal fun deserialize(encoded: String): CargoCraftPlan? = runCatching {
        require(encoded.length <= 16_000_000)
        DataInputStream(ByteArrayInputStream(Base64.getDecoder().decode(encoded))).use { input ->
            val version = input.readInt().also { require(it == 1 || it == 2) }
            fun text(): String {
                if (version == 1) return input.readUTF()
                val size = input.readInt().also { require(it in 0..2_000_000 && it <= input.available()) }
                return ByteArray(size).also(input::readFully).toString(Charsets.UTF_8)
            }
            val label = text()
            fun amounts(): List<CraftAmount> = List(input.readInt().also { require(it in 1..128) }) {
                CraftAmount(text(), input.readInt().also { n -> require(n in 1..1_000_000) })
            }
            val ingredients = amounts()
            val products = amounts()
            val grid = List(input.readInt().also { require(it == 0 || it == 9) }) { text().ifBlank { null } }
            require(input.available() == 0)
            CargoCraftPlan(label, ingredients, products, grid)
        }
    }.getOrNull()
}

internal object CargoCrafting {
    /** Vanilla gets one item per occupied grid slot; Paper supplies bucket/tool remainders. */
    fun resolve(grid: List<ItemStack?>, world: World, player: Player? = null): CargoCraftPlan? {
        if (grid.size != 9 || grid.all { it == null || it.type.isAir }) return null
        val matrix = Array(9) { i -> grid[i]?.clone()?.also { it.amount = 1 } ?: ItemStack(Material.AIR) }
        val keys = matrix.map { CargoTransfer.itemKeyOf(it) }
        val ingredients = keys.mapNotNull { it?.let { k -> CraftAmount(k, 1) } }
        val result = if (player == null) Bukkit.craftItemResult(matrix, world) else Bukkit.craftItemResult(matrix, world, player)
        if (!result.result.type.isAir) {
            val products = (listOf(result.result) + result.resultingMatrix.toList() + result.overflowItems)
                .filter { !it.type.isAir && it.amount > 0 }
                .map { CraftAmount(CargoTransfer.itemKeyOf(it) ?: return null, it.amount) }
            if (products.isEmpty()) return null
            return CargoCraftPlan(result.result.type.name.lowercase(), ingredients, products,
                keys)
        }
        // Only ordinary consumable machine recipes can be exported: catalysts, free generators,
        // duration-dependent generation and fuel semantics must remain in their real machines.
        val input = grid.filterNotNull().filter { !it.type.isAir }.groupBy { CargoTransfer.itemKeyOf(it) }
            .mapValues { (_, rows) -> rows.sumOf { it.amount } }
        val recipe = MachineRecipeManager.all.sortedByDescending { it.priority }.firstOrNull { recipe ->
            !recipe.generator && recipe.catalyst == null && recipe.inputs.isNotEmpty() &&
                recipe.inputs.groupBy { it.normalized }.mapValues { (_, rows) -> rows.sumOf { it.amount } } == input
        } ?: return null
        return machinePlan(recipe.id)
    }

    fun machinePlan(id: String): CargoCraftPlan? {
        val recipe = MachineRecipeManager.byId(id) ?: return null
        if (recipe.generator || recipe.catalyst != null || recipe.inputs.isEmpty()) return null
        val products = mutableListOf(CraftAmount(recipe.output, recipe.outputAmount))
        recipe.byproduct?.let { products += CraftAmount(it, recipe.byproductAmount) }
        if (products.any { CargoTransfer.buildItem(it.key, 1) == null }) return null
        return CargoCraftPlan(recipe.id, recipe.inputs.map { CraftAmount(it.normalized, it.amount) }, products)
    }

    fun sources(storages: List<CargoStorage>): List<CraftSource> = storages.map { storage ->
        CraftSource(storage::snapshot, { k, n -> storage.extract(k, n) }, storage::refundInsert)
    }

    fun contents(inv: Inventory, slots: List<Int>): List<CraftAmount?> = slots.map { slot ->
        inv.getItem(slot)?.takeUnless { it.type.isAir }?.let { stack ->
            CargoTransfer.itemKeyOf(stack)?.let { CraftAmount(it, stack.amount) }
        }
    }

    fun maxStack(key: String) = CargoTransfer.buildItem(key, 1)?.maxStackSize ?: 0

    fun apply(inv: Inventory, slots: List<Int>, plan: List<CraftAmount?>) {
        for ((i, amount) in plan.withIndex()) inv.setItem(slots[i], amount?.let { CargoTransfer.buildItem(it.key, it.amount) })
    }

    fun drop(key: CargoNodeKey, item: String, amount: Int) {
        val loc = key.block()?.location?.add(0.5, 1.0, 0.5)
            ?: error("Cargo refund world unloaded during synchronous transaction")
        var left = amount
        while (left > 0) {
            val stack = CargoTransfer.buildItem(item, minOf(left, maxStack(item).coerceAtLeast(1)))
                ?: error("Unresolvable cargo refund: $item")
            loc.world.dropItemNaturally(loc, stack)
            left -= stack.amount
        }
    }

    fun give(player: Player, stack: ItemStack) {
        player.inventory.addItem(stack).values.forEach { player.world.dropItemNaturally(player.location, it) }
    }
}
