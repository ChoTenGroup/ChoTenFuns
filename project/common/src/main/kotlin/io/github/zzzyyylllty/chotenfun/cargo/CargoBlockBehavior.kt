package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.ChoTenFun
import io.github.zzzyyylllty.chotenfun.machine.MachineItemKeys
import io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge
import io.github.zzzyyylllty.chotenfun.power.PowerNodeKey
import net.momirealms.craftengine.bukkit.block.behavior.BukkitBlockBehavior
import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.block.behavior.BlockBehavior
import net.momirealms.craftengine.core.block.behavior.BlockBehaviorFactory
import net.momirealms.craftengine.core.block.behavior.EntityBlock
import net.momirealms.craftengine.core.block.entity.BlockEntity
import net.momirealms.craftengine.core.block.entity.BlockEntityController
import net.momirealms.craftengine.core.block.entity.tick.BlockEntityTicker
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.core.world.CEWorld
import net.momirealms.craftengine.core.block.ImmutableBlockState
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import org.bukkit.World
import taboolib.common.platform.function.warning

/**
 * 物流方块行为基类。
 *
 * CE 侧接入 (外部方块定义):
 * ```yaml
 * behavior:
 *   type: chotenfun:cargo
 *   cargo-type: hub              # hub/bridge/unit/injector + 传输器类型
 *   link-distance: 8             # 拓扑连接距离
 *   variant: layered             # 物流单元变体 (仅 unit)
 *   energy-per-item: 1           # 按传输计费 (B/件, 仅传输器; 0 = 免电)
 * ```
 *
 * 生命周期与机器一致: EntityBlock -> 控制器; 控制器 onLoad/onUnload 时把
 * [CargoNode] 注册进 [CargoNetworkManager] (区块加载才在线)。
 * 计费走节点所在电力网络池 (中枢同时注册为电力 consumer; 断电停摆)。
 *
 * 节拍: 控制器 ticker 每 MC tick 由 CE 调用, 内部按 ChoTen tick 周期
 * (machine.ctick-interval, 与机器同一节拍源) 门控, 主线程串行, 不重叠。
 */
