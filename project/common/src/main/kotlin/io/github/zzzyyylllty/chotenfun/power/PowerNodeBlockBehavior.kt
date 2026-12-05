package io.github.zzzyyylllty.chotenfun.power

import net.momirealms.craftengine.bukkit.block.behavior.BukkitBlockBehavior
import net.momirealms.craftengine.bukkit.util.BlockStateUtils
import net.momirealms.craftengine.bukkit.util.LocationUtils
import net.momirealms.craftengine.core.block.BlockDefinition
import net.momirealms.craftengine.core.block.ImmutableBlockState
import net.momirealms.craftengine.core.block.behavior.BlockBehavior
import net.momirealms.craftengine.core.block.behavior.BlockBehaviorFactory
import net.momirealms.craftengine.core.block.behavior.EntityBlock
import net.momirealms.craftengine.core.block.entity.BlockEntity
import net.momirealms.craftengine.core.block.entity.BlockEntityController
import net.momirealms.craftengine.core.plugin.config.ConfigSection
import net.momirealms.craftengine.proxy.minecraft.world.level.LevelProxy
import net.momirealms.craftengine.core.util.VersionHelper
import net.momirealms.craftengine.core.world.BlockPos
import net.momirealms.craftengine.core.world.CEWorld
import net.momirealms.craftengine.core.world.chunk.CEChunk
import net.momirealms.craftengine.libraries.nbt.CompoundTag
import org.bukkit.Bukkit
import org.bukkit.World
import taboolib.common.platform.function.info
import taboolib.common.platform.function.warning
import java.util.concurrent.atomic.AtomicInteger

