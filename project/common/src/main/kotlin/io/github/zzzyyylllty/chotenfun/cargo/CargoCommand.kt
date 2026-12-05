package io.github.zzzyyylllty.chotenfun.cargo

import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import taboolib.common.platform.command.CommandBody
import taboolib.common.platform.command.CommandHeader
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.mainCommand
import taboolib.common.platform.command.subCommand

/**
 * 物流管理/调试命令 (独立顶级命令; TabooLib 反射注册, plugin.yml 无需声明):
 *
 *   /ctfcargo                -> 帮助
 *   /ctfcargo stats          -> 全局统计 (节点/网络/频道/蓝图)
 *   /ctfcargo net            -> 准星物流方块所在网络详情
 *   /ctfcargo mesh <方向> <input|output|none>  -> 配置准星网状传输器方向角色
 *   /ctfcargo mesh           -> 查看准星网状传输器全部方向角色
 *   /ctfcargo recipe [配方id|clear]            -> 查看/编码准星自动合成机蓝图
 *   /ctfcargo wireless [物品key|clear]         -> 查看/配置准星无线发射器模板
 */
@CommandHeader(
    name = "ctfcargo",
    aliases = ["ctfc"],
    description = "ChoTenFuns cargo admin/debug",
    permission = "chotenfuns.admin",
    permissionDefault = PermissionDefault.OP,
)
object CargoCommand {

    @CommandBody
    val main = mainCommand {
        exec<CommandSender> {
            sender.sendMessage("§b/ctfcargo §7stats | net | mesh [方向 角色] | recipe [配方id] | wireless [模板]")
        }
    }

    @CommandBody
    val stats = subCommand {
        exec<CommandSender> {
            val s = sender
            s.sendMessage("§b物流统计:")
            s.sendMessage(
                "§7 节点: §f${CargoNetworkManager.nodeCount} §7网络: §f${CargoNetworkManager.networkCount}" +
                    " §7无线频道: §f${WirelessChannels.receiverCount} §7蓝图: §f${BlueprintRegistry.size}"
            )
            s.sendMessage("§7 拓扑心跳: §f${if (CargoScheduler.running) "运行中" else "已停"} §7脏标记: §f${if (CargoScheduler.isDirty()) "待重算" else "无"}")
            for (network in CargoNetworkManager.networks().take(16)) {
                s.sendMessage(
                    "§7 - §f${network.nodeCount}节点 §7中枢×§f${network.hubCount} §7${network.reason} §7(${network.identity.substringAfter(':')})"
                )
            }
        }
    }

    @CommandBody
    val net = subCommand {
        exec<Player> {
            val block = sender.getTargetBlockExact(8) ?: run {
                sender.sendMessage("§c准星未指向方块 (距离 ≤ 8)")
                return@exec
            }
            val key = CargoNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
            val node = CargoNetworkManager.get(key) ?: run {
                sender.sendMessage("§c准星未指向已加载的物流方块")
                return@exec
            }
            val network = CargoNetworkManager.network(key)
            sender.sendMessage(
                "§b物流节点 §7类型: §f${node.type.name.lowercase()} §7连接距离: §f${node.linkDistance}" +
                    " §7变体: §f${node.variant.key} §7端点: ${if (node.storage?.isOnline() == true) "§a在线" else "§8无"}"
            )
            if (network == null) {
                sender.sendMessage("§7网络: §8尚未重算 (等待拓扑心跳)")
                return@exec
            }
            sender.sendMessage(
                "§7网络: §f${network.identity.substringAfter(':')} §7节点: §f${network.nodeCount}" +
                    " §7中枢×§f${network.hubCount} §7状态: §f${network.reason}"
            )
            sender.sendMessage("§7计费方式: 由物流中枢统一接入电网，其他物流节点无需单独进入电力拓扑")
            sender.sendMessage("§7中枢可用电量: §f${CargoTransfer.availableEnergy(key)} B")
            for (storage in network.storages().take(12)) {
                sender.sendMessage("§8 · §7端点: §f${storage.id}")
            }
        }
    }

