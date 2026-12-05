package io.github.zzzyyylllty.chotenfun.cargo

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest

/** Locked display menus: every template is a ghost, never a real inventory item. */
internal object CargoSpecialMenus {
    private val gridSlots = listOf(10, 11, 12, 19, 20, 21, 28, 29, 30)

    fun templates(player: Player, key: CargoNodeKey, title: String, count: Int,
                  read: () -> List<String>, write: (List<String>) -> Unit) {
        val owner = CargoBlockBehaviorRegistry.behaviorAt(key)
        var selected = 0
        player.openMenu<Chest>(title) {
            rows(6)
            handLocked(false)
            fun paint(inv: Inventory) {
                for (i in 0 until inv.size) inv.setItem(i, cargoIcon(Material.BLACK_STAINED_GLASS_PANE, " "))
                for (i in 0 until count) inv.setItem(9 + i,
                    read().getOrNull(i)?.let { CargoTransfer.buildItem(it, 1) }
                        ?: io.github.zzzyyylllty.chotenfun.menu.UiIcons.button(if (selected == i) "template_selected" else "template",
                            "§b模板 ${i + 1}", listOf("§7点击背包物品设置 / 右键清除")))
                inv.setItem(4, cargoIcon(Material.PAPER, "选择模板槽，再点击背包物品；右键模板清除"))
                inv.setItem(49, cargoIcon(Material.BARRIER, "清空所有模板 (停止工作)"))
            }
            onBuild { _, inv -> paint(inv) }
            onClick(lock = true) { e ->
                val click = e.clickEventOrNull() ?: return@onClick
                if (CargoBlockBehaviorRegistry.behaviorAt(key) !== owner) return@onClick
                if (click.click !in listOf(ClickType.LEFT, ClickType.RIGHT)) return@onClick
                if (click.rawSlot in 9 until 9 + count) {
                    selected = click.rawSlot - 9
                    if (click.isRightClick) {
                        val list = read().toMutableList()
                        if (selected < list.size) list.removeAt(selected)
                        write(list)
                    } else {
                        val cursor = click.cursor.takeUnless { it.type.isAir }
                        val itemKey = cursor?.let(CargoTransfer::itemKeyOf)
                        if (itemKey != null) {
                            val list = read().toMutableList()
                            if (selected < list.size) list[selected] = itemKey else list += itemKey
                            write(list)
                        }
                    }
                } else if (click.rawSlot >= 54) {
                    val itemKey = click.currentItem?.let(CargoTransfer::itemKeyOf) ?: return@onClick
                    val list = read().toMutableList()
                    if (selected < list.size) list[selected] = itemKey else list += itemKey
                    write(list)
                } else if (click.rawSlot == 49) write(emptyList())
                paint(e.inventory)
            }
        }
    }