/** CE behavior that binds an externally defined block to the power topology. */
class PowerNodeBlockBehavior private constructor(
    blockDefinition: BlockDefinition,
    val nodeType: PowerNodeType,
    /** 方块配置里显式写的 power_distance; null = 跟随 config.yml 默认值。 */
    private val explicitPowerDistance: Int?,
    val facing: String?,
    val generationRate: Long,
    val energyCapacity: Long
) : BukkitBlockBehavior(blockDefinition), EntityBlock {

    /**
     * 生效的连接距离。未显式配置时每次读取当前默认值 —— behavior 实例在 CE
     * 解析方块时就固化了, 若在那时把默认值抄进来, reload 改
     * `power.default-power-distance` 对已有节点永远不生效。
     */
    val powerDistance: Int
        get() = explicitPowerDistance ?: PowerBlockBehaviors.defaultPowerDistance

    companion object {
        const val TYPE = "chotenfun:power_node"
        val FACTORY: BlockBehaviorFactory<BlockBehavior> = Factory()
    }

    @Volatile
    private var controllerId: Int = -1  // -1 = 未初始化哨兵, 避免与 CE 合法 id 0 重叠

    // --- EntityBlock ---
    // CE only creates a BlockEntity for blocks whose behavior implements
    // EntityBlock (see AbstractBlockManager$BlockParser: getFirst(EntityBlock)
    // -> setHasBlockEntity, then initControllerId(0)). Without this interface
    // the controller below would never be constructed and chunk load/unload
    // would not register/unregister nodes - and node recovery after a restart
    // (blockEntities scan) would find nothing.

    override fun initControllerId(id: Int) {
        this.controllerId = id
    }

    override fun createBlockEntityController(blockEntity: BlockEntity): BlockEntityController =
        PowerNodeBlockEntityController(blockEntity, this)

    override fun onPlace(thisBlock: Any?, args: Array<out Any?>) {
        // 1.20 - 1.21.4: [0]=state [1]=Level [2]=pos [3]=oldState [4]=notify
        // 1.20.5+      : [0]=state [1]=Level [2]=pos [3]=oldState [4]=movedByPiston
        // 两种布局的 [1]/[2] 一致 (level, pos); CE 自身的 BlockReflections 也只匹配
        // 5 参 onPlace, 因此这里不按版本分支。
        val state = args.getOrNull(0) ?: return
        val world = args.getOrNull(1) ?: return
        val posArg = args.getOrNull(2) ?: return
        // 只有真正的自定义方块状态才注册: 原版覆盖 CE 方块状态下不产生节点。
        if (BlockStateUtils.getOptionalCustomBlockState(state).isEmpty) return
        val pos = runCatching { LocationUtils.fromBlockPos(posArg) }.getOrNull() ?: return
        PowerNodeBridge.register(world, pos, this)
    }

    // neighborChanged is intentionally NOT overridden: any adjacent block change
    // (redstone clocks, water flow, pistons) would trigger a full topology
    // recompute, while connectivity only depends on placement/removal of nodes.

    override fun affectNeighborsAfterRemoval(thisBlock: Any?, args: Array<out Any?>) {
        // Keep vanilla block-entity cleanup from the parent for 1.20-1.21.4.
        super.affectNeighborsAfterRemoval(thisBlock, args)
        // 参数布局随版本变化 (见 CE BlockBehavior.affectNeighborsAfterRemoval 文档):
        //   1.20 - 1.21.4: [0]=state [1]=Level [2]=pos [3]=oldState [4]=movedByPiston
        //   1.21.5+     : [0]=state [1]=ServerLevel [2]=pos [3]=movedByPiston
        // 两种布局下 [1]/[2] 都是 (level, pos), 因此这里无需分支 —— 但**绝不能**
        // 假定只有一种布局: 早前若按 1.21.5 的 4 参布局写死 [3] 取 pos, 在 1.20-1.21.4
        // 上就会把 oldState 当坐标用。保持 [1]/[2] 与 CE 自身行为 (PressurePlate/
        // SimpleStorage) 完全一致的取值方式。
        val world = args.getOrNull(1) ?: return
        val posArg = args.getOrNull(2) ?: return
        val pos = runCatching { LocationUtils.fromBlockPos(posArg) }.getOrNull() ?: return
        PowerNodeBridge.unregister(world, pos)
    }

    private class Factory : BlockBehaviorFactory<BlockBehavior> {
        override fun create(block: BlockDefinition, section: ConfigSection): BlockBehavior {
            val rawType = section.getString("node_type", "none")
            val type = PowerNodeType.parse(rawType)
            if (type == PowerNodeType.NONE && !rawType.isNullOrBlank() && !rawType.equals("none", ignoreCase = true)) {
                warning("[ChoTenFuns] Unknown node_type '$rawType' in block '${block.id().asString()}' - node will not participate in power topology")
            } else if (!type.usesBasicDistanceEdges && type != PowerNodeType.NONE) {
                // Known enum value that has no edge semantics yet (planar/solid matrix, remote)
                // - warn so configs don't silently no-op.
                warning("[ChoTenFuns] node_type '$rawType' in block '${block.id().asString()}' has no topology semantics yet and is ignored")
            }
            val distance = if (section.containsKey("power_distance")) {
                section.getInt("power_distance", 0).coerceAtLeast(0)
            } else {
                null
            }
            val facing = section.getString("facing")?.trim()?.takeIf { it.isNotEmpty() }
            // 发电机: 每 tick 注入电网池的能量; 电容: 贡献给电网池的储能上限。
            val generationRate = section.getLong("generation_rate", 0L).coerceAtLeast(0L)
            val energyCapacity = section.getLong("energy_capacity", 0L).coerceAtLeast(0L)
            if (type == PowerNodeType.GENERATOR && generationRate <= 0L) {
                warning("[ChoTenFuns] node_type 'generator' in block '${block.id().asString()}' has no generation_rate - it will not produce energy")
            }
            if (type == PowerNodeType.CAPACITOR && energyCapacity <= 0L) {
                warning("[ChoTenFuns] node_type 'capacitor' in block '${block.id().asString()}' has no energy_capacity - it will not store energy")
            }
            return if (PowerBlockBehaviors.powerEnabled) {
                PowerNodeBlockBehavior(block, type, distance, facing, generationRate, energyCapacity)
            } else {
                // No block entity: zero memory/save cost, no lifecycle callbacks.
                InertPowerNodeBlockBehavior(block)
            }
        }
    }
}

/**
 * Behavior used when `power.enabled` is false. Keeps CE config parsing happy
 * without allocating a block entity per node.
 */
