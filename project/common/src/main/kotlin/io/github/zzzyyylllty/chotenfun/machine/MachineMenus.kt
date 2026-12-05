package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.ChoTenFun
import io.github.zzzyyylllty.chotenfun.menu.MenuDefaults
import io.github.zzzyyylllty.chotenfun.menu.MenuDefinition
import io.github.zzzyyylllty.chotenfun.menu.MenuItemFactory
import io.github.zzzyyylllty.chotenfun.menu.MenuItemTemplate
import io.github.zzzyyylllty.chotenfun.menu.MenuRegistry
import io.github.zzzyyylllty.chotenfun.menu.MenuSlotRole
import io.github.zzzyyylllty.chotenfun.util.minimessage.legacyToMiniMessage
import io.github.zzzyyylllty.chotenfun.util.mmLegacySectionUtil
import io.github.zzzyyylllty.chotenfun.util.mmUtil
import io.github.zzzyyylllty.chotenfun.util.toComponent
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import taboolib.common.platform.function.submit
import taboolib.common.platform.function.warning
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest

/**
 * 机器 UI 系统 (实现顺序第 7 步):
 *
 *  - 字符布局 -> 动态槽位/装饰
 *  - 占位符: %machine% %status% %status-name% %progress% %progress-bar%
 *    %energy% %max-energy% %energy-bar% %time% %recipe% %recipe-name%
 *    %grid% %grid-max% %idle% %state-icon%
 *  - 可视化: 进度图标 (动态 lore + 名称进度), 能量条图标, 状态图标
 *  - 按钮: 暂停/继续, 红石模式循环, 自动输出开关
 *
 * 菜单打开期间由刷新任务低频 (每 10 tick) 把控制器库存镜像到菜单视图并更新
 * 动态图标; 玩家的放取**只回写被点击的那一格**, 且若该格已被机器在后台改动
 * 过则以控制器为准 (见 [drainMachine])。
 *
 * 安全约束 (避免刷物品): 绝不做"整视图回写"。因为机器在后台会直接消耗输入/
 * 写入产出, 整视图回写会把过期视图倒灌回控制器, 从而复制原料或复活已消耗的
 * 物品。
 */
object MachineMenus {

    /** 打开中的菜单: 玩家 -> 实例 (点击/关闭/刷新用)。 */
    val openMenus = java.util.concurrent.ConcurrentHashMap<java.util.UUID, MachineInstance>()

    /**
     * 玩家 -> 该机器菜单的视图 Inventory (与 [openMenus] 同步登记/摘除)。
     *
     * 刷新/回写前用它校验玩家当前顶层界面**确实是**这个菜单: 只按 openMenus
     * 判定时, 若登记残留 (例如从机器 A 直接切到别的界面), 机器物品会被镜像
     * 进玩家正开着的箱子等界面 -> 覆盖或刷物品。
     */
    private val openViews = java.util.concurrent.ConcurrentHashMap<java.util.UUID, org.bukkit.inventory.Inventory>()

    /** 玩家当前顶层界面就是 [machine] 的菜单视图时返回该视图, 否则 null。 */
    private fun liveView(player: org.bukkit.entity.Player, machine: MachineInstance): org.bukkit.inventory.Inventory? {
        if (openMenus[player.uniqueId] !== machine) return null
        val view = openViews[player.uniqueId] ?: return null
        return view.takeIf { player.openInventory.topInventory === it }
    }

    /**
     * 菜单视图被点击改动的槽位: 机器 -> (槽位下标 -> 点击者)。
     *
     * 只记录"哪一格被谁改了", 绝不做整视图回写 —— 整视图覆盖会把机器在
     * 后台消耗/产出的结果倒灌回控制器库存, 从而复制原料/产物。
     */
    private val pendingSlots =
        java.util.concurrent.ConcurrentHashMap<io.github.zzzyyylllty.chotenfun.power.PowerNodeKey, MutableMap<Int, java.util.UUID>>()

    /**
     * 玩家打开菜单时的机器库存快照: 机器 -> (槽位 -> 快照)。
     * 用于判断"控制器该槽位是否被机器自身改过", 避免用过期视图覆盖机器的新状态。
     */
    private val viewBaseline =
        java.util.concurrent.ConcurrentHashMap<io.github.zzzyyylllty.chotenfun.power.PowerNodeKey, MutableMap<Int, ItemStack?>>()

    /**
     * 取出类点击发生时, 该格在**视图里**的原内容: 机器 -> (槽位 -> 点击前内容)。
     * 用于在"过期视图点击"被拒绝时, 把玩家多拿的部分回收掉 (放入类点击不记录)。
     */
    private val clickBefore =
        java.util.concurrent.ConcurrentHashMap<io.github.zzzyyylllty.chotenfun.power.PowerNodeKey, MutableMap<Int, ItemStack?>>()

    private const val REFRESH_PERIOD_TICKS = 10L

