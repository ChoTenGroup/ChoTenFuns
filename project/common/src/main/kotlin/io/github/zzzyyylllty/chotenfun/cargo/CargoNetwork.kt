package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.power.PowerNodeKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 物流节点键 = 位置 (与电力节点同构)。
 */
typealias CargoNodeKey = PowerNodeKey

/**
 * 物流节点类型。
 *
 *  - HUB: 物流中枢, 每网络恰好 1 个; 提供网络运行资格
 *  - BRIDGE: 物流连接桥, 扩展连接距离
 *  - UNIT: 物流储存单元 (四变体由 [CargoUnitVariant] 描述)
 *  - INJECTOR: 物流注入器 (接入原版容器)
 *  - ACCESS: 检索/制造节点等访问类节点 (第二阶段)
 */
enum class CargoNodeType {
    HUB, BRIDGE, UNIT, INJECTOR, ACCESS;

    companion object {
        fun parse(raw: String?): CargoNodeType? = when (raw?.lowercase()) {
            "hub" -> HUB
            "bridge", "connector" -> BRIDGE
            "unit", "storage" -> UNIT
            "injector" -> INJECTOR
            "access", "terminal", "crafting_terminal", "point", "point_single", "point_transporter", "point-transporter",
            "mesh", "chain", "coordinate", "advanced_point", "advanced_mesh", "advanced_chain", "advanced_coordinate",
            "wireless_tx", "wireless_rx", "recipe_encoder", "auto_crafter", "auto_crafter_reserve", "destroyer" -> ACCESS
            else -> null
        }
    }
}

/** 物流储存单元变体 (plan: 普通/分层/限制/堆叠 + 两两组合)。 */
data class CargoUnitVariant(
    /** 分层: 前 27 槽只进, 后 27 槽只出 */
    val layered: Boolean = false,
    /** 限制: 每种物品只暴露 1 个可输入槽 (同类满即拒收) */
    val limited: Boolean = false,
    /** 堆叠: 每 ChoTen tick 合并同类堆 (向前合并, 余数不摊) */
    val stacking: Boolean = false,
) {
    val key: String
        get() = buildString {
            if (layered) append("layered_")
            if (limited) append("limited_")
            if (stacking) append("stacked")
            if (isEmpty()) append("plain")
        }.trimEnd('_')

    companion object {
        fun parse(raw: String?): CargoUnitVariant = when (raw?.lowercase()) {
            "layered" -> CargoUnitVariant(layered = true)
            "limited" -> CargoUnitVariant(limited = true)
            "stacked", "stacking" -> CargoUnitVariant(stacking = true)
            "layered_limited", "limited_layered" -> CargoUnitVariant(layered = true, limited = true)
            "layered_stacked", "stacked_layered" -> CargoUnitVariant(layered = true, stacking = true)
            "limited_stacked", "stacked_limited" -> CargoUnitVariant(limited = true, stacking = true)
            "layered_limited_stacked", "full" -> CargoUnitVariant(layered = true, limited = true, stacking = true)
            else -> CargoUnitVariant()
        }
    }
}

/**
 * 物流网络 (与电力网络同构): 由中枢 + 连接桥构成连通分量。
 *
 * 成员节点注册/注销由 CE 方块实体生命周期驱动 (区块加载才在线);
 * 拓扑与电力一致用欧氏距离 + min(power_distance) 边, 但独立成网。
 */
