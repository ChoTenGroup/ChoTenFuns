package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.menu.MenuDefaults
import io.github.zzzyyylllty.chotenfun.menu.MenuDefinition
import io.github.zzzyyylllty.chotenfun.menu.MenuItemFactory
import io.github.zzzyyylllty.chotenfun.menu.MenuItemTemplate
import io.github.zzzyyylllty.chotenfun.menu.MenuRegistry
import io.github.zzzyyylllty.chotenfun.menu.MenuRenderer
import io.github.zzzyyylllty.chotenfun.menu.MenuSlotRole
import io.github.zzzyyylllty.chotenfun.util.noItalicComponent
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest

/**
 * 物流终端 (检索/存取 GUI, ACCESS 节点):
 *
 *  - 汇总所在物流网络全部端点的物品 (key -> 总量);
 *  - 玩家点击物品: 左键取一组到背包, 右键取一件;
 *  - Shift+点击背包物品: 存入网络 (任意可收端点);
 *  - 上/下页浏览。
 *
 * 汇总在打开瞬间与点击时按需计算 (网络规模可控; 不做常驻缓存)。
 *
 * ## 外观配置
 * 布局/图标全部来自菜单文件的 `cargo_terminal` 定义 (默认
 * `menus/cargo/terminal.yml`):
 *
 *  - `cargo-item`   物品格 (第 n 格放本页第 n 件物品, 数量由布局决定页大小)
 *  - `cargo-info`   信息按钮
 *  - `prev-page` / `next-page` 翻页
 *  - `border`       边框
 *  - `items.item`   物品格的提示尾巴 (lore 追加在真实物品之后)
 */
object CargoTerminalMenu {

    /** 打开中的终端: 玩家 -> (ACCESS 节点 key, 当前页)。 */
    private val open = java.util.concurrent.ConcurrentHashMap<java.util.UUID, Pair<CargoNodeKey, Int>>()

    /**
     * 每玩家界面会话号: 每次 render 自增。翻页/刷新时新界面的 onBuild 早于旧界面的
     * onClose, 旧 onClose 只在会话号仍是自己时才摘除登记, 不会误删新界面的登记。
     */
    private val sessions = java.util.concurrent.ConcurrentHashMap<java.util.UUID, Int>()

    fun open(player: Player, key: CargoNodeKey) {
        open[player.uniqueId] = key to 0
        render(player, key, 0)
    }

    /** 玩家退出时清理终端会话登记 (防止退出重连后残留条目无界增长)。 */
    fun cleanup(playerId: java.util.UUID) {
        open.remove(playerId)
        sessions.remove(playerId)
    }

    /** 当前菜单定义 (缺失时用兜底定义, 保证终端始终能开)。 */
    private fun definition(): MenuDefinition? = MenuRegistry.getOrFallback(MenuDefaults.CARGO_TERMINAL)

