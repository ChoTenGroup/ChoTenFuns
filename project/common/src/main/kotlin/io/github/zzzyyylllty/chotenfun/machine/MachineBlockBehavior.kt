package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.ChoTenFun
import io.github.zzzyyylllty.chotenfun.item.ItemKeys
import io.github.zzzyyylllty.chotenfun.item.getChoTenId
import io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge
import net.momirealms.craftengine.bukkit.block.behavior.BukkitBlockBehavior
import net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine
import net.momirealms.craftengine.bukkit.util.BlockStateUtils
import net.momirealms.craftengine.bukkit.util.LocationUtils
import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.block.ImmutableBlockState
import net.momirealms.craftengine.core.block.behavior.BlockBehavior
import net.momirealms.craftengine.core.block.behavior.BlockBehaviorFactory
import net.momirealms.craftengine.core.block.behavior.EntityBlock
import net.momirealms.craftengine.core.block.entity.BlockEntity
import net.momirealms.craftengine.core.block.entity.BlockEntityController
import net.momirealms.craftengine.core.block.entity.tick.BlockEntityTicker
import net.momirealms.craftengine.core.entity.player.InteractionResult
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.core.util.Key
import net.momirealms.craftengine.core.world.BlockPos
import net.momirealms.craftengine.core.world.CEWorld
import net.momirealms.craftengine.core.world.context.UseOnContext
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import net.momirealms.craftengine.libraries.nbt.ListTag
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import taboolib.common.platform.function.warning
import java.util.UUID

/**
 * 机器方块行为 (CE 行为注册表 - 实现顺序第 1 步的 CE 侧)。
 *
 * 外部 CE 方块定义通过以下方式接入:
 * ```yaml
 * behavior:
 *   type: chotenfun:machine
 *   machine: electric_furnace   # 机器定义 id (dataFolder/machines 目录下 yml)
 *   node_type: consumer         # 可选: 电网角色 (默认 consumer; none = 不接入电网)
 *   power_distance: 4           # 可选: 电网连接距离
 * ```
 *
 * 职责:
 *  - EntityBlock: 创建 [MachineBlockEntityController] (NBT 持久化 + ticker)
 *  - useWithoutItem: 右键打开机器 UI
 *  - 比较器: 输出缓存电力/输出槽填充比例
 *  - onLoad/onUnload: 机器实例注册表同步 (区块加载才运行)
 */
