package io.github.zzzyyylllty.chotenfun.debug

import io.github.zzzyyylllty.chotenfun.ChoTenFun
import io.github.zzzyyylllty.chotenfun.cargo.AutoCrafterBehavior
import io.github.zzzyyylllty.chotenfun.cargo.CargoBlockBehaviorRegistry
import io.github.zzzyyylllty.chotenfun.cargo.CargoBlockEntityController
import io.github.zzzyyylllty.chotenfun.cargo.CargoInteractionProbe
import io.github.zzzyyylllty.chotenfun.cargo.CargoNetworkManager
import io.github.zzzyyylllty.chotenfun.cargo.CargoNodeType
import io.github.zzzyyylllty.chotenfun.cargo.CargoScheduler
import io.github.zzzyyylllty.chotenfun.cargo.CargoUnitVariant
import io.github.zzzyyylllty.chotenfun.cargo.CoordinateTransportBehavior
import io.github.zzzyyylllty.chotenfun.cargo.ParticleToggle
import io.github.zzzyyylllty.chotenfun.cargo.WirelessReceiverBehavior
import io.github.zzzyyylllty.chotenfun.cargo.WirelessTransmitterBehavior
import io.github.zzzyyylllty.chotenfun.item.ItemKeys
import io.github.zzzyyylllty.chotenfun.item.ItemManager
import io.github.zzzyyylllty.chotenfun.item.getChoTenId
import io.github.zzzyyylllty.chotenfun.machine.MachineDefinitionRegistry
import io.github.zzzyyylllty.chotenfun.machine.MachineItemKeys
import io.github.zzzyyylllty.chotenfun.machine.MachineProcessor
import io.github.zzzyyylllty.chotenfun.machine.MachineRecipeManager
import io.github.zzzyyylllty.chotenfun.machine.MachineRegistry
import io.github.zzzyyylllty.chotenfun.machine.MachineScheduler
import io.github.zzzyyylllty.chotenfun.machine.MachineStatus
import io.github.zzzyyylllty.chotenfun.machine.RedstoneMode
import io.github.zzzyyylllty.chotenfun.machine.SlotRole
import io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge
import io.github.zzzyyylllty.chotenfun.power.PowerNodeKey
import io.github.zzzyyylllty.chotenfun.power.PowerNodeType
import io.github.zzzyyylllty.chotenfun.util.ExternalItemHelper
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import taboolib.common.platform.command.CommandBody
import taboolib.common.platform.command.CommandHeader
import taboolib.common.platform.command.PermissionDefault
import taboolib.common.platform.command.mainCommand
import taboolib.common.platform.command.subCommand
import taboolib.common.platform.function.submit

/**
 * `/ctfdebug` —— **游戏内调试总入口**。
 *
 * 设计原则: 每个子系统都有一条"自解释"的诊断命令, 不必翻日志也不必修配置
 * 就能定位"为什么不工作"。所有涉及位置的分组都支持三种写法:
 *  - 无参数 = 准星指向的方块 (距离 ≤ 8);
 *  - `<x> <y> <z>`, 支持 `~` 相对坐标;
 *  - 控制台执行时补 `<世界名> <x> <y> <z>`。
 *
 * 分组:
 *  - `diag` / `report` / `counters` / `perf` —— 体检与计数
 *  - `status` —— 一个方块在机器/电力/物流三个子系统里的全部身份
 *  - `dump <对象>` —— 内容与状态的完整转储 (自动分页)
 *  - `machine / power / cargo` —— 单对象深挖与强制干预
 *  - `tick / trace / mark` —— 节拍控制、运行时追踪、方块标记
 *  - `item / ui / config / tp / give / tphere` —— 物品、界面、配置、位移
 *
 * 权限: `chotenfuns.admin` (与 `/ctfmachine`、`/ctfcargo` 一致)。
 * TabooLib 通过反射注册为独立顶级命令, plugin.yml 无需声明。
 */
@CommandHeader(
    name = "ctfdebug",
    aliases = ["ctfd", "ctfdbg"],
    description = "ChoTenFuns debug suite",
    permission = "chotenfuns.admin",
    permissionDefault = PermissionDefault.OP,
)
object DebugCommands {

    /** 位置参数的统一上限 (准星距离)。 */
    private const val TARGET_RANGE = 8

    /** 分页大小 (转储/清单一页的行数)。 */
    private const val PAGE_SIZE = 60

    // ================================================================== //
    // 根命令
    // ================================================================== //

    @CommandBody
    val main = mainCommand {
        exec<CommandSender> { help(sender) }
    }

    @CommandBody
    val help = subCommand {
        exec<CommandSender> { help(sender) }
    }

    @CommandBody
    val diag = subCommand {
        exec<CommandSender> { diag(sender) }
    }

    @CommandBody
    val report = subCommand {
        exec<CommandSender> { report(sender) }
    }

    @CommandBody
    val counters = subCommand {
        exec<CommandSender> { counters(sender) }
        literal("reset") {
            exec<CommandSender> {
                DebugCore.resetCounters()
                DebugCore.ok(sender, "计数器已归零")
            }
        }
    }

    @CommandBody
    val perf = subCommand {
        exec<CommandSender> { perf(sender) }
    }

    @CommandBody
    val reload = subCommand {
        exec<CommandSender> { deepReload(sender) }
    }

    // ================================================================== //
    // status —— 方块综合视图
    // ================================================================== //

    @CommandBody
    val status = subCommand {
        exec<CommandSender> { blockStatus(sender, null, null, null, null) }
        // /ctfdebug status <世界名> <x> <y> <z>  (控制台唯一可用形态)
        dynamic("world") {
            suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
            dynamic("x") {
                dynamic("y") {
                    dynamic("z") {
                        exec<CommandSender> { blockStatus(sender, ctx["x"], ctx["y"], ctx["z"], ctx["world"]) }
                    }
                }
            }
        }
    }

    // ================================================================== //
    // dump —— 转储
    // ================================================================== //