    /** Exactly 54 slots, shared 3x3 ghost matrix for encoder and network workbench. */
    fun crafting(player: Player, key: CargoNodeKey, encoder: Boolean) {
        val owner = CargoBlockBehaviorRegistry.behaviorAt(key)
        val grid = MutableList<ItemStack?>(9) { null }
        var selected = 0
        var page = 0
        var entries = emptyList<Pair<String, Int>>()
        var preview: CargoCraftPlan? = null
        player.openMenu<Chest>(if (encoder) "物流配方生成器" else "物流制造终端") {
            rows(6)
            handLocked(false)
            fun paint(inv: Inventory) {
                for (i in 0 until inv.size) inv.setItem(i, cargoIcon(Material.BLACK_STAINED_GLASS_PANE, " "))
                for (i in grid.indices) inv.setItem(gridSlots[i], grid[i]?.clone()
                    ?: io.github.zzzyyylllty.chotenfun.menu.UiIcons.button(if (selected == i) "template_selected" else "template",
                        "§b模板 ${i + 1}", listOf("§7左键选择 / 右键清除")))
                preview = CargoCrafting.resolve(grid, player.world, player)
                inv.setItem(24, preview?.products?.firstOrNull()?.let { CargoTransfer.buildItem(it.key, it.amount) }
                    ?: cargoIcon(Material.BARRIER, "没有匹配配方"))
                inv.setItem(4, cargoIcon(Material.PAPER, "选模板格，再点背包/网络物品；不消耗模板"))
                inv.setItem(33, cargoIcon(if (encoder) Material.MAP else Material.CRAFTING_TABLE,
                    if (encoder) "编码 · 消耗背包中的一张空白蓝图" else "合成一次 · 从物流取材料，产物及容器返还背包"))
                inv.setItem(0, cargoIcon(Material.CHEST, if (encoder) "配方支持原版工作台及无催化剂机器配方" else "打开物流检索 / 存取"))
                inv.setItem(45, cargoIcon(Material.ARROW, "上一页"))
                inv.setItem(53, cargoIcon(Material.ARROW, "下一页"))
                inv.setItem(49, cargoIcon(Material.SUNFLOWER, "刷新 · 第 ${page + 1} 页"))
                val network = CargoNetworkManager.network(key)?.takeIf { it.isUsable }
                val totals = linkedMapOf<String, Int>()
                network?.storages()?.forEach { storage -> storage.snapshot().forEach { (k, n) -> totals[k] = (totals[k] ?: 0) + n } }
                entries = totals.entries.sortedBy { it.key }.map { it.key to it.value }
                page = page.coerceIn(0, ((entries.size - 1) / 9).coerceAtLeast(0))
                for (i in 0..8) {
                    val entry = entries.getOrNull(page * 9 + i)
                    inv.setItem(36 + i, entry?.let { (k, n) -> CargoTransfer.buildItem(k, 1)?.also { stack ->
                        stack.itemMeta = stack.itemMeta.also { meta ->
                            meta.lore = (meta.lore ?: emptyList()) + "§7网络存量: $n · 点击作为模板"
                        }
                    } })
                }
            }
            onBuild { _, inv -> paint(inv) }
            onClick(lock = true) { e ->
                val click = e.clickEventOrNull() ?: return@onClick
                if (CargoBlockBehaviorRegistry.behaviorAt(key) !== owner) return@onClick
                if (click.click !in listOf(ClickType.LEFT, ClickType.RIGHT)) return@onClick
                val raw = click.rawSlot
                if (raw in gridSlots) {
                    selected = gridSlots.indexOf(raw)
                    if (click.isRightClick) grid[selected] = null
                    else if (!click.cursor.type.isAir) grid[selected] = click.cursor.clone().also { it.amount = 1 }
                } else if (raw >= 54) {
                    grid[selected] = click.currentItem?.takeUnless { it.type.isAir }?.clone()?.also {
                        // Right-click copies the whole amount for counted machine recipes.
                        if (!click.isRightClick) it.amount = 1
                    }
                    selected = (selected + 1) % 9
                } else if (raw in 36..44) {
                    entries.getOrNull(page * 9 + raw - 36)?.let { (k, _) -> grid[selected] = CargoTransfer.buildItem(k, 1) }
                    selected = (selected + 1) % 9
                } else if (raw == 45) page = (page - 1).coerceAtLeast(0)
                else if (raw == 53) page = (page + 1).coerceAtMost(((entries.size - 1) / 9).coerceAtLeast(0))
                else if (raw == 0 && !encoder) {
                    taboolib.common.platform.function.submit {
                        if (player.isOnline && CargoBlockBehaviorRegistry.behaviorAt(key) === owner)
                            CargoTerminalMenu.open(player, key)
                    }
                    return@onClick
                } else if (raw == 33 || raw == 24) {
                    // Re-resolve on click: recipe reloads and PrepareItemCraftEvent changes cannot
                    // make the displayed ghost grant an outdated or cancelled result.
                    val recipe = CargoCrafting.resolve(grid, player.world, player)
                    if (recipe == null) player.sendMessage("§c没有匹配配方")
                    else if (encoder) encode(player, recipe)
                    else craft(player, key, recipe)
                }
                paint(e.inventory)
            }
        }
    }

    private fun encode(player: Player, plan: CargoCraftPlan) {
        val inv = player.inventory
        val slot = (0 until 36).firstOrNull { inv.getItem(it)?.let(CargoBlueprints::isBlank) == true }
        if (slot == null) { player.sendMessage("§c背包中需要一张空白物流蓝图"); return }
        val blank = inv.getItem(slot) ?: return
        // Serialize before consuming the blank, so an invalid/oversized recipe cannot eat it.
        val encoded = CargoBlueprints.encode(blank, plan)
        inv.setItem(slot, if (blank.amount <= 1) null else blank.clone().also { it.amount -= 1 })
        CargoCrafting.give(player, encoded)
        player.sendMessage("§a已编码蓝图 · ${plan.label}")
    }

    private fun craft(player: Player, key: CargoNodeKey, plan: CargoCraftPlan) {
        val network = CargoNetworkManager.network(key)?.takeIf { it.isUsable }
        if (network == null) { player.sendMessage("§c物流网络不可用"); return }
        val slots = (0 until 36).toList()
        val before = CargoCrafting.contents(player.inventory, slots)
        val packed = CargoCraftTransaction.pack(before, plan.products, CargoCrafting::maxStack)
        if (packed == null) { player.sendMessage("§c背包无法同时容纳产物与所有容器返还"); return }
        if (!CargoCraftTransaction.execute(plan.ingredients, CargoCrafting.sources(network.storages()),
                emergencyRefund = { item, n -> CargoCrafting.drop(key, item, n) },
                commit = { CargoCrafting.apply(player.inventory, slots, packed) })) {
            player.sendMessage("§c物流中可提取的材料不足")
            return
        }
        ParticleToggle.work(key)
        player.sendMessage("§a合成完成，产物及所有返还物已放入背包")
    }
}
