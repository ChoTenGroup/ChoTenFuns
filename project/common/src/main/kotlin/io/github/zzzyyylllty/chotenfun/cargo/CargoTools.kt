package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.item.getChoTenId
import net.momirealms.craftengine.core.block.ImmutableBlockState
import net.momirealms.craftengine.core.block.behavior.BlockBehavior
import net.momirealms.craftengine.core.block.behavior.EntityBlock
import net.momirealms.craftengine.core.entity.player.InteractionResult
import net.momirealms.craftengine.core.world.context.UseOnContext
import net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine
import net.momirealms.craftengine.libraries.antigrieflib.Flag
import org.bukkit.Location
import org.bukkit.entity.Player
import taboolib.common.platform.function.warning
import taboolib.module.nms.getItemTag
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 物流方块通用交互 (第二阶段工具 + 配置):
 *
 *  - **坐标传输器**: 主手拿位置记录仪右键 -> 写入目标 (记录仪坐标 -> NBT);
 *    空手右键 -> 提示当前目标;
 *  - **网状传输器**: 主手拿配置器右键 -> 六方向逐向角色配置菜单 (命令替代见下);
 *  - **通用**: 配置器 sneak+右键复制 cargo 配置, 右键粘贴 (同类型方块);
 *  - **绘制器**: 右键切换节点粒子显示开关 (内存开关, 仅本会话)。
 *
 * 工具物品识别: ChoTenFuns 物品 id (`chotenfuns:<name>`)。
 */
abstract class CargoInteractiveBehavior(
    blockDefinition: net.momirealms.craftengine.core.block.BlockDefinition,
    nodeType: CargoNodeType,
    linkDistance: Int,
    unitVariant: CargoUnitVariant = CargoUnitVariant(),
) : CargoBlockBehavior(blockDefinition, nodeType, linkDistance, unitVariant) {

    /** CE 主线程交互回调 (工具优先, 其次打开配置菜单)。 */
    override fun useWithoutItem(context: UseOnContext, state: ImmutableBlockState): InteractionResult {
        // 注意: context.getPlayer() 返回的是 CE 的核心 Player 接口, 并非
        // org.bukkit.entity.Player; 直接 as? Player 会恒为 null, 导致所有物流
        // 交互(终端/配置器/记录仪)静默失效。必须先经 platformPlayer() 转换。
        val cePlayer = context.getPlayer() ?: return InteractionResult.SUCCESS_AND_CANCEL
        val player = cePlayer.platformPlayer() as? Player ?: return InteractionResult.FAIL
        val pos = context.getClickedPos()
        val bukkitWorld = context.getLevel().platformWorld() as? org.bukkit.World
            ?: return InteractionResult.FAIL
        val key = CargoNodeKey(bukkitWorld.uid.toString(), pos.x(), pos.y(), pos.z())
        val ceItem = context.getItem()
        val item = runCatching { ceItem?.platformItem() as? org.bukkit.inventory.ItemStack }.getOrNull()
        val itemId = runCatching { item?.cargoToolId() }.getOrNull()
        val sneaking = runCatching { cePlayer.isSecondaryUseActive() }.getOrDefault(false) == true
        // 反盗版检查 (失败时保守拒绝: 旧实现 getOrDefault(true) 一旦检疫
        // provider 抛异常就完全放行, 等于领地保护失效)
        val location = Location(bukkitWorld, pos.x().toDouble(), pos.y().toDouble(), pos.z().toDouble())
        val allowed = runCatching {
            BukkitCraftEngine.instance().antiGriefProvider()
                .test(player, Flag.OPEN_CONTAINER, location)
        }.getOrDefault(false)
        if (!allowed) return InteractionResult.SUCCESS_AND_CANCEL

        when {
            // 配置器: 复制/粘贴
            itemId == CONFIGURATOR_ID -> {
                handleConfigurator(player, key, sneaking)
                return InteractionResult.SUCCESS_AND_CANCEL
            }
            // 绘制器: 粒子开关
            itemId == PAINTER_ID -> {
                handlePainter(player, key)
                return InteractionResult.SUCCESS_AND_CANCEL
            }
            // 位置记录仪: 写坐标传输器目标
            itemId == RECORDER_ID -> {
                handleRecorderApply(player, key, item)
                return InteractionResult.SUCCESS_AND_CANCEL
            }
        }
        // 类型专属交互 (子类: 坐标传输器空手查目标, 网状开菜单)
        return onUse(player, key, context)
    }

    /** 子类专属空手交互。 */
    protected open fun onUse(player: Player, key: CargoNodeKey, context: UseOnContext): InteractionResult =
        InteractionResult.PASS

    // --- 配置器: 复制/粘贴 ---

    private fun handleConfigurator(player: Player, key: CargoNodeKey, sneaking: Boolean) {
        // 无线配对: 潜行+右键接收器复制频道, 右键发射器粘贴频道
        if (sneaking && this is WirelessReceiverBehavior) {
            val channel = channelOf(key) ?: return
            WirelessClipboards[player.uniqueId] = channel
            player.sendMessage("§7[物流] 已复制接收器频道, 右键无线发射器完成配对")
            return
        }
        if (!sneaking && this is WirelessTransmitterBehavior &&
            ConfiguratorClipboards[player.uniqueId]?.type != configurationType) {
            val channel = WirelessClipboards[player.uniqueId]
            if (channel == null) {
                player.sendMessage("§7[物流] 先潜行+右键无线接收器复制频道")
                return
            }
            setChannel(key, channel)
            markChanged(key)
            player.sendMessage("§7[物流] 无线发射器已配对")
            return
        }
        if (sneaking) {
            ConfiguratorClipboards[player.uniqueId] = ConfiguratorClipboard(configurationType, copySettings(key))
            player.sendMessage("§a已复制方向和模板设置")
        } else {
            val clip = ConfiguratorClipboards[player.uniqueId] ?: return
            if (clip.type != configurationType) {
                player.sendMessage("§c只能粘贴到相同类型的方块")
                return
            }
            pasteSettings(key, clip.settings)
            markChanged(key)
            player.sendMessage("§a已粘贴方向和模板设置")
        }
    }

    internal open fun copySettings(key: CargoNodeKey): Map<String, String> = emptyMap()
    internal open fun pasteSettings(key: CargoNodeKey, data: Map<String, String>) {}

    // --- 绘制器: 粒子开关 ---

    private fun handlePainter(player: Player, key: CargoNodeKey) {
        val now = ParticleToggle.get(key)
        ParticleToggle.set(key, !now)
        player.sendMessage("§7[物流] 粒子显示: ${if (!now) "§a开" else "§c关"}")
    }

    // --- 位置记录仪 -> 坐标传输器 ---

    private fun handleRecorderApply(player: Player, key: CargoNodeKey, item: org.bukkit.inventory.ItemStack?) {
        if (item == null) return
        val target = RecorderData.read(item)
        if (target == null) {
            player.sendMessage("§c[物流] 位置记录仪为空 (先对目标容器潜行+右键记录)")
            return
        }
        val owner = RecorderData.owner(item)
        if (owner != player.uniqueId) {
            player.sendMessage("§c记录仪必须由你本人记录")
            return
        }
        val coordinator = this as? CoordinateTransportBehavior
        if (coordinator == null) {
            player.sendMessage("§c[物流] 此方块不是坐标传输器")
            return
        }
        coordinator.setTarget(key, target, owner)
        player.sendMessage("§7[物流] 目标已设置: ${target.worldId.take(8)}… (${target.x}, ${target.y}, ${target.z})")
    }

    companion object {
        const val CONFIGURATOR_ID = "chotenfuns:cargo_configurator"
        const val PAINTER_ID = "chotenfuns:cargo_painter"
        const val RECORDER_ID = "chotenfuns:cargo_recorder"
    }
}