    fun open(player: Player, machine: MachineInstance) {
        val def = machine.definition
        if (def == null) {
            player.sendMessage("§c机器定义缺失: ${machine.machineId}")
            return
        }
        val slots = MachineDefinitionRegistry.slotMap(def)
        val menu = resolveMenu(def)
        val rows = MachineMenuLayout.ROWS

        fun slotOf(role: MenuSlotRole, fallbackChar: Char?): Int? =
            MachineMenuLayout.iconSlot(def, slots, menu, role, fallbackChar)

        val progressSlot = slotOf(MenuSlotRole.MACHINE_PROGRESS, def.ui.progressChar)
        val energySlot = slotOf(MenuSlotRole.MACHINE_ENERGY, def.ui.energyChar)
        val statusSlot = slotOf(MenuSlotRole.MACHINE_STATUS, def.ui.statusChar)
        val infoSlot = slotOf(MenuSlotRole.MACHINE_INFO, def.ui.infoChar)
        val pauseSlot = slotOf(MenuSlotRole.MACHINE_PAUSE, def.ui.pauseButtonChar)
        val redstoneSlot = slotOf(MenuSlotRole.MACHINE_REDSTONE, def.ui.redstoneButtonChar)
        val autoSlot = slotOf(MenuSlotRole.MACHINE_AUTO_OUTPUT, def.ui.autoOutputButtonChar)

        // 标题: 菜单文件优先 (`%machine%` / `%status%` 均可展开)
        val title = (menu?.title?.takeIf { it.isNotBlank() } ?: def.ui.title)
            .let { format(machine, it) }
            .legacyTitle()

        val placeholders = mapOf(
            "machine" to stripTags(def.name),
            "machine-id" to machine.machineId,
        )

        player.openMenu<Chest>(title) {
            rows(rows)
            handLocked(false)
            onBuild { _, inv ->
                // 注册放这里: openMenu 构建视图成功才登记, 失败不残留
                // 玩家 -> 机器映射 (否则刷新任务会往任意打开的界面里写图标)。
                openMenus[player.uniqueId] = machine
                openViews[player.uniqueId] = inv
                // 镜像控制器库存 -> 菜单视图 (容器槽位; 玩家可从这里放取)
                mirrorFromMachine(inv, machine, slots)
                // 装饰: 菜单文件声明了边框模板就用它, 否则用内置装饰
                val border = menu?.itemTemplate("border")
                val decoration = if (border != null) {
                    MenuItemFactory.build(border, placeholders, fallbackMaterial = Material.GRAY_STAINED_GLASS_PANE)
                } else {
                    decoration()
                }
                for (i in 0 until inv.size) {
                    if (!slots.isKnownSlot(i)) inv.setItem(i, decoration)
                }
                // 菜单文件声明的静态图标 (纯展示)
                paintStaticIcons(inv, menu.takeIf { MachineMenuLayout.usesMenuLayout(def) }, slots, placeholders)
                // 动态图标 (统一走 refresh: 内含越界防护)
                refresh(inv, machine, def, slots, menu, progressSlot, energySlot, statusSlot, infoSlot, pauseSlot, redstoneSlot, autoSlot)
            }
            onClick(lock = false) { event ->
                // 保留其他监听器的取消结果; 机器库存只支持逐槽左键回写。
                if (event.isCancelled) return@onClick
                // 拖拽可能同时改动多个槽位, 当前逐槽同步机制不放行拖拽。
                if (event.clickType == taboolib.module.ui.ClickType.DRAG) {
                    event.isCancelled = true
                    return@onClick
                }
                val rawSlot = event.rawSlot
                val click = event.clickEventOrNull()
                if (rawSlot >= event.inventory.size) {
                    // 允许玩家在下方背包拿起/整理物品; 禁止会影响顶层库存的批量操作。
                    event.isCancelled = click == null ||
                        (click.click != org.bukkit.event.inventory.ClickType.LEFT &&
                            click.click != org.bukkit.event.inventory.ClickType.RIGHT)
                    return@onClick
                }
                if (rawSlot < 0) {
                    event.isCancelled = true
                    return@onClick
                }
                // 顶层默认锁定; 只有通过规则的容器单击才放行。
                event.isCancelled = true
                // 按钮处理
                when (rawSlot) {
                    pauseSlot -> {
                        machine.state.paused = !machine.state.paused
                        MachineProcessor.wake(machine)
                        MachineScheduler.enqueue(machine)
                        refresh(event.inventory, machine, def, slots, menu, progressSlot, energySlot, statusSlot, infoSlot, pauseSlot, redstoneSlot, autoSlot)
                    }
                    redstoneSlot -> {
                        machine.state.redstoneMode = machine.state.redstoneMode.next()
                        MachineScheduler.enqueue(machine)
                        refresh(event.inventory, machine, def, slots, menu, progressSlot, energySlot, statusSlot, infoSlot, pauseSlot, redstoneSlot, autoSlot)
                    }
                    autoSlot -> {
                        machine.state.autoOutput = !machine.state.autoOutput
                        refresh(event.inventory, machine, def, slots, menu, progressSlot, energySlot, statusSlot, infoSlot, pauseSlot, redstoneSlot, autoSlot)
                    }
                    progressSlot, energySlot, statusSlot, infoSlot -> { /* 只读图标 */ }
                    else -> {
                        // 槽位规则: 非容器格禁止点击; 拖拽/双击等危险动作一律取消
                        val slot = slots.slotAt(rawSlot)
                        when {
                            slot == null || event.clickType != taboolib.module.ui.ClickType.CLICK ->
                                event.isCancelled = true
                            click == null || click.click != org.bukkit.event.inventory.ClickType.LEFT ->
                                // 只放行普通左键: shift/右键/数字键交换/双击收集/中键等
                                // 全部取消 (数字键交换 cursor 为空, 会绕过 accepts 过滤)。
                                event.isCancelled = true
                            // 单击放/取: 只把"被点击的这一格"在结算后同步回控制器。
                            // (Bukkit 事件顺序: InventoryClickEvent 监听全部返回后结算,
                            //  因此推迟到下一 tick 读取结算结果)
                            // 放入: cursor 非空, 需 mayInsert + accepts; 取出: cursor 空, 需 mayExtract
                            click.cursor != null && !click.cursor.type.isAir -> {
                                // 槽内已有物品时, 原版左键会做"交换": 槽内物品会被换到光标上。
                                // 若该槽不允许取出 (mayExtract=false), 交换等于绕过取出限制,
                                // 因此仅在槽内为空、或该槽同样允许取出时才放行。
                                val slotHasItem = event.inventory.getItem(rawSlot)?.let { !it.type.isAir } == true
                                // 同一 tick 内该格已有待回写记录: 取消二次点击防止刷物品
                                val alreadyPending = synchronized(markLock) {
                                    pendingSlots[machine.key]?.containsKey(rawSlot) == true
                                }
                                if (alreadyPending) {
                                    event.isCancelled = true
                                } else if (slot.mayInsert() && slot.accepts(MachineItemKeys.keyOf(click.cursor)) &&
                                    (!slotHasItem || slot.mayExtract())
                                ) {
                                    event.isCancelled = false
                                    // 放入类点击: 不参与"过期回收"(物主是玩家自己)
                                    markSlot(machine, rawSlot, player.uniqueId, null, isTake = false)
                                } else {
                                    event.isCancelled = true
                                }
                            }
                            else -> {
                                if (slot.mayExtract()) {
                                    // 同一 tick 内该格已有待回写记录: 取消二次点击防止刷物品
                                    val alreadyPending = synchronized(markLock) {
                                        pendingSlots[machine.key]?.containsKey(rawSlot) == true
                                    }
                                    if (alreadyPending) {
                                        event.isCancelled = true
                                    } else {
                                        event.isCancelled = false
                                        // 取出类点击: 记录操作前视图内容, 供过期回收计算差额
                                        markSlot(
                                            machine, rawSlot, player.uniqueId,
                                            event.inventory.getItem(rawSlot)?.clone(),
                                            isTake = true,
                                        )
                                    }
                                } else {
                                    // 展示/锁定槽位不可取
                                    event.isCancelled = true
                                }
                            }
                        }
                    }
                }
            }
            onClose { event ->
                // 先回写本玩家点击过的槽位, 再摘除注册: drainMachine 内部的
                // 守卫是 `openMenus[playerId] !== machine` 就直接跳过, 若提前
                // remove 会让本次收尾必然空转 —— 玩家关菜单前最后一次取出
                // 不会回写控制器, 控制器凭空多一份 (刷物品)。
                // 显式传入正在关闭的视图: 从 A 直接打开 B 时, B 的 onBuild 先于
                // A 的 onClose 执行, 此刻 openMenus 已指向 B, 按登记判定会跳过
                // A 的收尾回写 (刷物品)。
                drainMachine(machine, event.player.uniqueId, closingView = event.inventory)
                // 条件摘除: 登记已被新菜单覆盖时不能把新菜单的登记删掉。
                if (openMenus.remove(event.player.uniqueId, machine)) {
                    openViews.remove(event.player.uniqueId, event.inventory)
                }
                // 本机没有其他观看者时, 清理快照/残留, 避免状态表泄漏。
                if (openMenus.values.none { it === machine }) {
                    viewBaseline.remove(machine.key)
                    // 这三张表都以 machine.key 为键 (见 :47/:54/:61), 这里必须按
                    // key 摘除。原写法 pendingSlots 是 MutableMap<Int, UUID>,
                    // 传 machine.key 属于类型不匹配的误写, 一次都没生效。
                    pendingSlots.remove(machine.key)
                    clickBefore.remove(machine.key)
                }
            }
        }
    }

