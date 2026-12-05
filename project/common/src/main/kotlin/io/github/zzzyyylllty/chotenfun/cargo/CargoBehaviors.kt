package io.github.zzzyyylllty.chotenfun.cargo

import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.entity.player.InteractionResult
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.core.world.context.UseOnContext
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import net.momirealms.craftengine.libraries.nbt.ListTag
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.util.concurrent.ConcurrentHashMap

/**
 * 物流行为实现注册表: cargo-type 字符串 -> 行为构造。
 *
 * 全部走 [CargoFactory] 分发; 基础四类在本文件, 传输器与特殊节点在
 * CargoTransports.kt / CargoSpecial.kt (createFull 统一分发)。
 *
 * 纪律: 行为对象是每方块定义单例 (多个方块共享), 因此任何 per-instance
 * 状态必须按键 ([CargoNodeKey]) 存放, 严禁裸字段。
 */
object CargoBehaviors {

    fun create(
        cargoType: String,
        block: BlockDefinition,
        nodeType: CargoNodeType,
        linkDistance: Int,
        variant: CargoUnitVariant,
        section: ConfigSection?,
    ): CargoBlockBehavior? = createFull(cargoType, block, nodeType, linkDistance, variant, section)
}

// ------------------------------------------------------------------ //
// 拓扑节点 (中枢/连接桥): 无库存, 只参与网络连通性

/**
 * 物流中枢: 每网络恰好 1 个; 同时作为电力 consumer (按传输计费的电费来源)。
 * 电网注册随网络重算推进 (断电/缺网 -> 物流停摆)。
 */
class CargoHubBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
) : CargoBlockBehavior(block, nodeType, linkDistance) {
    override fun onCargoTick(key: CargoNodeKey) {}
}

/** 物流连接桥: 扩展连接距离 (与基础电力连接器同构)。 */
class CargoBridgeBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
) : CargoBlockBehavior(block, nodeType, linkDistance) {
    override fun onCargoTick(key: CargoNodeKey) {}
}

// ------------------------------------------------------------------ //
// 物流储存单元 (54 槽, 四变体)

/**
 * 物流储存单元库存钩子: 包装 Bukkit 库存, 实现变体语义。
 *
 *  - 分层 (layered): 前 27 槽只进, 后 27 槽只出
 *  - 限制 (limited): 同类物品已有槽满后不再开新槽 (每类只占现有槽)
 *  - 堆叠 (stacking): 每 ChoTen tick 合并同类堆 (向前合并, 余数不摊)
 */