class MachineBlockBehavior private constructor(
    blockDefinition: BlockDefinition,
    val machineId: String,
    /** 电网角色 (CONSUMER/none); 机器默认作为耗电器接入电网 */
    val joinsGrid: Boolean = true,
) : BukkitBlockBehavior(blockDefinition), EntityBlock {

    companion object {
        const val TYPE = "chotenfun:machine"
        val FACTORY: BlockBehaviorFactory<BlockBehavior> = Factory()

        /**
         * 掉落机器全部内容: 先回写菜单点击并关界面, 再掉槽内物品与滞留产物。
         * 掉落后清空 pending, 重复调用不会二次掉落。
         */
        fun dropContents(machine: MachineInstance, world: World, pos: BlockPos) {
            // 关闭该机器的所有视图 (forget 内部先回写已结算的点击): 否则玩家稍后
            // 关闭菜单时会把视图内容回写进已注销的库存, 凭空"复活"已掉落的物品。
            MachineMenus.forget(machine.key)
            MachineInventoryAdapter.dropAll(machine, world, pos)
            // 完工未落槽的滞留产物也掉落 (否则随实例注销凭空消失)
            val dropLocation = Location(world, pos.x() + 0.5, pos.y() + 0.5, pos.z() + 0.5)
            listOfNotNull(machine.state.pendingOutput, machine.state.pendingByproduct).forEach { pending ->
                MachineItemKeys.build(pending.key, pending.amount)?.let { stack ->
                    runCatching { world.dropItemNaturally(dropLocation, stack) }
                }
            }
            machine.state.pendingOutput = null
            machine.state.pendingByproduct = null
        }
    }
    @Volatile
    private var controllerId: Int = 0

    // --- EntityBlock ---

    override fun initControllerId(id: Int) {
        this.controllerId = id
    }

    override fun createBlockEntityController(blockEntity: BlockEntity): BlockEntityController =
        MachineBlockEntityController(blockEntity, this)

    // --- 交互: 右键打开 UI ---

    override fun useWithoutItem(context: UseOnContext, state: ImmutableBlockState): InteractionResult {
        val player = context.getPlayer() ?: return InteractionResult.SUCCESS_AND_CANCEL
        val pos = context.getClickedPos()
        val bukkitWorld = context.getLevel().platformWorld() as? World
            ?: return InteractionResult.FAIL
        val bukkitPlayer = player.platformPlayer() as? Player ?: return InteractionResult.FAIL
        // 反盗版检查 (与 CE 自身容器一致)
        val location = Location(bukkitWorld, pos.x().toDouble(), pos.y().toDouble(), pos.z().toDouble())
        val allowed = runCatching {
            BukkitCraftEngine.instance().antiGriefProvider()
                .test(bukkitPlayer, net.momirealms.craftengine.libraries.antigrieflib.Flag.OPEN_CONTAINER, location)
        }.getOrDefault(true)
        if (!allowed) return InteractionResult.SUCCESS_AND_CANCEL
        val key = io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(bukkitWorld.uid.toString(), pos.x(), pos.y(), pos.z())
        val machine = MachineRegistry.get(key)
        if (machine == null) {
            warning("[ChoTenFuns] Machine block at $key has no live instance (chunk not activated?)")
            return InteractionResult.FAIL
        }
        MachineProcessor.wake(machine)
        MachineScheduler.enqueue(machine)
        // UI 打开必须主线程; CE 回调在主线程, 但保守 submit
        taboolib.common.platform.function.submit {
            runCatching { MachineMenus.open(bukkitPlayer, machine) }
                .onFailure { warning("[ChoTenFuns] Failed to open machine UI: ${it.message}") }
        }
        return InteractionResult.SUCCESS_AND_CANCEL
    }

    // --- 比较器输出: 机器内部缓存电力比例 (0-15) ---

    override fun hasAnalogOutputSignal(thisBlock: Any?, args: Array<out Any?>): Boolean = true

    override fun getAnalogOutputSignal(thisBlock: Any?, args: Array<out Any?>): Int {
        val world = args.getOrNull(1) ?: return 0
        val posArg = args.getOrNull(2) ?: return 0
        val pos = LocationUtils.fromBlockPos(posArg)
        val bukkitWorld = LevelWorld(world) ?: return 0
        val machine = MachineRegistry.get(
            io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(bukkitWorld.uid.toString(), pos.x(), pos.y(), pos.z())
        ) ?: return 0
        val def = machine.definition ?: return 0
        return when (def.comparatorFill) {
            "output" -> {
                val slots = machine.slotMap
                val outSlots = slots.byRole(SlotRole.OUTPUT)
                if (outSlots.isEmpty()) return 0
                var filled = 0f
                for (slot in outSlots) {
                    val amount = machine.access.itemAmount(slot.index)
                    if (amount > 0) filled += amount.toFloat() / 64f
                }
                filled /= outSlots.size
                (filled * 15f).toInt().coerceIn(0, 15)
            }
            // energy (默认)
            else -> {
                val cap = def.energyCapacity
                if (cap <= 0) return 0
                ((machine.state.storedEnergy.toFloat() / cap) * 15f).toInt().coerceIn(0, 15)
            }
        }
    }

    // --- 破坏: 注销实例 (物品掉落由 CE 方块定义的 loot 处理; 槽内物品返还掉落) ---

    override fun affectNeighborsAfterRemoval(thisBlock: Any?, args: Array<out Any?>) {
        super.affectNeighborsAfterRemoval(thisBlock, args)
        // 版本化的参数布局 (见 CE BlockBehavior.affectNeighborsAfterRemoval):
        //   1.20 - 1.21.4: [1]=Level [2]=pos
        //   1.21.5+     : [1]=ServerLevel [2]=pos
        // 两种情况一致, 且与 CE 自身的 SimpleStorageBlockBehavior / PressurePlate 取法相同。
        val world = args.getOrNull(1) ?: return
        val posArg = args.getOrNull(2) ?: return
        val pos = runCatching { LocationUtils.fromBlockPos(posArg) }.getOrNull() ?: return
        val bukkitWorld = LevelWorld(world) ?: return
        val key = io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(bukkitWorld.uid.toString(), pos.x(), pos.y(), pos.z())
        // 兜底: 正常情况下 CE 在写方块状态时已先调 controller.onRemove() 完成
        // 掉落并注销 (见 MachineBlockEntityController.onRemove), 此处实例一般已不在。
        MachineRegistry.get(key)?.let { dropContents(it, bukkitWorld, pos) }
        MachineRegistry.unregister(key)
    }

    private class Factory : BlockBehaviorFactory<BlockBehavior> {
        override fun create(block: BlockDefinition, section: ConfigSection): BlockBehavior {
            val machineId = section.getString("machine")?.trim()?.takeIf { it.isNotEmpty() }
            if (machineId == null) {
                warning("[ChoTenFuns] Machine behavior in block '${block.id().asString()}' is missing the 'machine' key - block will be inert")
                return InertMachineBlockBehavior(block)
            }
            val nodeTypeRaw = section.getString("node_type", "consumer") ?: "consumer"
            val joinsGrid = !nodeTypeRaw.equals("none", ignoreCase = true)
            return MachineBlockBehavior(block, machineId.substringAfter(':'), joinsGrid)
        }
    }
}

