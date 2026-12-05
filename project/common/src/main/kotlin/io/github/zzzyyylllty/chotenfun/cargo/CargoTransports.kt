package io.github.zzzyyylllty.chotenfun.cargo

import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.entity.player.InteractionResult
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.core.world.context.UseOnContext
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import org.bukkit.entity.Player
import java.util.concurrent.ConcurrentHashMap

/**
 * 传输器公共参数 (从 CE ConfigSection 解析; 高级版全部可调, 基础版硬编码默认)。
 *
 * @param rate 每 ChoTen tick 传输件数 (默认 64)
 * @param filter 模板物品 key (null = 放行全部)
 * @param range 有效范围 (单格 1 / 对点 8)
 * @param facing 朝向 (north/south/east/west/up/down)
 */
data class TransportConfig(
    val rate: Int = 64,
    val filter: String? = null,
    val range: Int = 1,
    val facing: String? = null,
) {
    companion object {
        fun of(section: ConfigSection?, defaults: TransportConfig = TransportConfig()): TransportConfig {
            if (section == null) return defaults
            return TransportConfig(
                rate = section.getInt("rate", defaults.rate).coerceAtLeast(1),
                filter = section.getString("filter", "")?.takeIf { it.isNotBlank() },
                range = section.getInt("range", defaults.range).coerceAtLeast(0),
                facing = section.getString("facing", "")?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * 传输器寻仓: 从物流网络里选目标端点。
 *
 * 规则 (plan/自动化与物流.md):
 *  - 对点/单格: 直连目标 = 面朝方向相邻容器 (不经物流网络);
 *  - 网状: 端点必须同物流网络;
 *  - 链式: 沿朝向连续容器链。
 */
object CargoRouting {

    /** 面朝方向向量 (facing 字符串 -> xyz)。 */
    fun dirOf(facing: String?): IntArray = when (facing?.lowercase()) {
        "north" -> intArrayOf(0, 0, -1)
        "south" -> intArrayOf(0, 0, 1)
        "west" -> intArrayOf(-1, 0, 0)
        "east" -> intArrayOf(1, 0, 0)
        "up" -> intArrayOf(0, 1, 0)
        "down" -> intArrayOf(0, -1, 0)
        else -> intArrayOf(0, 0, -1) // 默认北
    }

    /** 沿方向 [steps] 格的位置键。 */
    fun offset(key: CargoNodeKey, dir: IntArray, steps: Int): CargoNodeKey =
        CargoNodeKey(key.worldId, key.x + dir[0] * steps, key.y + dir[1] * steps, key.z + dir[2] * steps)
}

/**
 * 原版容器的槽位语义 (模拟漏斗规则的最小子集)。
 *
 * 直接遍历 `0 until inv.size` 会把物品塞进熔炉燃料/产物槽、酿造台燃料槽等,
 * 熔炉产物槽被占后整台卡死; 抽取也会抽走熔炉的待烧原料/燃料。
 */
internal object ContainerSlots {
    /** 允许写入的槽位。 */
    fun insertSlots(inv: org.bukkit.inventory.Inventory, key: String): List<Int>? = when (inv) {
        // 熔炉/烟熏炉/高炉: 只写原料槽 (0)
        is org.bukkit.inventory.FurnaceInventory -> listOf(0)
        // 酿造台: 药水/玻璃瓶只进药水槽 0..2, 烈焰粉进燃料槽 4, 其余进材料槽 3
        // (早前 0..3 一视同仁, 任意物品会被塞进药水槽, 酿造台卡死)
        is org.bukkit.inventory.BrewerInventory -> when (CargoTransfer.buildItem(key, 1)?.type) {
            null -> null
            org.bukkit.Material.POTION, org.bukkit.Material.SPLASH_POTION,
            org.bukkit.Material.LINGERING_POTION, org.bukkit.Material.GLASS_BOTTLE -> listOf(0, 1, 2)
            org.bukkit.Material.BLAZE_POWDER -> listOf(4, 3)
            else -> listOf(3)
        }
        else -> {
            val holder = inv.holder
            when {
                // 潜影盒不能装潜影盒 (原版规则)
                holder is org.bukkit.block.ShulkerBox && CargoTransfer.buildItem(key, 1)?.type?.name?.endsWith("SHULKER_BOX") == true -> null
                // 合成器: 被禁用的槽位不可写入 (原版漏斗同规则)
                holder is org.bukkit.block.Crafter ->
                    (0 until inv.size).filter { !runCatching { holder.isSlotDisabled(it) }.getOrDefault(false) }
                else -> (0 until inv.size).toList()
            }
        }
    }

    /**
     * 两个库存是否为同一个容器。
     *
     * 每次 `block.state.inventory` 都返回新的包装对象 (大箱子更是每次新建合并库存),
     * `===` 永远为假; 这里按 equals + 容器位置判同, 用于跳过"取出再塞回原处"的自环。
     */
    fun sameContainer(a: org.bukkit.inventory.Inventory?, b: org.bukkit.inventory.Inventory?): Boolean {
        if (a == null || b == null) return false
        if (a === b || a == b) return true
        val la = runCatching { a.location }.getOrNull() ?: return false
        val lb = runCatching { b.location }.getOrNull() ?: return false
        return la.world == lb.world && la.blockX == lb.blockX && la.blockY == lb.blockY && la.blockZ == lb.blockZ
    }

    /** 允许抽取的槽位。 */
    fun extractSlots(inv: org.bukkit.inventory.Inventory): IntRange = when (inv) {
        // 熔炉: 只取产物槽 (2)
        is org.bukkit.inventory.FurnaceInventory -> 2..2
        // 酿造台: 只取药水槽
        is org.bukkit.inventory.BrewerInventory -> 0..2
        else -> 0 until inv.size
    }
}

/**
 * 原版容器临时端点 (传输器直连不经过物流网络时使用)。
 * 无状态; 每次存取按位置解析容器, 区块卸载自动离线。
 */
class VanillaContainerStorage(private val key: CargoNodeKey) : CargoStorage {

    override val id: String get() = "vanilla@$key"

    private fun attached(): org.bukkit.inventory.Inventory? {
        val world = runCatching { java.util.UUID.fromString(key.worldId) }.getOrNull()
            ?.let { org.bukkit.Bukkit.getWorld(it) } ?: return null
        // 未加载区块: getBlockAt 会同步加载区块 (每 tick 对任意目标触发 = 卡服),
        // 视为离线跳过 (坐标/无线等远程目标解析都走这里)
        if (!world.isChunkLoaded(key.x shr 4, key.z shr 4)) return null
        val block = world.getBlockAt(key.x, key.y, key.z)
        if (block.type.isAir) return null
        val holder = runCatching { block.state as? org.bukkit.inventory.InventoryHolder }.getOrNull() ?: return null
        if (holder is org.bukkit.entity.Player) return null
        val inv = holder.inventory ?: return null
        return if (inv.size > 0) inv else null
    }

    override fun isOnline(): Boolean = attached() != null

    override fun backingInventory(): org.bukkit.inventory.Inventory? = attached()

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
            // 只与"完全同款"的堆合并, 避免把附魔/改名/损伤不同的物品堆在一起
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

    override fun extract(filter: String?, amount: Int): Pair<String, Int>? {
        val inv = attached() ?: return null
        for (i in ContainerSlots.extractSlots(inv)) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            val key = CargoTransfer.itemKeyOf(cur) ?: continue
            if (filter != null && key != filter) continue
            // 带自定义 meta 的物品不参与"按 key 重建"的搬运, 原地保留
            if (!CargoTransfer.isPlainStack(cur)) continue
            val take = minOf(cur.amount, amount)
            if (take <= 0) continue
            cur.amount -= take
            if (cur.amount <= 0) inv.setItem(i, null)
            return key to take
        }
        return null
    }

    override fun refundInsert(key: String, amount: Int): Int {
        val inv = attached() ?: return 0
        val port = CargoPort(inv, ContainerSlots.extractSlots(inv).toList(), { emptyList() })
        return CargoBufferStorage("refund", port).refundInsert(key, amount)
    }

    override fun transportable(key: String): Boolean {
        val inv = attached() ?: return false
        for (i in ContainerSlots.extractSlots(inv)) {
            val cur = inv.getItem(i) ?: continue
            if (cur.type.isAir) continue
            if (CargoTransfer.itemKeyOf(cur) == key && CargoTransfer.isPlainStack(cur)) return true
        }
        return false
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

    companion object {
        fun at(key: CargoNodeKey): VanillaContainerStorage? {
            val storage = VanillaContainerStorage(key)
            return if (storage.isOnline()) storage else null
        }
    }
}

private val pointOptions = listOf("source-search" to "输入检索", "target-search" to "输出检索").map { (id, label) ->
    CargoOption(id, label, listOf("range", "adjacent", "inherit"))
}

open class PointTransportBehavior(block: BlockDefinition, type: CargoNodeType, distance: Int,
                                  section: ConfigSection?, private val range: Int, advanced: Boolean = false) :
    ConfigurableTransport(block, type, distance, section, advanced) {
    override val options get() = pointOptions
    private val price = (section?.getLong("energy-per-item", 1L) ?: 1L).coerceAtLeast(0L)

    private fun search(key: CargoNodeKey, input: Boolean): CargoPort? {
        val mode = value(key, if (input) "source-search" else "target-search")
        var dir = face(key).let { if (input) it.oppositeFace else it }
        val span = if (mode == "adjacent") 1 else range
        var left = span
        var pos = key
        val visited = hashSetOf(key)
        while (left-- > 0) {
            pos = pos.next(dir)
            if (!visited.add(pos)) return null
            val block = pos.block() ?: return null
            CargoPort.at(pos)?.let { return it }
            if (mode != "adjacent" && block.type == org.bukkit.Material.END_ROD) {
                left = span
                if (mode == "inherit") {
                    val heading = (block.blockData as? org.bukkit.block.data.Directional)?.facing ?: return null
                    dir = if (input) heading.oppositeFace else heading
                }
            }
        }
        return null
    }
    override fun onCargoTick(key: CargoNodeKey) {
        val source = search(key, true)
        if (source == null) {
            CargoRuntimeStatus.reason(key, "朝向 ${face(key).name.lowercase()}，反向 $range 格内未找到来源库存")
            return
        }
        val target = search(key, false)
        if (target == null) {
            CargoRuntimeStatus.reason(key, "朝向 ${face(key).name.lowercase()}，正向 $range 格内未找到目标库存")
            return
        }
        move(key, source, target, budget(key), price)
    }
}

class MeshTransportBehavior(block: BlockDefinition, type: CargoNodeType, distance: Int,
                            section: ConfigSection?, advanced: Boolean = false) :
    ConfigurableTransport(block, type, distance, section, advanced, 18) {
    companion object {
        val FACES = directions
        private val meshOptions = directions.map { CargoOption(it, "方向 " + it, listOf("none","input","output")) } +
            CargoOption("search", "检索", listOf("adjacent","remote"))
    }
    override val options get() = meshOptions
    private val price = (section?.getLong("energy-per-item", 1L) ?: 1L).coerceAtLeast(0L)
    fun setFaceRole(key: CargoNodeKey, face: String, role: String) =
        face.lowercase() in FACES && setOption(key, face.lowercase(), role.lowercase())
    fun faceRolesOf(key: CargoNodeKey) = FACES.associateWith { value(key, it) }.filterValues { it != "none" }
    override fun onNodeLoaded(key: CargoNodeKey) { CargoBlockBehaviorRegistry.registerMesh(key, this) }
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        super.loadExtra(root,key)
        root.getCompound("face-roles")?.let { sub ->
            for (f in FACES) sub.getString(f, "").takeIf { it.isNotEmpty() }?.let { setFaceRole(key, f, it) }
        }
    }
    private fun neighbor(key: CargoNodeKey, side: String): CargoPort? {
        val dir = org.bukkit.block.BlockFace.valueOf(side.uppercase())
        var pos = key.next(dir)
        var gaps = if (value(key,"search") == "remote") 7 else 0
        while (true) {
            val b = pos.block() ?: return null
            if (value(key,"search") == "remote" && CargoBlockBehaviorRegistry.behaviorAt(pos)?.configurationType == configurationType) {
                pos = pos.next(dir)
                continue
            }
            CargoPort.at(pos)?.let { return it }
            val chain = b.type.name == "CHAIN" || b.type.name.endsWith("_CHAIN")
            if (!chain && (!b.type.isAir || gaps-- <= 0)) return null
            pos = pos.next(dir)
        }
    }
    override fun onCargoTick(key: CargoNodeKey) {
        val roles = faceRolesOf(key)
        if (roles.isEmpty()) {
            CargoRuntimeStatus.reason(key, "六方向均为 none，请右键配置输入/输出方向")
            return
        }
        val net = CargoNetworkManager.network(key)?.takeIf { it.isUsable }
        if (net == null) {
            CargoRuntimeStatus.reason(key, "物流网不可用或尚未入网")
            return
        }
        val inv = buffer(key) ?: return
        val incoming = CargoPort(inv, (0..8).toList(), { (0..8).toList() })
        val outgoing = CargoPort(inv, (9..17).toList(), { (9..17).toList() })
        val inputs = roles.filterValues { it == "input" }.keys.mapNotNull { neighbor(key,it) }
        val outputs = roles.filterValues { it == "output" }.keys.mapNotNull { neighbor(key,it) }
        fun distribute(peers: List<CargoPort>, collecting: Boolean) {
            var left = budget(key)
            for (peer in peers) {
                if (left <= 0) break
                val n = if (collecting) move(key, peer, incoming, left, price) else move(key, outgoing, peer, left, price)
                if (shared(key)) left -= n
            }
        }
        val stores = if (roles.values.toSet().size == 1) net.nodes().filter {
            it.key != key && it.storage != null && CargoBlockBehaviorRegistry.behaviorAt(it.key) !is ConfigurableTransport
        }.mapNotNull { CargoPort.at(it.key) }.filter { store ->
            (inputs + outputs).none { ContainerSlots.sameContainer(store.inv, it.inv) }
        } else emptyList()
        distribute(if ("output" in roles.values) outputs else stores, false)
        // Each input slot feeds only its matching output slot. Nine full stacks cost one CT.
        for (i in 0..8) {
            val stack = inv.getItem(i) ?: continue
            val dest = inv.getItem(i + 9)
            if (dest != null && !dest.isSimilar(stack)) continue
            val n = minOf(stack.amount, stack.maxStackSize - (dest?.amount ?: 0))
            if (n <= 0) continue
            inv.setItem(i + 9, stack.clone().also { it.amount = (dest?.amount ?: 0) + n })
            inv.setItem(i, if (n == stack.amount) null else stack.also { it.amount -= n })
        }
        distribute(if ("input" in roles.values) inputs else stores, true)
    }
}

class ChainTransportBehavior(block: BlockDefinition, type: CargoNodeType, distance: Int,
                             section: ConfigSection?, advanced: Boolean = false) :
    ConfigurableTransport(block, type, distance, section, advanced, 9) {
    override val options = listOf(
        CargoOption("search","链检索",listOf("interrupt","penetrate","zero")),
        CargoOption("chain-order","链顺序",listOf("forward","reverse","random")),
        CargoOption("cycle","首尾循环",listOf("off","on")),
        CargoOption("self","自身插队",listOf("none","start","end"))
    )
    private val price = (section?.getLong("energy-per-item",1L) ?: 1L).coerceAtLeast(0L)
    override fun onCargoTick(key: CargoNodeKey) {
        val dir = face(key)
        val mode = value(key,"search")
        val ports = ArrayList<CargoPort>()
        var pos = key
        var steps = 0
        while (mode != "zero" || steps < 2) {
            pos = pos.next(dir)
            steps++
            val peer = CargoBlockBehaviorRegistry.behaviorAt(pos)
            val same = peer?.configurationType == configurationType
            if (same && mode == "penetrate") continue
            ports += CargoPort.at(pos) ?: break
            if (same && mode == "interrupt") break
        }
        val self = value(key,"self")
        if (self != "none") CargoPort.at(key)?.let { ports.add(if (self == "start") 0 else ports.size,it) }
        when (value(key,"chain-order")) {
            "reverse" -> ports.reverse()
            "random" -> ports.shuffle()
        }
        if (ports.size < 2) {
            CargoRuntimeStatus.reason(key, "朝向 ${dir.name.lowercase()}仅找到 ${ports.size} 个库存，链式至少需要两个")
            return
        }
        if (value(key,"cycle") == "on") ports.add(ports.first())
        var left = budget(key)
        for (i in ports.size - 2 downTo 0) {
            if (left <= 0) break
            val n = move(key,ports[i],ports[i+1],left,price)
            if (shared(key)) left -= n
        }
    }
}

class CoordinateTransportBehavior(block: BlockDefinition, type: CargoNodeType, distance: Int,
                                  section: ConfigSection?, advanced: Boolean = false) :
    ConfigurableTransport(block, type, distance, section, advanced) {
    private val targets = ConcurrentHashMap<CargoNodeKey, CargoNodeKey>()
    private val owners = ConcurrentHashMap<CargoNodeKey, java.util.UUID>()
    private val price = (section?.getLong("energy-per-item",2L) ?: 2L).coerceAtLeast(0L)
    override fun onCargoTick(key: CargoNodeKey) {
        val target = targets[key] ?: return
        val targetBlock = target.block() ?: return
        val owner = owners[key] ?: return
        if (org.bukkit.Bukkit.getPlayer(owner) != null && !recorderPermission(owner, targetBlock)) return
        val src = CargoPort.at(key.next(face(key).oppositeFace)) ?: return
        val dst = CargoPort.at(target) ?: return
        move(key, src, dst, budget(key), price)
    }
    fun setTarget(key: CargoNodeKey, target: CargoNodeKey, owner: java.util.UUID) {
        val block = target.block() ?: return
        if (!recorderPermission(owner, block)) return
        targets[key] = target
        owners[key] = owner
        markChanged(key)
    }
    fun targetOf(key: CargoNodeKey) = targets[key]
    override fun onNodeUnloaded(key: CargoNodeKey) {
        super.onNodeUnloaded(key)
        targets.remove(key)
        owners.remove(key)
    }
    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        super.saveExtra(root,key)
        targets[key]?.let {
            root.putString("target-world",it.worldId)
            root.putInt("target-x",it.x)
            root.putInt("target-y",it.y)
            root.putInt("target-z",it.z)
        }
        owners[key]?.let { root.putString("target-owner",it.toString()) }
    }
    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        super.loadExtra(root,key)
        val world = root.getString("target-world","")
        if (world.isNotBlank()) targets[key] = CargoNodeKey(world, root.getInt("target-x",0),root.getInt("target-y",0),root.getInt("target-z",0))
        runCatching { java.util.UUID.fromString(root.getString("target-owner","")) }.getOrNull()?.let { owners[key] = it }
    }
}

/**
 * 物流行为类型注册 (LOAD 阶段)。
 *
 * 按类别注册多个 CE 行为类型, 以节约性能 (纯拓扑/交互类别的方块实体不挂 ticker):
 *  - `chotenfun:cargo`           兼容入口 (按 cargo-type/定义自动决定 tick)
 *  - `chotenfun:cargo_hub`       货运中心 (不 tick)
 *  - `chotenfun:cargo_link`      链接用: 连接桥/注入器/终端 (不 tick)
 *  - `chotenfun:cargo_transport` 传输用: 对点/网状/链式/坐标/无线 (tick)
 *  - `chotenfun:cargo_storage`   储存单元 (仅分层/堆叠变体 tick)
 *  - `chotenfun:cargo_machine`   加工用: 配方编码/自动合成/清除器 (tick)
 *
 * 与 MachineBlockBehaviors / PowerBlockBehaviors 相同的复用纪律。
 */
object CargoBlockBehaviors {
    @Volatile
    var registered: Boolean = false
        private set

    fun register() {
        if (registered) return
        val types = mutableListOf(CargoBlockBehavior.TYPE to CargoBlockBehavior.FACTORY)
        for (category in CargoCategory.entries) {
            types += ("chotenfun:" + category.behaviorId) to CargoBlockBehavior.factoryFor(category)
        }
        // 与 PowerBlockBehaviors / MachineBlockBehaviors 同一纪律: 注册失败
        // (插件 reload 后 CE 注册表里已有同名条目) 时回查既有条目复用。
        // 早前这里只是吞掉异常并打日志 —— `registered = true` 却拿不到任何
        // BlockBehaviorType 引用, 后续调试统计与实际注册状态脱节。
        for ((type, factory) in types) {
            val key = net.momirealms.craftengine.core.util.Key.of(type)
            try {
                net.momirealms.craftengine.core.block.behavior.BlockBehaviors.register(key, factory)
            } catch (t: Throwable) {
                taboolib.common.platform.function.warning("[ChoTenFuns] Cargo behavior '$type' already registered in CraftEngine, reusing it")
                val existing = net.momirealms.craftengine.core.registry.BuiltInRegistries.BLOCK_BEHAVIOR_TYPE.getValue(key)
                if (existing == null) {
                    throw IllegalStateException("Failed to register or locate $type", t)
                }
            }
        }
        registered = true
        taboolib.common.platform.function.info("[ChoTenFuns] Registered ${types.size} cargo behavior types: ${types.map { it.first }.joinToString(", ")}")
    }
}

/**
 * pre-ENABLE 存量物流节点补注册 (复用电力扫描的区块遍历)。
 * CE 区块实体扫描发现 cargo 行为时回调这里; 正常生命周期由控制器 onLoad 负责。
 * 与 CargoBlockEntityController.onLoad 一致: 用行为上的真实参数 (nodeType /
 * linkDistance / unitVariant) 注册节点; 中枢同时补注册电力 consumer 节点,
 * 否则重载后物流网有中枢、电网却没有计费入口, 传送永久停摆。
 */
object CargoExistingNodeScan {
    fun registerNode(world: org.bukkit.World, pos: net.momirealms.craftengine.core.world.BlockPos, behavior: CargoBlockBehavior) {
        val key = CargoNodeKey(world.uid.toString(), pos.x(), pos.y(), pos.z())
        if (CargoNetworkManager.get(key) == null) {
            CargoNetworkManager.register(CargoNode(key, behavior.nodeType, behavior.linkDistance, behavior.unitVariant))
        }
        if (behavior.nodeType == CargoNodeType.HUB) {
            io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.registerMachineNode(
                io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(key.worldId, key.x, key.y, key.z)
            )
        }
        CargoScheduler.markDirty()
    }
}

/** CargoBehaviors.create 的完整分发 (含传输器与特殊节点)。 */
internal fun createFull(
    cargoType: String,
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    variant: CargoUnitVariant,
    section: ConfigSection?,
): CargoBlockBehavior? = when (cargoType.lowercase()) {
    "hub" -> CargoHubBehavior(block, nodeType, linkDistance)
    "bridge" -> CargoBridgeBehavior(block, nodeType, linkDistance)
    "unit", "storage" -> CargoUnitBehavior(block, nodeType, linkDistance, variant)
    "injector" -> CargoInjectorBehavior(block, nodeType, linkDistance)
    "point_single", "point-transporter" -> PointTransportBehavior(block, nodeType, linkDistance, section, 1)
    "point", "point_transporter" -> PointTransportBehavior(block, nodeType, linkDistance, section, 8)
    "mesh" -> MeshTransportBehavior(block, nodeType, linkDistance, section)
    "chain" -> ChainTransportBehavior(block, nodeType, linkDistance, section)
    "coordinate" -> CoordinateTransportBehavior(block, nodeType, linkDistance, section)
    "advanced_point" -> PointTransportBehavior(block, nodeType, linkDistance, section, 8, true)
    "advanced_mesh" -> MeshTransportBehavior(block, nodeType, linkDistance, section, true)
    "advanced_chain" -> ChainTransportBehavior(block, nodeType, linkDistance, section, true)
    "advanced_coordinate" -> CoordinateTransportBehavior(block, nodeType, linkDistance, section, true)
    "crafting_terminal" -> CargoTerminalBehavior(block, nodeType, linkDistance, section, true)
    "wireless_tx" -> WirelessTransmitterBehavior(block, nodeType, linkDistance, section)
    "wireless_rx" -> WirelessReceiverBehavior(block, nodeType, linkDistance, section)
    "recipe_encoder" -> RecipeEncoderBehavior(block, nodeType, linkDistance, section)
    "auto_crafter" -> AutoCrafterBehavior(block, nodeType, linkDistance, section, reserve = false)
    "auto_crafter_reserve" -> AutoCrafterBehavior(block, nodeType, linkDistance, section, reserve = true)
    "destroyer" -> CargoDestroyerBehavior(block, nodeType, linkDistance, section)
    "terminal", "access" -> CargoTerminalBehavior(block, nodeType, linkDistance, section)
    else -> null
}