    /**
     * 记录某个玩家点击改动过的槽位 (下一 tick 单独回写这一格)。
     *
     * 同一格已有待回写记录时**不覆盖**:
     *  - 同一 tick 内连点两次: 第二次的 `before` 已经是"第一次点击后"的视图内容,
     *    覆盖会让 drainMachine 的过期回收算出错误的差额 (多退/少退 -> 复制或丢失);
     *  - 两名玩家点同一格: 覆盖会把归属改成后者, 前者的视图改动永不回写,
     *    但前者可能已在过期视图上真实拿到了物品 -> 复制。
     * 保持首次记录, 让该格在本次结算中只被回写一次, 语义最保守。
     */
    private fun markSlot(
        machine: MachineInstance,
        slotIndex: Int,
        playerId: java.util.UUID,
        before: ItemStack?,
        isTake: Boolean,
    ) {
        val slots = pendingSlots.computeIfAbsent(machine.key) {
            java.util.Collections.synchronizedMap(mutableMapOf())
        }
        val befores = clickBefore.computeIfAbsent(machine.key) {
            java.util.Collections.synchronizedMap(mutableMapOf())
        }
        // 两表同一把锁: 分开加锁会在并发点击下出现"pending 已记、before 未记"
        // 的中间态 (drainMachine 读到 pending 却拿不到 before -> 误判为放入类点击)。
        synchronized(markLock) {
            if (slots.containsKey(slotIndex)) return
            slots[slotIndex] = playerId
            befores[slotIndex] = if (isTake) before else null
        }
    }

    /** markSlot 双表写入的共用锁。 */
    private val markLock = Any()

    /**
     * 丢弃某台机器的全部菜单状态并关闭其所有视图。
     *
     * 方块被破坏/实例注销时调用: 不这样做的话, 玩家稍后关闭菜单会在
     * onClose 里把过期视图回写进已注销的控制器库存, 把已掉落的物品复活。
     */
    fun forget(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey) {
        // 先把视图里已结算的点击回写控制器, 再清表/关界面: 否则 onClose 时
        // pendingSlots 已空, 最近一次取出不回写 (控制器多一份 -> 刷物品),
        // 放入则凭空消失。
        flush(key)
        pendingSlots.remove(key)
        viewBaseline.remove(key)
        clickBefore.remove(key)
        val affected = openMenus.entries.filter { it.value.key == key }
        for ((playerId, _) in affected) {
            openMenus.remove(playerId)
            openViews.remove(playerId)
            runCatching { org.bukkit.Bukkit.getPlayer(playerId)?.closeInventory() }
        }
    }

    /**
     * 只回写、不关界面: 区块保存 (`saveCustomData`) 用。
     * 保存不需要关掉玩家的视图, 只要求控制器库存已包含所有已结算的点击。
     */
    fun flush(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey) {
        val machine = openMenus.values.firstOrNull { it.key == key } ?: return
        drainMachine(machine)
    }

