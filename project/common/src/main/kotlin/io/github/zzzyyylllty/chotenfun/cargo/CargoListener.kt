package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.item.getChoTenId
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import taboolib.common.LifeCycle
import taboolib.common.platform.Awake
import taboolib.common.platform.function.pluginId
import taboolib.common.platform.function.warning

/**
 * 物流 Bukkit 事件监听 (位置记录仪写入):
 *
 *  潜行 + 位置记录仪右键任意**容器方块** -> 把该方块坐标写入记录仪 NBT
 *  (chotenfuns.target), 之后对坐标传输器普通右键即写入目标。
 *
 * 记录仪写入独立于 CE 方块交互 (目标是任意原版/CE 容器)。
 */
object CargoListener : Listener {

    @Awake(LifeCycle.ENABLE)
    fun register() {
        runCatching {
            val plugin = org.bukkit.Bukkit.getPluginManager().getPlugin(pluginId) ?: return
            org.bukkit.Bukkit.getPluginManager().registerEvents(this, plugin)
        }.onFailure {
            warning("[ChoTenFuns] Failed to register cargo listener: ${it.message}")
        }
    }

    @EventHandler(ignoreCancelled = true)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        val block = event.clickedBlock ?: return
        val item = event.item ?: return
        val id = runCatching { item.cargoToolId() }.getOrNull() ?: return
        if (id != CargoInteractiveBehavior.RECORDER_ID) return
        // 未潜行: 记录仪惰性 (正常打开容器), 不拦截
        if (!event.player.isSneaking) return
        val player = event.player
        // 目标必须是容器 (InventoryHolder 状态)
        val state = runCatching { block.state }.getOrNull()
        val key = CargoNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val isContainer = (state is org.bukkit.inventory.InventoryHolder && state !is org.bukkit.entity.Player) || CargoPort.at(key) != null
        if (!isContainer) {
            player.sendMessage("§c[物流] 位置记录仪只能记录容器方块 (潜行+右键)")
            event.isCancelled = true
            return
        }
        // 领地保护检查: 否则玩家可把任意(他人)容器设为坐标传输目标,
        // 变成隔墙把物品灌进别人箱子的 grief 向量。失败时保守拒绝。
        val allowed = runCatching {
            net.momirealms.craftengine.bukkit.plugin.BukkitCraftEngine.instance()
                .antiGriefProvider()
                .test(
                    player,
                    net.momirealms.craftengine.libraries.antigrieflib.Flag.OPEN_CONTAINER,
                    block.location,
                )
        }.getOrDefault(false)
        if (!allowed) {
            player.sendMessage("§c[物流] 此处受保护, 无法记录为目标")
            event.isCancelled = true
            return
        }
        RecorderData.write(item, block.world.uid.toString(), block.x, block.y, block.z, player.uniqueId)
        player.sendMessage("§a[物流] 已记录目标: (${block.x}, ${block.y}, ${block.z}) @ ${block.world.name}")
        player.sendMessage("§7对坐标传输器普通右键即可写入目标")
        event.isCancelled = true
    }

    /** 玩家退出时清理全部物流会话状态, 避免内存随重连玩家数无界增长。 */
    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        ConfiguratorClipboards.remove(id)
        WirelessClipboards.remove(id)
        // 终端菜单的 open/sessions 映射通过 cleanup 统一清除
        CargoTerminalMenu.cleanup(id)
    }
}