    private fun render(player: Player, key: CargoNodeKey, page: Int) {
        val network = CargoNetworkManager.network(key)
        if (network == null || !network.isUsable) {
            player.sendMessage("§c[物流终端] 所在网络不可用 (${network?.reason ?: "未入网"})")
            open.remove(player.uniqueId)
            return
        }
        val menu = definition()
        val summary = summarize(network)
        val itemSlots = menu?.slotsOfRole(MenuSlotRole.CARGO_ITEM).orEmpty()
        // 页大小 = 物品格数量 (菜单可自由决定是 36 格还是 45 格)
        val pageSize = itemSlots.size.coerceAtLeast(1)
        val maxPage = if (summary.isEmpty()) 0 else (summary.size - 1) / pageSize
        val safePage = page.coerceIn(0, maxPage)
        open[player.uniqueId] = key to safePage
        val session = sessions.merge(player.uniqueId, 1) { a, b -> a + b }!!

        val state = MenuRenderer.PageState(safePage, maxPage)
        val rows = 6
        val placeholders = mapOf(
            "count" to summary.size.toString(),
            "total" to summary.sumOf { it.amount.toLong() }.toString(),
            "page" to state.displayPage.toString(),
            "max" to state.displayMax.toString(),
        )
        val title = MenuRenderer.title(
            menu ?: fallbackDefinition(),
            placeholders,
        )
        // 终端顶部 (虚拟) 库存行数 -> 玩家背包 rawSlot 起点
        val topSize = rows * 9
        val itemSlotSet = itemSlots.toHashSet()

        player.openMenu<Chest>(title) {
            rows(rows)
            handLocked(false)
            onBuild { _, inv ->
                MenuRenderer.paint(player, inv, menu ?: fallbackDefinition(), state, placeholders)
                val slice = summary.drop(safePage * pageSize).take(pageSize)
                for ((i, entry) in slice.withIndex()) {
                    val slot = itemSlots.getOrNull(i) ?: break
                    if (slot !in 0 until inv.size) continue
                    inv.setItem(slot, iconOf(menu, entry.key, entry.amount, placeholders))
                }
                // 信息按钮 (数量类占位符已展开)
                menu?.firstSlotOfRole(MenuSlotRole.CARGO_INFO)?.takeIf { it in 0 until inv.size }
                    ?.let { inv.setItem(it, infoButton(menu, summary, placeholders)) }
            }
            onClick(lock = true) { event ->
                val raw = event.rawSlot
                val player1 = event.clicker
                val currentNetwork = CargoNetworkManager.network(key)?.takeIf { it.isUsable }
                if (currentNetwork == null || CargoBlockBehaviorRegistry.behaviorAt(key) !is CargoTerminalBehavior) {
                    event.isCancelled = true
                    player1.closeInventory()
                    return@onClick
                }
                val slotRole = menu?.slots?.firstOrNull { it.index == raw }?.role

                // 翻页在下一 tick 执行: closeInventory() 会同步派发
                // InventoryCloseEvent -> onClose 立刻 open.remove(player),
                // 若在同一次调用里先 close 再 render, render 的
                // open[key]=... 虽然会重新写入, 但紧接着关闭事件已把视图
                // 关掉, 界面再也不会弹回来 (翻页后菜单卡死)。
                // 推迟一 tick 让关闭流程先走完, 再由 render 重新打开。
                if (slotRole == MenuSlotRole.PREV_PAGE || slotRole == MenuSlotRole.NEXT_PAGE) {
                    event.isCancelled = true
                    val target = when (slotRole) {
                        MenuSlotRole.PREV_PAGE -> if (safePage > 0) safePage - 1 else return@onClick
                        else -> if (safePage < maxPage) safePage + 1 else return@onClick
                    }
                    submitLater(player1, key) { render(player1, key, target) }
                    return@onClick
                }
                if (slotRole == MenuSlotRole.CLOSE) {
                    event.isCancelled = true
                    player1.closeInventory()
                    return@onClick
                }
                // 背包区 (raw >= 顶部行数): shift = 存入网络。
                // 注意: Bukkit 中玩家背包的 rawSlot 是 topSize + n (恒为正),
                // 旧代码用 raw < 0 判定背包区, 导致该功能从未生效。
                if (raw >= topSize) {
                    if (!event.clickEvent().isShiftClick) return@onClick
                    event.isCancelled = true
                    val clicked = event.clickEvent().currentItem?.clone() ?: return@onClick
                    if (clicked.type.isAir) return@onClick
                    // 同步完成: 先扣减槽内数量, 再按实际扣减量存入网络。
                    // 不能"先存网络、下 tick 再改槽" —— 那个窗口里玩家把整堆
                    // 移走就会凭空复制一整堆。
                    val slot = event.clickEvent().slot
                    val clickedInv = event.clickEvent().clickedInventory ?: return@onClick
                    val live = clickedInv.getItem(slot)
                    if (live == null || live.type.isAir || !live.isSimilar(clicked)) return@onClick
                    // CargoTransfer's exact snapshots preserve metadata end to end.
                    val deposited = deposit(player1, currentNetwork, clicked)
                    if (deposited > 0) {
                        val left = live.amount - deposited
                        if (left <= 0) clickedInv.setItem(slot, null)
                        else live.amount = left
                        player1.updateInventory()
                        player1.sendMessage("§7[终端] 已存入 §f$deposited §7件")
                    } else {
                        player1.sendMessage("§c[终端] 网络已满")
                    }
                    return@onClick
                }
                // 物品区: 左键取一组 / 右键取一件
                if (raw in itemSlotSet) {
                    event.isCancelled = true
                    // 顶部物品区是纯展示槽 (不进任何真实库存)。只有"普通左/右键点击
                    // 顶部库存本身"才走下方直连网络的取出逻辑。
                    // shift 点击 / 数字键 / 双击收集等会由 Bukkit 在顶部与玩家背包之间
                    // 搬运物品: 顶部槽被清空/写入都会被丢弃, 而下方又已从网络取出一份
                    // -> 产生复制窗口。这些点击类型一律直接取消, 不做任何结算。
                    val ce = event.clickEvent()
                    if (ce.click !in listOf(org.bukkit.event.inventory.ClickType.LEFT, org.bukkit.event.inventory.ClickType.RIGHT) ||
                        ce.clickedInventory !== event.inventory) {
                        return@onClick
                    }
                    val position = itemSlots.indexOf(raw)
                    if (position < 0) return@onClick
                    val slice = summary.drop(safePage * pageSize).take(pageSize)
                    val entry = slice.getOrNull(position) ?: return@onClick
                    // key 已无法解析 (reload 改名): 跳过 (取出后 buildItem 失败会丢物品)
                    if (CargoTransfer.buildItem(entry.key, 1) == null) {
                        player1.sendMessage("§c[终端] 该物品已无法解析, 跳过")
                        return@onClick
                    }
                    val want = if (event.clickEvent().isRightClick) 1 else entry.key.let {
                        CargoTransfer.buildItem(it, 1)?.maxStackSize ?: 64
                    }
                    val got = withdraw(currentNetwork, entry.key, want)
                    if (got > 0) {
                        val stack = CargoTransfer.buildItem(entry.key, got)
                        if (stack != null) {
                            val leftover = player1.inventory.addItem(stack)
                            val back = leftover.values.sumOf { it.amount }
                            if (back > 0) {
                                // 背包满: 退回网络; 网络也放不下 -> 掉落在玩家脚下 (绝不静默销毁)
                                val refunded = depositAny(currentNetwork, entry.key, back)
                                val lost = back - refunded
                                if (lost > 0) {
                                    val drop = CargoTransfer.buildItem(entry.key, lost)
                                    if (drop != null) player1.world.dropItemNaturally(player1.location, drop)
                                    player1.sendMessage("§c[终端] 背包满且网络满, $lost 件已掉落")
                                }
                            }
                            player1.sendMessage("§7[终端] 已取出 §f${got - back} §7件")
                        } else {
                            // buildItem 失败 (极端竞态): 原样退回网络
                            depositAny(currentNetwork, entry.key, got)
                        }
                    }
                    // 操作后刷新图标 (延迟一 tick, 避开取消回滚窗口)。
                    // 玩家若已关闭终端则不再重开, 否则关掉的界面会自己弹回来。
                    submitLater(player1, key) { render(player1, key, safePage) }
                }
            }
            onClose {
                if (sessions[player.uniqueId] == session) {
                    open.remove(player.uniqueId)
                    sessions.remove(player.uniqueId)
                }
            }
        }
    }