/** machine 键缺失时的占位行为 (保持 CE 配置可解析)。 */
class InertMachineBlockBehavior(blockDefinition: BlockDefinition) : BukkitBlockBehavior(blockDefinition)

/** NMS Level -> Bukkit World。 */
private fun LevelWorld(level: Any): World? = runCatching {
    net.momirealms.craftengine.proxy.minecraft.world.level.LevelProxy.INSTANCE.getWorld(level) as? World
}.getOrNull()

// --------------------------------------------------------------------------- //

/**
 * 机器方块实体控制器: NBT 持久化 + 库存 + ticker 装配。
 */
class MachineBlockEntityController(
    blockEntity: BlockEntity,
    private val behavior: MachineBlockBehavior,
) : BlockEntityController(blockEntity) {

    /** 机器库存 (Bukkit Inventory, holder 指回控制器)。 */
    private val inventory: Inventory = Bukkit.createInventory(MachineInventoryHolder(), MachineMenuLayout.SIZE, " ")
    private var live: MachineInstance? = null

    // --- 库存访问 ---

    fun inventory(): Inventory = inventory

    // --- 生命周期 ---

    override fun onLoad() {
        val world = blockEntity.world ?: return
        val platformWorld = world.world.platformWorld() as? World ?: return
        val key = io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(
            platformWorld.uid.toString(), blockEntity.pos.x(), blockEntity.pos.y(), blockEntity.pos.z()
        )
        // 电网注册: 发电机类机器以 GENERATOR 角色接入, 其余为 CONSUMER。
        if (behavior.joinsGrid) {
            val nodeType = if (MachineDefinitionRegistry.find(behavior.machineId)?.type?.isGenerator == true) {
                io.github.zzzyyylllty.chotenfun.power.PowerNodeType.GENERATOR
            } else {
                io.github.zzzyyylllty.chotenfun.power.PowerNodeType.CONSUMER
            }
            PowerNodeBridge.registerMachineNode(key, nodeType)
        }
        val instance = MachineInstance(
            key = key,
            machineId = behavior.machineId,
            access = MachineInventoryAdapter(this),
            environment = BukkitMachineEnvironment,
        )
        val registered = MachineRegistry.register(instance)
        if (registered) {
            live = instance
        } else {
            // 重复注册 (区块重载回调缺失等异常路径): 采纳已有实例,
            // 保证 ticker 与 saveCustomData 仍然指向一个活实例。
            live = MachineRegistry.get(key) ?: instance
        }
        live?.let {
            // 采纳活实例时跳过 pendingState: 那是本次反序列化的旧快照,
            // 覆盖到活实例上会回滚它更新的运行时状态; 直接丢弃。
            if (registered) consumePendingState(it) else pendingState = null
            // 调试标记: 只有本次新注册才采纳存档值 (采纳活实例时内存表已是最新)
            if (registered) {
                pendingDebugMark?.let { mark -> io.github.zzzyyylllty.chotenfun.debug.DebugState.load(mark, true) }
            }
            pendingDebugMark = null
            // 运行时状态的落盘钩子: 调度器每 ctick 在状态真的变化时回调它,
            // 把本区块标记为需要保存 (否则库存/进度永远不写盘)。
            it.persistHook = { markDirty() }
            MachineScheduler.enqueue(it)
        }
    }

    override fun onUnload() {
        val world = blockEntity.world ?: return
        val platformWorld = world.world.platformWorld() as? World ?: return
        val key = io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(
            platformWorld.uid.toString(), blockEntity.pos.x(), blockEntity.pos.y(), blockEntity.pos.z()
        )
        if (behavior.joinsGrid) PowerNodeBridge.unregisterMachineNode(key)
        // 区块卸载/停服: 实例注销 (进度/能量在 saveCustomData 落盘)
        MachineRegistry.unregister(key)
        live = null
        // 关掉玩家身上的机器菜单视图 (玩家看的是 TabooLib 虚库存, 不是本控制器
        // 库存; 只关 inventory.viewers 是空操作, 会留下幽灵菜单+待回写状态)
        runCatching { MachineMenus.forget(key) }
        runCatching { inventory.viewers.toList().forEach { it.closeInventory() } }
    }

    /**
     * 方块被**移除/替换** (CE `WorldStorageInjector.removeBlockEntity` 的 `preRemove`)。
     *
     * 掉落必须在这里做: CE 在原版 `setBlockState` 内就先 `preRemove()` 再
     * `chunk.removeBlockEntity(pos)` (-> [onUnload] 注销实例), 早于方块行为的
     * `affectNeighborsAfterRemoval`; 等到那里注册表已查不到实例, 库存会全部消失。
     * 注销等清理仍统一由随后的 [onUnload] 负责。
     */
    override fun onRemove() {
        val world = blockEntity.world ?: return
        val platformWorld = world.world.platformWorld() as? World ?: return
        // 方块被永久移除: 清理调试标记, 避免 DebugState 留下幽灵条目
        // (区块卸载只走 onUnload, 不会触发这里, 存档标记仍然保留)
        io.github.zzzyyylllty.chotenfun.debug.DebugState.forget(
            io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(
                platformWorld.uid.toString(), blockEntity.pos.x(), blockEntity.pos.y(), blockEntity.pos.z()
            )
        )
        val instance = live ?: return
        MachineBlockBehavior.dropContents(instance, platformWorld, blockEntity.pos)
    }

    // --- 每 tick: 把机器交给调度器 (按需 tick 的入口) ---

    override fun <C : BlockEntityController> createBlockEntityTicker(
        world: CEWorld,
        blockState: ImmutableBlockState
    ): BlockEntityTicker<C> {
        return BlockEntityController.createTickerHelper(
            BlockEntityTicker<MachineBlockEntityController> { _, _, _, controller -> controller.onTick() }
        )
    }

    fun onTick() {
        val instance = live ?: return
        // 休眠/暂停机器不再入队 (空闲自动关闭的收益); 交互/命令会唤醒
        if (instance.state.off || instance.state.paused) return
        MachineScheduler.enqueue(instance)
    }

    /**
     * 把本方块所在区块标记为"需要保存"。
     *
     * CE 只在区块的 unsaved 标志为真时才调用 `saveCustomData`
     * (`BukkitWorldManager.handleChunkUnload:529-532`, `CEWorld.saveChunks:100-112`),
     * 而该标志只由**方块状态**变化 (`CEChunk.setBlockState:763`) 或显式
     * `CEWorld.blockEntityChanged` (`:307-312`) 置位。机器的库存/在制任务/
     * 燃烧进度都只写在自定义 NBT 里, 不动方块 —— 不主动标记的话, 玩家放好物品
     * 就退出/重启, 整个机器的库存与进度都会丢失 (只剩"放置那一刻"的空机器)。
     *
     * 只在**状态真的变化**时调用 (见各调用点), 避免每 tick 都把区块变脏。
     */
    fun markDirty() {
        runCatching { blockEntity.world?.blockEntityChanged(blockEntity.pos) }
    }

    // --- NBT 持久化 ---

    override fun saveCustomData(data: CompoundTag) {
        val instance = live ?: return
        // 保存前先关掉所有看着这台机器库存的界面 (对照 CE 参考实现
        // `SimpleStorageBlockEntityController.saveCustomData:54-56` 的做法)。
        // 不关的话, 区块卸载/服务器保存时玩家停在一个已失效的容器上,
        // 后续点击落在幽灵界面里, 且该视图还可能被回写进新实例 (刷物品)。
        //
        // 例外: 机器菜单是 TabooLib 虚库存, 自动保存/`/save-all` 也会走到这里,
        // 机器运行时区块几乎总是脏的 —— 不能每次保存都踢掉玩家的菜单。只把
        // 已结算的点击回写控制器 (保证存进 NBT 的是最新库存), 不关界面;
        // 区块真正卸载时由 onUnload 的 forget 关闭。
        runCatching { MachineMenus.flush(instance.key) }
        runCatching { inventory.viewers.toList().forEach { it.closeInventory() } }
        val stateMap = MachineCodec.serialize(instance.state)
        val root = CompoundTag()
        root.putLong("energy", asLong(stateMap["energy"]))
        root.putBoolean("paused", stateMap["paused"] == true)
        root.putString("redstone", stateMap["redstone"]?.toString() ?: "ignore")
        root.putBoolean("auto-output", stateMap["auto-output"] == true)
        root.putString("status", stateMap["status"]?.toString() ?: "idle")
        root.putLong("idle-ticks", asLong(stateMap["idle-ticks"]))
        root.putBoolean("off", stateMap["off"] == true)
        // 产能缓冲/累计发电 (小数产能的分数部分, 不落盘会在区块卸载时丢失)
        (stateMap["production"] as? Number)?.let { root.putDouble("production", it.toDouble()) }
        root.putLong("generated", asLong(stateMap["generated"]))
        // job (含产物快照: 缺失会导致重启后按配方回查, 配方被改/删则产物错乱)
        (stateMap["job"] as? Map<*, *>)?.let { jobMap ->
            val job = CompoundTag()
            job.putString("recipe", jobMap["recipe"]?.toString() ?: "")
            job.putLong("progress", asLong(jobMap["progress"]))
            job.putLong("total", asLong(jobMap["total"]))
            job.putLong("per-tick", asLong(jobMap["per-tick"]))
            job.putLong("production-per-tick", asLong(jobMap["production-per-tick"]))
            (jobMap["output"] as? Map<*, *>)?.let { job.put("output", itemTag(it)) }
            (jobMap["byproduct"] as? Map<*, *>)?.let { job.put("byproduct", itemTag(it)) }
            root.put("job", job)
        }
        // 燃烧状态 (燃料/剩余/总时长/每 tick 发电/承诺产物)
        (stateMap["burn"] as? Map<*, *>)?.let { burnMap ->
            val burn = CompoundTag()
            burn.putString("fuel", burnMap["fuel"]?.toString() ?: "")
            burn.putLong("remaining", asLong(burnMap["remaining"]))
            burn.putLong("total", asLong(burnMap["total"]))
            burn.putLong("generation", asLong(burnMap["generation"]))
            (burnMap["output"] as? Map<*, *>)?.let { burn.put("output", itemTag(it)) }
            (burnMap["byproduct"] as? Map<*, *>)?.let { burn.put("byproduct", itemTag(it)) }
            root.put("burn", burn)
        }
        // 待输出
        (stateMap["pending-output"] as? Map<*, *>)?.let { root.put("pending-output", itemTag(it)) }
        (stateMap["pending-byproduct"] as? Map<*, *>)?.let { root.put("pending-byproduct", itemTag(it)) }
        // 库存: 非空槽位列表 (key + count); 带 meta 的物品额外存 Paper 序列化字节,
        // 保证附魔/名字/损伤等跨存档还原 (字节解析失败时回退 key+count)。
        val slots = ListTag()
        for (index in 0 until inventory.size) {
            val stack = inventory.getItem(index) ?: continue
            if (stack.type.isAir || stack.amount <= 0) continue
            val tag = CompoundTag()
            tag.putInt("slot", index)
            tag.putString("id", MachineItemKeys.keyOf(stack) ?: stack.type.name.lowercase())
            tag.putInt("count", stack.amount)
            if (stack.hasItemMeta()) {
                runCatching { stack.serializeAsBytes() }.getOrNull()?.let { bytes ->
                    tag.putByteArray("paper", bytes)
                }
            }
            slots.addTag(slots.size, tag)
        }
        root.put("items", slots)
        // 调试标记: 让 `/ctfdebug mark` 的标记跨重启存活 (排查周期性问题必需)
        if (io.github.zzzyyylllty.chotenfun.debug.DebugState.shouldPersist(instance.key)) {
            root.putBoolean("debug", true)
        }
        data.put("chotenfun_machine", root)
    }

    override fun loadCustomData(data: CompoundTag) {
        val root = data.getCompound("chotenfun_machine") ?: return
        if (root.isEmpty) return
        val state = MachineState()
        val map = HashMap<String, Any>()
        map["energy"] = root.getLong("energy", 0L)
        map["paused"] = root.getBoolean("paused", false)
        map["redstone"] = root.getString("redstone", "ignore")
        map["auto-output"] = root.getBoolean("auto-output", false)
        map["status"] = root.getString("status", "idle")
        map["idle-ticks"] = root.getLong("idle-ticks", 0L)
        map["off"] = root.getBoolean("off", false)
        map["production"] = root.getDouble("production", 0.0)
        map["generated"] = root.getLong("generated", 0L)
        root.getCompound("job")?.takeIf { !it.isEmpty }?.let { jobTag ->
            val jobMap = HashMap<String, Any>()
            jobMap["recipe"] = jobTag.getString("recipe", "")
            jobMap["progress"] = jobTag.getLong("progress", 0L)
            jobMap["total"] = jobTag.getLong("total", 1L)
            jobMap["per-tick"] = jobTag.getLong("per-tick", 0L)
            jobMap["production-per-tick"] = jobTag.getLong("production-per-tick", 1L)
            jobTag.getCompound("output")?.takeIf { !it.isEmpty }?.let {
                jobMap["output"] = mapOf("key" to it.getString("key", ""), "amount" to it.getInt("amount", 1))
            }
            jobTag.getCompound("byproduct")?.takeIf { !it.isEmpty }?.let {
                jobMap["byproduct"] = mapOf("key" to it.getString("key", ""), "amount" to it.getInt("amount", 1))
            }
            map["job"] = jobMap
        }
        root.getCompound("burn")?.takeIf { !it.isEmpty }?.let { burnTag ->
            val burnMap = HashMap<String, Any>()
            burnMap["fuel"] = burnTag.getString("fuel", "")
            burnMap["remaining"] = burnTag.getLong("remaining", 0L)
            burnMap["total"] = burnTag.getLong("total", 1L)
            burnMap["generation"] = burnTag.getLong("generation", 0L)
            burnTag.getCompound("output")?.takeIf { !it.isEmpty }?.let {
                burnMap["output"] = mapOf("key" to it.getString("key", ""), "amount" to it.getInt("amount", 1))
            }
            burnTag.getCompound("byproduct")?.takeIf { !it.isEmpty }?.let {
                burnMap["byproduct"] = mapOf("key" to it.getString("key", ""), "amount" to it.getInt("amount", 1))
            }
            map["burn"] = burnMap
        }
        root.getCompound("pending-output")?.takeIf { !it.isEmpty }?.let { po ->
            map["pending-output"] = mapOf("key" to po.getString("key", ""), "amount" to po.getInt("amount", 1))
        }
        root.getCompound("pending-byproduct")?.takeIf { !it.isEmpty }?.let { pb ->
            map["pending-byproduct"] = mapOf("key" to pb.getString("key", ""), "amount" to pb.getInt("amount", 1))
        }
        MachineCodec.deserialize(map, state)
        // 延迟到 onLoad 建 instance 后应用: 存到待应用字段
        pendingState = state
        // 调试标记恢复 (读不出来 = 未标记)
        runCatching {
            val world = blockEntity.world?.world?.platformWorld() as? World
            if (world != null && root.getBoolean("debug", false)) {
                pendingDebugMark = io.github.zzzyyylllty.chotenfun.power.PowerNodeKey(
                    world.uid.toString(), blockEntity.pos.x(), blockEntity.pos.y(), blockEntity.pos.z(),
                )
            }
        }
        // 库存恢复: 优先 Paper 字节 (完整 meta), 失败/缺失回退 key+count
        val items = root.getList("items") ?: return
        // 存档槽位越界 (reload 缩行) 的物品不丢弃, 收集后掉落在方块位置
        val layout = MachineDefinitionRegistry.find(behavior.machineId)?.let(MachineDefinitionRegistry::slotMap)
        val overflow = ArrayList<ItemStack>()
        for (i in 0 until items.size) {
            val tag = items.get(i) as? CompoundTag ?: continue
            val index = tag.getInt("slot", -1)
            val id = tag.getString("id", "")
            val count = tag.getInt("count", 0)
            if (index < 0 || id.isEmpty() || count <= 0) continue
            val stack = runCatching { ItemStack.deserializeBytes(tag.getByteArray("paper")) }
                .getOrNull()
                ?: MachineItemKeys.build(id, count)
                ?: continue
            stack.amount = count.coerceIn(1, stack.maxStackSize)
            if (index >= inventory.size || layout?.isKnownSlot(index) == false) {
                overflow.add(stack)
            } else {
                inventory.setItem(index, stack)
            }
        }
        if (overflow.isNotEmpty()) {
            // CE 的加载顺序: `DefaultBlockEntitySerializer.deserialize` 调 loadCustomData
            // (`DefaultBlockEntitySerializer.java:34-35`), **之后** `CEChunk.setBlockEntity`
            // 才 `blockEntity.setWorld(...)` (`CEChunk.java:92` -> `:684`)。
            // 所以这里 blockEntity.world 必定还是 null, 当场掉落是不可能的。
            // 早前直接判 null 就丢弃 -> 每次 reload 缩行时越界槽位的物品凭空消失。
            // 现在改为暂存, 等 onLoad/onTick 拿到世界后再掉落。
            pendingOverflow.addAll(overflow)
            requestOverflowFlush()
        }
    }

    /**
     * 越界槽位的待掉落物品 (loadCustomData 阶段世界还不可用, 先攒着)。
     *
     * 用线程安全容器: loadCustomData 可能跑在区块加载线程, 掉落必须在主线程。
     */
    private val pendingOverflow = java.util.concurrent.ConcurrentLinkedQueue<ItemStack>()

    /** 标记需要在主线程掉落越界物品 (onTick 里消费)。 */
    @Volatile
    private var overflowFlushPending = false

    private fun requestOverflowFlush() {
        overflowFlushPending = true
        // onTick 每条 ctick 都会来, 由它兜底; 这里再争取一次立即掉落 (主线程时)。
        runCatching { flushOverflow() }
    }

    /**
     * 把越界物品掉落在方块位置; 无世界时保持待掉落。
     * @return true = 已全部处理完
     */
    private fun flushOverflow(): Boolean {
        if (pendingOverflow.isEmpty()) {
            overflowFlushPending = false
            return true
        }
        val world = (blockEntity.world?.world?.platformWorld() as? World)
            ?: runCatching { blockEntity.pos.let { Bukkit.getWorld(blockEntity.world!!.uuid()) } }.getOrNull()
            ?: return false
        if (!Bukkit.isPrimaryThread()) return false
        val location = Location(
            world,
            blockEntity.pos.x() + 0.5, blockEntity.pos.y() + 0.5, blockEntity.pos.z() + 0.5
        )
        while (true) {
            val stack = pendingOverflow.poll() ?: break
            val ok = runCatching { world.dropItemNaturally(location, stack) }.isSuccess
            if (!ok) {
                // 掉落失败: 放回队列重试, 避免静默丢失
                pendingOverflow.add(stack)
                warning("[ChoTenFuns] Machine at ${blockEntity.pos} failed to drop overflow stack, will retry")
                return false
            }
        }
        overflowFlushPending = false
        return true
    }

    /** loadCustomData 先到 (区块反序列化), onLoad 后到 (激活) -> 暂存应用。 */
    private var pendingState: MachineState? = null

    /** 存档里的调试标记 (loadCustomData 暂存, onLoad 新注册时采纳)。 */
    private var pendingDebugMark: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey? = null

    internal fun consumePendingState(into: MachineInstance) {
        pendingState?.let { saved ->
            into.state.storedEnergy = saved.storedEnergy
            into.state.paused = saved.paused
            into.state.redstoneMode = saved.redstoneMode
            into.state.autoOutput = saved.autoOutput
            into.state.idleTicks = saved.idleTicks
            into.state.off = saved.off
            into.state.job = saved.job
            into.state.pendingOutput = saved.pendingOutput
            into.state.pendingByproduct = saved.pendingByproduct
            // 进行中任务的产物快照: 不恢复会在完工时退化为按配方回查
            into.state.recipeOutput = saved.recipeOutput
            into.state.recipeByproduct = saved.recipeByproduct
            // 燃烧状态与产能缓冲/累计发电 (遗漏会在区块重载时丢燃烧进度与小数产能)
            into.state.burn = saved.burn
            into.state.productionBuffer = saved.productionBuffer
            into.state.generatedTotal = saved.generatedTotal
        }
        pendingState = null
    }

    private fun itemTag(map: Map<*, *>): CompoundTag {
        val tag = CompoundTag()
        tag.putString("key", map["key"]?.toString() ?: "")
        tag.putInt("amount", asLong(map["amount"]).toInt())
        return tag
    }

    private fun asLong(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        else -> 0L
    }

    // --- InventoryHolder 桥 ---

    inner class MachineInventoryHolder : InventoryHolder {
        override fun getInventory(): Inventory = inventory
    }
}

