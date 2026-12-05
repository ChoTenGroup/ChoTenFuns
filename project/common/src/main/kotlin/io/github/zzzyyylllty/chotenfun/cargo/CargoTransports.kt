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
                holder is org.bukkit.block.ShulkerBox && key.contains("shulker_box") -> null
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

/**
 * 对点传输器: 输入取朝向**反向**容器, 输出送朝向容器; 有效范围 [range]
 * (沿朝向/反向 1..range 格内最近容器)。单格对点 = range 1; 对点 = range 8。
 */
abstract class PointTransportBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    val config: TransportConfig,
    /** 每 B/件 (按传输计费) */
    val energyPerItem: Long,
) : CargoBlockBehavior(block, nodeType, linkDistance) {

    override fun onCargoTick(key: CargoNodeKey) {
        val dir = CargoRouting.dirOf(config.facing)
        // 输入: 反向最近容器; 输出: 朝向最近容器 (1..range 扫描)
        var source: CargoStorage? = null
        var target: CargoStorage? = null
        for (s in 1..config.range) {
            if (source == null) source = VanillaContainerStorage.at(CargoRouting.offset(key, dir, -s))
            if (target == null) target = VanillaContainerStorage.at(CargoRouting.offset(key, dir, s))
            if (source != null && target != null) break
        }
        val src = source ?: return
        val dst = target ?: return
        CargoTransfer.move(src, dst, config.filter, config.rate, energyPerItem, key)
    }
}

/** 单格对点传输器: 范围 1, 64 件/轮, 全部硬编码默认。 */
class PointTransportSingleBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : PointTransportBehavior(
    block, nodeType, linkDistance,
    TransportConfig.of(section, TransportConfig(rate = 64, range = 1)),
    energyPerItem = section?.getLong("energy-per-item", 1L) ?: 1L,
)

/** 对点传输器: 范围 8。 */
class PointTransportBehavior8(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : PointTransportBehavior(
    block, nodeType, linkDistance,
    TransportConfig.of(section, TransportConfig(rate = 64, range = 8)),
    energyPerItem = section?.getLong("energy-per-item", 1L) ?: 1L,
)

/**
 * 网状传输器: 六方向逐向角色配置 (input/output/none)。
 *  - input: 相邻容器 -> 网络; output: 网络 -> 相邻容器; none (默认): 该向不工作;
 *  - 未配置任何方向 = 完全不工作 (plan 语义);
 *  - 576 件/ALL 上限; 角色配置 per-key 内存 + NBT 持久化。
 */
class MeshTransportBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoInteractiveBehavior(block, nodeType, linkDistance) {

    private val rate = section?.getInt("rate", 576)?.coerceAtLeast(1) ?: 576
    private val energyPerItem = section?.getLong("energy-per-item", 1L) ?: 1L
    /** 首版 config 单值 (与 per-key 六向配置合并; config 优先级低)。 */
    private val defaultFacing: String? = section?.getString("facing", "")?.takeIf { it.isNotBlank() }

    /** 每方块位置 -> 六方向角色 (小写; 缺省 "none")。 */
    private val faceRoles = ConcurrentHashMap<CargoNodeKey, MutableMap<String, String>>()

    override fun onCargoTick(key: CargoNodeKey) {
        val network = CargoNetworkManager.network(key) ?: return
        if (!network.isUsable) return
        val storages = network.storages()
        if (storages.isEmpty()) return
        val roles = rolesOf(key)
        var worked = false
        // 先处理所有 input 向
        for ((face, role) in roles) {
            if (role != "input") continue
            val neighbor = VanillaContainerStorage.at(CargoRouting.offset(key, CargoRouting.dirOf(face), 1)) ?: continue
            val neighborInv = neighbor.backingInventory()
            for (target in storages) {
                // 注入器也包着这个容器时会"取出再塞回原处", 白白扣电
                if (ContainerSlots.sameContainer(neighborInv, target.backingInventory())) continue
                if (CargoTransfer.move(neighbor, target, null, rate, energyPerItem, key) > 0) {
                    worked = true
                    break
                }
            }
        }
        if (worked) return
        // output 向
        for ((face, role) in roles) {
            if (role != "output") continue
            val neighbor = VanillaContainerStorage.at(CargoRouting.offset(key, CargoRouting.dirOf(face), 1)) ?: continue
            val neighborInv = neighbor.backingInventory()
            for (from in storages) {
                if (ContainerSlots.sameContainer(neighborInv, from.backingInventory())) continue
                if (CargoTransfer.move(from, neighbor, null, rate, energyPerItem, key) > 0) {
                    worked = true
                    break
                }
            }
        }
    }

    private fun rolesOf(key: CargoNodeKey): Map<String, String> {
        // 显式配置过 (即使全 none) = 完全使用配置; 未配置才回退 config facing
        val configured = faceRoles[key] ?: return defaultFacing?.let { mapOf(it.lowercase() to "input") } ?: emptyMap()
        return configured
    }

    /** 菜单/命令设置某方向角色 (input/output/none)。@return 是否生效。 */
    fun setFaceRole(key: CargoNodeKey, face: String, role: String): Boolean {
        val f = face.lowercase()
        if (f !in FACES) return false
        val r = role.lowercase()
        if (r !in listOf("input", "output", "none")) return false
        val roles = faceRoles.computeIfAbsent(key) { ConcurrentHashMap() }
        if (r == "none") roles.remove(f) else roles[f] = r
        return true
    }

    fun faceRolesOf(key: CargoNodeKey): Map<String, String> = rolesOf(key)

    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        val roles = rolesOf(key)
        val summary = FACES.map { f -> "$f=${roles[f] ?: "none"}" }.joinToString(", ")
        player.sendMessage("§7[物流] 网状传输器角色: $summary")
        player.sendMessage("§7[物流] 用配置器菜单或 /ctfcargo mesh <方向> <input|output|none> 配置")
        return InteractionResult.SUCCESS_AND_CANCEL
    }

    override fun onNodeLoaded(key: CargoNodeKey) {
        CargoBlockBehaviorRegistry.registerMesh(key, this)
    }

    override fun onNodeUnloaded(key: CargoNodeKey) {
        faceRoles.remove(key)
        CargoBlockBehaviorRegistry.unregister(key)
    }

    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        val roles = faceRoles[key] ?: return
        if (roles.isEmpty()) return
        val sub = CompoundTag()
        for ((face, role) in roles) sub.putString(face, role)
        root.put("face-roles", sub)
    }

    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        val sub = root.getCompound("face-roles") ?: return
        val roles = ConcurrentHashMap<String, String>()
        for (face in FACES) {
            val role = sub.getString(face, "")?.takeIf { it.isNotBlank() } ?: continue
            roles[face] = role
        }
        if (roles.isNotEmpty()) faceRoles[key] = roles
    }

    companion object {
        val FACES = listOf("north", "south", "east", "west", "up", "down")
    }
}

