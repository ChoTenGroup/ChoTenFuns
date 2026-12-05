package io.github.zzzyyylllty.chotenfun.cargo

import io.github.zzzyyylllty.chotenfun.power.PowerNodeKey

/**
 * 物流行为的 **per-key 运行时状态** 只读探查。
 *
 * 为什么需要它: 交互类行为 (网状/坐标/无线/自动合成) 的状态都按方块位置存在
 * 行为单例内部的 map 里, 行为对象本身对命令侧不可见。调试命令拿到一个位置后,
 * 只能通过这里的静态入口读到 `频道 / 目标 / 六向角色 / 蓝图` —— 否则就只能
 * "挖了重放"来观察状态。
 *
 * 全部实现都是**回查 + 只读**: 不新建行为、不修改状态。行为是每方块定义单例,
 * 注册表里登记的就是运行时真正在用的那个对象, 状态按键存放。
 */
object CargoInteractionProbe {

    /**
     * 描述某位置交互类行为的全部状态行 (MiniMessage)。
     * 非交互类节点 / 未登记返回空表。
     */
    fun describe(key: PowerNodeKey): List<String> {
        val out = ArrayList<String>()
        val node = CargoNetworkManager.get(key) ?: return out

        CargoBlockBehaviorRegistry.meshAt(key)?.let { mesh ->
            val roles = mesh.faceRolesOf(key)
            val summary = MeshTransportBehavior.FACES.joinToString(" ") { face ->
                val role = roles[face] ?: "none"
                val color = when (role) {
                    "input" -> "<#7fa87a>"
                    "output" -> "<#6fb3b0>"
                    else -> "<#6d6d76>"
                }
                "$color$face=$role"
            }
            out.add("<#6fb3b0>网状六向角色: $summary")
            if (roles.isEmpty()) {
                out.add("<#ffee66>尚未配置任何方向 -> 该传输器完全不工作")
            }
        }

        val behavior = CargoBlockBehaviorRegistry.behaviorAt(key) ?: return out
        out.add("<#6fb3b0>物流执行: <#e4e4e8>${CargoRuntimeStatus.describe(key)}")
        if (behavior is ConfigurableTransport) {
            val settings = behavior.copySettings(key)
            out.add("<#6fb3b0>传输设置: <#e4e4e8>" + settings.filterKeys { !it.startsWith("template-") }
                .entries.joinToString(" ") { "${it.key}=${it.value}" })
        }
        when (behavior) {
            is WirelessTransmitterBehavior -> {
                val channel = behavior.channelOf(key)
                out.add("<#6fb3b0>无线发射器频道: <#e4e4e8>${channel ?: "<未分配>"}")
                val receiver = channel?.let { WirelessChannels.receiver(it) }
                if (channel != null && receiver == null) {
                    out.add("<#c4797a>该频道没有接收器 -> 发送永远无效")
                } else if (receiver != null) {
                    out.add("<#7fa87a>接收器: <#e4e4e8>${receiver.x}, ${receiver.y}, ${receiver.z} " +
                        "<#6d6d76>@ ${receiver.worldId}")
                }
            }
            is WirelessReceiverBehavior -> {
                val channel = behavior.channelOf(key)
                out.add("<#6fb3b0>无线接收器频道: <#e4e4e8>${channel ?: "<未分配>"}")
            }
            is CoordinateTransportBehavior -> {
                val target = behavior.targetOf(key)
                out.add(
                    "<#6fb3b0>坐标目标: " + (target?.let {
                        "<#e4e4e8>${it.x}, ${it.y}, ${it.z} <#6d6d76>@ ${it.worldId}"
                    } ?: "<#c4797a>未设置 (位置记录仪右键, 或 /ctfdebug cargo settarget)")
                )
            }
            is AutoCrafterBehavior -> {
                val recipeId = behavior.recipeOf(key)
                out.add("<#6fb3b0>蓝图配方: <#e4e4e8>${recipeId ?: "<未设置>"}")
            }
            else -> Unit
        }
        return out
    }

    /** 自动合成机的蓝图配方 id (非合成机返回 null)。 */
    fun crafterRecipe(key: PowerNodeKey): String? {
        val behavior = CargoBlockBehaviorRegistry.behaviorAt(key) ?: return null
        return (behavior as? AutoCrafterBehavior)?.recipeOf(key)
    }

    /** 坐标传输器行为实例 (非坐标传输器返回 null)。 */
    fun coordinateAt(key: PowerNodeKey): CoordinateTransportBehavior? =
        CargoBlockBehaviorRegistry.behaviorAt(key) as? CoordinateTransportBehavior
}