/** 配置器剪贴板 (类型 + 距离 + 变体)。 */
data class ConfiguratorClipboard(val type: String, val settings: Map<String, String>)

/** 玩家剪贴板 (内存; 重登清空)。 */
val ConfiguratorClipboards = ConcurrentHashMap<UUID, ConfiguratorClipboard>()

/** 无线频道剪贴板 (配置器复制接收器频道; 内存)。 */
val WirelessClipboards = ConcurrentHashMap<UUID, String>()

/**
 * 交互行为实例注册表 (behavior 是 per-definition 单例; 记录"哪个位置用哪个实例"
 * 供命令寻路)。onLoad 登记, onUnload 注销。
 */
object CargoBlockBehaviorRegistry {
    private val meshBehaviors = ConcurrentHashMap<CargoNodeKey, MeshTransportBehavior>()

    /**
     * 全部交互/传输类行为的实例 (位置 -> 行为)。
     *
     * 只有行为对象能回答"这个位置的频道/目标/蓝图是什么", 而行为是每方块定义
     * 单例、状态按键存放 —— 因此调试命令需要一个"位置 -> 行为"的反查表。
     * 登记点统一在 [CargoBlockBehavior] 的节点装载钩子里 (见 notifyNodeLoaded),
     * 注销点在卸载钩子。
     */
    private val behaviors = ConcurrentHashMap<CargoNodeKey, CargoBlockBehavior>()

    internal fun registerMesh(key: CargoNodeKey, behavior: MeshTransportBehavior) {
        meshBehaviors[key] = behavior
    }

    /** 登记任意行为实例 (调试反查用)。 */
    internal fun registerBehavior(key: CargoNodeKey, behavior: CargoBlockBehavior) {
        behaviors[key] = behavior
    }