class CargoNetwork(
    val identity: String,
) {
    /** nodeId -> 节点 */
    private val nodes = LinkedHashMap<CargoNodeKey, CargoNode>()
    /** 中枢数量 (0 = 冻结, >1 = 冲突冻结); @Volatile 供跨线程可读性。 */
    @Volatile
    var hubCount: Int = 0
        private set

    val nodeCount: Int get() = synchronized(this) { nodes.size }
    val reason: String
        get() = when {
            hubCount == 0 -> "missing_hub"
            hubCount > 1 -> "hub_conflict"
            else -> "active"
        }
    val isUsable: Boolean get() = hubCount == 1

    /** 供拓扑重算: 简单版本 = 同连通分量聚合 (由 CargoNetworkManager 填充)。 */
    fun add(node: CargoNode) = synchronized(this) {
        nodes[node.key] = node
        if (node.type == CargoNodeType.HUB) hubCount++
    }

    fun remove(key: CargoNodeKey) = synchronized(this) {
        val node = nodes.remove(key) ?: return@synchronized
        if (node.type == CargoNodeType.HUB) hubCount--
    }

    fun nodes(): List<CargoNode> = synchronized(this) { nodes.values.toList() }

    fun get(key: CargoNodeKey): CargoNode? = synchronized(this) { nodes[key] }

    /** 网络内全部可用库存钩子 (单元 + 注入器), 供传输器寻仓。 */
    fun storages(): List<CargoStorage> = synchronized(this) {
        val inventories = mutableListOf<org.bukkit.inventory.Inventory>()
        nodes.values.mapNotNull { it.storage }.filter { storage ->
            val inv = storage.backingInventory()
            storage.isOnline() && (inv == null || inventories.none { ContainerSlots.sameContainer(it, inv) }.also { fresh ->
                if (fresh) inventories.add(inv)
            })
        }
    }

    override fun toString(): String = "CargoNetwork($identity, $nodeCount nodes, $reason)"
}

/**
 * 物流节点: 一个 CE 方块在网络中的成员资格。
 *
 * @param storage 该节点携带的库存钩子 (单元/注入器); 纯拓扑节点 (中枢/桥) 为 null
 */
class CargoNode(
    val key: CargoNodeKey,
    val type: CargoNodeType,
    /** 连接距离 (中枢/桥用于拓扑边计算) */
    val linkDistance: Int,
    /** 单元变体 (仅 UNIT) */
    val variant: CargoUnitVariant = CargoUnitVariant(),
    /** 库存钩子 (UNIT/INJECTOR 实现) */
    val storage: CargoStorage? = null,
)

/**
 * 物流库存钩子: 传输器可寻址的存取端点。
 * 物流单元包装自身库存; 注入器包装相邻原版容器。
 */
interface CargoStorage {
    /** 端点标识 (调试/日志)。 */
    val id: String

    /** 端点当前是否在线 (区块已加载且容器存在)。 */
    fun isOnline(): Boolean

    /**
     * 向端点放入物品。
     * @param key 物品 key (material:xxx / chotenfuns:xxx)
     * @param amount 期望放入数量
     * @return 实际放入数量 (0 = 拒收)
     */
    fun insert(key: String, amount: Int): Int

    /**
     * 从端点取出物品。
     * @param filter 模板匹配 (null = 任意); matched 传入则只取同 key
     * @param amount 期望取出数量
     * @return 实际取出数量 (物品直接进入调用方缓冲, 由调用方落位)
     */
    fun extract(filter: String?, amount: Int): Pair<String, Int>?

    /**
     * 该 key 是否可安全地"按模板重建"运输。
     *
     * 物流搬运以 key 为单位重建 ItemStack, 无法保留附魔/改名/损伤等 meta。
     * 因此对带自定义 meta 的物品 (以及容器类物品) 返回 false, 让调用方跳过,
     * 避免把玩家资产静默降级成裸物品。
     */
    fun transportable(key: String): Boolean = true

    /**
     * 退回物品 (搬运中途失败时把已取出的物品放回来源)。
     *
     * 默认等同 [insert]; 分区式端点 (如分层单元) 会重写以便写回物品原本所在的分区,
     * 否则退回可能永远失败并导致物品丢失。
     */
    fun refundInsert(key: String, amount: Int): Int = insert(key, amount)

    /**
     * 只读统计端点内匹配 key 的物品总数 (无副作用; 预留/状态检查用)。
     */
    fun countOf(key: String): Int = 0

    /**
     * 只读快照: 端点内全部物品 (key -> 总量; 终端汇总用)。
     * 合并同类 (不同 meta 的原版堆会按 key 合并计数, 数量可能略高于实际可堆叠分发)。
     */
    fun snapshot(): Map<String, Int> = emptyMap()

    /** 底层 Bukkit 库存 (同一容器判定用; 无则 null)。 */
    fun backingInventory(): org.bukkit.inventory.Inventory? = null
}

/**
 * 物流网络管理器: 注册表 + 拓扑计算 (与 PowerNetworkManager 同纪律)。
 *
 * 节点注册/注销由方块实体 onLoad/onUnload 驱动; 拓扑按周期重算
 * (复用电力拓扑的 recompute 心跳, 或由节点增删触发脏标记)。
 */