/** Bukkit 机器环境: 电网取电 + 电网发电 + 红石/日照读取。 */
internal object BukkitMachineEnvironment : MachineEnvironment {

    override fun drawFromGrid(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey, amount: Long): Long {
        if (amount <= 0) return 0L
        val manager = io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.manager ?: return 0L
        val network = manager.network(key) ?: return 0L
        if (!network.isUsable) return 0L
        return ChoTenFun.powerGridEnergy.draw(network.identity, amount)
    }

    override fun generateToGrid(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey, amount: Long): Long {
        if (amount <= 0L) return 0L
        val manager = io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.manager ?: return 0L
        val network = manager.network(key) ?: return 0L
        if (!network.isUsable) return 0L
        return ChoTenFun.powerGridEnergy.deposit(network.identity, amount)
    }

    override fun canAcceptGeneration(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey): Boolean {
        val manager = io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.manager ?: return false
        val network = manager.network(key) ?: return false
        if (!network.isUsable) return false
        return ChoTenFun.powerGridEnergy.freeCapacity(network.identity) > 0L
    }

    override fun isRedstonePowered(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey): Boolean? {
        val world = runCatching { Bukkit.getWorld(UUID.fromString(key.worldId)) }.getOrNull() ?: return null
        return runCatching {
            world.getBlockAt(key.x, key.y, key.z).isBlockIndirectlyPowered
        }.getOrNull()
    }