    /** 下一 tick 执行 (若玩家仍开着终端)。 */
    private fun submitLater(player: Player, key: CargoNodeKey, action: () -> Unit) {
        taboolib.common.platform.function.submit {
            // 玩家已关闭终端 (或换到别的终端) 时不再重开
            if (open[player.uniqueId]?.first != key) return@submit
            runCatching { action() }
                .onFailure {
                    taboolib.common.platform.function.warning("[ChoTenFuns] Terminal refresh failed: ${it.message}")
                }
        }
    }

    // --- 网络汇总/存取 ---

    /** 网络全部端点物品汇总 (key -> 总量), 按量降序。 */
    private fun summarize(network: CargoNetwork): List<CargoEntry> {
        val totals = HashMap<String, Int>()
        for (storage in network.storages()) {
            for ((key, amount) in storage.snapshot()) {
                totals[key] = (totals[key] ?: 0) + amount
            }
        }
        return totals.map { CargoEntry(it.key, it.value) }.sortedByDescending { it.amount }
    }

    /** 从网络取物品 (逐端点凑)。 */
    private fun withdraw(network: CargoNetwork, key: String, amount: Int): Int {
        var remaining = amount
        for (storage in network.storages()) {
            if (remaining <= 0) break
            val got = storage.extract(key, remaining) ?: continue
            remaining -= got.second
        }
        return amount - remaining
    }

    /** 存入持定 ItemStack (完整 meta; 逐端点)。 */
    private fun deposit(player: Player, network: CargoNetwork, stack: ItemStack): Int {
        if (stack.type.isAir) return 0
        val id = CargoTransfer.itemKeyOf(stack) ?: "material:" + stack.type.name.lowercase()
        var remaining = stack.amount
        for (storage in network.storages()) {
            if (remaining <= 0) break
            remaining -= storage.insert(id, remaining)
        }
        return stack.amount - remaining
    }