    /**
     * 把"玩家改动过的槽位"从菜单视图同步回控制器库存。
     *
     * 关键安全约束 (修复刷物品):
     *  - 只回写被点击的格子, 且只读"点击者自己的视图", 不再整视图覆盖;
     *  - 若控制器该格已与"上次同步时的快照"不一致, 说明机器在后台动过这一格
     *    (消耗输入/产出成品), 此时以控制器为准, 丢弃过期视图内容 —— 否则
     *    会把机器已消耗的原料复活, 造成凭空产出;
     *  - 同一格被多名玩家同时点击时, 只接受最后一次点击的归属者, 其余视图
     *    会在下一次刷新被控制器状态覆盖, 不会互相叠加。
     */
    private fun drainMachine(
        machine: MachineInstance,
        onlyPlayer: java.util.UUID? = null,
        closingView: org.bukkit.inventory.Inventory? = null,
    ) {
        val all = pendingSlots[machine.key] ?: return
        if (all.isEmpty()) return
        // 取出要处理的目标 (可选: 只处理指定玩家的点击)
        val targets: Map<Int, java.util.UUID> = if (onlyPlayer == null) {
            pendingSlots.remove(machine.key) ?: return
        } else {
            val picked = synchronized(all) { all.filterValues { it == onlyPlayer } }
            if (picked.isEmpty()) return
            synchronized(all) { picked.keys.forEach { all.remove(it) } }
            if (synchronized(all) { all.isEmpty() }) pendingSlots.remove(machine.key)
            picked
        }
        if (targets.isEmpty()) return
        val controller = (machine.access as? MachineInventoryAdapter)?.controller ?: return
        val def = machine.definition ?: return
        val slots = MachineDefinitionRegistry.slotMap(def)
        val real = controller.inventory()
        var written = false

        for ((index, playerId) in targets) {
            val slot = slots.slotAt(index) ?: continue
            if (!slot.mayInsert() && !slot.mayExtract()) continue
            val player = org.bukkit.Bukkit.getPlayer(playerId) ?: continue
            // 玩家已关闭/切换视图时不要再回写 (可能是别的界面);
            // onClose 收尾时用显式传入的关闭中视图。
            val view = (if (playerId == onlyPlayer) closingView else null)
                ?: liveView(player, machine) ?: continue
            if (index >= view.size || index >= real.size) continue
            val displayed = view.getItem(index)
            val current = real.getItem(index)
            if (displayed == current ||
                (displayed != null && current != null &&
                    displayed.isSimilar(current) && displayed.amount == current.amount)
            ) {
                continue
            }
            // 机器在后台改动过该格 -> 以控制器为准, 丢弃过期视图内容。
            // 取出类点击可能已被 Bukkit 在过期视图上结算 (玩家"拿到"了机器
            // 已消耗的物品), 此时需要回收多拿的部分;
            // 放入类点击的物品则已离开玩家, 需退回给玩家 (否则凭空消失)。
            if (!baselineMatches(machine, index, current)) {
                val before = clickBefore[machine.key]?.remove(index)
                view.setItem(index, current?.clone())
                if (before != null) {
                    reclaimStalePickup(player, before, current)
                } else {
                    refundStalePlacement(player, displayed)
                }
                continue
            }
            clickBefore[machine.key]?.remove(index)
            real.setItem(index, displayed?.clone())
            written = true
            // 回写后刷新快照, 让下一次点击的判定基于新状态
            baseline(machine)[index] = real.getItem(index)?.clone()
        }
        if (written) {
            // 库存不在 persistSignature 里, 暂停/休眠机器不会被调度器标脏:
            // 这里主动请求保存, 否则重启后库存回滚 (取出的物品回到机器 -> 刷物品)。
            runCatching { machine.persistHook?.invoke() }
            // 放入原料要能唤醒已休眠的机器 (暂停状态不受影响)
            MachineScheduler.wakeAndEnqueue(machine)
        }
    }

    /**
     * 退回"过期视图放入"的物品。
     *
     * 玩家把物品放进了过期视图 (已被 Bukkit 结算, 物品离开玩家), 但控制器该格
     * 已被机器改动, 我们不接受这次放入 —— 此时必须把物品还给玩家, 否则凭空消失。
     */
    private fun refundStalePlacement(player: Player, placed: ItemStack?) {
        val stack = placed ?: return
        val amount = stack.amount
        if (amount <= 0) return
        val leftover = player.inventory.addItem(stack.clone())
        val lost = leftover.values.sumOf { it.amount }
        player.updateInventory()
        if (lost > 0) {
            // 背包满: 掉在脚下 (不静默销毁)
            runCatching { player.world.dropItemNaturally(player.location, stack.clone().apply { this.amount = lost }) }
            player.sendMessage("§7[机器] 背包已满, $lost 件已掉落")
        }
    }

    /**
     * 回收"过期视图点击"导致的多拿物品。
     *
     * 仅用于**取出**类点击: 玩家在视图里取走了 N 件, 但控制器只剩 M 件
     * (差额被机器消耗掉), 则该点击只应生效 M 件, 多出的 N-M 件属于凭空复制,
     * 这里从玩家背包/光标中扣回。放入类点击 (玩家主动交出物品) 不回收 ——
     * 物品已在视图侧离开玩家, 控制器不收就是了。
     */
    private fun reclaimStalePickup(player: Player, before: ItemStack?, current: ItemStack?) {
        val taken = before?.amount ?: 0
        if (taken <= 0) return
        val legit = current?.takeIf { before != null && it.isSimilar(before) }?.amount ?: 0
        var excess = taken - legit
        if (excess <= 0) return
        val key = before?.let { MachineItemKeys.keyOf(it) } ?: return
        // 先清光标, 再清背包
        val cursor = player.openInventory.cursor
        if (cursor != null && !cursor.type.isAir && MachineItemKeys.keyOf(cursor) == key) {
            val take = minOf(excess, cursor.amount)
            if (take >= cursor.amount) player.openInventory.setCursor(null)
            else cursor.amount = cursor.amount - take
            excess -= take
        }
        val contents = player.inventory.storageContents
        for (i in contents.indices) {
            if (excess <= 0) break
            val stack = contents[i] ?: continue
            if (stack.type.isAir || MachineItemKeys.keyOf(stack) != key) continue
            val take = minOf(excess, stack.amount)
            if (take >= stack.amount) contents[i] = null else stack.amount = stack.amount - take
            excess -= take
        }
        player.inventory.storageContents = contents
        player.updateInventory()
        if (excess > 0) {
            warning("[ChoTenFuns] Failed to fully reclaim $excess x $key from ${player.name} (stale machine view)")
        }
    }

    private fun baseline(machine: MachineInstance): MutableMap<Int, ItemStack?> =
        viewBaseline.computeIfAbsent(machine.key) { java.util.Collections.synchronizedMap(mutableMapOf()) }

    /** 控制器该格是否仍等于菜单快照 (未被机器后台改动)。 */
    private fun baselineMatches(machine: MachineInstance, index: Int, current: ItemStack?): Boolean {
        val snapshot = baseline(machine)[index] ?: return current == null
        return current != null && current.isSimilar(snapshot) && current.amount == snapshot.amount
    }

    /** 记录整机快照 (菜单刷新后调用); 用于识别机器后台改动。 */
    private fun snapshotBaseline(machine: MachineInstance, real: org.bukkit.inventory.Inventory, slots: SlotMap) {
        val map = baseline(machine)
        for (slot in slots.slots) {
            if (!slot.mayInsert() && !slot.mayExtract()) continue
            if (slot.index < 0 || slot.index >= real.size) continue
            map[slot.index] = real.getItem(slot.index)?.clone()
        }
    }

    /** 控制器库存 -> 菜单视图 (打开/刷新时调用; 容器槽位逐槽搬运)。 */
    private fun mirrorFromMachine(inv: org.bukkit.inventory.Inventory, machine: MachineInstance, slots: SlotMap) {
        val controller = (machine.access as? MachineInventoryAdapter)?.controller ?: return
        val real = controller.inventory()
        for (slot in slots.slots) {
            if (!slot.mayInsert() && !slot.mayExtract()) continue
            // 视图可能因 reload 缩行而变小: 越界直接跳过, 不让异常打死调用方
            if (slot.index < 0 || slot.index >= inv.size || slot.index >= real.size) continue
            inv.setItem(slot.index, real.getItem(slot.index)?.clone())
        }
        snapshotBaseline(machine, real, slots)
    }