class CargoUnitStorage(
    private val inventoryOf: () -> Inventory?,
    private val variant: CargoUnitVariant,
) : CargoStorage {

    override val id: String get() = "unit:${variant.key}"

    override fun isOnline(): Boolean = inventoryOf() != null

    private fun inputSlots(): IntRange = if (variant.layered) 0..26 else 0..53
    private fun outputSlots(): IntRange = if (variant.layered) 27..53 else 0..53

    override fun insert(key: String, amount: Int): Int {
        val inv = inventoryOf() ?: return 0
        if (amount <= 0) return 0
        val sample = CargoTransfer.buildItem(key, 1) ?: return 0
        val maxStack = sample.maxStackSize
        var remaining = amount
        // 同类堆叠优先
        for (i in inputSlots()) {
            if (remaining <= 0) break
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (CargoTransfer.itemKeyOf(cur) != key) continue
            // 只与"完全同款"的堆合并 (同 VanillaContainerStorage.insert):
            // 否则按 key 重建的裸物品会被并进带 meta 的堆, 玩家资产静默降级
            if (cur.itemMeta != null && !cur.isSimilar(sample)) continue
            val room = maxStack - cur.amount
            if (room <= 0) continue
            val put = minOf(room, remaining)
            cur.amount += put
            remaining -= put
        }
        // 空槽新建 (限制变体: 同类已有槽满后不再开新槽)
        if (!(variant.limited && hasAnyOf(inv, key))) {
            for (i in inputSlots()) {
                if (remaining <= 0) break
                val cur = inv.getItem(i)
                if (cur != null && !cur.type.isAir) continue
                val put = minOf(maxStack, remaining)
                inv.setItem(i, CargoTransfer.buildItem(key, put))
                remaining -= put
            }
        }
        return amount - remaining
    }

    private fun hasAnyOf(inv: Inventory, key: String): Boolean {
        for (i in inputSlots()) {
            val cur = inv.getItem(i) ?: continue
            if (!cur.type.isAir && CargoTransfer.itemKeyOf(cur) == key) return true
        }
        return false
    }

    override fun extract(filter: String?, amount: Int): Pair<String, Int>? {
        val inv = inventoryOf() ?: return null
        for (i in outputSlots()) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            val key = CargoTransfer.itemKeyOf(cur) ?: continue
            if (filter != null && key != filter) continue
            if (!CargoTransfer.isPlainStack(cur)) continue
            val take = minOf(cur.amount, amount)
            if (take <= 0) continue
            cur.amount -= take
            if (cur.amount <= 0) inv.setItem(i, null)
            return key to take
        }
        return null
    }

    override fun transportable(key: String): Boolean {
        val inv = inventoryOf() ?: return false
        for (i in outputSlots()) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (CargoTransfer.itemKeyOf(cur) == key && CargoTransfer.isPlainStack(cur)) return true
        }
        return false
    }

    /**
     * 退回物品 (CargoTransfer 回退用)。
     *
     * 分层变体的输入区 (0..26) 与输出区 (27..53) 是分离的, 正常 insert 只写输入区;
     * 若"取出后回退"仍写输入区, 输入区满时物品会永久丢失。这里重写为:
     * 优先按正常 insert 语义写入输入区, 剩余部分再尝试写回**输出区**
     * (退回的物品本就来自输出区, 放回去是安全的)。
     */
    override fun refundInsert(key: String, amount: Int): Int {
        if (amount <= 0) return 0
        val accepted = insert(key, amount)
        var remaining = amount - accepted
        if (remaining <= 0 || !variant.layered) return accepted
        val inv = inventoryOf() ?: return accepted
        val sample = CargoTransfer.buildItem(key, 1) ?: return accepted
        val maxStack = sample.maxStackSize
        for (i in outputSlots()) {
            if (remaining <= 0) break
            val cur = inv.getItem(i)
            if (cur == null || cur.type.isAir) {
                val put = minOf(maxStack, remaining)
                inv.setItem(i, CargoTransfer.buildItem(key, put))
                remaining -= put
                continue
            }
            if (CargoTransfer.itemKeyOf(cur) != key || !cur.isSimilar(sample)) continue
            val room = maxStack - cur.amount
            if (room <= 0) continue
            val put = minOf(room, remaining)
            cur.amount += put
            remaining -= put
        }
        return amount - remaining
    }

    override fun countOf(key: String): Int {
        val inv = inventoryOf() ?: return 0
        var total = 0
        for (i in 0 until inv.size) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (CargoTransfer.itemKeyOf(cur) == key) total += cur.amount
        }
        return total
    }

    override fun snapshot(): Map<String, Int> {
        val inv = inventoryOf() ?: return emptyMap()
        val totals = HashMap<String, Int>()
        // 与 extract 同口径: 只统计输出区里可搬运的普通物品, 否则终端显示的数量取不出来
        for (i in outputSlots()) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (!CargoTransfer.isPlainStack(cur)) continue
            val key = CargoTransfer.itemKeyOf(cur) ?: continue
            totals[key] = (totals[key] ?: 0) + cur.amount
        }
        return totals
    }

    /** 堆叠变体: 每 ChoTen tick 合并同类堆 (向前合并, 余数不摊)。 */
    fun compact() {
        if (!variant.stacking) return
        val inv = inventoryOf() ?: return
        val size = inv.size
        for (i in 0 until size) {
            val a = inv.getItem(i) ?: continue
            if (a.type.isAir) continue
            val keyA = CargoTransfer.itemKeyOf(a) ?: continue
            for (j in i + 1 until size) {
                val b = inv.getItem(j) ?: continue
                if (b.type.isAir) continue
                if (CargoTransfer.itemKeyOf(b) != keyA) continue
                // key 相同不代表同款 (meta 可能不同): 只合并完全一致的堆
                if (!a.isSimilar(b)) continue
                val room = a.maxStackSize - a.amount
                if (room <= 0) break
                val moved = minOf(room, b.amount)
                a.amount += moved
                b.amount -= moved
                if (b.amount <= 0) inv.setItem(j, null) else break
            }
        }
    }

    // --- 持久化 (控制器经行为委托; 数据在 chotenfun_cargo root 下) ---

    fun save(root: CompoundTag) {
        val inv = inventoryOf() ?: return
        val list = ListTag()
        for (i in 0 until inv.size) {
            val stack = inv.getItem(i) ?: continue
            if (stack.type.isAir || stack.amount <= 0) continue
            val tag = CompoundTag()
            tag.putInt("slot", i)
            tag.putString("id", CargoTransfer.itemKeyOf(stack) ?: "material:" + stack.type.name.lowercase())
            tag.putInt("count", stack.amount)
            // 完整 meta (附魔/名称/耐久/ChoTen NBT): Paper 字节, 回退 key+count
            if (stack.hasItemMeta()) {
                runCatching { stack.serializeAsBytes() }.getOrNull()?.let { bytes ->
                    tag.putByteArray("paper", bytes)
                }
            }
            list.addTag(list.size, tag)
        }
        root.put("items", list)
    }

    fun load(root: CompoundTag) {
        val inv = inventoryOf() ?: return
        val items = root.getList("items") ?: return
        for (i in 0 until items.size) {
            val tag = items.get(i) as? CompoundTag ?: continue
            val index = tag.getInt("slot", -1)
            val id = tag.getString("id", "")
            val count = tag.getInt("count", 0)
            if (index < 0 || index >= inv.size || id.isEmpty() || count <= 0) continue
            // 优先 Paper 字节 (完整 meta), 失败/缺失回退 key+count
            val bytes = tag.getByteArray("paper")
            val fromBytes = if (bytes.isNotEmpty()) {
                runCatching { ItemStack.deserializeBytes(bytes) }.getOrNull()
            } else null
            val resolved = fromBytes ?: CargoTransfer.buildItem(id, count) ?: continue
            if (fromBytes == null) resolved.amount = count.coerceIn(1, resolved.maxStackSize)
            inv.setItem(index, resolved)
        }
    }
}