    /** 世界 UUID -> Bukkit 世界名 (world / world_nether / world_the_end); 解析失败原样返回。 */
    override fun worldName(worldId: String): String =
        runCatching { Bukkit.getWorld(UUID.fromString(worldId))?.name }.getOrNull() ?: worldId

    /**
     * 日照系数 (0.0 - 1.0), 供太阳能发电机使用。null = 无法读取。
     *
     * 判定规则 (与 plan/电力机器.md 的"上方不能有完整方块遮挡"一致):
     *  - 非主世界/末地之外的下界永远无日照
     *  - 用 `getHighestBlockYAt` 判定遮挡: 机器上方存在任何方块即视为被遮挡
     *  - 天空光照等级最高 15, 按 `skyLight / 15.0` 线性转换成系数
     *  - 夜间由配置的 night-factor 兜底 (默认 0)
     *
     * 注意: 这里读的是**方块光照**而非时间, 因此雷雨/遮蔽结构会自动生效。
     */
    override fun solarFactor(key: io.github.zzzyyylllty.chotenfun.power.PowerNodeKey): Double? {
        val world = runCatching { Bukkit.getWorld(UUID.fromString(key.worldId)) }.getOrNull() ?: return null
        return runCatching {
            // 下界环境无天空光照 (维度有 CEILING), 直接 0。
            if (world.environment == World.Environment.NETHER) {
                return@runCatching 0.0
            }
            // 上方被任何方块遮挡 -> 无日照。
            val highest = world.getHighestBlockYAt(key.x, key.z)
            if (highest > key.y) {
                return@runCatching 0.0
            }
            // 读取机器上方一格的天空光照（机器方块本身是实心方块，内部光照为0）
            val blockAbove = world.getBlockAt(key.x, key.y + 1, key.z)
            val skyLight = blockAbove.lightFromSky
            (skyLight / 15.0).coerceIn(0.0, 1.0)
        }.getOrNull()
    }
}

/** 物品 key 与 ItemStack 互转 (material:XXX / chotenfuns:xxx / <provider>:<id>)。 */
object MachineItemKeys {

    fun keyOf(stack: ItemStack): String? = ItemKeys.keyStringOf(stack)

    /** 按 key 构建 ItemStack; 未知 key 返回 null。 */
    fun build(key: String, amount: Int): ItemStack? = ItemKeys.build(key, amount)

    /** 构建 (带玩家上下文, 供依赖玩家变量的外部物品使用)。 */
    fun build(key: String, amount: Int, player: org.bukkit.entity.Player?): ItemStack? =
        ItemKeys.build(key, amount, player)
}