abstract class CargoBlockBehavior protected constructor(
    blockDefinition: BlockDefinition,
    val nodeType: CargoNodeType,
    val linkDistance: Int,
    /** 单元变体 (仅 UNIT; 其他类型忽略) */
    val unitVariant: CargoUnitVariant = CargoUnitVariant(),
) : BukkitBlockBehavior(blockDefinition), EntityBlock {

    /**
     * 是否需要 CE 方块实体 ticker (纯拓扑/交互节点 false -> 不挂 ticker, 节约性能)。
     * 由 [CargoFactory] 在构造后按类别设置 (行为是每方块定义单例, 一次性赋值)。
     */
    internal val configurationType = blockDefinition.id().asString()

    internal var ticking: Boolean = true

    override fun updateStateForPlacement(
        context: net.momirealms.craftengine.core.world.context.BlockPlaceContext,
        state: ImmutableBlockState,
    ): ImmutableBlockState {
        val property = state.getProperty<net.momirealms.craftengine.core.util.Direction>("facing") ?: return state
        val direction = context.nearestLookingDirections.firstOrNull()?.opposite() ?: return state
        return if (direction in property.possibleValues()) state.with(property, direction) else state
    }

    companion object {
        const val TYPE = "chotenfun:cargo"
        val FACTORY: BlockBehaviorFactory<BlockBehavior> = CargoFactory(null)

        /** 分类别行为类型 (chotenfun:cargo_hub / cargo_link / ...); 与 TYPE 同时注册。 */
        fun factoryFor(category: CargoCategory): BlockBehaviorFactory<BlockBehavior> = CargoFactory(category)
    }

    // initControllerId: EntityBlock 接口要求实现; 物流行为不使用控制器 id, 空实现即可。
    final override fun initControllerId(id: Int) {}

    final override fun createBlockEntityController(blockEntity: BlockEntity): BlockEntityController =
        CargoBlockEntityController(blockEntity, this)

    /** 子类实现: 每 ChoTen tick 调用一次 (主线程)。 */
    protected abstract fun onCargoTick(key: CargoNodeKey)

    /** 子类在节点注册后恢复状态 (onLoad 尾声, 主线程)。 */
    protected open fun onNodeLoaded(key: CargoNodeKey) {}

    /** 子类在节点注销前保存状态 (onUnload 先于注册表移除调用)。 */
    protected open fun onNodeSaving(key: CargoNodeKey) {}

    /** 子类在节点注销后清理 per-key 状态 (库存/频道/目标等)。 */
    protected open fun onNodeUnloaded(key: CargoNodeKey) {}

    /**
     * 方块被**移除** (破坏/爆炸/活塞等) 时调用, 早于 onUnload。
     *
     * CE 时序: preRemove -> controller.onRemove -> removeBlockEntity -> onUnload;
     * 区块卸载只走 onUnload。子类在此掉落库存内容 (区块卸载时不能掉)。
     */
    protected open fun onNodeRemoved(key: CargoNodeKey) {}

    /**
     * 本 tick 后是否需要请求区块保存。默认 true; 储存单元按内容签名判定,
     * 避免每台单元每个节拍都把区块标脏。
     */
    internal open fun needsSave(key: CargoNodeKey): Boolean = true

    /** 子类创建库存钩子 (unit/injector 返回实现, 纯拓扑节点返回 null)。 */
    protected open fun createStorage(key: CargoNodeKey): CargoStorage? = null

    /** 控制器桥 (protected 跨类访问)。 */
    internal fun createStoragePublic(key: CargoNodeKey): CargoStorage? = createStorage(key)

    internal fun notifyNodeLoaded(key: CargoNodeKey) {
        // 调试反查表: "位置 -> 行为实例" (频道/目标/蓝图都挂在行为上)
        CargoBlockBehaviorRegistry.registerBehavior(key, this)
        onNodeLoaded(key)
    }

    internal fun notifyNodeSaving(key: CargoNodeKey) = onNodeSaving(key)

    internal fun notifyNodeRemoved(key: CargoNodeKey) {
        ParticleToggle.remove(key)
        // 方块被永久移除: 清理调试标记, 防止 DebugState 留下幽灵条目
        // (区块卸载只走 onUnload -> notifyNodeUnloaded, 存档标记仍然保留)
        io.github.zzzyyylllty.chotenfun.debug.DebugState.forget(key)
        onNodeRemoved(key)
    }

    /** 每位置配置器粘贴的连接距离 (覆盖行为默认值; NBT 持久化)。 */
    private val linkOverrides = java.util.concurrent.ConcurrentHashMap<CargoNodeKey, Int>()

    internal fun setLinkDistanceOverride(key: CargoNodeKey, distance: Int) {
        linkOverrides[key] = distance
    }

    /** 每位置控制器 (请求区块保存用)。 */
    private val controllers = java.util.concurrent.ConcurrentHashMap<CargoNodeKey, CargoBlockEntityController>()

    internal fun bindController(key: CargoNodeKey, controller: CargoBlockEntityController?) {
        if (controller == null) controllers.remove(key) else controllers[key] = controller
    }

    /** 状态被交互改动 (非 tick 路径) 时请求区块保存, 否则不 tick 的节点改动会丢。 */
    internal fun markChanged(key: CargoNodeKey) {
        controllers[key]?.markDirty()
    }

    internal fun notifyNodeUnloaded(key: CargoNodeKey) {
        CargoRuntimeStatus.remove(key)
        linkOverrides.remove(key)
        onNodeUnloaded(key)
        ParticleToggle.remove(key)
        CargoBlockBehaviorRegistry.unregister(key)
    }

    internal fun dispatchTick(key: CargoNodeKey) {
        CargoRuntimeStatus.tick(key)
        io.github.zzzyyylllty.chotenfun.debug.DebugCore.transportCalls.incrementAndGet()
        if (io.github.zzzyyylllty.chotenfun.debug.DebugCore.tracing) {
            io.github.zzzyyylllty.chotenfun.debug.DebugCore.trace("cargo ${nodeType.name.lowercase()} tick @${key.x},${key.y},${key.z}")
        }
        if (io.github.zzzyyylllty.chotenfun.debug.DebugState.isMarked(key)) {
            io.github.zzzyyylllty.chotenfun.debug.DebugState.emit(
                io.github.zzzyyylllty.chotenfun.debug.DebugState.worldOf(key.worldId), key.x, key.y, key.z,
                org.bukkit.Color.fromRGB(0xFFD966),
            )
        }
        onCargoTick(key)
    }

    /** 控制器调用: 子类持久化 (NBT root 为 chotenfun_cargo 标签内容)。 */
    internal fun dispatchSave(root: CompoundTag, key: CargoNodeKey?) {
        if (key == null) return
        // 调试标记随存档保存 (跨重启的周期性问题排查)
        saveDebugFlag(root, key)
        linkOverrides[key]?.let { root.putInt("link-distance", it) }
        saveExtra(root, key)
    }

    internal fun dispatchLoad(root: CompoundTag, key: CargoNodeKey) {
        loadDebugFlag(root, key)
        // 配置器粘贴过的连接距离: 按存档值重新注册节点
        val distance = runCatching { root.getInt("link-distance", -1) }.getOrDefault(-1)
        if (distance >= 0) {
            val node = CargoNetworkManager.get(key)
            if (node != null) {
                linkOverrides[key] = distance
                CargoNetworkManager.register(CargoNode(key, node.type, distance, node.variant, node.storage))
            }
        }
        loadExtra(root, key)
    }

    /** NBT 键: 调试标记 (bytе 1 = 标记)。 */
    private fun saveDebugFlag(root: CompoundTag, key: CargoNodeKey) {
        if (io.github.zzzyyylllty.chotenfun.debug.DebugState.shouldPersist(key)) root.putBoolean("debug", true)
    }

    private fun loadDebugFlag(root: CompoundTag, key: CargoNodeKey) {
        val stored = runCatching { root.getBoolean("debug", false) }.getOrDefault(false)
        io.github.zzzyyylllty.chotenfun.debug.DebugState.load(key, stored)
    }

    /** 子类持久化钩子 (onLoad 内调用, storage/状态档已建; key 非空)。 */
    protected open fun saveExtra(root: CompoundTag, key: CargoNodeKey) {}

    protected open fun loadExtra(root: CompoundTag, key: CargoNodeKey) {}
}