/**
 * 物流储存单元行为: 54 槽 Bukkit 库存 (每方块位置一个) + 堆叠变体节拍。
 * 库存在 [createStorage] 创建 (onLoad 主线程), [onNodeUnloaded] 注销。
 *
 * 继承 [CargoInteractiveBehavior] 而不是 [CargoBlockBehavior]: 若无右键交互,
 * 54 槽库存**没有任何入口** (库存在行为内部私有, 终端菜单只做网络检索),
 * 玩家既放不进也取不出物品 —— 储存单元等于完全不可用。
 */
class CargoUnitBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    private val variant: CargoUnitVariant,
) : CargoInteractiveBehavior(block, nodeType, linkDistance, variant) {

    /** 每方块位置 -> 库存 (onLoad 建, onUnload 清)。 */
    private val inventories = ConcurrentHashMap<CargoNodeKey, Inventory>()

    /**
     * 右键打开储存单元库存。
     *
     * 打开的是**行为持有的真实库存** (与物流端点用的是同一个对象),
     * 因此玩家放取的物品立刻对传输可见, 不需要额外的回写通道。
     */
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        val inv = inventories[key] ?: run {
            player.sendMessage("§c[物流] 储存单元尚未载入 (区块未激活)")
            return InteractionResult.SUCCESS_AND_CANCEL
        }
        // UI 打开必须在主线程; CE 回调通常已在主线程, 这里保守 submit
        taboolib.common.platform.function.submit {
            runCatching { player.openInventory(inv) }
                .onFailure {
                    taboolib.common.platform.function.warning("[ChoTenFuns] Failed to open cargo unit: ${it.message}")
                }
        }
        return InteractionResult.SUCCESS_AND_CANCEL
    }

    override fun onCargoTick(key: CargoNodeKey) {
        val inv = inventories[key] ?: return
        // 分层变体: 输入区 (0..26) -> 输出区 (27..53) 的搬运。
        // 没有这一步, 存入输入区的物品永远取不出来 (输出区恒空 -> 死锁)。
        if (variant.layered) {
            promoteLayered(inv)
            return
        }
        // 堆叠变体: 每 ChoTen tick 合并同类堆
        if (variant.stacking) compactInventory(inv)
    }

    /** 分层单元: 把输入区最前面的物品挪进输出区空位/同类堆。 */
    private fun promoteLayered(inv: Inventory) {
        for (i in 0..26) {
            val src = inv.getItem(i) ?: continue
            if (src.type.isAir) continue
            val sample = CargoTransfer.buildItem(CargoTransfer.itemKeyOf(src) ?: continue, 1) ?: continue
            if (src.itemMeta != null && !src.isSimilar(sample)) continue
            val maxStack = sample.maxStackSize
            var amount = src.amount
            // 先并入输出区同类堆
            for (j in 27..53) {
                if (amount <= 0) break
                val dst = inv.getItem(j) ?: continue
                if (dst.type.isAir || !dst.isSimilar(src)) continue
                val room = maxStack - dst.amount
                if (room <= 0) continue
                val moved = minOf(room, amount)
                dst.amount += moved
                amount -= moved
            }
            // 余下放入输出区空槽
            for (j in 27..53) {
                if (amount <= 0) break
                val dst = inv.getItem(j)
                if (dst != null && !dst.type.isAir) continue
                val put = minOf(maxStack, amount)
                inv.setItem(j, CargoTransfer.buildItem(CargoTransfer.itemKeyOf(src)!!, put))
                amount -= put
            }
            if (amount <= 0) inv.setItem(i, null) else src.amount = amount
        }
    }

    private fun compactInventory(inv: Inventory) {
        val size = inv.size
        for (i in 0 until size) {
            val a = inv.getItem(i) ?: continue
            if (a.type.isAir) continue
            val keyA = CargoTransfer.itemKeyOf(a) ?: continue
            for (j in i + 1 until size) {
                val b = inv.getItem(j) ?: continue
                if (b.type.isAir) continue
                if (CargoTransfer.itemKeyOf(b) != keyA) continue
                // key 相同不代表同款 (meta 可能不同): 只合并完全一致的堆
                if (!a.isSimilar(b)) continue
                val room = a.maxStackSize - a.amount
                if (room <= 0) break
                val moved = minOf(room, b.amount)
                a.amount += moved
                b.amount -= moved
                if (b.amount <= 0) inv.setItem(j, null) else break
            }
        }
    }

    override fun createStorage(key: CargoNodeKey): CargoStorage {
        val inv = Bukkit.createInventory(null, 54, " ")
        inventories[key] = inv
        return CargoUnitStorage({ inventories[key] }, variant)
    }

    /** 每位置上次请求保存时的内容签名 (见 [needsSave])。 */
    private val savedSignature = ConcurrentHashMap<CargoNodeKey, Int>()

    override fun needsSave(key: CargoNodeKey): Boolean {
        val inv = inventories[key] ?: return false
        var sig = 1
        for (item in inv.contents) sig = 31 * sig + (item?.hashCode() ?: 0)
        val prev = savedSignature.put(key, sig)
        return prev != sig
    }

    override fun onNodeRemoved(key: CargoNodeKey) {
        val inv = inventories[key] ?: return
        // 先关闭查看者, 防止玩家在已移除的库存上继续存取 (复制/丢失)
        closeViewers(inv)
        val world = runCatching { Bukkit.getWorld(java.util.UUID.fromString(key.worldId)) }.getOrNull() ?: return
        val loc = org.bukkit.Location(world, key.x + 0.5, key.y + 0.5, key.z + 0.5)
        for (item in inv.contents) {
            if (item == null || item.type.isAir) continue
            world.dropItemNaturally(loc, item)
        }
        inv.clear()
    }

    override fun onNodeUnloaded(key: CargoNodeKey) {
        // 区块卸载: 旧界面不关的话, 重载后会出现两份库存 (旧视图可取 -> 复制)
        inventories.remove(key)?.let { closeViewers(it) }
        savedSignature.remove(key)
    }

    private fun closeViewers(inv: Inventory) {
        for (viewer in inv.viewers.toList()) runCatching { viewer.closeInventory() }
    }

    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        // 与 createStorage 同一查找模式 ({ inventories[key] }): 库存缺失时 save 内部自返回
        CargoUnitStorage({ inventories[key] }, variant).save(root)
    }

    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        // onLoad 时序: createStorage 已建档, 直接恢复物品
        // 与 createStorage 同一查找模式 ({ inventories[key] }): 库存缺失时 load 内部自返回
        CargoUnitStorage({ inventories[key] }, variant).load(root)
    }
}