/**
 * 链式传输器: 沿朝向运输 —— 收集朝向连续容器链, 物品逐段向前流动。
 * 从链尾向链头遍历 (tail-first): 同一 ChoTen tick 内每件物品只前移一段。
 * 任意成功搬运即耗尽本轮预算 (rate); 链中断 (非容器) 自然终止。
 */
class ChainTransportBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoBlockBehavior(block, nodeType, linkDistance) {

    private val facing: String = section?.getString("facing", "north")?.takeIf { it.isNotBlank() } ?: "north"
    private val rate = section?.getInt("rate", 64)?.coerceAtLeast(1) ?: 64
    private val energyPerItem = section?.getLong("energy-per-item", 1L) ?: 1L

    override fun onCargoTick(key: CargoNodeKey) {
        val dir = CargoRouting.dirOf(facing)
        // 链: 从朝向第 1 格开始的连续容器 (chain[0] 最靠近传输器)
        val chain = ArrayList<VanillaContainerStorage>(4)
        var steps = 1
        while (steps <= MAX_CHAIN) {
            val at = VanillaContainerStorage.at(CargoRouting.offset(key, dir, steps)) ?: break
            chain.add(at)
            steps++
        }
        if (chain.size < 2) return
        var budget = rate
        // 尾 -> 头: 每段把物品推向下一段
        for (i in chain.size - 2 downTo 0) {
            if (budget <= 0) break
            // 大箱子两半在链里相邻: 同一库存内搬运是空转, 跳过
            if (ContainerSlots.sameContainer(chain[i].backingInventory(), chain[i + 1].backingInventory())) continue
            val moved = CargoTransfer.move(chain[i], chain[i + 1], null, budget, energyPerItem, key)
            budget -= moved
        }
        // 入料: 传输器**背面**的容器若有货, 推进链头。
        // 早前只做链内 shift, 背面容器从不被抽取 —— 玩家按常规习惯
        // "背面上料 / 正面排出"摆放时, 传输器表现为完全不通。
        // 放在链内推进之后: 否则刚上料的物品同一 tick 又被 chain[0] -> chain[1] 推走。
        if (budget > 0) {
            val behind = VanillaContainerStorage.at(CargoRouting.offset(key, dir, -1))
            if (behind != null && !ContainerSlots.sameContainer(behind.backingInventory(), chain[0].backingInventory())) {
                CargoTransfer.move(behind, chain[0], null, budget, energyPerItem, key)
            }
        }
    }