/** CE 的存储世界包装器不是 NMS Level；先解包平台世界，与机器控制器保持一致。 */
internal fun blockEntityKey(entity: BlockEntity): CargoNodeKey? {
    val world = entity.world ?: return null
    val bukkit = world.world.platformWorld() as? World ?: return null
    return CargoNodeKey(bukkit.uid.toString(), entity.pos.x(), entity.pos.y(), entity.pos.z())
}

/**
 * 物流区块实体控制器: ChoTen tick 门控 ticker + 节点生命周期 + NBT 委托。
 */
class CargoBlockEntityController(
    blockEntity: BlockEntity,
    private val behavior: CargoBlockBehavior,
) : BlockEntityController(blockEntity) {

    // 不缓存: reload 修改 machine.ctick-interval 后须即时生效
    private fun interval(): Long = cargoTickInterval()
    private var subTick = 0L
    private var key: CargoNodeKey? = null

    /** loadCustomData 先于 onLoad (区块反序列化): 暂存, onLoad 建档后应用。 */
    private var pendingNbt: CompoundTag? = null

    override fun onLoad() {
        val k = blockEntityKey(blockEntity) ?: return
        key = k
        val storage = behavior.createStoragePublic(k)
        CargoNetworkManager.register(CargoNode(k, behavior.nodeType, behavior.linkDistance, behavior.unitVariant, storage))
        // 中枢接入电网 (电力 consumer): 物流传送的计费入口
        if (behavior.nodeType == CargoNodeType.HUB) {
            PowerNodeBridge.registerMachineNode(PowerNodeKey(k.worldId, k.x, k.y, k.z))
        }
        // NBT 恢复 (storage 已建; behavior 在此按 key 建档)
        behavior.bindController(k, this)
        pendingNbt?.let { behavior.dispatchLoad(it, k) }
        pendingNbt = null
        behavior.notifyNodeLoaded(k)
        CargoScheduler.markDirty()
    }

    override fun onRemove() {
        val k = key ?: return
        behavior.notifyNodeRemoved(k)
    }

    override fun onUnload() {
        val k = key ?: return
        behavior.notifyNodeSaving(k)
        CargoNetworkManager.unregister(k)
        CargoScheduler.markDirty()
        behavior.notifyNodeUnloaded(k)
        behavior.bindController(k, null)
        if (behavior.nodeType == CargoNodeType.HUB) {
            PowerNodeBridge.unregisterMachineNode(PowerNodeKey(k.worldId, k.x, k.y, k.z))
        }
        key = null
    }

    override fun <C : BlockEntityController> createBlockEntityTicker(
        world: CEWorld,
        blockState: ImmutableBlockState
    ): BlockEntityTicker<C>? {
        // 非 tick 类别 (纯拓扑/交互节点) 返回 null: CE 不创建 ticker, 零节拍开销
        if (!behavior.ticking) return null
        return BlockEntityController.createTickerHelper(
            BlockEntityTicker<CargoBlockEntityController> { _, _, _, controller -> controller.onTick() }
        )
    }

    fun onTick() {
        if (++subTick < interval()) return
        subTick = 0
        val k = key ?: return
        behavior.dispatchTick(k)
        // 本 tick 可能改动了库存/内部状态 (单元里的物品、传输器缓存等), 但都不动
        // 方块状态 -> CE 不会把区块标脏 -> 卸载时不调 saveCustomData, 物品在
        // 重启/走远后凭空消失。这里按 tick 结束请求一次保存 (内容未变则跳过)。
        if (behavior.needsSave(k)) markDirty()
    }

    /**
     * 把本方块所在区块标记为需要保存。
     *
     * 见 [onTick] 的说明: 物流状态只写在自定义 NBT 里, 必须主动请求保存。
     */
    fun markDirty() {
        runCatching { blockEntity.world?.blockEntityChanged(blockEntity.pos) }
    }

    override fun saveCustomData(data: CompoundTag) {
        behavior.dispatchSave(data, key)
    }

    override fun loadCustomData(data: CompoundTag) {
        // loadCustomData 先于 onLoad (区块反序列化): 暂存引用, onLoad 建档后应用
        pendingNbt = data
    }

    companion object {
        @Volatile
        var tickIntervalOverride: Long = -1L

        fun cargoTickInterval(): Long {
            if (tickIntervalOverride > 0) return tickIntervalOverride
            return runCatching {
                ChoTenFun.config.getLong("machine.ctick-interval", 10L)
            }.getOrDefault(10L).coerceAtLeast(1L)
        }
    }
}