    /** 定时刷新打开中的机器菜单 (主类接线)。 */
    fun startRefreshTask() {
        if (refreshTaskStarted) return
        refreshTaskStarted = true
        refreshTask = taboolib.common.platform.function.submit(period = REFRESH_PERIOD_TICKS) {
            runCatching {
                // 1) 玩家上一轮点击改动: 仅回写被点击的槽位 (含"机器改过则不覆盖"判定)
                drainAllPending()
                // 2) 机器后台产出/消耗: 控制器库存 -> 菜单视图 + 图标刷新
                for ((playerId, machine) in openMenus) {
                    val player = org.bukkit.Bukkit.getPlayer(playerId) ?: continue
                    // 只写入确实是本机菜单的视图, 残留登记不会误写到别的界面
                    val openInv = liveView(player, machine) ?: continue
                    val def = machine.definition ?: continue
                    val slots = MachineDefinitionRegistry.slotMap(def)
                    mirrorFromMachine(openInv, machine, slots)
                    val menu = resolveMenu(def)
                    fun slotOf(role: MenuSlotRole, fallbackChar: Char?): Int? =
                        MachineMenuLayout.iconSlot(def, slots, menu, role, fallbackChar)
                    refresh(openInv, machine, def, slots, menu,
                        slotOf(MenuSlotRole.MACHINE_PROGRESS, def.ui.progressChar),
                        slotOf(MenuSlotRole.MACHINE_ENERGY, def.ui.energyChar),
                        slotOf(MenuSlotRole.MACHINE_STATUS, def.ui.statusChar),
                        slotOf(MenuSlotRole.MACHINE_INFO, def.ui.infoChar),
                        slotOf(MenuSlotRole.MACHINE_PAUSE, def.ui.pauseButtonChar),
                        slotOf(MenuSlotRole.MACHINE_REDSTONE, def.ui.redstoneButtonChar),
                        slotOf(MenuSlotRole.MACHINE_AUTO_OUTPUT, def.ui.autoOutputButtonChar))
                }
            }.onFailure { warning("[ChoTenFuns] Machine menu refresh failed: ${it.message}") }
        }
    }

    /** 停止刷新任务 (reload / DISABLE 重启用)。 */
    fun stopRefreshTask() {
        refreshTask?.cancel()
        refreshTask = null
        refreshTaskStarted = false
        pendingSlots.clear()
        viewBaseline.clear()
        // clickBefore 与 pendingSlots 配对使用, 漏清会残留"取出前快照",
        // 下次打开同一台机器时可能被当成本次点击的 before 值误用 (错误回收)。
        clickBefore.clear()
    }

    private var refreshTaskStarted = false
    private var refreshTask: taboolib.common.platform.service.PlatformExecutor.PlatformTask? = null

    /** 消费所有待回写槽位 (玩家点击后的下一 tick, Bukkit 已完成点击结算)。 */
    private fun drainAllPending() {
        if (pendingSlots.isEmpty()) return
        for (key in pendingSlots.keys.toList()) {
            val machine = MachineRegistry.get(key)
            if (machine == null) {
                // 机器已被破坏/卸载: 丢弃待回写, 绝不复活进已注销的库存
                pendingSlots.remove(key)
                viewBaseline.remove(key)
                clickBefore.remove(key)
                continue
            }
            drainMachine(machine)
        }
    }

    private fun refresh(
        inv: org.bukkit.inventory.Inventory,
        machine: MachineInstance,
        def: MachineDefinition,
        slots: SlotMap,
        menu: MenuDefinition?,
        progressSlot: Int?,
        energySlot: Int?,
        statusSlot: Int?,
        infoSlot: Int?,
        pauseSlot: Int?,
        redstoneSlot: Int?,
        autoSlot: Int?,
    ) {
        // reload 后行数可能变小, 旧视图槽位会越界; setItem 越界会抛异常并
        // 打死整个刷新任务 (任务一死视图永久过期 -> 过期视图复制窗口常开)。
        val size = inv.size
        fun put(index: Int?, stack: ItemStack) {
            if (index == null || index < 0 || index >= size) return
            inv.setItem(index, stack)
        }
        put(progressSlot, progressIcon(machine, def, menu))
        put(energySlot, energyIcon(machine, def, menu))
        put(statusSlot, statusIcon(machine, menu))
        put(infoSlot, infoIcon(machine, def, menu))
        put(pauseSlot, pauseButton(machine, menu))
        put(redstoneSlot, redstoneButton(machine, menu))
        if (def.autoOutputAllowed) put(autoSlot, autoOutputButton(machine, menu))
    }