class InertPowerNodeBlockBehavior(blockDefinition: BlockDefinition) : BukkitBlockBehavior(blockDefinition)

/** CE lifecycle callbacks are kept separate from the pure topology manager. */
object PowerNodeBridge {
    @Volatile
    var manager: PowerNetworkManager? = null

    fun register(world: Any, pos: BlockPos, behavior: PowerNodeBlockBehavior) {
        val worldId = worldId(world)
        if (worldId == null) {
            warning("[ChoTenFuns] Failed to resolve world for power node at ${pos.x()},${pos.y()},${pos.z()} - node will not participate in the power topology")
            return
        }
        manager?.register(
            PowerNode(
                PowerNodeKey(worldId, pos.x(), pos.y(), pos.z()),
                behavior.nodeType,
                behavior.powerDistance,
                behavior.facing,
                behavior.generationRate,
                behavior.energyCapacity
            )
        )
    }

    fun unregister(world: Any, pos: BlockPos) {
        val worldId = worldId(world) ?: return
        manager?.unregister(PowerNodeKey(worldId, pos.x(), pos.y(), pos.z()))
    }

    /**
     * 机器接入电网: 以 CONSUMER 角色注册, 电网距离沿用 power.default-power-distance。
     * 机器节点与 power_node 方块共用拓扑。
     */
    fun registerMachineNode(key: PowerNodeKey) {
        manager?.register(PowerNode(key, PowerNodeType.CONSUMER, PowerBlockBehaviors.defaultPowerDistance))
    }

    /**
     * 机器接入电网 (显式指定电网角色)。
     *
     * 发电机类机器 (标准/可变/太阳能发电机) 必须以 [PowerNodeType.GENERATOR] 接入:
     * 它们不参与 `generationRate` 拓扑聚合 (发电量由方块自身的燃烧/光照逻辑
     * 每 ctick 通过 [PowerGridEnergyManager.deposit] 注入), 但 GENERATOR 角色
     * 会影响拓扑校验与菜单里的电网展示语义。
     */
    fun registerMachineNode(key: PowerNodeKey, type: PowerNodeType) {
        manager?.register(PowerNode(key, type, PowerBlockBehaviors.defaultPowerDistance))
    }

    fun unregisterMachineNode(key: PowerNodeKey) {
        manager?.unregister(key)
    }

    private fun worldId(world: Any): String? = when (world) {
        is World -> world.uid.toString()
        // NMS Level callbacks: LevelProxy.getWorld returns the Bukkit world (see CE's own behaviors).
        else -> runCatching { (LevelProxy.INSTANCE.getWorld(world) as World).uid.toString() }.getOrNull()
    }