object CargoNetworkManager {

    private val lock = Any()
    private val nodes = LinkedHashMap<CargoNodeKey, CargoNode>()
    private val networks = LinkedHashMap<String, CargoNetwork>()
    /** 节点 -> 所属网络 (recompute 时重建; O(1) 查询)。 */
    private val networkByNode = HashMap<CargoNodeKey, CargoNetwork>()
    private val idGen = AtomicLong(0L)

    val nodeCount: Int get() = synchronized(lock) { nodes.size }
    val networkCount: Int get() = synchronized(lock) { networks.size }

    fun register(node: CargoNode) = synchronized(lock) {
        nodes[node.key] = node
        // Stop using a captured topology until the next rebuild, including hub additions.
        networkByNode[node.key]?.let { old ->
            old.nodes().forEach { member -> networkByNode.remove(member.key) }
            old.nodes().forEach { member -> old.remove(member.key) }
        }
        Unit
    }

    fun unregister(key: CargoNodeKey) = synchronized(lock) {
        val removed = nodes.remove(key)
        networkByNode[key]?.let { old ->
            old.nodes().forEach { member -> networkByNode.remove(member.key) }
            old.nodes().forEach { member -> old.remove(member.key) }
        }
        removed
    }

    fun get(key: CargoNodeKey): CargoNode? = synchronized(lock) { nodes[key] }

    fun allNodes(): List<CargoNode> = synchronized(lock) { nodes.values.toList() }

    /**
     * 重算拓扑: 欧氏距离 <= min(两端 linkDistance) 连边, 并查集聚合同连通分量。
     * 与电力拓扑同一算法, 独立运行 (物流网与电网互不干扰)。
     */
    fun recompute(): Int {
        val snapshot = synchronized(lock) { nodes.values.toList() }
        val parent = HashMap<CargoNodeKey, CargoNodeKey>()
        fun find(k: CargoNodeKey): CargoNodeKey {
            var cur = k
            while (true) {
                val p = parent[cur] ?: return cur
                if (p == cur) return cur
                parent[cur] = parent[p] ?: p // 路径减半
                cur = p
            }
        }
        fun union(a: CargoNodeKey, b: CargoNodeKey) {
            val ra = find(a); val rb = find(b)
            if (ra != rb) parent[ra] = rb
        }
        // 建边: 先按世界分组 (跨世界永不连边), 组内用平方距离比较 (无 sqrt)
        for (node in snapshot) parent.putIfAbsent(node.key, node.key)
        val byWorld = HashMap<String, MutableList<CargoNode>>()
        for (node in snapshot) {
            byWorld.getOrPut(node.key.worldId) { mutableListOf() }.add(node)
        }
        for (group in byWorld.values) {
            for (i in group.indices) {
                val a = group[i]
                for (j in i + 1 until group.size) {
                    val b = group[j]
                    val limit = minOf(a.linkDistance, b.linkDistance)
                    if (limit <= 0) continue
                    val dx = (a.key.x - b.key.x).toDouble()
                    val dy = (a.key.y - b.key.y).toDouble()
                    val dz = (a.key.z - b.key.z).toDouble()
                    if (dx * dx + dy * dy + dz * dz <= limit.toDouble() * limit) union(a.key, b.key)
                }
            }
        }
        // 聚合网络
        val built = LinkedHashMap<String, CargoNetwork>()
        for (node in snapshot) {
            val root = find(node.key)
            val id = "cargo:$root"
            val net = built.getOrPut(id) { CargoNetwork(id) }
            net.add(node)
        }
        synchronized(lock) {
            networks.clear()
            networks.putAll(built)
            networkByNode.clear()
            for (net in built.values) {
                for (node in net.nodes()) networkByNode[node.key] = net
            }
        }
        return built.size
    }

    fun network(key: CargoNodeKey): CargoNetwork? = synchronized(lock) {
        networkByNode[key]
    }

    fun networks(): List<CargoNetwork> = synchronized(lock) { networks.values.toList() }

    fun nextId(): Long = idGen.incrementAndGet()

    fun clear() = synchronized(lock) {
        nodes.clear()
        networks.clear()
        networkByNode.clear()
    }
}