/**
 * `chotenfun:cargo*` 行为工厂: 按类别注册多个 CE 行为类型 ([forcedCategory]),
 * 以节约性能 —— 纯拓扑/交互类别 (hub/link) 的方块实体不挂 ticker。
 *
 * 参数来源:
 *  1. `cargo: <id>` -> [CargoDefinitionRegistry] 定义 (yml 文件 / API 注册),
 *     参数全部来自定义, CE behavior 段内联 key 可逐项覆盖;
 *  2. 兼容旧写法: 无 `cargo` 时从 behavior 段内联读取 (cargo-type/link-distance/...),
 *     类别从 cargo-type 推断。
 */
class CargoFactory(private val forcedCategory: CargoCategory?) : BlockBehaviorFactory<BlockBehavior> {
    override fun create(block: BlockDefinition, section: ConfigSection): BlockBehavior {
        val defId = section.getString("cargo", "")?.takeIf { it.isNotBlank() }
            ?: section.getString("node", "")?.takeIf { it.isNotBlank() }
        if (defId != null) {
            val def = CargoDefinitionRegistry.get(defId)
            if (def == null) {
                warning("[ChoTenFuns] Unknown cargo node '$defId' in block '${block.id().asString()}' (not registered) - cargo block will not work")
                return InertCargoBlockBehavior(block)
            }
            val category = forcedCategory ?: def.category
            if (forcedCategory != null && forcedCategory != def.category) {
                warning("[ChoTenFuns] Cargo node '$defId' is category ${def.category} but block '${block.id().asString()}' uses chotenfun:${forcedCategory.behaviorId} - behavior follows the definition")
            }
            val linkDistance = if (section.containsKey("link-distance")) section.getInt("link-distance", def.linkDistance).coerceAtLeast(0) else def.linkDistance
            val variant = if (section.containsKey("variant")) CargoUnitVariant.parse(section.getString("variant", "")) else def.variant
            val effective = def.copy(linkDistance = linkDistance, variant = variant)
            val behavior = CargoBehaviors.create(
                effective.cargoType, block, effective.nodeType, effective.linkDistance, effective.variant,
                effective.toConfigSection(section),
            )
            if (behavior == null) {
                warning("[ChoTenFuns] Unknown cargo-type '${def.cargoType}' of cargo node '$defId' - cargo block will not work")
            }
            return (behavior ?: InertCargoBlockBehavior(block)).also { (it as? CargoBlockBehavior)?.ticking = effective.ticking() }
        }

        // 兼容路径: 内联参数
        val cargoType = section.getString("cargo-type", "hub") ?: "hub"
        val nodeRaw = section.getString("node-type", "")?.takeIf { it.isNotBlank() }
        val nodeType = CargoNodeType.parse(nodeRaw ?: cargoType)
            ?: CargoNodeType.UNIT
        val linkDistance = section.getInt("link-distance", 8).coerceAtLeast(0)
        val variantRaw = section.getString("variant", "")?.takeIf { it.isNotBlank() }
        val variant = CargoUnitVariant.parse(variantRaw)
        val category = forcedCategory ?: CargoCategory.parse(section.getString("category")) ?: CargoCategory.of(cargoType)
        // 储存单元一律挂 ticker: 普通/限量单元虽无节拍逻辑, 但要靠 ticker 检测
        // 内容变化并请求区块保存 (CE 不会因自定义 NBT 变化标脏区块)。
        val ticking = category.ticking || category == CargoCategory.STORAGE
        val behavior = CargoBehaviors.create(cargoType, block, nodeType, linkDistance, variant, section)
        if (behavior == null) {
            warning("[ChoTenFuns] Unknown cargo-type '$cargoType' in block '${block.id().asString()}' - cargo block will not work")
        }
        return (behavior ?: InertCargoBlockBehavior(block)).also { (it as? CargoBlockBehavior)?.ticking = ticking }
    }
}