// ------------------------------------------------------------------ //
// 物流注入器: 接入原版容器 (相邻方块库存)

/**
 * 物流注入器: 包装相邻原版容器 (箱子/木桶等) 为物流端点。
 * 存取直接透传到容器库存; 容器未加载/被毁时端点离线。
 */
class CargoInjectorBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
) : CargoBlockBehavior(block, nodeType, linkDistance) {

    override fun onCargoTick(key: CargoNodeKey) {}

    override fun createStorage(key: CargoNodeKey): CargoStorage = CargoInjectorStorage(key)

    companion object {
        val FACES = arrayOf(
            intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0),
            intArrayOf(0, 1, 0), intArrayOf(0, -1, 0),
            intArrayOf(0, 0, 1), intArrayOf(0, 0, -1),
        )
    }
}

/** 注入器库存钩子: 透传到相邻原版容器。 */
class CargoInjectorStorage(private val injectorKey: CargoNodeKey) : CargoStorage {

    override val id: String get() = "injector@$injectorKey"

    private fun attached(): Inventory? {
        val world = runCatching { Bukkit.getWorld(java.util.UUID.fromString(injectorKey.worldId)) }.getOrNull() ?: return null
        for (dir in CargoInjectorBehavior.FACES) {
            val bx = injectorKey.x + dir[0]
            val bz = injectorKey.z + dir[2]
            // 未加载区块: getBlockAt 会同步加载区块, 视为无容器跳过
            if (!world.isChunkLoaded(bx shr 4, bz shr 4)) continue
            val block = world.getBlockAt(bx, injectorKey.y + dir[1], bz)
            if (block.type.isAir) continue
            val holder = runCatching { block.state as? org.bukkit.inventory.InventoryHolder }.getOrNull() ?: continue
            if (holder is org.bukkit.entity.Player) continue
            val inv = holder.inventory ?: continue
            if (inv.size > 0) return inv
        }
        return null
    }