    internal fun unregister(key: CargoNodeKey) {
        meshBehaviors.remove(key)
        behaviors.remove(key)
    }

    fun meshAt(key: CargoNodeKey): MeshTransportBehavior? = meshBehaviors[key]

    /** 该位置上登记的行为实例 (没有则 null)。 */
    fun behaviorAt(key: CargoNodeKey): CargoBlockBehavior? = behaviors[key]

    /** 按类型反查该位置的行为实例 (命令配置用)。 */
    @Suppress("UNCHECKED_CAST")
    fun <T : CargoBlockBehavior> typedAt(key: CargoNodeKey, type: Class<T>): T? =
        behaviorAt(key)?.takeIf { type.isInstance(it) } as? T

    /** 已登记的行为实例总数 (统计用)。 */
    val behaviorCount: Int get() = behaviors.size

    /** 插件停机清理。 */
    internal fun clearAll() {
        meshBehaviors.clear()
        behaviors.clear()
    }
}

/** 节点粒子显示开关 (内存; 仅本会话; 节点卸载/移除时清理)。 */
object ParticleToggle {
    private val map = ConcurrentHashMap<CargoNodeKey, Boolean>()
    fun work(key: CargoNodeKey) {
        if (!get(key)) return
        val world = org.bukkit.Bukkit.getWorld(UUID.fromString(key.worldId)) ?: return
        world.spawnParticle(org.bukkit.Particle.HAPPY_VILLAGER, key.x + 0.5, key.y + 1.15, key.z + 0.5, 3)
    }

    fun get(key: CargoNodeKey): Boolean = map[key] ?: false
    fun set(key: CargoNodeKey, on: Boolean) {
        if (on) map[key] = true else map.remove(key)
    }

    /** 节点卸载/移除时清理, 防止随区块增删无界增长。 */
    fun remove(key: CargoNodeKey) {
        map.remove(key)
    }
}

/**
 * 位置记录仪数据 (物品 NBT: chotenfuns.target = {world,x,y,z})。
 * 写入: 潜行+右键容器方块; 读取: 应用到坐标传输器。
 */
object RecorderData {

    private const val KEY_TARGET = "chotenfuns.target"

    /** 潜行+右键容器 -> 写入记录仪。 */
    fun write(item: org.bukkit.inventory.ItemStack, worldId: String, x: Int, y: Int, z: Int, owner: UUID) {
        runCatching {
            val tag = item.getItemTag()
            val sub = taboolib.module.nms.ItemTag()
            sub["owner"] = taboolib.module.nms.ItemTagData(owner.toString())
            sub["world"] = taboolib.module.nms.ItemTagData(worldId)
            sub["x"] = taboolib.module.nms.ItemTagData(x)
            sub["y"] = taboolib.module.nms.ItemTagData(y)
            sub["z"] = taboolib.module.nms.ItemTagData(z)
            tag.putDeep(KEY_TARGET, sub)
            tag.saveTo(item)
        }.onFailure {
            warning("[ChoTenFuns] Failed to write recorder target: ${it.message}")
        }
    }

    fun owner(item: org.bukkit.inventory.ItemStack): UUID? = runCatching {
        val sub = item.getItemTag().getDeep(KEY_TARGET) as? taboolib.module.nms.ItemTag
        UUID.fromString(sub?.get("owner")?.asString())
    }.getOrNull()

    /** 读取记录仪目标。 */
    fun read(item: org.bukkit.inventory.ItemStack): CargoNodeKey? {
        return runCatching {
            val sub = item.getItemTag().getDeep(KEY_TARGET) as? taboolib.module.nms.ItemTag ?: return null
            val world = (sub["world"] as? taboolib.module.nms.ItemTagData)?.asString() ?: return null
            val x = (sub["x"] as? taboolib.module.nms.ItemTagData)?.asInt() ?: return null
            val y = (sub["y"] as? taboolib.module.nms.ItemTagData)?.asInt() ?: return null
            val z = (sub["z"] as? taboolib.module.nms.ItemTagData)?.asInt() ?: return null
            CargoNodeKey(world, x, y, z)
        }.getOrNull()
    }
}


internal fun org.bukkit.inventory.ItemStack.cargoToolId(): String? =
    getChoTenId() ?: net.momirealms.craftengine.bukkit.api.CraftEngineItems.getCustomItemId(this)?.asString()


internal fun recorderPermission(owner: UUID, block: org.bukkit.block.Block): Boolean = runCatching {
    val player = org.bukkit.Bukkit.getPlayer(owner) ?: return false
    net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine.instance().antiGriefProvider()
        .test(player, net.momirealms.craftengine.libraries.antigrieflib.Flag.OPEN_CONTAINER, block.location)
}.getOrDefault(false)