/** 未知 cargo-type 的空实现 (与电力 Inert 行为同纪律)。 */
class InertCargoBlockBehavior(blockDefinition: BlockDefinition) : BukkitBlockBehavior(blockDefinition)

/**
 * 一次物流搬运的结算: 计费 + 移动。
 *
 * 按传输计费 (用户决策): 每搬运 1 件从**来源位置所在电力网络**扣
 * [energyPerItem] B; 电力网络不可用 (缺中枢/断电/未接网) 则停摆。
 */
object CargoTransfer {

    /**
     * 把至多 [amount] 件物品从 [from] 搬到 [to]。
     *
     * 结算顺序: **先按可用电力确定本次到底买得起几件, 再取物、再落位**。
     *
     * 早前是"先全量 extract 再按预算缩小 payable", 结果是电网池被抽到 0、
     * 而 payable 变成 0 (或远小于 gAmount) 时物品虽然退回、电却已经付掉了 ——
     * 每次 tick 白烧一份电、一件物品都搬不动, 电网池永远缓不过来。
     * 现在把 `amount` 裁到预算买得起的整件数, 买不起就一件都不取、一分电都不付。
     *
     * @param key 模板匹配 (null = 任意物品)
     * @param sourceKey 来源节点位置 (用于电力计费寻网)
     * @return 实际搬运数量
     */
    fun move(
        from: CargoStorage,
        to: CargoStorage,
        key: String?,
        amount: Int,
        energyPerItem: Long,
        sourceKey: CargoNodeKey,
    ): Int {
        if (amount <= 0 || from === to || ContainerSlots.sameContainer(from.backingInventory(), to.backingInventory())) return 0
        if (!from.isOnline() || !to.isOnline()) return 0
        // 预算前置: 只买得起 n 件就最多取 n 件。
        var wish = amount
        if (energyPerItem > 0) {
            val affordable = (availableEnergy(sourceKey) / energyPerItem).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (affordable <= 0) return 0
            wish = minOf(amount, affordable)
        }
        // 带自定义 meta 的物品不参与按 key 重建的搬运 (避免丢附魔/改名/损伤)
        val grabbed = from.extract(key, wish) ?: return 0
        val (gKey, gAmount) = grabbed
        var payable = gAmount
        if (energyPerItem > 0) {
            // 理论上 wish 已经保证够付; 仍然按实际取到的量重算一次, 防止
            // extract 返回少于 wish 或被并发抽走 (此时只付实际件数的电)。
            val budget = drawEnergy(sourceKey, gAmount * energyPerItem)
            payable = (budget / energyPerItem).toInt().coerceAtMost(gAmount)
            if (payable <= 0) {
                refund(from, gKey, gAmount, "insufficient power")
                return 0
            }
        }
        val accepted = to.insert(gKey, payable)
        // 退回总差额 (未付电费的 gAmount - payable + 目标拒收的 payable - accepted),
        // 否则电费只够付部分时, 未付部分已在 extract 时扣掉却既没送达也没退回 -> 物品凭空消失。
        val shortfall = gAmount - accepted
        if (shortfall > 0) refund(from, gKey, shortfall, "destination rejected or unpaid")
        if (accepted > 0) ParticleToggle.work(sourceKey)
        io.github.zzzyyylllty.chotenfun.debug.DebugCore.transportItems.addAndGet(accepted.toLong())
        if (io.github.zzzyyylllty.chotenfun.debug.DebugCore.tracing) {
            io.github.zzzyyylllty.chotenfun.debug.DebugCore.trace(
                "move $gKey x$accepted: ${from.id} -> ${to.id}" +
                    (if (shortfall > 0) " (退回 $shortfall)" else "")
            )
        }
        return accepted
    }