    override fun isOnline(): Boolean = attached() != null

    override fun backingInventory(): Inventory? = attached()

    override fun insert(key: String, amount: Int): Int {
        val inv = attached() ?: return 0
        val slots = ContainerSlots.insertSlots(inv, key) ?: return 0
        val sample = CargoTransfer.buildItem(key, 1) ?: return 0
        val maxStack = sample.maxStackSize
        var remaining = amount
        for (i in slots) {
            if (remaining <= 0) break
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (CargoTransfer.itemKeyOf(cur) != key) continue
            // 只与"完全同款"的堆合并 (与 CargoUnitStorage.insert / VanillaContainerStorage.insert
            // 同一守卫)。缺少这一句时, 按 key 重建的裸物品会被并进带附魔/改名/损伤的堆,
            // 堆数量被人为放大, 之后整堆按 key 重建搬运 -> 玩家资产静默降级成裸物品。
            if (cur.itemMeta != null && !cur.isSimilar(sample)) continue
            val room = maxStack - cur.amount
            if (room <= 0) continue
            val put = minOf(room, remaining)
            cur.amount += put
            remaining -= put
        }
        for (i in slots) {
            if (remaining <= 0) break
            val cur = inv.getItem(i)
            if (cur != null && !cur.type.isAir) continue
            val put = minOf(maxStack, remaining)
            inv.setItem(i, CargoTransfer.buildItem(key, put))
            remaining -= put
        }
        return amount - remaining
    }

