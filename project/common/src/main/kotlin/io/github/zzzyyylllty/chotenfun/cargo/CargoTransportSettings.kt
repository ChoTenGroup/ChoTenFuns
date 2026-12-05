package io.github.zzzyyylllty.chotenfun.cargo

import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.entity.player.InteractionResult
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.core.world.context.UseOnContext
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest
import java.util.concurrent.ConcurrentHashMap

internal val directions = listOf("north", "south", "east", "west", "up", "down")

internal data class CargoOption(val id: String, val label: String, val values: List<String>)

internal fun cargoIcon(type: Material, label: String): ItemStack =
    io.github.zzzyyylllty.chotenfun.menu.UiIcons.button(
        io.github.zzzyyylllty.chotenfun.menu.UiIcons.forMaterial(type, label), "§f$label")

abstract class ConfigurableTransport(block: BlockDefinition, type: CargoNodeType, distance: Int,
                                     protected val section: ConfigSection?, protected val advanced: Boolean,
                                     private val bufferSize: Int = 0) : CargoInteractiveBehavior(block, type, distance) {
    private val values = ConcurrentHashMap<CargoNodeKey, MutableMap<String, String>>()
    private val inventories = ConcurrentHashMap<CargoNodeKey, Inventory>()
    internal open val options: List<CargoOption> get() = emptyList()
    internal val settings: List<CargoOption> get() = listOf(CargoOption("facing", "朝向", listOf("block") + directions)) + options +
        (if (advanced) advancedOptions else emptyList())

    internal fun value(key: CargoNodeKey, option: CargoOption): String {
        val configured = values[key]?.get(option.id) ?: section?.getString(option.id, "")
        return configured?.takeIf { it in option.values }
            ?: if (option.id == "limit" && this is MeshTransportBehavior) "all" else option.values.first()
    }
    protected fun value(key: CargoNodeKey, id: String): String = value(key, settings.first { it.id == id })
    protected fun face(key: CargoNodeKey): BlockFace {
        val f = value(key, "facing")
        return if (f == "block") key.facing("north") else BlockFace.valueOf(f.uppercase())
    }
    protected fun budget(key: CargoNodeKey) = if (advanced) value(key, "rate").toInt()
        else if (this is MeshTransportBehavior) 576 else 64
    protected fun shared(key: CargoNodeKey) = !advanced || value(key, "quantity-mode") == "shared"
    internal fun move(key: CargoNodeKey, a: CargoPort, b: CargoPort, n: Int, price: Long): Int {
        val network = CargoNetworkManager.network(key)
        if (network?.isUsable != true) {
            CargoRuntimeStatus.reason(key, "物流网不可用：${network?.reason ?: "尚未入网"}")
            return 0
        }
        if (price > 0 && CargoTransfer.availableEnergy(key) < price) {
            CargoRuntimeStatus.reason(key, "中枢电量不足或中枢未接入有效电网")
            return 0
        }
        fun selection(side: String): SlotSelection {
            if (!advanced) return SlotSelection()
            return SlotSelection(value(key, side + "-slots").toIntOrNull() ?: Int.MAX_VALUE, value(key, side + "-order"))
        }
        val filter = if (this is CoordinateTransportBehavior) null else section?.getString("filter", "")?.takeIf { it.isNotBlank() }
        val patterns = if (this is CoordinateTransportBehavior) emptyList() else templates(key)
        val filtered = if (patterns.isEmpty()) a else CargoPort(a.inv, a.outputs.filter { index ->
            a.inv.getItem(index)?.let(CargoTransfer::itemKeyOf) in patterns
        }, a.inputs, a.dirty, { item -> if (CargoTransfer.itemKeyOf(item) in patterns) a.inputGroup(item) else emptyList() },
            a.outputGroup.filter { index -> a.inv.getItem(index)?.let(CargoTransfer::itemKeyOf) in patterns }, a.writableOutputs)
        val moved = transferSlots(key, filtered, b, n, price, selection("source"), selection("target"),
            if (advanced) value(key, "limit") else if (this is MeshTransportBehavior) "all" else "first", filter,
            if (advanced) value(key, "source-scope") else "outputs",
            if (advanced) value(key, "target-scope") else "inputs")
        CargoRuntimeStatus.reason(key, if (moved > 0) "本轮已搬运 $moved 件" else "未搬运：来源无匹配物品、槽位范围不符或目标已满")
        return moved
    }
    internal fun setOption(key: CargoNodeKey, id: String, v: String): Boolean {
        if (settings.none { it.id == id && v in it.values }) return false
        if (id == "facing" && v != "block") {
            val block = key.block() ?: return false
            val state = net.momirealms.craftengine.bukkit.api.CraftEngineBlocks.getCustomBlockState(block)
            val property = state?.getProperty<net.momirealms.craftengine.core.util.Direction>("facing")
            if (property != null) {
                val direction = net.momirealms.craftengine.core.util.Direction.valueOf(v.uppercase())
                if (direction !in property.possibleValues() ||
                    !net.momirealms.craftengine.bukkit.api.CraftEngineBlocks.place(block.location, state.with(property, direction), false)) return false
            }
        }
        values.computeIfAbsent(key) { ConcurrentHashMap() }[id] = v
        markChanged(key)
        return true
    }
    override fun copySettings(key: CargoNodeKey) = settings.associate {
        it.id to if (it.id == "facing") face(key).name.lowercase() else value(key, it)
    } + (values[key]?.filterKeys { it.startsWith("template-") } ?: emptyMap())
    override fun pasteSettings(key: CargoNodeKey, data: Map<String, String>) {
        values[key]?.keys?.removeIf { it.startsWith("template-") }
        for ((id, v) in data) {
            if (id in (0..8).map { "template-$it" } && this !is CoordinateTransportBehavior) {
                if (CargoTransfer.isRebuildable(v)) values.computeIfAbsent(key) { ConcurrentHashMap() }[id] = v
            } else setOption(key, id, v)
        }
        markChanged(key)
    }
    private fun templates(key: CargoNodeKey): List<String> = (0..8).mapNotNull { values[key]?.get("template-$it") }
    private fun setTemplate(key: CargoNodeKey, index: Int, item: ItemStack?) {
        val map = values.computeIfAbsent(key) { ConcurrentHashMap() }
        val id = item?.let(CargoTransfer::itemKeyOf)
        if (id == null) map.remove("template-$index") else map["template-$index"] = id
        markChanged(key)
    }
    protected fun buffer(key: CargoNodeKey) = inventories[key]
    override fun createStorage(key: CargoNodeKey): CargoStorage? {
        if (bufferSize == 0) return null
        val inv = Bukkit.createInventory(null, 54, "物流缓冲")
        inventories[key] = inv
        val inputs = (0 until 9).toList()
        val outputs = if (bufferSize == 18) (9 until 18).toList() else inputs
        val port = CargoPort(inv, outputs, { inputs }, { markChanged(key) },
            inputGroup = { inputs }, writableOutputs = { outputs })
        return CargoBufferStorage("buffer@" + key, port) { inventories[key] === inv }
    }
    override fun onNodeRemoved(key: CargoNodeKey) { inventories[key]?.let { dropCargoInventory(key, it) } }
    override fun onNodeUnloaded(key: CargoNodeKey) { values.remove(key); inventories.remove(key)?.viewers?.toList()?.forEach { it.closeInventory() } }
    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        values[key]?.let { v ->
            val sub = CompoundTag()
            v.forEach { (id, value) -> sub.putString(id, value) }
            root.put("transport-settings", sub)
        }
        inventories[key]?.let { inv -> CargoUnitStorage({ inv }, CargoUnitVariant()).save(root) }
    }
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        root.getCompound("transport-settings")?.let { sub ->
            for (option in settings) {
                val v = sub.getString(option.id, "")
                if (v in option.values) values.computeIfAbsent(key) { ConcurrentHashMap() }[option.id] = v
            }
            for (i in 0..8) {
                val v = sub.getString("template-$i", "")
                if (v.isNotBlank()) values.computeIfAbsent(key) { ConcurrentHashMap() }["template-$i"] = v
            }
        }
        inventories[key]?.let { inv -> CargoUnitStorage({ inv }, CargoUnitVariant()).load(root) }
    }
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        val choices = settings.associateBy { it.id }
        val controls = TransportMenuLayout.options(choices.keys.toList())
        var selectedTemplate = 0
        var inventoryTab = false
        val owner = this
        val title = when (this) {
            is MeshTransportBehavior -> "网状传输器"
            is ChainTransportBehavior -> "链式传输器"
            is CoordinateTransportBehavior -> "坐标传输器"
            else -> "对点传输器"
        }
        player.openMenu<Chest>("§8$title §3· 控制面板") {
            rows(6)
            handLocked(false)
            fun button(model: String, name: String, vararg lore: String) =
                io.github.zzzyyylllty.chotenfun.menu.UiIcons.button(model, name, lore.toList())
            fun paint(inv: Inventory) {
                for (i in 0 until 54) inv.setItem(i, button("panel", " "))
                inv.setItem(4, button(if (inventoryTab) "storage" else "route", "§b$title",
                    if (inventoryTab) "§7真实缓冲与过滤模板" else "§7方向、规则与传输预算"))
                inv.setItem(45, button(if (inventoryTab) "scope" else "compass", "§b方向与规则", "§7点击切换设置页"))
                inv.setItem(46, button(if (inventoryTab) "storage" else "template", "§e缓冲与模板", "§7点击切换库存页"))
                inv.setItem(49, button("refresh", "§b刷新", "§7" + CargoRuntimeStatus.describe(key)))
                inv.setItem(53, button("close", "§c关闭"))
                if (!inventoryTab) {
                    for ((slot, id) in controls) {
                        val option = choices.getValue(id)
                        val current = value(key, option)
                        inv.setItem(slot, button(optionModel(id, current), "§f${option.label}",
                            "§7当前：§b${optionText(current)}", "", "§b左键 §7下一项", "§e右键 §7上一项"))
                    }
                } else {
                    val source = buffer(key)
                    inv.setItem(0, button("input", "§b输入缓冲", "§7普通左键放入或取出"))
                    if (source != null) {
                        for (slot in TransportMenuLayout.inputSlots) {
                            val index = TransportMenuLayout.bufferSlot(slot, bufferSize) ?: continue
                            inv.setItem(slot, source.getItem(index)?.clone())
                        }
                        if (bufferSize == 18) {
                            inv.setItem(18, button("output", "§a输出缓冲", "§7输入区与输出区一对一推进"))
                            for (slot in TransportMenuLayout.outputSlots) {
                                val index = TransportMenuLayout.bufferSlot(slot, bufferSize) ?: continue
                                inv.setItem(slot, source.getItem(index)?.clone())
                            }
                        }
                    } else inv.setItem(13, button("link", "§7直接传输", "§7此传输器没有内部缓冲"))
                    if (owner !is CoordinateTransportBehavior) {
                        inv.setItem(8, button("template", "§e过滤模板", "§7先选模板格，再 Shift 点击背包物品", "§7右键清除；空模板放行全部"))
                        for ((index, slot) in TransportMenuLayout.templateSlots.withIndex()) {
                            val sample = values[key]?.get("template-$index")?.let { CargoTransfer.buildItem(it, 1) }
                            inv.setItem(slot, sample ?: button(if (index == selectedTemplate) "template_selected" else "template",
                                "${if (index == selectedTemplate) "§b" else "§7"}模板 ${index+1}", "§7左键选择 / 右键清除"))
                        }
                    } else inv.setItem(40, button("disabled", "§7坐标传输不使用过滤模板"))
                }
            }
            onBuild { _, inv -> paint(inv) }
            onClick(lock = false) { e ->
                if (e.isCancelled) return@onClick
                e.isCancelled = true
                val click = e.clickEventOrNull() ?: return@onClick
                if (CargoBlockBehaviorRegistry.behaviorAt(key) !== owner) {
                    player.closeInventory()
                    return@onClick
                }
                val raw = click.rawSlot
                if (raw >= 54) {
                    if (inventoryTab && click.isShiftClick && owner !is CoordinateTransportBehavior) {
                        setTemplate(key, selectedTemplate, click.currentItem)
                        paint(e.inventory)
                    } else if (click.click in listOf(org.bukkit.event.inventory.ClickType.LEFT, org.bukkit.event.inventory.ClickType.RIGHT)) {
                        e.isCancelled = false
                    }
                    return@onClick
                }
                if (click.click !in listOf(org.bukkit.event.inventory.ClickType.LEFT, org.bukkit.event.inventory.ClickType.RIGHT)) return@onClick
                when (raw) {
                    45 -> inventoryTab = false
                    46 -> inventoryTab = true
                    49 -> Unit
                    53 -> { player.closeInventory(); return@onClick }
                    else -> if (inventoryTab) {
                        if (raw in TransportMenuLayout.templateSlots && owner !is CoordinateTransportBehavior) {
                            selectedTemplate = TransportMenuLayout.templateSlots.indexOf(raw)
                            if (click.isRightClick) setTemplate(key, selectedTemplate, null)
                            else if (!click.cursor.isCargoAir()) setTemplate(key, selectedTemplate, click.cursor)
                        } else {
                            val index = TransportMenuLayout.bufferSlot(raw, bufferSize)
                            val source = buffer(key)
                            if (index != null && source != null && click.isLeftClick) {
                                val cursor = click.cursor.takeUnless { it.isCargoAir() }?.clone()
                                val current = source.getItem(index)?.clone()
                                source.setItem(index, cursor)
                                player.setItemOnCursor(current)
                                markChanged(key)
                            }
                        }
                    } else {
                        val option = controls[raw]?.let(choices::get) ?: return@onClick
                        val step = if (click.isRightClick) -1 else 1
                        val v = option.values[Math.floorMod(option.values.indexOf(value(key, option)) + step, option.values.size)]
                        setOption(key, option.id, v)
                    }
                }
                paint(e.inventory)
            }
        }
        return InteractionResult.SUCCESS_AND_CANCEL
    }

    private fun optionModel(id: String, v: String): String = when {
        id in directions -> "direction_${id}_${when (v) { "input" -> "input"; "output" -> "output"; else -> "disabled" }}"
        id == "facing" -> if (v in directions) "direction_$v" else "compass"
        id == "rate" -> "quantity"
        id == "quantity-mode" -> "quantity_mode"
        id == "limit" -> "limit"
        id.endsWith("scope") || id.endsWith("slots") -> "scope"
        id.endsWith("order") -> "order"
        id == "cycle" -> "cycle_$v"
        id == "self" -> if (v == "none") "self_off" else "self_on"
        else -> "search"
    }

    private fun optionText(v: String): String = when (v) {
        "north" -> "北"; "south" -> "南"; "east" -> "东"; "west" -> "西"
        "up" -> "上"; "down" -> "下"; "block" -> "跟随方块"
        "none" -> "无"; "input" -> "输入"; "output" -> "输出"
        "on" -> "开启"; "off" -> "关闭"; "forward" -> "正序"; "reverse" -> "倒序"; "random" -> "随机"
        "all" -> "全部"; "first" -> "优先"; "type" -> "同类"; "stack" -> "单组"; "nonempty" -> "仅非空格"
        "shared" -> "共享预算"; "per-link" -> "每段独立"; "inputs" -> "输入槽"; "outputs" -> "输出槽"
        "inputs-outputs" -> "输入后输出"; "outputs-inputs" -> "输出后输入"
        "range" -> "范围检索"; "adjacent" -> "相邻检索"; "inherit" -> "继承朝向"
        "interrupt" -> "遇同类中断"; "penetrate" -> "穿透同类"; "zero" -> "前方两格"
        "remote" -> "远程检索"; "start" -> "链首"; "end" -> "链尾"
        else -> v
    }

    companion object {
        private val advancedOptions = listOf(
            CargoOption("rate", "搬运数量", listOf("64") + (1..576).filter { it != 64 }.map(Int::toString)),
            CargoOption("quantity-mode", "数量预算", listOf("shared", "per-link")),
            CargoOption("limit", "限制", listOf("first", "all", "type", "stack", "nonempty")),
        ) + listOf("source" to "来源", "target" to "目标").flatMap { (side, label) ->
            listOf(CargoOption(side + "-scope", label + "槽位范围", if (side == "source") listOf("outputs", "inputs", "inputs-outputs", "outputs-inputs") else listOf("inputs", "outputs", "inputs-outputs", "outputs-inputs")),
                CargoOption(side + "-slots", label + "检索格数", listOf("all") + (1..54).map(Int::toString)),
                CargoOption(side + "-order", label + "槽序", listOf("forward", "reverse", "random")))
        }
    }
}

internal fun dropCargoInventory(key: CargoNodeKey, inv: Inventory) {
    val loc = key.block()?.location?.add(0.5, 0.5, 0.5) ?: return
    for (stack in inv.contents.filterNotNull()) if (!stack.type.isAir) loc.world.dropItemNaturally(loc, stack)
    inv.clear()
}