    /**
     * 只读: 来源节点所在电力网络池当前存量 (不扣电)。
     *
     * 用于在 [move] 里预算本次能搬多少件。返回 0 表示电网不可用/断网/缺中枢。
     */
    fun availableEnergy(sourceKey: CargoNodeKey): Long {
        val manager = PowerNodeBridge.manager ?: return 0L
        val cargoNet = CargoNetworkManager.network(sourceKey) ?: return 0L
        if (!cargoNet.isUsable) return 0L
        val hub = cargoNet.nodes().firstOrNull { it.type == CargoNodeType.HUB } ?: return 0L
        val powerNet = manager.network(PowerNodeKey(hub.key.worldId, hub.key.x, hub.key.y, hub.key.z)) ?: return 0L
        if (!powerNet.isUsable) return 0L
        return ChoTenFun.powerGridEnergy.stored(powerNet.identity)
    }

    /**
     * 退回物品到来源端点。
     *
     * 退回可能因来源已满而失败 —— 此时**绝不能静默丢弃**, 否则物品凭空消失。
     * 这里尽力退还, 并对无法退还的部分打到警告日志, 便于管理员追查。
     */
    private fun refund(from: CargoStorage, key: String, amount: Int, reason: String) {
        if (amount <= 0) return
        val back = runCatching { from.refundInsert(key, amount) }.getOrDefault(0)
        val lost = amount - back
        if (lost > 0) {
            warning("[ChoTenFuns] Cargo refund failed ($reason): $lost x $key could not be returned to ${from.id}")
        }
    }

    /**
     * 从来源节点所在物流网络的**中枢**接入的电力网络池计费。
     * 中枢 = 电力 consumer; 物流网无效 (缺中枢/冻结) 或中枢未接电网 -> 0 (停摆)。
     */
    fun drawEnergy(sourceKey: CargoNodeKey, amount: Long): Long {
        if (amount <= 0L) return 0L
        val manager = PowerNodeBridge.manager ?: return 0L
        val cargoNet = CargoNetworkManager.network(sourceKey) ?: return 0L
        if (!cargoNet.isUsable) return 0L
        val hub = cargoNet.nodes().firstOrNull { it.type == CargoNodeType.HUB } ?: return 0L
        val powerNet = manager.network(PowerNodeKey(hub.key.worldId, hub.key.x, hub.key.y, hub.key.z)) ?: return 0L
        if (!powerNet.isUsable) return 0L
        return ChoTenFun.powerGridEnergy.draw(powerNet.identity, amount)
    }

    private const val EXACT = "stack64:"

    fun buildItem(key: String, amount: Int): org.bukkit.inventory.ItemStack? {
        if (!key.startsWith(EXACT)) return MachineItemKeys.build(key, amount)
        return runCatching {
            org.bukkit.inventory.ItemStack.deserializeBytes(java.util.Base64.getDecoder().decode(key.substring(EXACT.length)))
                .also { it.amount = amount }
        }.getOrNull()
    }

    /** 可按注册模板重建的物品沿用旧 key，其他物品用完整的单件快照区分。 */
    fun itemKeyOf(stack: org.bukkit.inventory.ItemStack): String? {
        if (stack.type.isAir) return null
        val id = MachineItemKeys.keyOf(stack)
        if (id != null && MachineItemKeys.build(id, 1)?.isSimilar(stack) == true) return id
        val single = stack.clone().also { it.amount = 1 }
        return EXACT + java.util.Base64.getEncoder().encodeToString(single.serializeAsBytes())
    }

    fun isPlainStack(stack: org.bukkit.inventory.ItemStack): Boolean = !stack.type.isAir
    fun isRebuildable(key: String): Boolean = buildItem(key, 1) != null
}