    @CommandBody
    val mesh = subCommand {
        exec<Player> {
            val behavior = getTargetMesh(sender) ?: run {
                sender.sendMessage("§c准星未指向已加载的网状传输器")
                return@exec
            }
            val key = targetKey(sender) ?: return@exec
            val roles = behavior.faceRolesOf(key)
            val summary = MeshTransportBehavior.FACES.joinToString(", ") { f -> "$f=${roles[f] ?: "none"}" }
            sender.sendMessage("§b网状传输器角色: §f$summary")
            sender.sendMessage("§7配置: §f/ctfcargo mesh <方向> <input|output|none>")
        }
        dynamic("face") {
            suggestion<Player>(uncheck = true) { _, _ ->
                MeshTransportBehavior.FACES + listOf("all")
            }
            dynamic("role") {
                suggestion<Player>(uncheck = true) { _, _ ->
                    listOf("input", "output", "none")
                }
                exec<Player> {
                    val faceRaw = ctx["face"]
                    val roleRaw = ctx["role"]
                    val behavior = getTargetMesh(sender) ?: run {
                        sender.sendMessage("§c准星未指向已加载的网状传输器")
                        return@exec
                    }
                    val key = targetKey(sender) ?: return@exec
                    var changed = 0
                    if (faceRaw.equals("all", ignoreCase = true)) {
                        for (face in MeshTransportBehavior.FACES) {
                            if (behavior.setFaceRole(key, face, roleRaw)) changed++
                        }
                    } else {
                        if (behavior.setFaceRole(key, faceRaw, roleRaw)) changed++
                    }
                    if (changed > 0) {
                        sender.sendMessage("§a已设置 §f$faceRaw = ${roleRaw.lowercase()} §7($changed 向)")
                    } else {
                        sender.sendMessage("§c设置失败 (方向须为 ${MeshTransportBehavior.FACES.joinToString("/")}/all; 角色须为 input/output/none)")
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ //

    @CommandBody
    val recipe = subCommand {
        exec<Player> {
            val key = targetKey(sender) ?: return@exec
            val crafter = getTarget<AutoCrafterBehavior>(sender, AutoCrafterBehavior::class.java) ?: run {
                sender.sendMessage("§c准星未指向已加载的自动合成机")
                return@exec
            }
            val current = crafter.recipeOf(key)
            sender.sendMessage("§b自动合成机蓝图: §f${current ?: "§8未编码"}")
            sender.sendMessage("§7设置: §f/ctfcargo recipe <配方id> §7清除: §f/ctfcargo recipe clear")
        }
        dynamic("recipe") {
            suggestion<Player>(uncheck = true) { _, _ -> listOf("clear") }
            exec<Player> {
                val key = targetKey(sender) ?: return@exec
                val crafter = getTarget<AutoCrafterBehavior>(sender, AutoCrafterBehavior::class.java) ?: run {
                    sender.sendMessage("§c准星未指向已加载的自动合成机")
                    return@exec
                }
                val raw = ctx["recipe"]
                if (raw.equals("clear", ignoreCase = true)) {
                    crafter.clearRecipe(key)
                    sender.sendMessage("§a已清除该自动合成机的蓝图")
                    return@exec
                }
                // 配方必须已存在: 否则合成机每 tick 静默查不到配方, 玩家无从得知
                val resolved = io.github.zzzyyylllty.chotenfun.machine.MachineRecipeManager.byId(raw)
                if (resolved == null) {
                    sender.sendMessage("§c配方不存在: §f$raw")
                    return@exec
                }
                if (resolved.generator || resolved.catalyst != null || resolved.inputs.isEmpty()) {
                    sender.sendMessage("§c此配方不能编码到自动合成机")
                    return@exec
                }
                crafter.setRecipe(key, resolved.id)
                sender.sendMessage("§a已编码蓝图: §f${resolved.id} §7-> ${resolved.output}")
            }
        }
    }

    @CommandBody
    val wireless = subCommand {
        exec<Player> {
            val key = targetKey(sender) ?: return@exec
            val behavior = CargoBlockBehaviorRegistry.behaviorAt(key) ?: run {
                sender.sendMessage("§c准星未指向已加载的物流方块")
                return@exec
            }
            when (behavior) {
                is WirelessTransmitterBehavior -> {
                    val templates = behavior.templatesOf(key)
                    sender.sendMessage("§b无线发射器 §7频道: §f${behavior.channelOf(key) ?: "-"}")
                    sender.sendMessage("§7模板: §f${if (templates.isEmpty()) "未设置，停止发送" else templates.joinToString(", ")}")
                    sender.sendMessage("§7设置: §f/ctfcargo wireless <物品key|clear>")
                }
                is WirelessReceiverBehavior -> {
                    sender.sendMessage("§b无线接收器 §7频道: §f${behavior.channelOf(key) ?: "-"}")
                    sender.sendMessage("§7把发射器的频道对齐到此处即可配对")
                }
                else -> sender.sendMessage("§c准星未指向无线发射器/接收器")
            }
        }
        dynamic("template") {
            suggestion<Player>(uncheck = true) { _, _ -> listOf("clear") }
            exec<Player> {
                val key = targetKey(sender) ?: return@exec
                val tx = getTarget<WirelessTransmitterBehavior>(sender, WirelessTransmitterBehavior::class.java) ?: run {
                    sender.sendMessage("§c准星未指向已加载的无线发射器")
                    return@exec
                }
                val raw = ctx["template"]
                if (raw.equals("clear", ignoreCase = true)) {
                    tx.setTemplates(key, emptyList())
                    sender.sendMessage("§a已清空模板 (发射器停止发送)")
                    return@exec
                }
                // 逗号分隔可一次配置多个模板
                val list = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (list.isEmpty()) {
                    sender.sendMessage("§c模板为空")
                    return@exec
                }
                tx.setTemplates(key, list)
                sender.sendMessage("§a已设置模板: §f${list.joinToString(", ")}")
            }
        }
    }

    // ------------------------------------------------------------------ //

    /** 准星指向位置的行为实例 (指定类型)。 */
    private fun <T : CargoBlockBehavior> getTarget(player: Player, type: Class<T>): T? {
        val key = targetKey(player) ?: return null
        return CargoBlockBehaviorRegistry.typedAt(key, type)
    }

    private fun getTargetMesh(player: Player): MeshTransportBehavior? {
        val key = targetKey(player) ?: return null
        // 通过注册表条目无法拿到行为实例; 走 CE 区块实体回查行为
        return CargoBlockBehaviorRegistry.meshAt(key)
    }

    private fun targetKey(player: Player): CargoNodeKey? {
        val block = player.getTargetBlockExact(8) ?: return null
        return CargoNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
    }
}