    /**
     * 解析机器菜单定义。
     *
     * 顺序: 机器的 `ui.menu` (若配置了) -> 全局 `machine` 菜单 -> 兜底定义。
     * 允许每台机器挑不同皮肤, 而不用改代码。
     */
    private fun resolveMenu(def: MachineDefinition): MenuDefinition? {
        val explicit = def.ui.menuId?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            MenuRegistry.getOrFallback(explicit)?.let { return it }
            org.bukkit.Bukkit.getLogger().warning("[ChoTenFuns] machine '${def.id}': menu '$explicit' not found, fallback to 'machine'")
        }
        return MenuRegistry.getOrFallback(MenuDefaults.MACHINE)
    }

    /** 把菜单文件里声明的静态图标画上去 (仅装饰, 不参与机器逻辑)。 */
    private fun paintStaticIcons(
        inv: org.bukkit.inventory.Inventory,
        menu: MenuDefinition?,
        slots: SlotMap,
        placeholders: Map<String, String>,
    ) {
        if (menu == null) return
        for (decl in menu.slots) {
            if (decl.index < 0 || decl.index >= inv.size) continue
            if (slots.isKnownSlot(decl.index)) continue // 机器容器槽位不允许被覆盖
            if (decl.role == MenuSlotRole.EMPTY) continue
            if (!decl.hasStaticIcon) continue
            val template = menu.itemTemplate(decl.item) ?: continue
            inv.setItem(decl.index, MenuItemFactory.build(template, placeholders))
        }
    }

    // ------------------------------------------------------------------ //
    // 占位符

    /** 展开机器占位符到任意文本 (含 UI lore 与外部 API 用)。 */
    fun placeholder(machine: MachineInstance, key: String): String {
        val def = machine.definition
        val state = machine.state
        val job = state.job
        return when (key) {
            "machine" -> def?.name ?: machine.machineId
            "machine-id" -> machine.machineId
            "status" -> state.status.key
            "status-name" -> statusName(state.status)
            "state-icon" -> statusIconChar(state.status)
            "progress" -> PowerFormat.percent(job?.progressRatio ?: 0.0).toString()
            "progress-bar" -> PowerFormat.renderBar(job?.progressRatio ?: 0.0, barLength())
            "time" -> {
                val j = job ?: return "-"
                // 剩余 ChoTen tick × 周期 (MC tick) / 20 = 秒
                val remainingMcTicks = (j.totalTicks - j.progress).coerceAtLeast(0) * MachineScheduler.interval
                (remainingMcTicks / 20).toString()
            }
            "time-ticks" -> {
                val j = job ?: return "-"
                // 剩余换算为 MC 游戏刻显示
                ((j.totalTicks - j.progress).coerceAtLeast(0) * MachineScheduler.interval).toString()
            }
            "recipe" -> job?.recipeId ?: "-"
            "recipe-name" -> job?.let { MachineRecipeManager.byId(it.recipeId)?.id } ?: "-"
            "energy" -> PowerFormat.formatEnergy(state.storedEnergy)
            "energy-raw" -> state.storedEnergy.toString()
            "max-energy" -> PowerFormat.formatEnergy(def?.energyCapacity ?: 0L)
            "max-energy-raw" -> (def?.energyCapacity ?: 0L).toString()
            "energy-bar" -> {
                val cap = def?.energyCapacity ?: 0L
                val ratio = if (cap > 0) state.storedEnergy.toDouble() / cap else 0.0
                PowerFormat.renderBar(ratio, barLength(), "<#d6c68a>", "<#6d6d76>")
            }
            "grid" -> gridInfo(machine).first
            "grid-max" -> gridInfo(machine).second
            "grid-bar" -> {
                val (storedText, capText) = gridInfo(machine)
                val stored = PowerFormat.parseEnergy(storedText)
                val cap = PowerFormat.parseEnergy(capText)
                val ratio = if (cap > 0) stored.toDouble() / cap else 0.0
                PowerFormat.renderBar(ratio, barLength(), "<#6fb3b0>", "<#6d6d76>")
            }
            "idle" -> state.idleTicks.toString()
            "idle-drain" -> PowerFormat.formatEnergy(def?.idleDrain ?: 0L)
            "idle-timeout" -> (def?.idleTimeout ?: 0L).toString()
            "max-draw" -> PowerFormat.formatEnergy(def?.maxDrawPerTick ?: 0L)
            "off" -> if (state.off) "true" else "false"
            "paused" -> if (state.paused) "true" else "false"
            "redstone" -> redstoneName(state.redstoneMode)
            "auto-output" -> if (state.autoOutput) "开" else "关"
            "machine-type" -> def?.type?.id ?: "-"
            "machine-type-name" -> def?.type?.name ?: "-"
            "energy-role" -> when {
                def == null -> "-"
                def.type.isSolar -> "太阳能发电"
                def.type.isGenerator -> "发电"
                else -> "用电"
            }
            "generation" -> PowerFormat.formatEnergy(state.generationPerTick)
            "generation-raw" -> state.generationPerTick.toString()
            "max-generation" -> PowerFormat.formatEnergy(def?.defaultGenerationPerTick() ?: 0L)
            "generated" -> PowerFormat.formatEnergy(state.generatedTotal)
            "generated-raw" -> state.generatedTotal.toString()
            "burn" -> state.burn?.fuelKey ?: "-"
            "burn-remaining" -> {
                val b = state.burn ?: return "-"
                // 剩余燃烧刻 × 周期 (MC tick) / 20 = 秒
                (b.remainingTicks.coerceAtLeast(0L) * MachineScheduler.interval / 20).toString()
            }
            "burn-remaining-ticks" -> (state.burn?.remainingTicks ?: 0L).toString()
            "burn-total" -> (state.burn?.totalTicks ?: 0L).toString()
            "burn-progress" -> PowerFormat.percent(state.burn?.progressRatio ?: 0.0).toString()
            "burn-bar" -> PowerFormat.renderBar(
                state.burn?.progressRatio ?: 0.0, barLength(), "<#c2a06a>", "<#6d6d76>"
            )
            // PercentFormat.percent 内部已经 ×100, 这里再乘一次会被 coerceIn 夹到 1.0
            // -> 永远显示 100% (与同文件 :584 burn-progress 的写法一致)。
            "production" -> PowerFormat.percent(productionRatio(machine)).toString()
            "production-bar" -> PowerFormat.renderBar(
                productionRatio(machine), barLength(), "<#7fa87a>", "<#6d6d76>"
            )
            "production-per-tick" -> (job?.productionRate ?: 1.0).toString()
            else -> ""
        }
    }

    /** 展开文本中的全部 %ctf_xxx% 占位符。 */
    fun format(machine: MachineInstance, text: String): String {
        if (!text.contains("%")) return text
        var out = text
        // 快速路径: 常见占位符逐个替换 (避免正则开销)
        val keys = listOf(
            "machine", "machine-id", "status", "status-name", "state-icon",
            "progress", "progress-bar", "time", "time-ticks", "recipe", "recipe-name",
            "energy", "energy-raw", "max-energy", "max-energy-raw", "energy-bar",
            "grid", "grid-max", "grid-bar", "idle", "idle-drain", "idle-timeout", "max-draw",
            "off", "paused", "redstone", "auto-output",
            // 机器类型 / 发电 / 燃烧 / 产出速率
            "machine-type", "machine-type-name", "energy-role",
            "generation", "generation-raw", "max-generation", "generated", "generated-raw",
            "burn", "burn-remaining", "burn-remaining-ticks", "burn-total",
            "burn-progress", "burn-bar",
            "production", "production-bar", "production-per-tick"
        )
        for (key in keys) {
            val token = "%$key%"
            if (out.contains(token)) out = out.replace(token, placeholder(machine, key))
        }
        return out
    }

    private fun gridInfo(machine: MachineInstance): Pair<String, String> {
        val manager = io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.manager ?: return "-" to "-"
        val network = manager.network(machine.key) ?: return "未连接" to "-"
        if (!network.isUsable) return "离线" to "-"
        val pool = ChoTenFun.powerGridEnergy.pool(network.identity) ?: return "0B" to "0B"
        return PowerFormat.formatEnergy(pool.stored) to PowerFormat.formatEnergy(pool.capacity)
    }

    /**
     * 可变耗能机器的产出进度 (0.0 ~ 1.0)。
     *
     * 固定 production 配方的进度就是 job 进度; `production-per-tick > 1` 时
     * 一次配方要攒够 [MachineState.productionBuffer] 才出产物, 因此进度要按
     * 缓冲值折算 —— 否则界面会在配方刚过半时就显示"已完成"。
     */
    private fun productionRatio(machine: MachineInstance): Double {
        val job = machine.state.job ?: return 0.0
        val need = job.productionRate
        if (need <= 1) return job.progressRatio
        return (machine.state.productionBuffer / need.toDouble()).coerceIn(0.0, 1.0)
    }

    internal fun barLength(): Int {
        // 唯一来源: 机器菜单文件里的 `bar-length` (menus/machine/default.yml)
        val fromMenu = MenuRegistry.getOrFallback(MenuDefaults.MACHINE)?.barLength
        return (fromMenu?.takeIf { it > 0 } ?: DEFAULT_BAR_LENGTH).coerceIn(4, 64)
    }

    /** 菜单文件没写 `bar-length` 时的进度条字符数。 */
    private const val DEFAULT_BAR_LENGTH = 20

    internal fun statusName(status: MachineStatus): String =
        statusText(status, "status-name", defaultStatusName(status))

    internal fun statusIconChar(status: MachineStatus): String =
        statusText(status, "state-icon", defaultStatusIconChar(status))

    internal fun redstoneName(mode: RedstoneMode): String = when (mode) {
        RedstoneMode.IGNORE -> "忽略"
        RedstoneMode.ON -> "有信号"
        RedstoneMode.OFF -> "无信号"
    }

    /** 状态文案可在菜单文件 `status.<状态>.<键>` 里覆盖。 */
    private fun statusText(status: MachineStatus, key: String, def: String): String {
        val menu = MenuRegistry.getOrFallback(MenuDefaults.MACHINE) ?: return def
        return menu.optionString("status.${status.key}.$key") ?: def
    }

    private fun defaultStatusName(status: MachineStatus): String = when (status) {
        MachineStatus.IDLE -> "空闲"
        MachineStatus.RUNNING -> "运行中"
        MachineStatus.NO_POWER -> "缺能量"
        MachineStatus.NO_INPUT -> "缺输入"
        MachineStatus.OUTPUT_FULL -> "输出满"
        MachineStatus.BLOCKED -> "堵塞"
        MachineStatus.ERROR -> "错误"
    }

    private fun defaultStatusIconChar(status: MachineStatus): String = when (status) {
        MachineStatus.IDLE -> "○"
        MachineStatus.RUNNING -> "▶"
        MachineStatus.NO_POWER -> "⚡"
        MachineStatus.NO_INPUT -> "✿"
        MachineStatus.OUTPUT_FULL -> "■"
        MachineStatus.BLOCKED -> "⛔"
        MachineStatus.ERROR -> "✖"
    }

    // ------------------------------------------------------------------ //
    // 图标构建
    //
    // 全部走菜单文件 (`items.*` 声明材质/item-model/cmd/文本), 代码只决定
    // "当前状态用哪个模板" 与占位符。菜单没配置时用内置文案, 因此删除
    // menus/ 也不会坏掉。

    /** 去除 MiniMessage 标签 (菜单标题不应包含未解析标签)。 */
    internal fun stripTags(text: String): String = text.replace(Regex("<[^>]+>"), "")

    /** MiniMessage -> legacy section 字符串 (Chest 菜单标题为 String)。 */
    internal fun String.legacyTitle(): String {
        val component = mmUtil.deserialize(this.legacyToMiniMessage())
        return mmLegacySectionUtil.serialize(component)
    }

    private fun icon(material: Material, name: String, lore: List<String>): ItemStack {
        val stack = ItemStack(material)
        val meta = stack.itemMeta ?: return stack
        meta.displayName(noItalic(name.toComponent()))
        if (lore.isNotEmpty()) meta.lore(lore.map { noItalic(it.toComponent()) })
        stack.itemMeta = meta
        return stack
    }

    private fun noItalic(component: Component) =
        component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE)

    /**
     * 按菜单模板构建一个动态图标。
     *
     * 模板不存在时用 [fallbackMaterial] + [fallbackName]/[fallbackLore] 兜底,
     * 保证机器界面在任何配置状况下都能用。
     */
    private fun build(
        menu: MenuDefinition?,
        templateKey: String,
        machine: MachineInstance,
        fallbackMaterial: Material,
        fallbackName: String,
        fallbackLore: List<String>,
        stateSuffix: String? = null,
    ): ItemStack {
        val placeholders = placeholdersOf(machine)
        val template = (
            stateSuffix?.let { menu?.itemTemplate("$templateKey-$it") }
                ?: menu?.itemTemplate(templateKey)
            )?.let { t ->
            t.copy(
                material = t.material.takeIf { it.isNotBlank() } ?: fallbackMaterial.name,
                name = t.name.takeIf { it.isNotBlank() } ?: fallbackName,
                lore = t.lore.takeIf { it.isNotEmpty() } ?: fallbackLore,
            )
        } ?: MenuItemTemplate(
            id = templateKey,
            material = fallbackMaterial.name,
            name = fallbackName,
            lore = fallbackLore,
        )
        val stateId = stateSuffix?.let { "$templateKey-$it" } ?: templateKey
        val model = io.github.zzzyyylllty.chotenfun.menu.UiIcons.forTemplate(stateId)
        val styled = if (model != null && (template.itemModel.isNullOrBlank() ||
                template.itemModel.startsWith(io.github.zzzyyylllty.chotenfun.menu.UiIcons.PREFIX))) {
            template.copy(itemModel = io.github.zzzyyylllty.chotenfun.menu.UiIcons.model(model))
        } else template
        return MenuItemFactory.build(styled, placeholders)
    }

    /** 机器占位符表 (`%key%` -> value), 供 [MenuItemFactory] 展开。 */
    fun placeholdersOf(machine: MachineInstance): Map<String, String> {
        val keys = listOf(
            "machine", "machine-id", "status", "status-name", "state-icon",
            "progress", "progress-bar", "time", "time-ticks", "recipe", "recipe-name",
            "energy", "energy-raw", "max-energy", "max-energy-raw", "energy-bar",
            "grid", "grid-max", "grid-bar", "idle", "idle-drain", "idle-timeout", "max-draw",
            "off", "paused", "redstone", "auto-output",
            "machine-type", "machine-type-name", "energy-role",
            "generation", "generation-raw", "max-generation", "generated", "generated-raw",
            "burn", "burn-remaining", "burn-remaining-ticks", "burn-total",
            "burn-progress", "burn-bar",
            "production", "production-bar", "production-per-tick",
        )
        return keys.associateWith { placeholder(machine, it) }
    }

    /** 装饰边框 (占位物品)。菜单文件 `items.border` 优先。 */
    fun decoration(): ItemStack = MenuItemFactory.build(
        MenuItemTemplate(
            id = "border",
            material = "GRAY_STAINED_GLASS_PANE",
            name = " ",
        ),
        fallbackMaterial = Material.GRAY_STAINED_GLASS_PANE,
    )

    /** 进度图标: 名称 %, lore 进度条 + 剩余时间。 */
    fun progressIcon(machine: MachineInstance, def: MachineDefinition, menu: MenuDefinition? = null): ItemStack {
        val job = machine.state.job
        val fallbackMaterial = when {
            job != null -> Material.LIME_STAINED_GLASS_PANE
            machine.state.off -> Material.GRAY_DYE
            else -> Material.CLOCK
        }
        val suffix = when {
            job != null -> "running"
            machine.state.off -> "off"
            else -> "idle"
        }
        return build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "progress",
            machine = machine,
            fallbackMaterial = fallbackMaterial,
            fallbackName = "<#7fa87a>进度 %progress%%",
            fallbackLore = listOf(
                "<#9a9aa2>%progress-bar%",
                "<#9a9aa2>剩余 <#6fb3b0>%time%<#9a9aa2> 秒",
                "<#9a9aa2>配方 <#d6c68a>%recipe%",
            ),
            stateSuffix = suffix,
        )
    }

    /** 能量条图标。 */
    fun energyIcon(machine: MachineInstance, def: MachineDefinition, menu: MenuDefinition? = null): ItemStack =
        build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "energy",
            machine = machine,
            fallbackMaterial = Material.LIGHTNING_ROD,
            fallbackName = "<#d6c68a>能量 %energy%<#6d6d76> / %max-energy%",
            fallbackLore = listOf(
                "<#9a9aa2>%energy-bar%",
                "<#9a9aa2>电网 <#6fb3b0>%grid%<#6d6d76>/<#6fb3b0>%grid-max%",
                "<#6d6d76>待机消耗: <#9a9aa2>%idle-drain%B/t",
            ),
        )

    /** 状态图标 (按状态分档材质)。 */
    fun statusIcon(machine: MachineInstance, menu: MenuDefinition? = null): ItemStack {
        val status = machine.state.status
        val fallbackMaterial = when (status) {
            MachineStatus.IDLE -> Material.YELLOW_STAINED_GLASS_PANE
            MachineStatus.RUNNING -> Material.GREEN_STAINED_GLASS_PANE
            MachineStatus.NO_POWER -> Material.RED_STAINED_GLASS_PANE
            MachineStatus.NO_INPUT -> Material.ORANGE_STAINED_GLASS_PANE
            MachineStatus.OUTPUT_FULL -> Material.BLUE_STAINED_GLASS_PANE
            MachineStatus.BLOCKED -> Material.BROWN_STAINED_GLASS_PANE
            MachineStatus.ERROR -> Material.MAGENTA_STAINED_GLASS_PANE
        }
        return build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "status",
            machine = machine,
            fallbackMaterial = fallbackMaterial,
            fallbackName = "<#e4e4e8>状态: %status-name%",
            fallbackLore = listOf(
                "<#9a9aa2>%state-icon% %status%",
                "<#6d6d76>红石: %redstone%",
                "<#6d6d76>空闲时长: %idle% t",
            ),
            stateSuffix = status.key,
        )
    }

    /** 信息面板。 */
    fun infoIcon(machine: MachineInstance, def: MachineDefinition, menu: MenuDefinition? = null): ItemStack =
        build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "info",
            machine = machine,
            fallbackMaterial = Material.BOOK,
            fallbackName = "<#6fb3b0>机器信息",
            fallbackLore = listOf(
                "<#6fb3b0>%machine%",
                "<#9a9aa2>类型: <#e4e4e8>%machine-id%",
                "<#9a9aa2>状态: %status-name%",
                "<#9a9aa2>能量: %energy% / %max-energy%",
                "<#6d6d76>待机: %idle-drain%B/t, 超时: %idle-timeout%t",
            ),
        )

    /** 暂停/继续按钮。 */
    fun pauseButton(machine: MachineInstance, menu: MenuDefinition? = null): ItemStack {
        val paused = machine.state.paused
        return build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "pause",
            machine = machine,
            fallbackMaterial = if (paused) Material.REDSTONE_TORCH else Material.LEVER,
            fallbackName = if (paused) "<#c4797a>已暂停 <#6d6d76>(点击继续)" else "<#7fa87a>运行中 <#6d6d76>(点击暂停)",
            fallbackLore = listOf("<#9a9aa2>暂停后机器停止加工与待机消耗"),
            stateSuffix = if (paused) "paused" else "running",
        )
    }

    /** 红石模式按钮。 */
    fun redstoneButton(machine: MachineInstance, menu: MenuDefinition? = null): ItemStack =
        build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "redstone",
            machine = machine,
            fallbackMaterial = Material.REPEATER,
            fallbackName = "<#c2a06a>红石模式: <#e4e4e8>%redstone%",
            fallbackLore = listOf("<#9a9aa2>点击切换 忽略/有信号/无信号"),
        )

    /** 自动输出开关按钮 (钩子: 自动化与物流)。 */
    fun autoOutputButton(machine: MachineInstance, menu: MenuDefinition? = null): ItemStack {
        val on = machine.state.autoOutput
        return build(
            menu = menu ?: MenuRegistry.getOrFallback(MenuDefaults.MACHINE),
            templateKey = "auto-output",
            machine = machine,
            fallbackMaterial = Material.HOPPER,
            fallbackName = "<#6fb3b0>自动输出: <#e4e4e8>%auto-output%",
            fallbackLore = listOf("<#6d6d76>物流网络接入后生效"),
            stateSuffix = if (on) "on" else "off",
        )
    }
}