    /**
     * Re-registers every power node currently living in loaded CE chunks.
     * Needed because world/chunk loading (and CE's onLoad callbacks) happen
     * before this plugin's enable phase, so placement callbacks alone miss
     * every pre-existing block after a server restart.
     */
    fun registerExistingNodes() {
        val manager = manager ?: return
        val registered = AtomicInteger(0)
        val migrated = AtomicInteger(0)
        // CE's own Folia detection - the previous Class.forName check used a
        // class name that does not exist, so the Folia branch never ran and
        // the scan accessed region-owned chunk data from the wrong thread.
        val folia = runCatching { VersionHelper.hasFoliaPatch }.getOrDefault(false)
        // Own plugin instance, needed as the region-scheduler owner on Folia.
        val plugin = runCatching { Bukkit.getPluginManager().getPlugin(taboolib.common.platform.function.pluginId) }.getOrNull()

        fun finishScan() {
            // 扫描期间注册/迁移都可能发生; register() 本身会把新节点标脏,
            // 但重载后参数未变的节点不会被 markDirty, 这里统一补一次脏标记。
            if (registered.get() > 0 || migrated.get() > 0) {
                manager.markAllDirty()
                info("[ChoTenFuns] Power node scan: ${registered.get()} block-entity node(s) registered, ${migrated.get()} legacy node(s) migrated")
            }
        }

        // 先收集全部待扫描区块再调度, 这样异步完成数可以精确递减到 0
        class Target(val world: World, val ceWorld: CEWorld, val chunkX: Int, val chunkZ: Int)
        val targets = ArrayList<Target>()
        for (world in Bukkit.getWorlds()) {
            val ceWorld = runCatching {
                net.momirealms.craftengine.bukkit.api.BukkitAdaptor.adapt(world).storageWorld()
            }.getOrNull() ?: continue
            for (chunk in world.loadedChunks) {
                targets.add(Target(world, ceWorld, chunk.x, chunk.z))
            }
        }
        if (targets.isEmpty()) return

        if (!folia) {
            for (target in targets) {
                registerChunkNodes(target.world, target.ceWorld, target.chunkX, target.chunkZ, registered, migrated)
            }
            finishScan()
            return
        }
        if (plugin == null) {
            warning("[ChoTenFuns] Cannot schedule power node scan on Folia: plugin instance unavailable")
            return
        }
        // Folia: chunk data is region-owned, hop onto the owning region.
        // Blocks placed while we scan may land after this batch; the next
        // recompute-period cycle picks up anything the callbacks catch.
        val pending = AtomicInteger(targets.size)
        for (target in targets) {
            runCatching {
                Bukkit.getRegionScheduler().execute(plugin, target.world, target.chunkX, target.chunkZ) {
                    try {
                        registerChunkNodes(target.world, target.ceWorld, target.chunkX, target.chunkZ, registered, migrated)
                    } finally {
                        // 最后一个区块任务结束后再统计/标脏: 原实现统计跑在主线程,
                        // 与区域任务存在竞态 (计数可能还是 0, markAllDirty 被跳过)。
                        if (pending.decrementAndGet() == 0) finishScan()
                    }
                }
            }.onFailure { failure: Throwable ->
                warning("[ChoTenFuns] Failed to schedule power node scan for chunk ${target.chunkX},${target.chunkZ} in ${target.world.name}: ${failure.message}")
                if (pending.decrementAndGet() == 0) finishScan()
            }
        }
    }

    private fun registerChunkNodes(world: World, ceWorld: CEWorld, chunkX: Int, chunkZ: Int, registered: AtomicInteger, migrated: AtomicInteger) {
        val ceChunk = runCatching { ceWorld.getChunkAtIfLoaded(chunkX, chunkZ) }.getOrNull() ?: return
        // 1) Nodes that already have a CE block entity (normal lifecycle path).
        val blockEntities = runCatching { ceChunk.blockEntities() }.getOrNull() ?: return
        for (blockEntity in blockEntities) {
            val behavior = blockEntity.blockState.behavior().getFirst(PowerNodeBlockBehavior::class.java)
            if (behavior != null) {
                register(world, blockEntity.pos, behavior)
                registered.incrementAndGet()
            }
            // 机器方块实体: spawn 区块在插件 ENABLE 前激活, onLoad 时 manager
            // 还不存在 -> 注册被跳过且这里的常规扫描只认 power_node, 补注册电网节点。
            // (机器实例本体由其 ticker/onLoad 生命周期与交互唤醒驱动, 不在此重建。)
            // 与 MachineBlockEntityController.onLoad 一致: 不接入电网的机器跳过,
            // 发电机类机器以 GENERATOR 角色接入, 其余为 CONSUMER。
            val machineBehavior = blockEntity.blockState.behavior().getFirst(io.github.zzzyyylllty.chotenfun.machine.MachineBlockBehavior::class.java)
            if (machineBehavior != null && machineBehavior.joinsGrid) {
                val machineNodeType = if (io.github.zzzyyylllty.chotenfun.machine.MachineDefinitionRegistry.find(machineBehavior.machineId)?.type?.isGenerator == true) {
                    PowerNodeType.GENERATOR
                } else {
                    PowerNodeType.CONSUMER
                }
                registerMachineNode(
                    PowerNodeKey(world.uid.toString(), blockEntity.pos.x(), blockEntity.pos.y(), blockEntity.pos.z()),
                    machineNodeType
                )
            }
            // 物流节点: 同样的 pre-ENABLE 生命周期问题 -> 补注册 (真实参数 + 中枢电力节点)。
            val cargoBehavior = blockEntity.blockState.behavior().getFirst(io.github.zzzyyylllty.chotenfun.cargo.CargoBlockBehavior::class.java)
            if (cargoBehavior != null) {
                io.github.zzzyyylllty.chotenfun.cargo.CargoExistingNodeScan.registerNode(
                    world, blockEntity.pos, cargoBehavior
                )
            }
        }
        // 2) Nodes placed by builds that did not implement EntityBlock: they have
        //    state data but no block entity. Backfill the block entity so the
        //    normal lifecycle (register on load, unregister on unload/removal)
        //    takes over from now on.
        migrateLegacyNodes(world, ceChunk, migrated)
    }