    /**
     * 该 key 能否被本注入器安全搬运。
     *
     * 注入器按 key 重建物品, 带自定义 meta 的物品会被降级成裸物品。默认契约
     * ([CargoStorage.transportable]) 恒为 true, 会把无法安全搬运的物品也对外宣称可搬运,
     * 因此这里必须显式判定: 该 key 必须能被 [CargoTransfer.buildItem] 无损重建。
     */
    override fun transportable(key: String): Boolean =
        CargoTransfer.buildItem(key, 1)?.let { CargoTransfer.isPlainStack(it) } ?: false

    override fun extract(filter: String?, amount: Int): Pair<String, Int>? {
        val inv = attached() ?: return null
        for (i in ContainerSlots.extractSlots(inv)) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            val key = CargoTransfer.itemKeyOf(cur) ?: continue
            if (filter != null && key != filter) continue
            if (!CargoTransfer.isPlainStack(cur)) continue
            val take = minOf(cur.amount, amount)
            if (take <= 0) continue
            cur.amount -= take
            if (cur.amount <= 0) inv.setItem(i, null)
            return key to take
        }
        return null
    }

    override fun countOf(key: String): Int {
        val inv = attached() ?: return 0
        var total = 0
        for (i in 0 until inv.size) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (CargoTransfer.itemKeyOf(cur) == key) total += cur.amount
        }
        return total
    }

    override fun snapshot(): Map<String, Int> {
        val inv = attached() ?: return emptyMap()
        val totals = HashMap<String, Int>()
        // 与 extract 同口径 (可取槽位 + 普通物品)
        for (i in ContainerSlots.extractSlots(inv)) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (!CargoTransfer.isPlainStack(cur)) continue
            val key = CargoTransfer.itemKeyOf(cur) ?: continue
            totals[key] = (totals[key] ?: 0) + cur.amount
        }
        return totals
    }
}

/**
 * 物流终端 (ACCESS 节点): 右键打开检索/存取 GUI ([CargoTerminalMenu])。
 * 无自身节拍逻辑; 只提供网络访问入口。
 */
class CargoTerminalBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoInteractiveBehavior(block, nodeType, linkDistance) {

    override fun onCargoTick(key: CargoNodeKey) {}

    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        val network = CargoNetworkManager.network(key)
        if (network == null || !network.isUsable) {
            player.sendMessage("§c[物流终端] 所在网络不可用 (${network?.reason ?: "未入网"})")
            return InteractionResult.SUCCESS_AND_CANCEL
        }
        // UI 打开必须主线程; CE 回调在主线程, 保守 submit
        taboolib.common.platform.function.submit {
            runCatching { CargoTerminalMenu.open(player, key) }
                .onFailure { taboolib.common.platform.function.warning("[ChoTenFuns] Failed to open cargo terminal: ${it.message}") }
        }
        return InteractionResult.SUCCESS_AND_CANCEL
    }
}