    @CommandBody
    val dump = subCommand {
        exec<CommandSender> {
            DebugCore.fail(sender, "缺少对象名")
            DebugCore.line(sender, "可用: ${DebugDump.TARGETS.joinToString(", ")}")
        }
        dynamic("target") {
            suggestion<CommandSender>(uncheck = true) { _, _ -> DebugDump.TARGETS }
            exec<CommandSender> { dumpObject(sender, ctx["target"], null) }
            dynamic("page", optional = true) {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "2", "3") }
                exec<CommandSender> { dumpObject(sender, ctx["target"], ctx["page"]) }
            }
        }
    }

    // ================================================================== //
    // tick —— 节拍控制
    // ================================================================== //

    @CommandBody
    val tick = subCommand {
        exec<CommandSender> { tickOnce(sender) }
        dynamic("count") {
            suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "10", "100") }
            exec<CommandSender> { tickMany(sender, ctx["count"]) }
        }
        literal("info") {
            exec<CommandSender> { DebugDump.scheduler().forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") } }
        }
        literal("pause") {
            exec<CommandSender> {
                MachineScheduler.setPaused(true)
                DebugCore.ok(sender, "机器调度已全局暂停 (队列保留)")
            }
        }
        literal("resume") {
            exec<CommandSender> {
                MachineScheduler.setPaused(false)
                DebugCore.ok(sender, "机器调度已恢复")
            }
        }
        literal("toggle") {
            exec<CommandSender> {
                MachineScheduler.setPaused(!MachineScheduler.paused)
                DebugCore.ok(sender, "机器调度暂停 = ${MachineScheduler.paused}")
            }
        }
        literal("interval") {
            dynamic("value") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "5", "10", "20") }
                exec<CommandSender> {
                    val value = ctx["value"].toLongOrNull()
                    if (value == null || value < 1) {
                        DebugCore.fail(sender, "需要一个 ≥ 1 的整数 (MC 刻)")
                        return@exec
                    }
                    val old = MachineScheduler.interval
                    MachineScheduler.configure(MachineScheduler.budget, MachineScheduler.asyncMatch, value.coerceAtMost(72000))
                    CargoBlockEntityController.tickIntervalOverride = value.coerceAtMost(72000)
                    DebugCore.ok(sender, "ctick 周期 $old -> ${MachineScheduler.interval} MC 刻 (机器 + 物流, 仅本次运行有效)")
                    DebugCore.hint(sender, "改回配置值用 /ctfdebug reload")
                }
            }
        }
        literal("budget") {
            dynamic("value") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("64", "256", "1024") }
                exec<CommandSender> {
                    val value = ctx["value"].toIntOrNull()
                    if (value == null || value < 1) {
                        DebugCore.fail(sender, "需要一个 ≥ 1 的整数 (台/世界/轮)")
                        return@exec
                    }
                    val old = MachineScheduler.budget
                    MachineScheduler.configure(value, MachineScheduler.asyncMatch, MachineScheduler.interval)
                    DebugCore.ok(sender, "预算 $old -> ${MachineScheduler.budget} 台/世界/轮")
                }
            }
        }
        literal("auto") {
            exec<CommandSender> {
                val next = !MachineScheduler.asyncMatch
                MachineScheduler.configure(MachineScheduler.budget, next, MachineScheduler.interval)
                DebugCore.ok(sender, "异步配方预热 = $next")
            }
            literal("on") {
                exec<CommandSender> {
                    MachineScheduler.configure(MachineScheduler.budget, true, MachineScheduler.interval)
                    DebugCore.ok(sender, "异步配方预热 = true")
                }
            }
            literal("off") {
                exec<CommandSender> {
                    MachineScheduler.configure(MachineScheduler.budget, false, MachineScheduler.interval)
                    DebugCore.ok(sender, "异步配方预热 = false (同步匹配, 便于打断点式排查)")
                }
            }
        }
        literal("queue") {
            exec<CommandSender> { DebugDump.scheduler().forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") } }
        }
        literal("clear") {
            exec<CommandSender> {
                val cleared = MachineScheduler.clearQueues()
                val cargo = CargoScheduler.consumeDirty()
                DebugCore.ok(sender, "已清空 $cleared 个世界的待处理队列" + if (cargo) " (物流脏标记已消费)" else "")
            }
        }
    }

    // ================================================================== //
    // trace —— 运行时追踪
    // ================================================================== //

    @CommandBody
    val trace = subCommand {
        exec<CommandSender> { traceShow(sender, "40") }
        literal("on") {
            exec<CommandSender> {
                DebugCore.tracing = true
                DebugCore.ok(sender, "运行时追踪已开启 (机器步进/配方匹配/事件/搬运)")
                DebugCore.hint(sender, "用 /ctfdebug trace show 查看; 忘记关会略微增加开销")
            }
        }
        literal("off") {
            exec<CommandSender> {
                DebugCore.tracing = false
                DebugCore.ok(sender, "运行时追踪已关闭 (缓冲保留 ${DebugCore.traceTotal()} 条)")
            }
        }
        literal("clear") {
            exec<CommandSender> {
                DebugCore.clearTrace()
                DebugCore.ok(sender, "追踪缓冲已清空")
            }
        }
        literal("show") {
            exec<CommandSender> { traceShow(sender, "40") }
            dynamic("count") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("20", "40", "128") }
                exec<CommandSender> { traceShow(sender, ctx["count"]) }
            }
        }
    }

    // ================================================================== //
    // mark —— 持久化方块标记
    // ================================================================== //

    @CommandBody
    val mark = subCommand {
        exec<CommandSender> { markToggle(sender, null, null, null, null) }
        literal("on") {
            exec<CommandSender> { markSet(sender, true, null, null, null, null) }
        }
        literal("off") {
            exec<CommandSender> { markSet(sender, false, null, null, null, null) }
        }
        literal("list") {
            exec<CommandSender> { markList(sender, null) }
            dynamic("page", optional = true) {
                exec<CommandSender> { markList(sender, ctx["page"]) }
            }
        }
        literal("tp") {
            dynamic("index") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "2", "3") }
                exec<Player> { markTeleport(sender, ctx["index"]) }
            }
        }
        literal("clear") {
            exec<CommandSender> {
                val count = DebugState.size
                DebugState.clear()
                DebugCore.ok(sender, "已清空 $count 个调试标记 (存档里的标记会在方块下次保存时同步清除)")
            }
        }
        // /ctfdebug mark <世界名> <x> <y> <z>
        literal("at") {
            dynamic("world") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
                dynamic("x") {
                    dynamic("y") {
                        dynamic("z") {
                            exec<CommandSender> { markToggle(sender, ctx["x"], ctx["y"], ctx["z"], ctx["world"]) }
                        }
                    }
                }
            }
        }
    }

    // ================================================================== //
    // machine —— 单机深挖
    // ================================================================== //

    @CommandBody
    val machine = subCommand {
        exec<CommandSender> { blockStatus(sender, null, null, null, null) }
        literal("state") {
            exec<CommandSender> { machineAction(sender, null, null, null, null) { machineState(sender, it) } }
        }
        literal("recipes") {
            exec<CommandSender> { machineAction(sender, null, null, null, null) { machineRecipes(sender, it) } }
        }
        literal("test") {
            exec<CommandSender> { machineAction(sender, null, null, null, null) { machineTest(sender, it) } }
        }
        literal("slots") {
            exec<CommandSender> { machineAction(sender, null, null, null, null) { machineSlots(sender, it) } }
        }
        literal("grid") {
            exec<CommandSender> { machineAction(sender, null, null, null, null) { machineGrid(sender, it) } }
        }
        literal("wake") {
            exec<CommandSender> {
                machineAction(sender, null, null, null, null) { machine ->
                    MachineProcessor.wake(machine)
                    MachineScheduler.enqueue(machine)
                    DebugCore.ok(sender, "已唤醒并重新入队")
                }
            }
        }
        literal("pause") {
            exec<CommandSender> {
                machineAction(sender, null, null, null, null) { machine ->
                    machine.state.paused = true
                    DebugCore.ok(sender, "已暂停该机器")
                }
            }
        }
        literal("resume") {
            exec<CommandSender> {
                machineAction(sender, null, null, null, null) { machine ->
                    machine.state.paused = false
                    MachineProcessor.wake(machine)
                    MachineScheduler.enqueue(machine)
                    DebugCore.ok(sender, "已恢复该机器")
                }
            }
        }
        literal("step") {
            dynamic("times") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "10", "100") }
                exec<CommandSender> {
                    machineAction(sender, null, null, null, null) { machine -> machineStep(sender, machine, ctx["times"]) }
                }
            }
        }
        literal("energy") {
            dynamic("amount") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("0", "1000", "100000") }
                exec<CommandSender> {
                    machineAction(sender, null, null, null, null) { machine -> machineEnergy(sender, machine, ctx["amount"]) }
                }
            }
        }
        literal("status") {
            dynamic("value") {
                suggestion<CommandSender>(uncheck = true) { _, _ ->
                    MachineStatus.entries.map { it.key }
                }
                exec<CommandSender> {
                    machineAction(sender, null, null, null, null) { machine -> machineForceStatus(sender, machine, ctx["value"]) }
                }
            }
        }
        literal("redstone") {
            dynamic("mode") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> RedstoneMode.entries.map { it.key } }
                exec<CommandSender> {
                    machineAction(sender, null, null, null, null) { machine -> machineRedstone(sender, machine, ctx["mode"]) }
                }
            }
        }
        literal("tp") {
            exec<Player> { machineTeleport(sender, null, null, null, null) }
            dynamic("world") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
                dynamic("x") {
                    dynamic("y") {
                        dynamic("z") {
                            exec<Player> { machineTeleport(sender, ctx["x"], ctx["y"], ctx["z"], ctx["world"]) }
                        }
                    }
                }
            }
        }
        // 带坐标的所有形态: /ctfdebug machine <动作> <世界名> <x> <y> <z>
        literal("at") {
            dynamic("world") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
                dynamic("x") {
                    dynamic("y") {
                        dynamic("z") {
                            exec<CommandSender> { blockStatus(sender, ctx["x"], ctx["y"], ctx["z"], ctx["world"]) }
                        }
                    }
                }
            }
        }
    }

    // ================================================================== //
    // power —— 电力深挖
    // ================================================================== //

    @CommandBody
    val power = subCommand {
        exec<CommandSender> { powerNet(sender) }
        literal("net") {
            exec<CommandSender> { powerNet(sender) }
        }
        literal("nodes") {
            exec<CommandSender> { powerNodes(sender) }
        }
        literal("at") {
            exec<CommandSender> { powerAt(sender, null, null, null, null) }
            dynamic("world") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
                dynamic("x") {
                    dynamic("y") {
                        dynamic("z") {
                            exec<CommandSender> { powerAt(sender, ctx["x"], ctx["y"], ctx["z"], ctx["world"]) }
                        }
                    }
                }
            }
        }
        literal("pool") {
            dynamic("identity") {
                exec<CommandSender> { powerPool(sender, ctx["identity"]) }
            }
        }
        literal("recompute") {
            exec<CommandSender> {
                val manager = PowerNodeBridge.manager
                if (manager == null) {
                    DebugCore.fail(sender, "电力拓扑未运行")
                    return@exec
                }
                manager.markAllDirty()
                val before = manager.networks().size
                DebugCore.ok(sender, "已标记全部节点待重算 (当前 $before 个网络); 一个周期后生效")
                DebugCore.hint(sender, "想立刻看到结果: /ctfdebug tick 或 /ctfdebug power net")
            }
        }
        literal("charge") {
            dynamic("amount") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1000", "10000") }
                exec<CommandSender> { powerCharge(sender, ctx["amount"], null, null, null, null) }
            }
            dynamic("world") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
                dynamic("x") {
                    dynamic("y") {
                        dynamic("z") {
                            dynamic("amount") {
                                exec<CommandSender> {
                                    powerCharge(sender, ctx["amount"], ctx["x"], ctx["y"], ctx["z"], ctx["world"])
                                }
                            }
                        }
                    }
                }
            }
        }
        literal("drain") {
            dynamic("amount") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1000", "10000") }
                exec<CommandSender> { powerDrain(sender, ctx["amount"], null, null, null, null) }
            }
        }
    }

    // ================================================================== //
    // cargo —— 物流深挖
    // ================================================================== //

    @CommandBody
    val cargo = subCommand {
        exec<CommandSender> { cargoNet(sender) }
        literal("net") {
            exec<CommandSender> { cargoNet(sender) }
        }
        literal("at") {
            exec<CommandSender> { cargoAt(sender, null, null, null, null) }
            dynamic("world") {
                suggestion<CommandSender>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
                dynamic("x") {
                    dynamic("y") {
                        dynamic("z") {
                            exec<CommandSender> { cargoAt(sender, ctx["x"], ctx["y"], ctx["z"], ctx["world"]) }
                        }
                    }
                }
            }
        }
        literal("storage") {
            exec<CommandSender> { cargoStorage(sender, null, null, null, null) }
        }
        literal("recompute") {
            exec<CommandSender> {
                val before = CargoNetworkManager.networkCount
                CargoScheduler.markDirty()
                val networks = runCatching { CargoNetworkManager.recompute() }
                    .onFailure { DebugCore.fail(sender, "重算失败: ${it.message}") }
                    .getOrDefault(-1)
                if (networks >= 0) {
                    DebugCore.ok(sender, "物流拓扑已重算: $before -> $networks 个网络 (${CargoNetworkManager.nodeCount} 节点)")
                }
            }
        }
        literal("channel") {
            exec<CommandSender> { cargoChannel(sender, null, null, null, null) }
        }
        literal("target") {
            exec<CommandSender> { cargoTarget(sender, null, null, null, null) }
        }
        literal("settarget") {
            dynamic("x") {
                dynamic("y") {
                    dynamic("z") {
                        exec<Player> { cargoSetTarget(sender, ctx["x"], ctx["y"], ctx["z"]) }
                    }
                }
            }
        }
        literal("crafter") {
            exec<CommandSender> { cargoCrafter(sender, null, null, null, null) }
        }
        literal("particles") {
            exec<CommandSender> {
                cargoAction(sender, null, null, null, null) { key ->
                    val now = ParticleToggle.get(key)
                    ParticleToggle.set(key, !now)
                    DebugCore.ok(sender, "该节点粒子显示 = ${!now}")
                }
            }
        }
    }

    // ================================================================== //
    // item —— 物品
    // ================================================================== //

    @CommandBody
    val item = subCommand {
        exec<CommandSender> { itemIdentify(sender) }
        literal("id") {
            exec<CommandSender> { itemIdentify(sender) }
        }
        literal("nbt") {
            exec<Player> { itemNbt(sender) }
        }
        literal("hand") {
            exec<Player> { itemNbt(sender) }
        }
        literal("parse") {
            dynamic("key") {
                exec<CommandSender> { itemParse(sender, ctx["key"]) }
            }
        }
        literal("build") {
            dynamic("key") {
                exec<CommandSender> { itemBuild(sender, ctx["key"], "1") }
                dynamic("amount", optional = true) {
                    suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "16", "64") }
                    exec<CommandSender> { itemBuild(sender, ctx["key"], ctx["amount"]) }
                }
            }
        }
        literal("give") {
            dynamic("key") {
                suggestion<CommandSender>(uncheck = true) { _, _ ->
                    ItemManager.all.take(64).map { it.path }
                }
                exec<Player> { giveToPlayer(sender, sender, ctx["key"], "1") }
                dynamic("amount", optional = true) {
                    suggestion<CommandSender>(uncheck = true) { _, _ -> listOf("1", "16", "64") }
                    exec<Player> { giveToPlayer(sender, sender, ctx["key"], ctx["amount"]) }
                }
            }
        }
        literal("tags") {
            dynamic("key") {
                exec<CommandSender> { itemTags(sender, ctx["key"]) }
            }
        }
        literal("list") {
            exec<CommandSender> { itemList(sender, null) }
            dynamic("page", optional = true) {
                exec<CommandSender> { itemList(sender, ctx["page"]) }
            }
        }
    }

    // ================================================================== //
    // give / tphere —— 其它插件给的便利入口
    // ================================================================== //

    @CommandBody
    val give = subCommand {
        dynamic("player") {
            suggestion<Player>(uncheck = true) { _, _ -> Bukkit.getOnlinePlayers().map { it.name } }
            dynamic("key") {
                suggestion<Player>(uncheck = true) { _, _ -> ItemManager.all.take(64).map { it.path } }
                exec<CommandSender> {
                    val target = Bukkit.getPlayerExact(ctx["player"])
                    if (target == null) {
                        DebugCore.fail(sender, "玩家不在线: ${ctx["player"]}")
                        return@exec
                    }
                    giveToPlayer(sender, target, ctx["key"], "1")
                }
                dynamic("amount", optional = true) {
                    exec<CommandSender> {
                        val target = Bukkit.getPlayerExact(ctx["player"])
                        if (target == null) {
                            DebugCore.fail(sender, "玩家不在线: ${ctx["player"]}")
                            return@exec
                        }
                        giveToPlayer(sender, target, ctx["key"], ctx["amount"])
                    }
                }
            }
        }
    }

    @CommandBody
    val tphere = subCommand {
        dynamic("x") {
            dynamic("y") {
                dynamic("z") {
                    exec<Player> { tphere(sender, ctx["x"], ctx["y"], ctx["z"]) }
                }
            }
        }
    }

    // ================================================================== //
    // ui —— 界面
    // ================================================================== //

    @CommandBody
    val ui = subCommand {
        exec<Player> {
            io.github.zzzyyylllty.chotenfun.menu.GuideMenus.openMainMenu(sender, 0)
            DebugCore.ok(sender, "已打开物品图鉴")
        }
        literal("guide") {
            exec<Player> {
                io.github.zzzyyylllty.chotenfun.menu.GuideMenus.openMainMenu(sender, 0)
                DebugCore.ok(sender, "已打开物品图鉴")
            }
        }
        literal("machine") {
            exec<Player> {
                val block = DebugCore.targetBlock(sender, TARGET_RANGE) ?: run {
                    DebugCore.fail(sender, "准星未指向方块")
                    return@exec
                }
                val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
                val machine = MachineRegistry.get(key) ?: run {
                    DebugCore.fail(sender, "该位置没有在线机器")
                    return@exec
                }
                io.github.zzzyyylllty.chotenfun.machine.MachineMenus.open(sender, machine)
                DebugCore.ok(sender, "已打开机器菜单 (${machine.machineId})")
            }
        }
        literal("item") {
            dynamic("key") {
                exec<Player> { uiItem(sender, ctx["key"]) }
            }
        }
    }

    // ================================================================== //
    // menu —— 菜单 (menus/ 文件夹)
    // ================================================================== //

    @CommandBody
    val menu = subCommand {
        exec<CommandSender> {
            io.github.zzzyyylllty.chotenfun.menu.MenuApi.summary()
                .forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") }
        }
        literal("list") {
            exec<CommandSender> {
                val menus = io.github.zzzyyylllty.chotenfun.menu.MenuApi.list()
                if (menus.isEmpty()) {
                    DebugCore.warn(sender, "没有任何菜单 (检查 plugins/ChoTenFuns/menus/)")
                    return@exec
                }
                DebugCore.line(sender, "共 ${menus.size} 个菜单")
                menus.sortedBy { it.id }.forEach { def ->
                    DebugCore.kv(sender, def.id, "${def.type} / ${def.resolvedRows} 行 / ${def.slots.size} 格 <- ${def.source}")
                }
            }
        }
        literal("show") {
            dynamic("id") {
                exec<CommandSender> {
                    val def = io.github.zzzyyylllty.chotenfun.menu.MenuApi.getOrFallback(ctx["id"])
                    if (def == null) {
                        DebugCore.fail(sender, "找不到菜单: ${ctx["id"]}")
                        return@exec
                    }
                    io.github.zzzyyylllty.chotenfun.menu.MenuApi.draw(def)
                        .forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") }
                }
            }
        }
        literal("check") {
            exec<CommandSender> {
                val menus = io.github.zzzyyylllty.chotenfun.menu.MenuApi.list()
                if (menus.isEmpty()) {
                    DebugCore.warn(sender, "没有任何菜单可校验")
                    return@exec
                }
                var problems = 0
                menus.forEach { def ->
                    val issues = io.github.zzzyyylllty.chotenfun.menu.MenuApi.validate(def)
                    if (issues.isEmpty()) {
                        DebugCore.ok(sender, "${def.id}: 正常")
                    } else {
                        problems += issues.size
                        DebugCore.warn(sender, "${def.id}: ${issues.size} 个问题")
                        issues.forEach { DebugCore.send(sender, "<dark_gray>│ <#c4797a>$it") }
                    }
                }
                if (problems == 0) {
                    DebugCore.ok(sender, "全部 ${menus.size} 个菜单校验通过")
                } else {
                    DebugCore.warn(sender, "共 $problems 个问题, 请检查 menus/ 下的配置")
                }
            }
        }
        literal("reload") {
            exec<CommandSender> {
                val count = runCatching { io.github.zzzyyylllty.chotenfun.menu.MenuApi.reload() }
                    .getOrElse {
                        DebugCore.fail(sender, "重载失败: ${it.message}")
                        return@exec
                    }
                io.github.zzzyyylllty.chotenfun.menu.MenuApi.validateAndWarn()
                DebugCore.ok(sender, "已重载 $count 个菜单")
            }
        }
        literal("open") {
            dynamic("id") {
                exec<Player> {
                    val ok = io.github.zzzyyylllty.chotenfun.menu.MenuOpener.open(sender, ctx["id"])
                    if (ok) DebugCore.ok(sender, "已打开菜单 ${ctx["id"]}")
                    else DebugCore.fail(sender, "找不到菜单: ${ctx["id"]}")
                }
            }
        }
    }

    // ================================================================== //
    // config —— 配置
    // ================================================================== //

    @CommandBody
    val config = subCommand {
        exec<CommandSender> {
            DebugDump.config().forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") }
        }
        literal("get") {
            dynamic("path") {
                exec<CommandSender> {
                    val path = ctx["path"]
                    val value = runCatching { ChoTenFun.config.get(path) }.getOrNull()
                    if (value == null) {
                        DebugCore.warn(sender, "配置项不存在或为空: $path")
                    } else {
                        DebugCore.kv(sender, path, value)
                        DebugCore.line(sender, "类型: ${value.javaClass.simpleName}")
                    }
                }
            }
        }
        literal("set") {
            dynamic("path") {
                dynamic("value") {
                    exec<CommandSender> { configSet(sender, ctx["path"], ctx["value"]) }
                }
            }
        }
        literal("devmode") {
            exec<CommandSender> {
                ChoTenFun.devMode = !ChoTenFun.devMode
                DebugCore.devMode = ChoTenFun.devMode
                DebugCore.ok(sender, "devMode = ${ChoTenFun.devMode} (仅本次运行; 永久生效请改 config.yml dev-mode)")
            }
        }
    }

    // ================================================================== //
    // tp —— 位移
    // ================================================================== //

    @CommandBody
    val tp = subCommand {
        dynamic("x") {
            dynamic("y") {
                dynamic("z") {
                    exec<Player> { tpTo(sender, null, ctx["x"], ctx["y"], ctx["z"]) }
                }
            }
        }
        dynamic("world") {
            suggestion<Player>(uncheck = true) { _, _ -> Bukkit.getWorlds().map { it.name } }
            dynamic("x") {
                dynamic("y") {
                    dynamic("z") {
                        exec<Player> { tpTo(sender, ctx["world"], ctx["x"], ctx["y"], ctx["z"]) }
                    }
                }
            }
        }
    }

    // ================================================================== //
    // 帮助
    // ================================================================== //

    private fun help(sender: CommandSender) {
        DebugCore.title(sender, "ChoTenFuns 调试控制台 (/ctfdebug)")
        DebugCore.line(sender, "准星指向方块时可省略坐标; 控制台请用 <世界名> <x> <y> <z>.")
        group(sender, "体检", listOf(
            "diag" to "一键体检 (依赖/行为注册/拓扑/调度/悬空引用)",
            "report" to "完整状态快照 + 计数器",
            "counters [reset]" to "机器步进/配方匹配/事件/搬运/被吞异常",
            "perf" to "节拍耗时、TPS、内存、各世界节拍",
            "reload" to "深度重载 (内容 + 调度 + 拓扑 + 物流)",
        ))
        group(sender, "方块", listOf(
            "status" to "看该方块在机器/电力/物流里的全部身份",
            "mark" to "切换持久化调试标记 (存档保存 + 粒子)",
            "mark list|tp <n>|clear|on|off" to "管理调试标记",
        ))
        group(sender, "转储", listOf(
            "dump <对象> [页]" to "对象: ${DebugDump.TARGETS.joinToString(", ")}",
            "dump config" to "生效配置 vs 运行时值 (检查 reload 是否漏项)",
            "dump machines" to "在线机器清单 (带排队/任务信息)",
        ))
        group(sender, "节拍", listOf(
            "tick" to "立即跑一轮 ChoTen tick",
            "tick <n>" to "连续跑 n 轮 (上限 2000)",
            "tick pause|resume|toggle" to "全局暂停/恢复机器调度",
            "tick interval <MC刻>" to "临时改 ctick 周期 (机器 + 物流)",
            "tick budget <n>" to "临时改每世界处理预算",
            "tick auto on|off" to "开关异步配方预热",
            "tick queue|info" to "队列与各世界节拍详情",
            "tick clear" to "清空所有世界的待处理队列",
        ))
        group(sender, "追踪", listOf(
            "trace on|off" to "开关运行时追踪 (环形缓冲)",
            "trace show [行数]" to "查看最近追踪",
            "trace clear" to "清空缓冲",
        ))
        group(sender, "机器", listOf(
            "machine state" to "状态/能量/任务/燃烧/发电",
            "machine recipes" to "可匹配配方 + 当前匹配结果 + 输出空间",
            "machine slots" to "槽位表 + 过滤 + 实际内容",
            "machine test" to "即时跑一步处理器, 看状态迁移",
            "machine step <n>" to "强制推进 n 轮 (只影响这台)",
            "machine energy <值>" to "设置内部缓存电力",
            "machine pause|resume|wake" to "单机控制",
            "machine redstone <ignore|on|off>" to "改红石模式",
            "machine status <状态>" to "强制写状态 (复现 UI)",
            "machine grid" to "该机所在电网",
            "machine tp" to "瞬移到机器旁",
        ))
        group(sender, "电力", listOf(
            "power net|nodes" to "全部电网 / 节点类型分布",
            "power at" to "准星方块的电网 + 池 + 邻居",
            "power pool <identity>" to "查单个池",
            "power recompute" to "标记全部节点待重算",
            "power charge <n>" to "给准星所在电网池充能 (调试)",
            "power drain <n>" to "从准星所在电网池抽能 (调试)",
        ))
        group(sender, "物流", listOf(
            "cargo net" to "全部物流网络",
            "cargo at" to "节点详情 (类型/变体/端点/频道/目标)",
            "cargo storage" to "端点库存快照",
            "cargo recompute" to "立即重算物流拓扑",
            "cargo channel" to "无线收发器频道",
            "cargo target|settarget <x y z>" to "坐标传输器目标",
            "cargo crafter" to "自动合成机的蓝图与材料检查",
            "cargo particles" to "切换节点粒子显示",
        ))
        group(sender, "物品/界面/配置", listOf(
            "item nbt" to "手持物品完整 NBT + 识别结果",
            "item parse|build <key>" to "解析/构建测试 (看落在哪个物品源)",
            "item tags <key>" to "物品标签匹配测试",
            "item give <key> [数量]" to "给自己物品",
            "item list [页]" to "全部本插件物品",
            "ui guide|machine|item <key>" to "打开图鉴/机器/物品界面",
            "menu list" to "列出 menus/ 下已加载的菜单",
            "menu show <id>" to "用字符网格打印某个菜单的布局",
            "menu check" to "校验全部菜单 (槽位越界/未知模板/未用字符)",
            "menu reload" to "只重载 menus/ (不重启调度与拓扑)",
            "menu open <id>" to "直接打开一个纯配置菜单",
            "config get|set <路径> [值]" to "读写配置并保存",
            "config devmode" to "切换 devMode",
            "tp <x y z> | tp <世界> <x y z>" to "瞬移",
            "give <玩家> <key> [数量]" to "给他人物品",
            "tphere <x y z>" to "把目标方块旁的生物传过来 (调试用)",
        ))
    }

    private fun group(sender: CommandSender, title: String, entries: List<Pair<String, String>>) {
        DebugCore.section(sender, title)
        entries.forEach { (cmd, desc) ->
            DebugCore.send(sender, "<dark_gray>│ <#e4e4e8>/ctfdebug $cmd <#6d6d76>— $desc")
        }
    }

    // ================================================================== //
    // 体检
    // ================================================================== //

    private fun diag(sender: CommandSender) {
        DebugCore.title(sender, "体检")
        DebugCore.section(sender, "插件环境")
        DebugCore.describePlugins().forEach { DebugCore.send(sender, "<dark_gray>│ $it") }

        DebugCore.section(sender, "CraftEngine 行为注册")
        DebugCore.flag(
            sender, "power node 行为",
            io.github.zzzyyylllty.chotenfun.power.PowerBlockBehaviors.powerEnabled,
        )
        DebugCore.flag(
            sender, "machine 行为",
            io.github.zzzyyylllty.chotenfun.machine.MachineBlockBehaviors.registered,
            if (io.github.zzzyyylllty.chotenfun.machine.MachineBlockBehaviors.registered) "" else "LOAD 阶段注册失败",
        )
        DebugCore.flag(
            sender, "cargo 行为",
            io.github.zzzyyylllty.chotenfun.cargo.CargoBlockBehaviors.registered,
        )
        DebugCore.kv(sender, "默认电网距离", io.github.zzzyyylllty.chotenfun.power.PowerBlockBehaviors.defaultPowerDistance)

        DebugCore.section(sender, "电力")
        val manager = PowerNodeBridge.manager
        if (manager == null) {
            DebugCore.warn(sender, "拓扑未运行 (power.enabled=false?) —— 所有机器都取不到电")
        } else {
            val networks = manager.networks()
            DebugCore.kv(sender, "节点 / 网络", "${manager.nodeCount()} / ${networks.size}")
            when {
                networks.isEmpty() -> DebugCore.warn(sender, "没有任何电网 —— 检查方块 power_distance (0 = 永不相连)")
                networks.any { !it.isUsable } -> DebugCore.warn(
                    sender, "${networks.count { !it.isUsable }} 个网络不可用: " +
                        networks.filter { !it.isUsable }.take(4).joinToString(", ") { it.reason }
                )
                else -> DebugCore.ok(sender, "${networks.size} 个网络全部活跃")
            }
        }

        DebugCore.section(sender, "机器")
        DebugCore.kv(sender, "定义 / 配方 / 实例", "${MachineDefinitionRegistry.size} / ${MachineRecipeManager.size} / ${MachineRegistry.size}")
        if (!MachineScheduler.isRunning()) DebugCore.warn(sender, "调度器未运行 —— 机器不会前进")
        if (MachineScheduler.paused) DebugCore.warn(sender, "调度被全局暂停 (调试后忘记恢复?)")
        val dangling = MachineRegistry.all().filter { it.definition == null }
        if (dangling.isNotEmpty()) {
            DebugCore.warn(sender, "${dangling.size} 台实例找不到定义 (reload 删了机器定义?)")
            dangling.take(5).forEach {
                DebugCore.line(sender, "<#c4797a>${it.machineId} @ ${it.key.x},${it.key.y},${it.key.z}")
            }
        }
        val byStatus = HashMap<MachineStatus, Int>()
        for (machine in MachineRegistry.all()) byStatus.merge(machine.state.status, 1, Int::plus)
        if (byStatus.isNotEmpty()) {
            DebugCore.line(sender, "状态分布: " + byStatus.entries.sortedByDescending { it.value }
                .joinToString(" ") { "${it.key.key}×${it.value}" })
        }
        val errored = byStatus[MachineStatus.ERROR] ?: 0
        if (errored > 0) DebugCore.warn(sender, "$errored 台机器处于 error (用 /ctfdebug machine state 逐台看)")

        DebugCore.section(sender, "物流")
        DebugCore.kv(sender, "节点 / 网络", "${CargoNetworkManager.nodeCount} / ${CargoNetworkManager.networkCount}")
        if (!CargoScheduler.running) DebugCore.warn(sender, "物流拓扑心跳未运行 —— 节点不会入网")
        val usable = CargoNetworkManager.networks().count { it.isUsable }
        if (usable < CargoNetworkManager.networkCount) {
            DebugCore.warn(sender, "${CargoNetworkManager.networkCount - usable} 个物流网不可用 (缺中枢/中枢冲突 -> 传输停摆)")
        }

        DebugCore.section(sender, "内容与外部源")
        DebugCore.kv(sender, "物品 / 图鉴配方", "${ItemManager.size} / ${io.github.zzzyyylllty.chotenfun.recipe.RecipeManager.recipeCount}")
        val sources = ExternalItemHelper.sources()
        DebugCore.kv(sender, "外部物品源", sources.joinToString(", ").ifBlank { "无 (只影响 <provider>:<id> 写法)" })
        DebugCore.kv(sender, "Sertraline", "开启=${io.github.zzzyyylllty.chotenfun.item.SertralineItemSource.isEnabled()}" +
            " 已同步=${io.github.zzzyyylllty.chotenfun.item.SertralineItemSource.isRegistered()}" +
            " 收录=${io.github.zzzyyylllty.chotenfun.item.SertralineItemSource.ids().size}")

        DebugCore.send(sender, "")
        DebugCore.line(sender, "下一步: <#e4e4e8>/ctfdebug status <#9a9aa2>(准星方块) · <#e4e4e8>/ctfdebug dump machines")
    }

    private fun report(sender: CommandSender) {
        DebugDump.summary().forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") }
        DebugCore.send(sender, "")
        counters(sender)
        DebugCore.section(sender, "追踪缓冲")
        val tail = DebugCore.traceTail(10)
        if (tail.isEmpty()) {
            DebugCore.line(sender, "<#6d6d76>无 (用 /ctfdebug trace on 开启)")
        } else {
            tail.forEach { DebugCore.send(sender, "<dark_gray>│ $it") }
        }
    }

    private fun counters(sender: CommandSender) {
        DebugCore.title(sender, "运行时计数器")
        DebugCore.kv(sender, "机器 tick 步", DebugCore.tickSteps.get())
        DebugCore.kv(sender, "配方匹配 (尝试/命中)", "${DebugCore.recipeMatches.get()} / ${DebugCore.recipeHits.get()}")
        DebugCore.kv(sender, "发出事件", DebugCore.eventsFired.get())
        DebugCore.kv(sender, "物流搬运 (次数/件数)", "${DebugCore.transportCalls.get()} / ${DebugCore.transportItems.get()}")
        DebugCore.kv(sender, "被吞掉的异常", DebugCore.swallowedErrors.get())
        DebugCore.kv(sender, "追踪记录", "${DebugCore.traceTotal()} 条 (缓冲 ${DebugCore.traceCapacity})")
        DebugCore.hint(sender, "自本次启动累计; /ctfdebug counters reset 归零")
    }

    private fun perf(sender: CommandSender) {
        DebugCore.title(sender, "性能")
        val (used, total, max) = DebugCore.memoryMb()
        DebugCore.kv(sender, "堆内存", "${used}MB 已用 / ${total}MB 已分配 / ${max}MB 上限")
        DebugCore.kv(sender, "uptime", DebugCore.uptime())
        DebugCore.kv(sender, "当前线程", DebugCore.threadName() + if (DebugCore.onMainThread()) " (主线程)" else " (异步)")
        DebugCore.kv(sender, "TPS (1m 平均)", "%.2f".format(runCatching { Bukkit.getTPS()[0] }.getOrDefault(0.0)))
        DebugCore.kv(sender, "机器实例 / 上轮处理 / 队列", "${MachineRegistry.size} / ${MachineScheduler.lastProcessed} / ${MachineScheduler.lastQueueSize}")
        DebugCore.kv(sender, "节拍", "每 ${MachineScheduler.interval} MC 刻, 预算 ${MachineScheduler.budget}/世界")
        DebugCore.section(sender, "各世界")
        Bukkit.getWorlds().forEach { world ->
            val id = world.uid.toString()
            DebugCore.line(
                sender,
                "<#e4e4e8>${world.name}<#6d6d76>: 机器 ${MachineRegistry.byWorld(id).size}" +
                    " 轮次 ${MachineScheduler.worldTick(id)} busy=${MachineScheduler.isWorldBusy(id)}" +
                    " 区块 ${world.loadedChunks.size}",
            )
        }
        val worlds = Bukkit.getWorlds().size.coerceAtLeast(1)
        if (MachineScheduler.lastQueueSize > MachineScheduler.budget * 2 * worlds) {
            DebugCore.warn(sender, "队列积压远超预算 —— 调大 machine.tick-budget 或减少常加载机器")
        }
    }

    // ================================================================== //
    // status —— 方块综合视图
    // ================================================================== //

    private fun blockStatus(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        DebugCore.title(sender, "方块状态 ${DebugCore.describe(block)}")
        DebugCore.kv(sender, "材料", block.type.name)
        DebugCore.flag(sender, "调试标记", DebugState.isMarked(key))

        DebugCore.section(sender, "机器")
        val machine = MachineRegistry.get(key)
        if (machine == null) {
            DebugCore.line(sender, "<#6d6d76>该位置没有在线机器实例 (非机器方块, 或区块未激活)")
        } else {
            renderMachineState(sender, machine)
            renderRecipeMatch(sender, machine)
        }

        DebugCore.section(sender, "电力节点")
        val manager = PowerNodeBridge.manager
        if (manager == null) {
            DebugCore.line(sender, "<#6d6d76>电力拓扑未运行")
        } else {
            val node = manager.node(key)
            if (node == null) {
                DebugCore.line(sender, "<#c4797a>该位置不在电力拓扑里")
            } else {
                DebugCore.kv(sender, "角色", "${node.type.name}  距离=${node.powerDistance}")
                DebugCore.kv(sender, "节点发电/容量", "${node.generationRate}B/t / ${node.energyCapacity}B")
                val network = manager.network(key)
                if (network == null) {
                    DebugCore.warn(sender, "尚未入网 (等下轮拓扑重算, 或孤立节点)")
                } else {
                    val pool = ChoTenFun.powerGridEnergy.pool(network.identity)
                    DebugCore.kv(sender, "所在电网", "${network.identity.substringBefore(':')}" +
                        " (${network.nodes.size} 节点, ${network.reason})")
                    DebugCore.kv(sender, "电网池", "${pool?.stored ?: 0L} / ${pool?.capacity ?: 0L} B")
                    if (!network.isUsable) DebugCore.warn(sender, "电网不可用 (${network.reason}) -> 取不到电")
                }
            }
        }

        DebugCore.section(sender, "物流节点")
        val cargo = CargoNetworkManager.get(key)
        if (cargo == null) {
            DebugCore.line(sender, "<#6d6d76>该位置不是物流节点")
        } else {
            DebugCore.kv(sender, "类型", "${cargo.type.name.lowercase()} 距离=${cargo.linkDistance} 变体=${cargo.variant.key}")
            val storage = cargo.storage
            if (storage == null) {
                DebugCore.line(sender, "端点: <#6d6d76>无 (纯拓扑节点)")
            } else {
                DebugCore.kv(sender, "端点", "${storage.id} 在线=${storage.isOnline()}")
                val snapshot = runCatching { storage.snapshot() }.getOrDefault(emptyMap())
                DebugCore.kv(sender, "端点内容", if (snapshot.isEmpty()) "空" else
                    "${snapshot.size} 种 / ${snapshot.values.sum()} 件")
            }
            val network = CargoNetworkManager.network(key)
            if (network == null) {
                DebugCore.warn(sender, "尚未入网 (等待拓扑心跳)")
            } else {
                DebugCore.kv(sender, "所在物流网", "${network.identity.substringAfter(':')}" +
                    " (${network.nodeCount} 节点, 中枢×${network.hubCount}, ${network.reason})")
                if (!network.isUsable) DebugCore.warn(sender, "物流网不可用 (${network.reason}) -> 传输停摆")
                DebugCore.kv(sender, "中枢可用电量", "${io.github.zzzyyylllty.chotenfun.cargo.CargoTransfer.availableEnergy(key)} B")
                DebugCore.line(sender, "<#6d6d76>物流由中枢统一接电，当前物流节点无需单独出现在电力拓扑")
            }
            cargoBehaviorProbe(sender, key)
        }

        DebugCore.section(sender, "相邻容器")
        var found = 0
        for ((face, offset) in FACES_OFFSETS) {
            val neighbor = block.world.getBlockAt(block.x + offset[0], block.y + offset[1], block.z + offset[2])
            val holder = runCatching { neighbor.state as? org.bukkit.inventory.InventoryHolder }.getOrNull() ?: continue
            val inv = runCatching { holder.inventory }.getOrNull() ?: continue
            found++
            DebugCore.line(sender, "$face: <#7fa87a>${neighbor.type.name} <#6d6d76>(${inv.size} 槽)")
        }
        if (found == 0) DebugCore.line(sender, "<#6d6d76>六个方向都没有容器")
    }

    private val FACES_OFFSETS = listOf(
        "north" to intArrayOf(0, 0, -1),
        "south" to intArrayOf(0, 0, 1),
        "east" to intArrayOf(1, 0, 0),
        "west" to intArrayOf(-1, 0, 0),
        "up" to intArrayOf(0, 1, 0),
        "down" to intArrayOf(0, -1, 0),
    )

    private fun renderMachineState(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        val def = machine.definition
        val state = machine.state
        DebugCore.kv(sender, "machineId", machine.machineId)
        if (def == null) {
            DebugCore.warn(sender, "定义缺失 (reload 删掉?) -> 永远 error, 任务被冻结")
            return
        }
        DebugCore.kv(sender, "名称", def.name)
        DebugCore.kv(sender, "类型", "${def.type.id} (${def.type.energyRole.key}) 分组=${def.groupId}" +
            " 可选配方=${def.type.recipeOptional}")
        DebugCore.kv(sender, "状态", "<#ffee66>${state.status.key}")
        DebugCore.kv(sender, "能量", "${state.storedEnergy} / ${def.energyCapacity}B" +
            "  (max-draw ${def.maxDrawPerTick}B/t, 待机 ${def.idleDrain}B/t)")
        DebugCore.kv(sender, "暂停/休眠", "${state.paused} / ${state.off}  (空闲 ${state.idleTicks}t, 超时 ${def.idleTimeout}t)")
        DebugCore.kv(sender, "红石", "${state.redstoneMode.key} 当前供能=" +
            runCatching { machine.environment.isRedstonePowered(machine.key) }.getOrNull())
        DebugCore.kv(sender, "自动输出", "${state.autoOutput} (定义允许=${def.autoOutputAllowed})")
        state.job?.let { job ->
            DebugCore.kv(sender, "任务", "${job.recipeId}  ${job.progress}/${job.totalTicks}" +
                " (${"%.1f".format(job.progressRatio * 100)}%) ${job.energyPerTick}B/t 速率=${job.productionRate}")
        } ?: DebugCore.kv(sender, "任务", "无")
        state.recipeOutput?.let { DebugCore.kv(sender, "承诺产出", "${it.key} ×${it.amount}") }
        state.recipeByproduct?.let { DebugCore.kv(sender, "承诺副产", "${it.key} ×${it.amount}") }
        state.pendingOutput?.let { DebugCore.kv(sender, "待落槽成品", "${it.key} ×${it.amount}") }
        state.pendingByproduct?.let { DebugCore.kv(sender, "待落槽副产", "${it.key} ×${it.amount}") }
        state.burn?.let {
            DebugCore.kv(sender, "燃烧", "${it.fuelKey} 剩余 ${it.remainingTicks}/${it.totalTicks}t ${it.generationPerTick}B/t")
        }
        DebugCore.kv(sender, "发电", "本 tick ${state.generationPerTick}B 累计 ${state.generatedTotal}B" +
            " (定义 ${def.generationPerTick}×${def.generationMultiplier})")
        DebugCore.kv(sender, "生产缓冲", state.productionBuffer)
        DebugCore.kv(sender, "签名", "state=${state.inputSignature} 预热=${machine.lastWarmSignature}")
    }

    private fun renderRecipeMatch(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        val def = machine.definition ?: return
        val slots = machine.slotMap
        val inputs = slots.byRole(SlotRole.INPUT)
        val catalysts = slots.byRole(SlotRole.CATALYST)
        DebugCore.section(sender, "配方匹配")
        if (inputs.isEmpty()) {
            DebugCore.warn(sender, "没有输入槽 -> 永远匹配不到配方 (检查 ui.layout / slots)")
            return
        }
        val contents = inputs.mapNotNull { slot ->
            val itemKey = machine.access.itemKey(slot.index) ?: return@mapNotNull null
            if (machine.access.itemAmount(slot.index) <= 0) return@mapNotNull null
            "${slot.index}:$itemKey×${machine.access.itemAmount(slot.index)}"
        }
        DebugCore.kv(sender, "输入槽", contents.joinToString(", ").ifBlank { "空" })
        val matched = runCatching {
            MachineRecipeManager.match(
                machine.machineId, inputs, catalysts,
                machine.access::itemKey, machine.access::itemAmount, def.type.recipeOptional,
            )
        }.onFailure { DebugCore.countError("match", it) }.getOrNull()
        if (matched == null) {
            DebugCore.warn(sender, "当前输入匹配不到任何配方")
            val candidates = MachineRecipeManager.byMachine(machine.machineId)
            DebugCore.line(sender, "该机器共 ${candidates.size} 条配方; 前 6 条:")
            candidates.take(6).forEach { recipe ->
                DebugCore.line(sender, "  · ${recipe.id}: " +
                    (recipe.inputs.joinToString("+") { "${it.key}×${it.amount}" }.ifBlank { "无输入" }))
            }
            return
        }
        DebugCore.ok(sender, "匹配到 ${matched.id}")
        DebugCore.line(sender, "  ${matched.durationTicks}t ${matched.energyPerTick}B/t -> " +
            "${matched.output}×${matched.outputAmount}")
        val outSlots = slots.byRole(SlotRole.OUTPUT)
        val room = runCatching {
            MachineProcessor.hasRoom(machine, outSlots, matched.output, matched.outputAmount)
        }.getOrDefault(false)
        DebugCore.flag(sender, "输出槽放得下", room, if (room) "" else "会停在 output_full")
    }

    // ================================================================== //
    // dump

    private fun dumpObject(sender: CommandSender, target: String?, pageRaw: String?) {
        val name = target?.trim()
        if (name.isNullOrEmpty()) {
            DebugCore.fail(sender, "缺少对象名")
            DebugCore.line(sender, "可用: ${DebugDump.TARGETS.joinToString(", ")}")
            return
        }
        val lines = DebugDump.dump(name) ?: run {
            DebugCore.fail(sender, "未知转储对象: $name")
            DebugCore.line(sender, "可用: ${DebugDump.TARGETS.joinToString(", ")}")
            return
        }
        val pages = ((lines.size - 1) / PAGE_SIZE + 1).coerceAtLeast(1)
        val page = (pageRaw?.toIntOrNull() ?: 1).coerceIn(1, pages)
        DebugCore.title(sender, "转储 $name ($page/$pages, ${lines.size} 行)")
        lines.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE).forEach {
            DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it")
        }
        if (page < pages) DebugCore.hint(sender, "下一页: /ctfdebug dump $name ${page + 1}")
    }

    // ================================================================== //
    // tick

    private fun tickOnce(sender: CommandSender) {
        if (!MachineScheduler.isRunning()) {
            DebugCore.fail(sender, "调度器未运行 —— 先 /ctfdebug reload 或重启插件")
            return
        }
        if (!DebugCore.onMainThread()) {
            submit { tickOnce(sender) }
            return
        }
        val before = MachineScheduler.worldTick()
        val start = System.nanoTime()
        MachineScheduler.tick()
        val elapsed = (System.nanoTime() - start) / 1_000_000.0
        val after = MachineScheduler.worldTick()
        DebugCore.ok(sender, "已立即执行一轮: ${after - before} 个世界, 处理 ${MachineScheduler.lastProcessed} 台, " +
            "耗时 ${"%.2f".format(elapsed)} ms, 队列剩余 ${MachineScheduler.lastQueueSize}")
        if (after - before == 0L) {
            DebugCore.hint(sender, "没有世界在调度 —— 说明当前没有已加载且非休眠的机器")
        }
    }

    private fun tickMany(sender: CommandSender, countRaw: String?) {
        val count = countRaw?.toIntOrNull() ?: run {
            DebugCore.fail(sender, "需要一个整数轮数")
            return
        }
        if (count < 1) {
            DebugCore.fail(sender, "轮数必须 ≥ 1")
            return
        }
        val limit = count.coerceAtMost(2000)
        if (limit != count) DebugCore.warn(sender, "轮数上限 2000, 已截断")
        if (!DebugCore.onMainThread()) {
            submit { tickMany(sender, limit.toString()) }
            return
        }
        val start = System.nanoTime()
        var processed = 0
        val before = MachineScheduler.worldTick()
        repeat(limit) {
            val p = MachineScheduler.lastProcessed
            MachineScheduler.tick()
            processed += p
        }
        val after = MachineScheduler.worldTick()
        val elapsed = (System.nanoTime() - start) / 1_000_000.0
        DebugCore.ok(
            sender,
            "已强制推进 $limit 轮: 处理 $processed 台, 世界轮次 +${after - before}, " +
                "总耗时 ${"%.2f".format(elapsed)} ms (${"%.3f".format(elapsed / limit)} ms/轮)"
        )
        DebugCore.hint(sender, "强制推进只在本命令里执行, 不改变正常节拍")
    }

    // ================================================================== //
    // trace

    private fun traceShow(sender: CommandSender, countRaw: String?) {
        val limit = (countRaw?.toIntOrNull() ?: 40).coerceIn(1, DebugCore.traceCapacity)
        DebugCore.title(sender, "追踪 (最近 $limit 条 / 共 ${DebugCore.traceTotal()} 条)")
        if (!DebugCore.tracing) {
            DebugCore.warn(sender, "追踪当前是关闭的 —— 打开: /ctfdebug trace on")
        }
        val tail = DebugCore.traceTail(limit)
        if (tail.isEmpty()) {
            DebugCore.line(sender, "<#6d6d76>缓冲为空")
            return
        }
        tail.forEach { DebugCore.send(sender, "<dark_gray>│ $it") }
    }

    // ================================================================== //
    // mark

    private fun markToggle(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val now = DebugState.toggle(key)
        if (now) {
            DebugCore.ok(sender, "已标记 ${DebugCore.describe(block)} (每 ChoTen tick 画粒子, 存档保存)")
            DebugState.emit(block.world, block.x, block.y, block.z)
        } else {
            DebugCore.ok(sender, "已取消标记 ${DebugCore.describe(block)}")
        }
    }

    private fun markSet(sender: CommandSender, marked: Boolean, x: String?, y: String?, z: String?, world: String?) {
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        DebugState.setMarked(key, marked)
        DebugCore.ok(sender, (if (marked) "已标记 " else "已取消标记 ") + DebugCore.describe(block))
        if (marked) DebugState.emit(block.world, block.x, block.y, block.z)
    }

    private fun markList(sender: CommandSender, pageRaw: String?) {
        val marked = DebugState.marked().toList()
        DebugCore.title(sender, "调试标记 (${marked.size})")
        if (marked.isEmpty()) {
            DebugCore.line(sender, "<#6d6d76>没有标记 —— 用 /ctfdebug mark 对准方块")
            return
        }
        val pages = ((marked.size - 1) / PAGE_SIZE + 1).coerceAtLeast(1)
        val page = (pageRaw?.toIntOrNull() ?: 1).coerceIn(1, pages)
        marked.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE).forEachIndexed { index, key ->
            val absolute = (page - 1) * PAGE_SIZE + index + 1
            val machine = MachineRegistry.get(key)
            val cargo = CargoNetworkManager.get(key)
            val tags = buildList {
                machine?.let { add("机器:${it.machineId} ${it.state.status.key}") }
                cargo?.let { add("物流:${it.type.name.lowercase()}") }
                if (isEmpty()) add("无子系统")
            }.joinToString(" ")
            DebugCore.line(sender, "<#6d6d76>#$absolute <#e4e4e8>${DebugCore.describe(key.worldId, key.x, key.y, key.z)} <#8a8a92>$tags")
        }
        if (page < pages) DebugCore.hint(sender, "下一页: /ctfdebug mark list ${page + 1}")
        DebugCore.hint(sender, "瞬移: /ctfdebug mark tp <序号>")
    }

    private fun markTeleport(player: Player, indexRaw: String?) {
        val index = indexRaw?.toIntOrNull() ?: run {
            DebugCore.fail(player, "需要一个序号 (先 /ctfdebug mark list)")
            return
        }
        val marked = DebugState.marked().toList()
        val key = marked.getOrNull(index - 1) ?: run {
            DebugCore.fail(player, "序号越界 (共 ${marked.size} 个标记)")
            return
        }
        val world = DebugState.worldOf(key.worldId) ?: run {
            DebugCore.fail(player, "该方块所在世界未加载")
            return
        }
        player.teleport(org.bukkit.Location(world, key.x + 0.5, key.y + 1.0, key.z + 0.5))
        DebugCore.ok(player, "已瞬移到 #$index ${DebugCore.describe(key.worldId, key.x, key.y, key.z)}")
    }

    // ================================================================== //
    // machine

    /**
     * 统一的"解析目标方块 -> 取机器实例"包装。
     * 三种位置写法 (准星 / 坐标 / 控制台世界名+坐标) 只需在这里处理一次。
     */
    private fun machineAction(
        sender: CommandSender,
        x: String?,
        y: String?,
        z: String?,
        world: String?,
        action: (io.github.zzzyyylllty.chotenfun.machine.MachineInstance) -> Unit,
    ) {
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val machine = MachineRegistry.get(key) ?: run {
            DebugCore.fail(sender, "该位置没有在线机器 (${DebugCore.describe(block)})")
            return
        }
        action(machine)
    }

    private fun machineState(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        DebugCore.title(sender, "机器 ${DebugCore.describe(machine.key.worldId, machine.key.x, machine.key.y, machine.key.z)}")
        renderMachineState(sender, machine)
        renderRecipeMatch(sender, machine)
    }

    private fun machineRecipes(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        val candidates = MachineRecipeManager.byMachine(machine.machineId)
        DebugCore.title(sender, "配方表 ${machine.machineId} (${candidates.size})")
        if (candidates.isEmpty()) {
            DebugCore.warn(sender, "该机器没有任何配方 —— 检查 yml 的 recipes 节点与机器 id 是否一致")
            return
        }
        candidates.sortedByDescending { it.priority }.forEach { recipe ->
            val inputs = recipe.inputs.joinToString("+") { "${it.key}×${it.amount}" }.ifBlank { "无输入" }
            val catalyst = recipe.catalyst?.let { " 催化 ${it.key}" } ?: ""
            DebugCore.line(sender, "<#e4e4e8>${recipe.id} <#6d6d76>(${recipe.durationTicks}t, ${recipe.energyPerTick}B/t, " +
                "优先级${recipe.priority})")
            DebugCore.line(sender, "  $inputs$catalyst -> ${recipe.output}×${recipe.outputAmount}" +
                (recipe.byproduct?.let { " +${it}×${recipe.byproductAmount}" } ?: ""))
        }
        renderRecipeMatch(sender, machine)
    }

    private fun machineSlots(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        val slots = machine.slotMap
        DebugCore.title(sender, "槽位表 ${machine.machineId} (${slots.slots.size} 个)")
        if (slots.slots.isEmpty()) {
            DebugCore.warn(sender, "槽位表为空 —— 检查 ui.layout 与 slots 配置")
            return
        }
        for (slot in slots.slots) {
            val amount = machine.access.itemAmount(slot.index)
            val itemKey = machine.access.itemKey(slot.index) ?: "-"
            val flags = buildList {
                add(if (slot.mayInsert()) "可放" else "禁放")
                add(if (slot.mayExtract()) "可取" else "禁取")
                if (slot.filter.isNotEmpty()) add("过滤${slot.filter.size}项")
            }.joinToString(" ")
            DebugCore.line(
                sender,
                "<#6d6d76>#${slot.index} <#e4e4e8>${slot.role.key} <#8a8a92>$flags" +
                    " 内容=<#e4e4e8>$itemKey×$amount",
            )
            if (slot.filter.isNotEmpty()) {
                DebugCore.line(sender, "   允许: ${slot.filter.joinToString(", ")}")
            }
        }
        DebugCore.hint(sender, "字符映射: " + slots.charToSlot.entries.joinToString(", ") { "${it.key}->${it.value}" })
    }

    private fun machineTest(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        if (!DebugCore.onMainThread()) {
            submit { machineAction(sender, null, null, null, null) { machineTest(sender, it) } }
            return
        }
        val before = machine.state.status
        val tick = MachineScheduler.worldTick(machine.key.worldId) + 1
        val result = runCatching { MachineProcessor.step(machine, tick) }
        result.onFailure {
            DebugCore.countError("machine-test", it)
            DebugCore.fail(sender, "处理器抛异常: ${it.javaClass.simpleName}: ${it.message}")
            it.printStackTrace()
        }
        val step = result.getOrNull() ?: return
        DebugCore.title(sender, "单步测试 ${machine.machineId}")
        DebugCore.kv(sender, "状态", "${before.key} -> <#ffee66>${step.current.key}" +
            (if (step.statusChanged) " <#7fa87a>(变化)" else " <#6d6d76>(未变)"))
        DebugCore.kv(sender, "取电 / 发电", "${step.gridDrawn}B / ${step.gridGained}B")
        DebugCore.kv(sender, "开工 / 完工", "${step.jobStarted} / ${step.jobCompleted}")
        step.deliveredOutput?.let { DebugCore.kv(sender, "本步入槽成品", "${it.key} ×${it.amount}") }
        step.deliveredByproduct?.let { DebugCore.kv(sender, "本步入槽副产", "${it.key} ×${it.amount}") }
        DebugCore.kv(sender, "能量", "${machine.state.storedEnergy} / ${machine.definition?.energyCapacity ?: 0L}B")
        machine.state.job?.let { DebugCore.kv(sender, "任务进度", "${it.progress}/${it.totalTicks}") }
        // 状态语义提示: 直接把"为什么是这个状态"讲清楚
        val hint = when (step.current) {
            MachineStatus.ERROR -> "定义或配方缺失 (reload 删过东西?)"
            MachineStatus.NO_POWER -> "取电为 0: 检查电网是否活跃、池里是否有电、max-draw 是否为 0"
            MachineStatus.NO_INPUT -> "有输入但没有配方匹配, 或异步匹配尚未回填"
            MachineStatus.OUTPUT_FULL -> "输出槽满了, 产物送不出去 (接物流或清空输出槽)"
            MachineStatus.BLOCKED -> "红石条件不满足 / 副产物槽满 / 太阳能被遮挡"
            MachineStatus.RUNNING -> "正常运行"
            MachineStatus.IDLE -> "空闲 (无任务、无输入, 或被手动暂停)"
        }
        DebugCore.line(sender, "解读: <#6fb3b0>$hint")
        DebugCore.hint(sender, "这一步不影响队列; 想连续推进用 /ctfdebug machine step <n>")
    }

    private fun machineStep(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance, countRaw: String?) {
        val count = (countRaw?.toIntOrNull() ?: 1).coerceIn(1, 100_000)
        if (!DebugCore.onMainThread()) {
            submit { machineAction(sender, null, null, null, null) { machineStep(sender, it, count.toString()) } }
            return
        }
        val startTick = MachineScheduler.worldTick(machine.key.worldId)
        val startNanos = System.nanoTime()
        var completed = 0
        var started = 0
        repeat(count) { i ->
            val step = runCatching { MachineProcessor.step(machine, startTick + i + 1) }
                .onFailure { DebugCore.countError("machine-step", it) }
                .getOrNull() ?: return@repeat
            if (step.jobCompleted) completed++
            if (step.jobStarted) started++
        }
        val elapsed = (System.nanoTime() - startNanos) / 1_000_000.0
        DebugCore.ok(sender, "已强制推进 $count 轮 (${"%.2f".format(elapsed)} ms)")
        DebugCore.kv(sender, "开工 / 完工", "$started / $completed")
        DebugCore.kv(sender, "当前状态", machine.state.status.key)
        DebugCore.kv(sender, "能量", "${machine.state.storedEnergy}B")
        machine.state.job?.let { DebugCore.kv(sender, "任务", "${it.recipeId} ${it.progress}/${it.totalTicks}") }
        machine.state.pendingOutput?.let { DebugCore.kv(sender, "待落槽", "${it.key} ×${it.amount}") }
    }

    private fun machineEnergy(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance, amountRaw: String?) {
        val amount = amountRaw?.toLongOrNull() ?: run {
            DebugCore.fail(sender, "需要一个整数能量值")
            return
        }
        val cap = machine.definition?.energyCapacity ?: 0L
        val clamped = amount.coerceIn(0L, cap)
        machine.state.storedEnergy = clamped
        DebugCore.ok(sender, "内部缓存电力 = $clamped B" + if (clamped != amount) " (已按容量夹紧, 上限 $cap)" else "")
    }

    private fun machineForceStatus(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance, value: String?) {
        val status = MachineStatus.parse(value) ?: run {
            DebugCore.fail(sender, "未知状态: $value (可用: ${MachineStatus.entries.joinToString(", ") { it.key }})")
            return
        }
        val before = machine.state.status
        machine.state.status = status
        machine.state.lastStatusChangeTick = MachineScheduler.worldTick(machine.key.worldId)
        DebugCore.ok(sender, "状态 ${before.key} -> ${status.key} (仅用于复现 UI, 下轮 tick 会按真实逻辑覆盖)")
    }

    private fun machineRedstone(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance, modeRaw: String?) {
        val mode = RedstoneMode.parse(modeRaw)
        machine.state.redstoneMode = mode
        MachineProcessor.wake(machine)
        MachineScheduler.enqueue(machine)
        DebugCore.ok(sender, "红石模式 = ${mode.key}")
    }

    private fun machineTeleport(player: Player, x: String?, y: String?, z: String?, world: String?) {
        val block = DebugCore.resolveTarget(player, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val machine = MachineRegistry.get(key) ?: run {
            DebugCore.fail(player, "该位置没有在线机器")
            return
        }
        val location = org.bukkit.Location(block.world, block.x + 0.5, block.y + 1.0, block.z + 0.5)
        // 找一个不与方块重叠的落点: 优先机器上方, 否则原路返回
        player.teleport(location)
        DebugCore.ok(player, "已瞬移到机器 ${machine.machineId}")
    }

    private fun machineGrid(sender: CommandSender, machine: io.github.zzzyyylllty.chotenfun.machine.MachineInstance) {
        val manager = PowerNodeBridge.manager ?: run {
            DebugCore.fail(sender, "电力拓扑未运行")
            return
        }
        val network = manager.network(machine.key) ?: run {
            DebugCore.fail(sender, "该机器不在任何电网中 (未接连接器/中枢, 或距离不够)")
            return
        }
        DebugCore.title(sender, "机器所在电网 [${network.identity.substringBefore(':')}]")
        DebugCore.kv(sender, "节点数 / 中枢", "${network.nodes.size} / ${network.hubCount}")
        DebugCore.kv(sender, "状态", network.reason)
        DebugCore.kv(sender, "拓扑发电", "${network.generationPerTick}B/t")
        DebugCore.kv(sender, "电容容量", "${network.capacitorCapacity}B")
        val pool = ChoTenFun.powerGridEnergy.pool(network.identity)
        DebugCore.kv(sender, "池", "${pool?.stored ?: 0L} / ${pool?.capacity ?: 0L} B")
        DebugCore.kv(sender, "该机角色", manager.node(machine.key)?.type?.name ?: "未注册")
        DebugCore.kv(sender, "该机 max-draw", "${machine.definition?.maxDrawPerTick ?: 0L}B/t")
        if (!network.isUsable) DebugCore.warn(sender, "电网不可用 (${network.reason}) -> 这台机器取不到电")
        else if ((pool?.stored ?: 0L) <= 0L) DebugCore.warn(sender, "电网池已空 -> 需要发电或给电容充电")
    }

    // ================================================================== //
    // power

    private fun powerNet(sender: CommandSender) {
        val manager = PowerNodeBridge.manager ?: run {
            DebugCore.fail(sender, "电力拓扑未运行 (power.enabled=false?)")
            return
        }
        val networks = manager.networks()
        DebugCore.title(sender, "电网 (${manager.nodeCount()} 节点 / ${networks.size} 网络)")
        DebugCore.kv(sender, "revision / 待重算", "${manager.currentRevision()} / ${manager.hasDirtyNodes()}")
        if (networks.isEmpty()) {
            DebugCore.warn(sender, "没有任何电网 —— power_distance 为 0 的节点永远孤立")
            return
        }
        networks.sortedByDescending { it.nodes.size }.forEach { network ->
            val pool = ChoTenFun.powerGridEnergy.pool(network.identity)
            val color = if (network.isUsable) "<#7fa87a>" else "<#c4797a>"
            DebugCore.line(
                sender,
                "$color[${network.identity.substringBefore(':')}]<#6d6d76> ${network.nodes.size} 节点 中枢×${network.hubCount}" +
                    " ${network.reason}",
            )
            DebugCore.line(sender, "  发电 ${network.generationPerTick}B/t 电容 ${network.capacitorCapacity}B" +
                " 池 ${pool?.stored ?: 0L}/${pool?.capacity ?: 0L}B")
        }
    }

    private fun powerNodes(sender: CommandSender) {
        val manager = PowerNodeBridge.manager ?: run {
            DebugCore.fail(sender, "电力拓扑未运行")
            return
        }
        val networks = manager.networks()
        val byType = HashMap<PowerNodeType, Int>()
        networks.forEach { network ->
            network.nodes.forEach { key ->
                val type = manager.node(key)?.type ?: PowerNodeType.NONE
                byType.merge(type, 1, Int::plus)
            }
        }
        DebugCore.title(sender, "电力节点类型分布")
        if (byType.isEmpty()) {
            DebugCore.line(sender, "<#6d6d76>暂无节点")
            return
        }
        byType.entries.sortedByDescending { it.value }.forEach { (type, count) ->
            DebugCore.line(sender, "<#e4e4e8>${type.name}<#6d6d76> ×$count")
        }
        DebugCore.line(sender, "合计 ${manager.nodeCount()} 个节点 (含未入网的孤立节点)")
    }

    private fun powerAt(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val manager = PowerNodeBridge.manager ?: run {
            DebugCore.fail(sender, "电力拓扑未运行")
            return
        }
        DebugCore.title(sender, "电力节点 ${DebugCore.describe(block)}")
        val node = manager.node(key) ?: run {
            DebugCore.fail(sender, "该位置不是电力节点")
            return
        }
        DebugCore.kv(sender, "角色 / 距离", "${node.type.name} / ${node.powerDistance}")
        DebugCore.kv(sender, "发电 / 容量", "${node.generationRate}B/t / ${node.energyCapacity}B")
        DebugCore.kv(sender, "朝向", node.facing ?: "-")
        val network = manager.network(key) ?: run {
            DebugCore.warn(sender, "该节点尚未入网 (孤立节点或等待重算)")
            return
        }
        DebugCore.kv(sender, "电网", "${network.identity.substringBefore(':')} (${network.nodes.size} 节点, ${network.reason})")
        val pool = ChoTenFun.powerGridEnergy.pool(network.identity)
        DebugCore.kv(sender, "池", "${pool?.stored ?: 0L} / ${pool?.capacity ?: 0L} B  (发电 ${pool?.generationPerTick ?: 0L}B/t)")
        DebugCore.section(sender, "同网节点 (前 16)")
        val nodes = network.nodes.toList()
        nodes.take(16).forEach { nk ->
            val other = manager.node(nk)
            DebugCore.line(sender, "${other?.type?.name ?: "?"} @ ${DebugCore.describe(nk.worldId, nk.x, nk.y, nk.z)}" +
                "  dist=${other?.powerDistance ?: 0}")
        }
        if (nodes.size > 16) DebugCore.line(sender, "<#6d6d76>... 还有 ${nodes.size - 16} 个")
        if (!network.isUsable) DebugCore.warn(sender, "网络不可用: ${network.reason} " +
            "(缺中枢 = 没放 hub; 中枢冲突 = 一个网络里放了多个 hub)")
    }

    private fun powerPool(sender: CommandSender, identity: String?) {
        val id = identity?.trim()
        if (id.isNullOrEmpty()) {
            DebugCore.fail(sender, "需要 identity (见 /ctfdebug power net 的 [xxxx] 前缀, 也接受完整节点键)")
            return
        }
        val pool = ChoTenFun.powerGridEnergy.pool(id)
        if (pool == null) {
            DebugCore.fail(sender, "没有该电网的池: $id")
            DebugCore.hint(sender, "identity 是网络里最小节点键, 形如 '<世界UUID>:x,y,z'; 用 /ctfdebug power net 查")
            return
        }
        DebugCore.title(sender, "电网池 $id")
        DebugCore.kv(sender, "存量 / 容量", "${pool.stored} / ${pool.capacity} B")
        DebugCore.kv(sender, "发电速率", "${pool.generationPerTick}B/t")
        DebugCore.kv(sender, "中枢基础容量", "${ChoTenFun.powerGridEnergy.hubBaseCapacity()}B")
    }

    private fun powerCharge(sender: CommandSender, amountRaw: String?, x: String?, y: String?, z: String?, world: String?) {
        val amount = amountRaw?.toLongOrNull() ?: run {
            DebugCore.fail(sender, "需要一个整数能量值")
            return
        }
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val manager = PowerNodeBridge.manager ?: run {
            DebugCore.fail(sender, "电力拓扑未运行")
            return
        }
        val network = manager.network(key) ?: run {
            DebugCore.fail(sender, "该方块不在任何电网中")
            return
        }
        val pool = ChoTenFun.powerGridEnergy.pool(network.identity) ?: run {
            DebugCore.fail(sender, "该电网还没有结算出池 (等一个周期)")
            return
        }
        val added = ChoTenFun.powerGridEnergy.deposit(network.identity, amount)
        DebugCore.ok(sender, "已充能 $added B (池 ${pool.stored} -> ${ChoTenFun.powerGridEnergy.stored(network.identity)} / ${pool.capacity})")
        if (added < amount) DebugCore.warn(sender, "池已接近容量上限或网络非活跃, 只充入了部分")
    }

    private fun powerDrain(sender: CommandSender, amountRaw: String?, x: String?, y: String?, z: String?, world: String?) {
        val amount = amountRaw?.toLongOrNull() ?: run {
            DebugCore.fail(sender, "需要一个整数能量值")
            return
        }
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        val manager = PowerNodeBridge.manager ?: run {
            DebugCore.fail(sender, "电力拓扑未运行")
            return
        }
        val network = manager.network(key) ?: run {
            DebugCore.fail(sender, "该方块不在任何电网中")
            return
        }
        val drawn = ChoTenFun.powerGridEnergy.draw(network.identity, amount)
        DebugCore.ok(sender, "已抽取 $drawn B (池剩 ${ChoTenFun.powerGridEnergy.stored(network.identity)} B)")
        if (drawn < amount) DebugCore.warn(sender, "池里没有那么多电")
    }

    // ================================================================== //
    // cargo

    private fun cargoNet(sender: CommandSender) {
        DebugCore.title(sender, "物流网络 (${CargoNetworkManager.nodeCount} 节点 / ${CargoNetworkManager.networkCount} 网络)")
        DebugCore.kv(sender, "心跳 / 脏标记", "${if (CargoScheduler.running) "运行" else "停止"} / " +
            if (CargoScheduler.isDirty()) "待重算" else "无")
        DebugCore.kv(sender, "ctick 周期", "${CargoBlockEntityController.cargoTickInterval()} MC 刻")
        val networks = CargoNetworkManager.networks()
        if (networks.isEmpty()) {
            DebugCore.warn(sender, "没有任何物流网络 —— 用 /ctfdebug cargo recompute 强制重算")
            return
        }
        networks.forEach { network ->
            val color = if (network.isUsable) "<#7fa87a>" else "<#c4797a>"
            DebugCore.line(sender, "$color[${network.identity.substringAfter(':')}]<#6d6d76> ${network.nodeCount} 节点" +
                " 中枢×${network.hubCount} ${network.reason} 端点=${network.storages().size}")
        }
    }

    private fun cargoAction(
        sender: CommandSender,
        x: String?,
        y: String?,
        z: String?,
        world: String?,
        action: (PowerNodeKey) -> Unit,
    ) {
        val block = DebugCore.resolveTarget(sender, world, x, y, z, TARGET_RANGE) ?: return
        val key = PowerNodeKey(block.world.uid.toString(), block.x, block.y, block.z)
        if (CargoNetworkManager.get(key) == null) {
            DebugCore.fail(sender, "该位置不是物流节点 (${DebugCore.describe(block)})")
            return
        }
        action(key)
    }

    private fun cargoAt(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        cargoAction(sender, x, y, z, world) { key ->
            val node = CargoNetworkManager.get(key)!!
            DebugCore.title(sender, "物流节点 ${DebugCore.describe(key.worldId, key.x, key.y, key.z)}")
            DebugCore.kv(sender, "类型", node.type.name.lowercase())
            DebugCore.kv(sender, "连接距离", node.linkDistance)
            if (node.type == CargoNodeType.UNIT) {
                val v: CargoUnitVariant = node.variant
                DebugCore.kv(sender, "变体", "${v.key} (分层=${v.layered} 限制=${v.limited} 堆叠=${v.stacking})")
            }
            val storage = node.storage
            if (storage == null) {
                DebugCore.line(sender, "端点: <#6d6d76>无")
            } else {
                DebugCore.kv(sender, "端点", "${storage.id} 在线=${storage.isOnline()}")
                val sample = listOf("material:stone", "chotenfuns:ruby")
                sample.forEach { probe ->
                    val buildable = runCatching { ItemKeys.isBuildable(probe) }.getOrDefault(false)
                    DebugCore.flag(sender, "可构建 $probe", buildable)
                }
            }
            val network = CargoNetworkManager.network(key)
            if (network == null) {
                DebugCore.warn(sender, "尚未入网 —— /ctfdebug cargo recompute 强制重算")
            } else {
                DebugCore.kv(sender, "网络", "${network.identity.substringAfter(':')}" +
                    " (${network.nodeCount} 节点, 中枢×${network.hubCount}, ${network.reason})")
                DebugCore.kv(sender, "网络端点", network.storages().size)
                DebugCore.kv(sender, "中枢可用电量", "${io.github.zzzyyylllty.chotenfun.cargo.CargoTransfer.availableEnergy(key)} B")
                DebugCore.line(sender, "<#6d6d76>物流由中枢统一计费，其他物流节点无需单独接入电力拓扑")
                if (!network.isUsable) DebugCore.warn(sender, "网络不可用 (${network.reason})")
            }
            // 各交互行为的 per-key 状态
            cargoBehaviorProbe(sender, key)
            DebugCore.flag(sender, "粒子显示", ParticleToggle.get(key))
        }
    }

    /** 交互类行为的状态探查 (频道/目标/网状角色/蓝图)。 */
    private fun cargoBehaviorProbe(sender: CommandSender, key: PowerNodeKey) {
        val probe = runCatching { CargoInteractionProbe.describe(key) }.getOrDefault(emptyList())
        if (probe.isEmpty()) return
        DebugCore.section(sender, "行为状态")
        probe.forEach { DebugCore.line(sender, it) }
    }

    private fun cargoStorage(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        cargoAction(sender, x, y, z, world) { key ->
            val node = CargoNetworkManager.get(key)!!
            val storage = node.storage ?: run {
                DebugCore.warn(sender, "该节点没有库存端点 (纯拓扑节点)")
                return@cargoAction
            }
            val network = CargoNetworkManager.network(key)
            DebugCore.title(sender, "端点快照 ${storage.id}")
            val snapshot = runCatching { storage.snapshot() }.getOrDefault(emptyMap())
            if (snapshot.isEmpty()) {
                DebugCore.line(sender, "<#6d6d76>空")
            } else {
                DebugCore.kv(sender, "种类 / 总量", "${snapshot.size} / ${snapshot.values.sum()}")
                snapshot.entries.sortedByDescending { it.value }.take(30).forEach { (itemKey, amount) ->
                    DebugCore.line(sender, "<#e4e4e8>$itemKey <#6d6d76>×$amount")
                }
            }
            if (network != null) {
                DebugCore.section(sender, "同网全部端点")
                network.storages().forEachIndexed { index, other ->
                    val stats = runCatching { other.snapshot() }.getOrDefault(emptyMap())
                    DebugCore.line(sender, "#${index + 1} ${other.id} 在线=${other.isOnline()}" +
                        " ${stats.size} 种/${stats.values.sum()} 件")
                }
            }
        }
    }

    private fun cargoChannel(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        // 无坐标: 汇总所有无线频道
        if (x == null && sender !is Player && world == null) {
            DebugCore.title(sender, "无线频道")
            val receiver = io.github.zzzyyylllty.chotenfun.cargo.WirelessChannels.receiverCount
            DebugCore.kv(sender, "已登记接收器", receiver)
            return
        }
        cargoAction(sender, x, y, z, world) { key ->
            DebugCore.title(sender, "无线节点 ${DebugCore.describe(key.worldId, key.x, key.y, key.z)}")
            val lines = runCatching { CargoInteractionProbe.describe(key) }.getOrDefault(emptyList())
            if (lines.none { it.contains("频道") }) {
                DebugCore.line(sender, "<#6d6d76>该节点不是无线收发器")
            } else {
                lines.filter { it.contains("频道") }.forEach { DebugCore.line(sender, it) }
            }
        }
    }

    private fun cargoTarget(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        cargoAction(sender, x, y, z, world) { key ->
            DebugCore.title(sender, "坐标/无线目标")
            val lines = runCatching { CargoInteractionProbe.describe(key) }.getOrDefault(emptyList())
                .filter { it.contains("目标") || it.contains("频道") }
            if (lines.isEmpty()) {
                DebugCore.line(sender, "<#6d6d76>该节点没有可配置目标 (只有坐标传输器使用目标)")
            } else {
                lines.forEach { DebugCore.line(sender, it) }
            }
        }
    }

    /** 把玩家视线方向前方的那个方块设为坐标传输器目标 (省掉位置记录仪)。 */
    private fun cargoSetTarget(player: Player, x: String?, y: String?, z: String?) {
        val targetBlock = DebugCore.resolveTarget(player, null, x, y, z, TARGET_RANGE) ?: return
        val targetKey = PowerNodeKey(targetBlock.world.uid.toString(), targetBlock.x, targetBlock.y, targetBlock.z)
        // 目标必须是容器
        val holder = runCatching {
            targetBlock.state as? org.bukkit.inventory.InventoryHolder
        }.getOrNull() ?: run {
            DebugCore.fail(player, "目标方块不是容器")
            return
        }
        val siteBlock = DebugCore.targetBlock(player, TARGET_RANGE) ?: run {
            DebugCore.fail(player, "准星未指向方块")
            return
        }
        val siteKey = PowerNodeKey(siteBlock.world.uid.toString(), siteBlock.x, siteBlock.y, siteBlock.z)
        val behavior = io.github.zzzyyylllty.chotenfun.cargo.CargoInteractionProbe.coordinateAt(siteKey)
        if (behavior == null) {
            DebugCore.fail(player, "准星方块不是坐标传输器 (先对准传输器, 再用坐标指定目标容器)")
            return
        }
        behavior.setTarget(siteKey, targetKey, player.uniqueId)
        DebugCore.ok(player, "已设置目标: ${targetBlock.type.name} @ " +
            "${DebugCore.describe(targetBlock)} (${holder.inventory.size} 槽)")
        DebugCore.hint(player, "目标不同步落盘, 直到方块保存; /ctfdebug cargo target 可复查")
    }

    private fun cargoCrafter(sender: CommandSender, x: String?, y: String?, z: String?, world: String?) {
        cargoAction(sender, x, y, z, world) { key ->
            val node = CargoNetworkManager.get(key)!!
            if (node.type != CargoNodeType.ACCESS) {
                DebugCore.warn(sender, "该节点不是加工类节点 (自动合成机通常是 access/terminal)")
            }
            val recipeId = CargoInteractionProbe.crafterRecipe(key)
            DebugCore.title(sender, "自动合成机 ${DebugCore.describe(key.worldId, key.x, key.y, key.z)}")
            if (recipeId == null) {
                DebugCore.line(sender, "蓝图配方: <#6d6d76>未设置")
                return@cargoAction
            }
            DebugCore.kv(sender, "蓝图配方", recipeId)
            val recipe = MachineRecipeManager.byId(recipeId)
            if (recipe == null) {
                DebugCore.fail(sender, "配方不存在 (被删?): $recipeId")
                return@cargoAction
            }
            DebugCore.kv(sender, "时长 / 耗电", "${recipe.durationTicks}t / ${recipe.energyPerTick}B/t")
            val network = CargoNetworkManager.network(key)
            if (network == null) {
                DebugCore.fail(sender, "所在物流网络缺失")
                return@cargoAction
            }
            DebugCore.section(sender, "材料检查")
            val endpoints = network.storages()
            recipe.inputs.forEach { item ->
                val have = endpoints.sumOf { runCatching { it.countOf(item.normalized) }.getOrDefault(0) }
                DebugCore.flag(sender, "${item.key} ×${item.amount}", have >= item.amount, "网络内 $have")
            }
            val outHave = endpoints.sumOf { runCatching { it.countOf(recipe.output) }.getOrDefault(0) }
            DebugCore.kv(sender, "网络内产物", "${recipe.output} ×$outHave")
        }
    }

    // ================================================================== //
    // item

    private fun itemIdentify(sender: CommandSender) {
        val player = sender as? Player ?: run {
            DebugCore.fail(sender, "该命令需要玩家手持物品")
            return
        }
        val stack = player.inventory.itemInMainHand
        if (stack.type.isAir) {
            DebugCore.fail(sender, "主手是空的")
            return
        }
        DebugCore.title(sender, "手持物品识别")
        val key = runCatching { ItemKeys.keyOf(stack) }.getOrNull()
        DebugCore.kv(sender, "type", stack.type.name)
        DebugCore.kv(sender, "amount", stack.amount)
        DebugCore.kv(sender, "canonical key", key?.canonical ?: "<#c4797a>null")
        DebugCore.kv(sender, "key 类型", key?.javaClass?.simpleName ?: "-")
        DebugCore.kv(sender, "NBT 标识", runCatching { stack.getChoTenId() }.getOrNull() ?: "<#6d6d76>无")
        val allIds = runCatching { ExternalItemHelper.idsOf(stack) }.getOrDefault(emptyMap())
        if (allIds.isEmpty()) {
            DebugCore.line(sender, "外部源识别: <#6d6d76>无")
        } else {
            DebugCore.section(sender, "外部源识别")
            allIds.forEach { (plugin, id) -> DebugCore.line(sender, "$plugin -> $id") }
        }
        val readable = runCatching { ItemKeys.isBuildable(key?.canonical) }.getOrDefault(false)
        DebugCore.flag(sender, "可被机器/物流重建", readable,
            if (readable) "" else "搬运时会被跳过 (避免丢 meta)")
    }

    private fun itemNbt(player: Player) {
        val stack = player.inventory.itemInMainHand
        if (stack.type.isAir) {
            DebugCore.fail(player, "主手是空的")
            return
        }
        DebugCore.title(player, "手持物品 NBT")
        DebugCore.dumpItemTag(stack).forEach { DebugCore.send(player, "<dark_gray>│ <#9a9aa2>$it") }
        DebugCore.hint(player, "读取键顺序: ${io.github.zzzyyylllty.chotenfun.item.ItemTagKeys.idKeys.joinToString(" -> ")}")
    }

    private fun itemParse(sender: CommandSender, raw: String?) {
        val input = raw?.trim()
        if (input.isNullOrEmpty()) {
            DebugCore.fail(sender, "需要一个 key (如 chotenfuns:ruby / material:stone / itemsadder:xxx)")
            return
        }
        DebugCore.title(sender, "解析 key: $input")
        val parsed = runCatching { io.github.zzzyyylllty.chotenfun.item.ItemKey.parse(input) }.getOrNull()
        if (parsed == null) {
            DebugCore.fail(sender, "解析返回 null")
            return
        }
        DebugCore.kv(sender, "解析为", parsed.javaClass.simpleName)
        DebugCore.kv(sender, "canonical", parsed.canonical)
        val stack = runCatching { parsed.build(1) }.getOrNull()
        if (stack == null) {
            DebugCore.fail(sender, "无法构建")
            when (parsed) {
                is io.github.zzzyyylllty.chotenfun.item.ItemKey.Unknown ->
                    DebugCore.hint(sender, "前缀没有对应的物品源, 也不是本插件物品/原版材质")
                is io.github.zzzyyylllty.chotenfun.item.ItemKey.External ->
                    DebugCore.hint(sender, "外部源 '${parsed.provider}' 是否已挂钩? 用 /ctfdebug dump sources 看")
                else -> DebugCore.hint(sender, "构建失败, 检查材质/物品定义")
            }
        } else {
            DebugCore.ok(sender, "构建成功: ${stack.type.name} (maxStack ${stack.maxStackSize})")
        }
    }

    private fun itemBuild(sender: CommandSender, raw: String?, amountRaw: String?) {
        val input = raw?.trim()
        if (input.isNullOrEmpty()) {
            DebugCore.fail(sender, "需要一个 key")
            return
        }
        val amount = (amountRaw?.toIntOrNull() ?: 1).coerceIn(1, 2304)
        val stack = runCatching { ItemKeys.build(input, amount) }.getOrNull()
        if (stack == null) {
            DebugCore.fail(sender, "构建失败: $input ×$amount")
            DebugCore.hint(sender, "用 /ctfdebug item parse $input 看解析路径")
            return
        }
        DebugCore.ok(sender, "构建成功: ${stack.type.name} ×${stack.amount} (maxStack ${stack.maxStackSize})")
        DebugCore.dumpItemTag(stack, 8).forEach { DebugCore.send(sender, "<dark_gray>│ <#9a9aa2>$it") }
    }

    private fun itemTags(sender: CommandSender, raw: String?) {
        val tag = raw?.trim()
        if (tag.isNullOrEmpty()) {
            DebugCore.fail(sender, "需要一个标签, 如 #minecraft:coals")
            return
        }
        val normalized = if (tag.startsWith("#")) tag else "#$tag"
        DebugCore.title(sender, "标签匹配测试 $normalized")
        val candidates = listOf("material:coal", "material:charcoal", "material:iron_ore", "chotenfuns:ruby_chunk")
        candidates.forEach { key ->
            val matched = runCatching {
                io.github.zzzyyylllty.chotenfun.item.ItemTagMatcher.matches(key, normalized)
            }.getOrDefault(false)
            DebugCore.flag(sender, key, matched)
        }
        DebugCore.hint(sender, "标签匹配依赖真实物品构建, 外部源未挂钩时一律 false")
    }

    private fun itemList(sender: CommandSender, pageRaw: String?) {
        val items = ItemManager.all
        DebugCore.title(sender, "本插件物品 (${items.size})")
        val pages = ((items.size - 1) / PAGE_SIZE + 1).coerceAtLeast(1)
        val page = (pageRaw?.toIntOrNull() ?: 1).coerceIn(1, pages)
        items.drop((page - 1) * PAGE_SIZE).take(PAGE_SIZE).forEach { item ->
            DebugCore.line(sender, "<#e4e4e8>${item.fullId} <#6d6d76>[${item.category}] ${item.material}" +
                if (item.itemModel != null) " model=${item.itemModel}" else "")
        }
        if (page < pages) DebugCore.hint(sender, "下一页: /ctfdebug item list ${page + 1}")
    }

    private fun uiItem(player: Player, raw: String?) {
        val key = raw?.trim()
        if (key.isNullOrEmpty()) {
            DebugCore.fail(player, "需要一个物品 id")
            return
        }
        val resolved = runCatching { ItemManager.get(key) }.getOrNull() ?: run {
            DebugCore.fail(player, "未找到本插件物品: $key")
            return
        }
        io.github.zzzyyylllty.chotenfun.menu.GuideMenus.openItemMenu(player, resolved.id)
        DebugCore.ok(player, "已打开物品详情 (${resolved.fullId})")
    }

    private fun giveToPlayer(sender: CommandSender, target: Player, raw: String?, amountRaw: String?) {
        val key = raw?.trim()
        if (key.isNullOrEmpty()) {
            DebugCore.fail(sender, "需要一个物品 key")
            return
        }
        val amount = (amountRaw?.toIntOrNull() ?: 1).coerceIn(1, 2304)
        val stack = runCatching { ItemKeys.build(key, 1, target) }.getOrNull() ?: run {
            DebugCore.fail(sender, "构建失败: $key (用 /ctfdebug item parse $key 排查)")
            return
        }
        var remaining = amount
        var given = 0
        while (remaining > 0) {
            val size = minOf(remaining, stack.maxStackSize.coerceAtLeast(1))
            remaining -= size
            val part = stack.clone().apply { this.amount = size }
            val leftover = target.inventory.addItem(part)
            given += size
            leftover.values.forEach { target.world.dropItemNaturally(target.location, it) }
        }
        DebugCore.ok(sender, "已给予 ${target.name} $given ×$key")
    }

    private fun tpTo(player: Player, world: String?, x: String?, y: String?, z: String?) {
        val (targetWorld, pos) = DebugCore.resolveLocation(player, world, x, y, z) ?: run {
            DebugCore.fail(player, "坐标解析失败")
            return
        }
        player.teleport(org.bukkit.Location(targetWorld, pos[0] + 0.5, pos[1].toDouble(), pos[2] + 0.5))
        DebugCore.ok(player, "已瞬移到 ${targetWorld.name} ${pos[0]}, ${pos[1]}, ${pos[2]}")
    }

    private fun tphere(player: Player, x: String?, y: String?, z: String?) {
        val (world, pos) = DebugCore.resolveLocation(player, null, x, y, z) ?: run {
            DebugCore.fail(player, "坐标解析失败")
            return
        }
        val location = org.bukkit.Location(world, pos[0] + 0.5, pos[1].toDouble(), pos[2] + 0.5)
        val moved = world.getNearbyEntities(location, 2.0, 2.0, 2.0)
            .filterIsInstance<org.bukkit.entity.LivingEntity>()
            .onEach { it.teleport(player.location) }
        DebugCore.ok(player, "已把 ${moved.size} 个实体传到身边")
    }

    private fun configSet(sender: CommandSender, path: String?, value: String?) {
        if (path.isNullOrBlank() || value == null) {
            DebugCore.fail(sender, "用法: /ctfdebug config set <路径> <值>")
            return
        }
        val config = ChoTenFun.config
        val old = runCatching { config.get(path) }.getOrNull()
        val typed: Any = when {
            value.equals("true", true) || value.equals("false", true) -> value.toBoolean()
            value.toLongOrNull() != null -> value.toLong()
            value.toDoubleOrNull() != null -> value.toDouble()
            else -> value
        }
        runCatching { config.set(path, typed) }
            .onFailure {
                DebugCore.fail(sender, "写入失败: ${it.message}")
                return
            }
        runCatching { config.saveToFile() }
            .onFailure { DebugCore.warn(sender, "写文件失败 (内存已生效): ${it.message}") }
        DebugCore.ok(sender, "$path: ${old ?: "null"} -> $typed")
        DebugCore.hint(sender, "生效需要 /ctfdebug reload (部分项如 dev-mode 需 reload)")
    }

    // ================================================================== //
    // 深度重载

    private fun deepReload(sender: CommandSender) {
        DebugCore.title(sender, "深度重载")
        val before = MachineRegistry.size
        submit {
            runCatching { ChoTenFun.reloadCustomConfig(async = false) }
                .onFailure { DebugCore.fail(sender, "重载失败: ${it.message}") }
            runCatching { CargoNetworkManager.recompute() }
                .onFailure { DebugCore.fail(sender, "物流重算失败: ${it.message}") }
            runCatching { PowerNodeBridge.registerExistingNodes() }
                .onFailure { DebugCore.fail(sender, "电力节点重扫失败: ${it.message}") }
            // 清掉临时覆盖的节拍, 让 reload 后的配置值生效
            CargoBlockEntityController.tickIntervalOverride = -1L
            DebugCore.ok(sender, "重载完成")
            DebugCore.kv(sender, "定义 / 配方", "${MachineDefinitionRegistry.size} / ${MachineRecipeManager.size}")
            DebugCore.kv(sender, "机器实例", "$before -> ${MachineRegistry.size}")
            DebugCore.kv(sender, "reload 次数", ChoTenFun.reloadTimes)
            DebugCore.kv(sender, "调度器", "running=${MachineScheduler.isRunning()} paused=${MachineScheduler.paused}" +
                " interval=${MachineScheduler.interval} budget=${MachineScheduler.budget}")
            DebugCore.kv(sender, "物流", "${CargoNetworkManager.nodeCount} 节点 / ${CargoNetworkManager.networkCount} 网络")
        }
    }
}