    private fun migrateLegacyNodes(world: World, ceChunk: CEChunk, migrated: AtomicInteger) {
        val sections = runCatching { ceChunk.sections() }.getOrNull() ?: return
        val baseX = ceChunk.chunkPos.x shl 4
        val baseZ = ceChunk.chunkPos.z shl 4
        for (section in sections) {
            val container = section.statesContainer
            // Palette-level pre-filter: skips whole sections without any power node
            // before touching the 4096 per-section positions.
            val hasNode = runCatching {
                container.hasAny { state -> state.behavior().getFirst(PowerNodeBlockBehavior::class.java) != null }
            }.getOrDefault(false)
            if (!hasNode) continue
            val baseY = section.sectionY shl 4
            for (y in 0 until 16) for (z in 0 until 16) for (x in 0 until 16) {
                val state = runCatching { container.get(x, y, z) }.getOrNull() ?: continue
                if (state.behavior().getFirst(PowerNodeBlockBehavior::class.java) == null) continue
                val pos = BlockPos(baseX + x, baseY + y, baseZ + z)
                if (backfillBlockEntity(ceChunk, pos, state)) {
                    register(world, pos, state.behavior().getFirst(PowerNodeBlockBehavior::class.java)!!)
                    migrated.incrementAndGet()
                }
            }
        }
    }

    /**
     * Creates the missing CE block entity for a pre-EntityBlock power node.
     * [CEChunk.addBlockEntity] wires world/valid state and fires the controller
     * `onLoad`, which registers the node through the normal lifecycle.
     */
    private fun backfillBlockEntity(ceChunk: CEChunk, pos: BlockPos, state: ImmutableBlockState): Boolean {
        return runCatching {
            when {
                // Already covered by the block-entity scan (case 1).
                ceChunk.getBlockEntity(pos, false) != null -> false
                !state.hasBlockEntity() -> false
                else -> {
                    ceChunk.addBlockEntity(BlockEntity(pos, state))
                    true
                }
            }
        }.getOrDefault(false)
    }
}

class PowerNodeBlockEntityController(
    blockEntity: BlockEntity,
    private val behavior: PowerNodeBlockBehavior
) : BlockEntityController(blockEntity) {
    override fun onLoad() {
        val world = blockEntity.world ?: return
        PowerNodeBridge.register(world.world.platformWorld(), blockEntity.pos, behavior)
    }

    override fun onUnload() {
        val world = blockEntity.world ?: return
        PowerNodeBridge.unregister(world.world.platformWorld(), blockEntity.pos)
    }

    override fun onRemove() {
        // CE 会把 onRemove (preRemove) 与 onUnload (removeBlockEntity) 各调一次,
        // 所以这里与 onUnload 做同一件事是**幂等**的: unregister 找不到节点时
        // 直接返回 false, 不会误删别人的节点。
        val world = blockEntity.world ?: return
        PowerNodeBridge.unregister(world.world.platformWorld(), blockEntity.pos)
        // 节点永久移除: 清理调试标记, 防止 DebugState 留有幽灵条目
        val w = runCatching { world.world.platformWorld() as? org.bukkit.World }.getOrNull() ?: return
        io.github.zzzyyylllty.chotenfun.debug.DebugState.forget(
            PowerNodeKey(w.uid.toString(), blockEntity.pos.x(), blockEntity.pos.y(), blockEntity.pos.z())
        )
    }

    override fun saveCustomData(data: CompoundTag) {
        // Topology is runtime-owned; no graph data is persisted in CE.
    }
}