    /** 按数量存入 (取出的退回用)。 */
    private fun depositAny(network: CargoNetwork, key: String, amount: Int): Int {
        var remaining = amount
        for (storage in network.storages()) {
            if (remaining <= 0) break
            remaining -= storage.insert(key, remaining)
        }
        return amount - remaining
    }

    /**
     * 物品格图标: 真实物品 + 菜单配置的提示。
     *
     * 菜单里 `items.item` 的 `lore` 会**追加**在真实物品描述之后
     * (`%amount%` = 存量, `%key%` = 物品 key, `%count%` = 种类数)。
     */
    private fun iconOf(
        menu: MenuDefinition?,
        key: String,
        amount: Int,
        placeholders: Map<String, String>,
    ): ItemStack {
        val stack = CargoTransfer.buildItem(key, 1)
        val local = HashMap(placeholders).apply {
            put("amount", amount.toString())
            put("key", if (key.startsWith("stack64:")) "${stack?.type?.name?.lowercase() ?: "item"} · 精确物品" else key)
        }
        if (stack != null) {
            stack.amount = 1
            val meta = stack.itemMeta
            if (meta != null) {
                val lore = ArrayList(meta.lore() ?: emptyList())
                val template = menu?.itemTemplate("item")
                val lines = template?.lore?.takeIf { it.isNotEmpty() }
                    ?: listOf("<#9a9aa2>存量: <#e4e4e8>%amount%", "<#6d6d76>%key%", "<#d6c68a>左键取一组 <#6d6d76>/ <#d6c68a>右键取一件")
                lines.forEach { line ->
                    lore.add(MenuItemFactory.noItalic(MenuItemFactory.render(line, local)))
                }
                meta.lore(lore)
                template?.itemModel?.takeIf { it.isNotBlank() }
                    ?.let { MenuItemFactory.applyItemModel(meta, it, "cargo-item") }
                stack.itemMeta = meta
            }
            return stack
        }
        val template = menu?.itemTemplate("unknown")
        return if (template != null) {
            MenuItemFactory.build(template, local, fallbackMaterial = Material.BARRIER)
        } else {
            io.github.zzzyyylllty.chotenfun.menu.UiIcons.button("status_error", "§c未知物品")
        }
    }

    /** 信息按钮 (种类数 / 总量等占位符已展开)。 */
    private fun infoButton(
        menu: MenuDefinition?,
        summary: List<CargoEntry>,
        placeholders: Map<String, String>,
    ): ItemStack {
        val local = HashMap(placeholders).apply {
            put("count", summary.size.toString())
            put("total", summary.sumOf { it.amount.toLong() }.toString())
        }
        val template = menu?.itemTemplate("info") ?: MenuItemTemplate(
            id = "info",
            material = "CHEST",
            name = "<#6fb3b0>物流终端",
            lore = listOf("<#9a9aa2>物品种类: <#e4e4e8>%count%", "<#6d6d76>Shift+点击背包物品 = 存入"),
        )
        return MenuItemFactory.build(template, local, fallbackMaterial = Material.CHEST)
    }

    /** 兜底定义 (menus/ 被删光时终端仍可用)。 */
    private fun fallbackDefinition(): MenuDefinition = MenuDefinition(
        id = MenuDefaults.CARGO_TERMINAL,
        rows = 6,
        title = "<#6d6d76>物流终端 <#6fb3b0>%count% <#6d6d76>(%page%/%max%)",
        layout = io.github.zzzyyylllty.chotenfun.menu.MenuLayout(
            rows = listOf(
                "#########",
                "IIIIIIIII",
                "IIIIIIIII",
                "IIIIIIIII",
                "IIIIIIIII",
                "####P#N#S",
            ),
            chars = mapOf(
                '#' to io.github.zzzyyylllty.chotenfun.menu.MenuSlot(index = -1, role = MenuSlotRole.BORDER),
                'I' to io.github.zzzyyylllty.chotenfun.menu.MenuSlot(index = -1, role = MenuSlotRole.CARGO_ITEM),
                'P' to io.github.zzzyyylllty.chotenfun.menu.MenuSlot(index = -1, role = MenuSlotRole.PREV_PAGE),
                'N' to io.github.zzzyyylllty.chotenfun.menu.MenuSlot(index = -1, role = MenuSlotRole.CARGO_INFO),
                'S' to io.github.zzzyyylllty.chotenfun.menu.MenuSlot(index = -1, role = MenuSlotRole.NEXT_PAGE),
            ),
        ),
    )

    private data class CargoEntry(val key: String, val amount: Int)
}