    companion object {
        /** 链扫描上限 (防卡服)。 */
        const val MAX_CHAIN = 64
    }
}

/**
 * 坐标传输器: 传输到位置记录仪指定位置; 距离无上限、可跨世界 (目标世界需加载)。
 * 无过滤功能 (filter 硬编码放行)。目标: 位置记录仪物品右键写入 (NBT 持久化)。
 */
class CoordinateTransportBehavior(
    block: BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    section: ConfigSection?,
) : CargoInteractiveBehavior(block, nodeType, linkDistance) {

    private val rate = section?.getInt("rate", 64)?.coerceAtLeast(1) ?: 64
    private val energyPerItem = section?.getLong("energy-per-item", 2L) ?: 2L
    /** 输入侧朝向 (默认北; 输出 = 反向)。 */
    private val facing: String = section?.getString("facing", "north")?.takeIf { it.isNotBlank() } ?: "north"

    /** 每方块位置 -> 目标位置 (onLoad 恢复, NBT 持久化)。 */
    private val targets = ConcurrentHashMap<CargoNodeKey, CargoNodeKey>()

    override fun onCargoTick(key: CargoNodeKey) {
        val target = targets[key] ?: return
        val source = VanillaContainerStorage.at(CargoRouting.offset(key, CargoRouting.dirOf(facing), -1)) ?: return
        val dest = VanillaContainerStorage.at(target) ?: return
        // 目标就是来源容器 (或同一大箱子另一半): 自环只会白扣电
        if (ContainerSlots.sameContainer(source.backingInventory(), dest.backingInventory())) return
        CargoTransfer.move(source, dest, null, rate, energyPerItem, key)
    }

    /** 位置记录仪/命令设置目标 (跨世界)。 */
    fun setTarget(key: CargoNodeKey, target: CargoNodeKey) {
        targets[key] = target
    }

    fun targetOf(key: CargoNodeKey): CargoNodeKey? = targets[key]

    /** 空手右键: 报告当前目标。 */
    override fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult {
        val t = targets[key]
        player.sendMessage(
            if (t == null) "§7[物流] 坐标传输器: 未设置目标 (拿位置记录仪右键写入)"
            else "§7[物流] 坐标传输器目标: (${t.x}, ${t.y}, ${t.z}) @ ${t.worldId.take(8)}…"
        )
        return InteractionResult.SUCCESS_AND_CANCEL
    }

    override fun onNodeUnloaded(key: CargoNodeKey) {
        targets.remove(key)
    }

    override fun saveExtra(root: CompoundTag, key: CargoNodeKey) {
        targets[key]?.let {
            root.putString("target-world", it.worldId)
            root.putInt("target-x", it.x)
            root.putInt("target-y", it.y)
            root.putInt("target-z", it.z)
        }
    }

    override fun loadExtra(root: CompoundTag, key: CargoNodeKey) {
        val world = root.getString("target-world", "")
        if (world.isNotBlank()) {
            targets[key] = CargoNodeKey(world, root.getInt("target-x", 0), root.getInt("target-y", 0), root.getInt("target-z", 0))
        }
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
    "point_single", "point-transporter" -> PointTransportSingleBehavior(block, nodeType, linkDistance, section)
    "point", "point_transporter" -> PointTransportBehavior8(block, nodeType, linkDistance, section)
    "mesh" -> MeshTransportBehavior(block, nodeType, linkDistance, section)
    "chain" -> ChainTransportBehavior(block, nodeType, linkDistance, section)
    "coordinate" -> CoordinateTransportBehavior(block, nodeType, linkDistance, section)
    "wireless_tx" -> WirelessTransmitterBehavior(block, nodeType, linkDistance, section)
    "wireless_rx" -> WirelessReceiverBehavior(block, nodeType, linkDistance, section)
    "recipe_encoder" -> RecipeEncoderBehavior(block, nodeType, linkDistance, section)
    "auto_crafter" -> AutoCrafterBehavior(block, nodeType, linkDistance, section, reserve = false)
    "auto_crafter_reserve" -> AutoCrafterBehavior(block, nodeType, linkDistance, section, reserve = true)
    "destroyer" -> CargoDestroyerBehavior(block, nodeType, linkDistance, section)
    "terminal", "access" -> CargoTerminalBehavior(block, nodeType, linkDistance, section)
    else -> null
}
