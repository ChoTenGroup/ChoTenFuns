package io.github.zzzyyylllty.chotenfun.debug

import io.github.zzzyyylllty.chotenfun.ChoTenFun
import io.github.zzzyyylllty.chotenfun.item.getChoTenId
import io.github.zzzyyylllty.chotenfun.util.ExternalItemHelper
import io.github.zzzyyylllty.chotenfun.util.mmUtil
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.world.WorldUnloadEvent
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.submitAsync
import taboolib.common.platform.function.warning
import taboolib.module.nms.getItemTag
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 调试基础设施 —— 游戏内调试的单一入口。
 *
 * 设计目标: **任何一条命令的输出都必须能在游戏里看懂**。
 *  - 所有输出走 MiniMessage ([send]), 与原版 § 颜色混排不会互相污染;
 *  - 逐行打印带缩进/编号, 复制到日志里就能当排障记录;
 *  - 关键路径 (配方匹配 / tick / 事件 / 物流传输) 可选运行时追踪,
 *    以"最近 N 条环形缓冲"输出, 不刷爆控制台。
 *
 * 三层开关:
 *  1. [devMode]  —— config.yml `dev-mode`, 全局详细日志 (与原 devLog 一致);
 *  2. [DebugState] —— **按方块**的调试标记, 随存档持久化 (机器/物流方块各自独立);
 *  3. 本对象的计数器/环形缓冲 —— 时刻在采集, 只在 `/ctfdebug` 里读取。
 *
 * 线程纪律: 计数器与缓冲全部无锁 (Atomic/固定数组), 可在主线程与异步
 * 配方匹配线程同时写入; 命令侧只在主线程读。
 */
object DebugCore {

    /** config.yml 的 dev-mode 镜像 (由 ChoTenFun 启动/reload 时同步)。 */
    @Volatile
    var devMode: Boolean = false

    /**
     * 插件启用/reload 的毫秒时间戳 (uptime 用)。
     * 由 ChoTenFun 在 ENABLE 和 reloadCustomConfig 时调用 [resetSessionStart] 更新,
     * 防止 object 初始化时间 (JVM 启动) 与插件实际 enable 时间的偏差导致 uptime 虚高。
     */
    @Volatile
    var sessionStart: Long = System.currentTimeMillis()
        private set

    /** 插件启用或 reload 时重置 uptime 计时。 */
    fun resetSessionStart() {
        sessionStart = System.currentTimeMillis()
    }

    // 已生成但尚未移除的浮空文字盔甲架 UUID 集合 (防泄漏)
    private val liveHolograms: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    // ------------------------------------------------------------------ //
    // 输出

    private const val TITLE_PREFIX = "<dark_gray>» <#66ccff>"

    /**
     * 发送一行调试输出 (MiniMessage)。
     *
     * 解析失败 (玩家把 `<` 写错) 时回退成纯文本, 绝不让一条调试消息
     * 因为 MiniMessage 语法异常而静默丢掉。
     */
    fun send(sender: CommandSender?, text: String) {
        if (sender == null) return
        val component: Component = runCatching { mmUtil.deserialize(text) }
            .getOrElse { Component.text(text.replace(Regex("<[^>]+>"), "")) }
        // 菜单/物品名以外的聊天行统一去斜体 (Adventure 默认给物品名加斜体, 聊天不会)
        val plain = component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE)
        runCatching { sender.sendMessage(plain) }
            .onFailure { runCatching { sender.sendMessage(stripTags(text)) } }
    }

    /** 标题行 (加粗 + 前置标记)。 */
    fun title(sender: CommandSender?, text: String) {
        send(sender, "$TITLE_PREFIX<b>$text")
    }

    /** 小节标题 (换行 + 弱化色)。 */
    fun section(sender: CommandSender?, text: String) {
        send(sender, "<dark_gray>├ <#6fb3b0>$text")
    }

    /** 正文一行。 */
    fun line(sender: CommandSender?, text: String) {
        send(sender, "<dark_gray>│ <#9a9aa2>$text")
    }

    /** 键值一行: `key: §fvalue`。 */
    fun kv(sender: CommandSender?, key: String, value: Any?) {
        send(sender, "<dark_gray>│ <#8a8a92>$key: <#e4e4e8>$value")
    }

    /**
     * 键值一行, 只有值为 true/正数时才高亮 (用于布尔诊断)。
     */
    fun flag(sender: CommandSender?, key: String, value: Boolean, detail: String = "") {
        val mark = if (value) "<#7fa87a>✔" else "<#c4797a>✘"
        send(sender, "<dark_gray>│ $mark <#8a8a92>$key${if (detail.isBlank()) "" else " <#6d6d76>($detail)"}")
    }

    /** 成功/失败提示 (非诊断流, 直接给结论)。 */
    fun ok(sender: CommandSender?, text: String) = send(sender, "<#7fa87a>✔ <#e4e4e8>$text")

    fun fail(sender: CommandSender?, text: String) = send(sender, "<#c4797a>✘ <#e4e4e8>$text")

    fun warn(sender: CommandSender?, text: String) = send(sender, "<#ffee66>▲ <#eeeeaa>$text")

    /** 提示用法 (灰色)。 */
    fun hint(sender: CommandSender?, text: String) = send(sender, "<dark_gray>  $text")

    /** 多个候选的列表 (自动缩进 + 序号)。 */
    fun list(sender: CommandSender?, entries: List<String>, emptyText: String = "无") {
        if (entries.isEmpty()) {
            line(sender, "<#6d6d76>$emptyText")
            return
        }
        entries.forEach { line(sender, it) }
    }

    /** 去掉全部 MiniMessage 标签 (日志/文件落盘用)。 */
    fun stripTags(text: String): String = text.replace(Regex("<[^>]+>"), "")

    // ------------------------------------------------------------------ //
    // 运行时追踪 (环形缓冲)

    private const val TRACE_CAPACITY = 256

    /** 缓冲里最多保留多少条 (溢出丢最旧)。 */
    val traceCapacity: Int get() = TRACE_CAPACITY

    private val traceBuffer = arrayOfNulls<String>(TRACE_CAPACITY)
    private val traceCount = AtomicInteger(0)

    /**
     * 记录一条追踪。仅在 [tracing] 打开时写入, 因此热路径只需一次 volatile 读。
     */
    @Volatile
    var tracing: Boolean = false

    fun trace(message: String) {
        if (!tracing) return
        val index = traceCount.getAndIncrement()
        traceBuffer[index % TRACE_CAPACITY] = "<#6d6d76>[${now()}] <#9a9aa2>$message"
    }

    /** 已记录条数 (含被环形覆盖的)。 */
    fun traceTotal(): Int = traceCount.get()

    /** 最近 [limit] 条追踪 (旧 -> 新)。 */
    fun traceTail(limit: Int = 40): List<String> {
        val total = traceCount.get()
        if (total <= 0) return emptyList()
        val available = minOf(total, TRACE_CAPACITY)
        val take = limit.coerceIn(1, available)
        val out = ArrayList<String>(take)
        for (i in total - take until total) {
            traceBuffer[i % TRACE_CAPACITY]?.let { out.add(it) }
        }
        return out
    }

    fun clearTrace() {
        traceBuffer.fill(null)
        traceCount.set(0)
    }

    // ------------------------------------------------------------------ //
    // 计数器

    /** 调度器处理的机器步数 (按世界分桶统计总数)。 */
    val tickSteps = AtomicLong(0)

    /** 配方匹配次数 (同步 + 异步)。 */
    val recipeMatches = AtomicLong(0)

    /** 配方匹配命中次数。 */
    val recipeHits = AtomicLong(0)

    /** 事件派发次数 (机器事件族)。 */
    val eventsFired = AtomicLong(0)

    /** 物流搬运调用次数。 */
    val transportCalls = AtomicLong(0)

    /** 物流实际搬运件数。 */
    val transportItems = AtomicLong(0)

    /** 被吞掉的异常次数 (派发失败/处理器失败等, 见各处 runCatching)。 */
    val swallowedErrors = AtomicLong(0)

    /** 记一次被吞掉的异常 (排查"静默失效"用)。 */
    fun countError(name: String, error: Throwable?) {
        swallowedErrors.incrementAndGet()
        trace("ERROR $name: ${error?.javaClass?.simpleName}: ${error?.message}")
    }

    /** 归零全部计数器 (`/ctfdebug counters reset`)。 */
    fun resetCounters() {
        tickSteps.set(0)
        recipeMatches.set(0)
        recipeHits.set(0)
        eventsFired.set(0)
        transportCalls.set(0)
        transportItems.set(0)
        swallowedErrors.set(0)
    }

    /** 运行时长人类可读。 */
    fun uptime(): String {
        val ms = System.currentTimeMillis() - sessionStart
        val totalSeconds = ms / 1000
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return when {
            h > 0 -> "${h}h ${m}m ${s}s"
            m > 0 -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }

    private fun now(): String {
        val ms = System.currentTimeMillis()
        return java.time.Instant.ofEpochMilli(ms)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
    }

    // ------------------------------------------------------------------ //
    // 线程 / 性能

    /** 当前是否在主线程 (Folia 之外的服务端都认 Bukkit.isPrimaryThread)。 */
    fun onMainThread(): Boolean = runCatching { Bukkit.isPrimaryThread() }.getOrDefault(true)

    /** 当前线程名 (异步排查用)。 */
    fun threadName(): String = Thread.currentThread().name

    /** 堆内存快照 (MB)。 */
    fun memoryMb(): Triple<Long, Long, Long> {
        val runtime = Runtime.getRuntime()
        val total = runtime.totalMemory() / 1024 / 1024
        val free = runtime.freeMemory() / 1024 / 1024
        val max = runtime.maxMemory() / 1024 / 1024
        return Triple(total - free, total, max)
    }

    /** JVM 启动至今的秒数。 */
    fun jvmUptimeSeconds(): Long = runCatching {
        ManagementFactory.getRuntimeMXBean().uptime / 1000
    }.getOrDefault(0L)

    /**
     * 在异步线程跑一段只读代码, 结果回主线程消费。
     * 用于 `/ctfdebug ...` 里那些可能要扫几百个节点的重活。
     */
    fun <T> asyncThen(task: () -> T, then: (T) -> Unit) {
        submitAsync {
            val result = runCatching(task)
            // 走 taboolib submit 回主线程: 插件卸载期间 getPlugin(...)!! 会 NPE
            taboolib.common.platform.function.submit {
                result.onSuccess(then).onFailure {
                    warning("[ChoTenFuns] Debug async task failed: ${it.message}")
                }
            }
        }
    }

    // ------------------------------------------------------------------ //
    // 坐标 / 目标方块 解析

    /**
     * 把 `/ctfdebug` 的显式坐标串解析成世界内坐标。
     * 只给 y/z 时以玩家脚下为基准; `~` 前缀 = 相对玩家。
     * 无世界参数时用玩家所在世界 (控制台必须给世界名)。
     */
    fun resolveLocation(
        sender: CommandSender,
        worldName: String?,
        xRaw: String?,
        yRaw: String?,
        zRaw: String?,
    ): Pair<org.bukkit.World, IntArray>? {
        val world: org.bukkit.World? = when {
            !worldName.isNullOrBlank() -> Bukkit.getWorld(worldName)
            sender is Player -> sender.world
            else -> null
        }
        if (world == null) return null
        val baseX: Int
        val baseY: Int
        val baseZ: Int
        if (sender is Player && sender.world == world) {
            baseX = sender.location.blockX
            baseY = sender.location.blockY
            baseZ = sender.location.blockZ
        } else {
            baseX = 0; baseY = 0; baseZ = 0
        }
        val x = parseCoord(xRaw, baseX) ?: return null
        val y = parseCoord(yRaw, baseY) ?: return null
        val z = parseCoord(zRaw, baseZ) ?: return null
        return world to intArrayOf(x, y, z)
    }

    /** `~` / `~5` / `-12` 三种写法。 */
    fun parseCoord(raw: String?, base: Int): Int? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty()) return null
        if (s == "~") return base
        if (s.startsWith("~")) return s.substring(1).trim().toIntOrNull()?.let { base + it }
        return s.toIntOrNull()
    }

    /**
     * 玩家准星指向的方块位置 (距离 ≤ [range])。
     * 玩家离线/没看方块时返回 null, 由调用方给提示。
     */
    fun targetBlock(player: Player, range: Int = 8): org.bukkit.block.Block? =
        runCatching { player.getTargetBlockExact(range) }.getOrNull()

    /**
     * 统一的"目标解析"口径: 优先显式坐标, 其次准星方块。
     *
     * 这是全部调试子命令的共用入口 —— 让 `info x y z` 与 `info`(准星)
     * 的行为完全一致, 不必每个子命令各写一遍。
     */
    fun resolveTarget(
        sender: CommandSender,
        worldName: String?,
        xRaw: String?,
        yRaw: String?,
        zRaw: String?,
        range: Int = 8,
    ): org.bukkit.block.Block? {
        if (!xRaw.isNullOrBlank() || !yRaw.isNullOrBlank() || !zRaw.isNullOrBlank()) {
            val (world, pos) = resolveLocation(sender, worldName, xRaw, yRaw, zRaw) ?: run {
                fail(sender, "坐标解析失败 (需要世界名 + x y z, 支持 ~ 相对坐标)")
                return null
            }
            return world.getBlockAt(pos[0], pos[1], pos[2])
        }
        if (sender !is Player) {
            fail(sender, "控制台执行需要显式坐标: <世界名> <x> <y> <z>")
            return null
        }
        val block = targetBlock(sender, range) ?: run {
            fail(sender, "准星未指向方块 (距离 ≤ $range); 也可以直接给坐标")
            return null
        }
        // 指定了世界但与准星世界不同 -> 用坐标而不是准星
        if (!worldName.isNullOrBlank() && !block.world.name.equals(worldName, ignoreCase = true)) {
            fail(sender, "目标方块在 '${block.world.name}', 与指定世界 '$worldName' 不同")
            return null
        }
        return block
    }

    /** 位置的可读描述 (世界名 + 坐标)。 */
    fun describe(block: org.bukkit.block.Block): String =
        "<#6fb3b0>${block.world.name}<#6d6d76>@<#e4e4e8>${block.x}, ${block.y}, ${block.z}"

    fun describe(worldId: String, x: Int, y: Int, z: Int): String {
        val name = runCatching { Bukkit.getWorld(java.util.UUID.fromString(worldId))?.name }.getOrNull() ?: worldId
        return "<#6fb3b0>$name<#6d6d76>@<#e4e4e8>$x, $y, $z"
    }

    // ------------------------------------------------------------------ //
    // 浮空文字 (标记/诊断标签)

    /**
     * 在方块上方生成一段短命文本标记 (默认 10 秒)。
     * 只在 [worldspawn]-able 服务端可用; 失败静默 (调试标记不该打断命令)。
     *
     * 生成的 ArmorStand UUID 记录在 [liveHolograms]; 插件禁用或世界卸载时统一清理,
     * 防止 runTaskLater 未能调度时盔甲架永久残留于存档。
     */
    fun hologram(
        block: org.bukkit.block.Block,
        text: String,
        seconds: Int = 10,
        offsetY: Double = 1.15,
    ): Boolean {
        return runCatching {
            val location = block.location.clone().add(0.5, offsetY, 0.5)
            val armorStand = block.world.spawn(location, org.bukkit.entity.ArmorStand::class.java) { stand ->
                stand.isVisible = false
                stand.isMarker = true
                stand.isInvulnerable = true
                stand.isSmall = true
                stand.setGravity(false)
                stand.isSilent = true
                stand.setCanPickupItems(false)
                stand.isCollidable = false
                stand.customName(mmUtil.deserialize(text))
                stand.isCustomNameVisible = true
                // 不保存到存档: 插件/服务端异常退出时盔甲架不会残留
                runCatching { stand.isPersistent = false }
            }
            liveHolograms.add(armorStand.uniqueId)
            val plugin = Bukkit.getPluginManager().getPlugin("ChoTenFuns")
            // 插件缺失或调度失败 (插件已 disable) 时同步移除, 避免盔甲架残留
            val scheduled = plugin != null && runCatching {
                Bukkit.getScheduler().runTaskLater(plugin, Runnable {
                    runCatching { armorStand.remove() }
                    liveHolograms.remove(armorStand.uniqueId)
                }, seconds * 20L)
            }.isSuccess
            if (!scheduled) {
                runCatching { armorStand.remove() }
                liveHolograms.remove(armorStand.uniqueId)
            }
            true
        }.onFailure {
            warning("[ChoTenFuns] Failed to spawn debug hologram: ${it.message}")
        }.getOrDefault(false)
    }

    /** 世界卸载时清理属于该世界的全部调试浮空文字盔甲架。 */
    @SubscribeEvent
    fun onWorldUnload(event: WorldUnloadEvent) {
        val world = event.world
        val iter = liveHolograms.iterator()
        while (iter.hasNext()) {
            val uid = iter.next()
            val entity = runCatching { world.getEntity(uid) }.getOrNull()
            if (entity != null) {
                runCatching { entity.remove() }
                iter.remove()
            }
        }
    }

    /** 插件禁用时清理所有仍存活的调试浮空文字盔甲架 (由 ChoTenFun.shutdown 调用)。 */
    fun cleanupHolograms() {
        val iter = liveHolograms.iterator()
        while (iter.hasNext()) {
            val uid = iter.next()
            iter.remove()
            runCatching {
                for (world in Bukkit.getWorlds()) {
                    val entity = world.getEntity(uid)
                    if (entity != null) { entity.remove(); break }
                }
            }
        }
    }

    // ------------------------------------------------------------------ //
    // 物品 NBT 转储

    /**
     * 把 ItemStack 的完整 ItemTag 摊平成可读行 (键 = 值)。
     *
     * 用 TabooLib 自带的 `toJsonSimplified` 做渲染, 不手写 NBT 遍历 ——
     * 它的输出与插件自身读写路径 (getDeep/putDeep) 完全同源, 排障时看到的就是
     * 代码真正读到的结构。整串太长时按行截断, 避免刷屏。
     */
    fun dumpItemTag(stack: org.bukkit.inventory.ItemStack, limit: Int = 24): List<String> {
        val out = ArrayList<String>()
        out.add("<#8a8a92>material: <#e4e4e8>${stack.type.name} <#8a8a92>x<#e4e4e8>${stack.amount}")
        // 显式回显"本插件会怎么认这件物品", 这是最常见的排查点
        val choTenId = runCatching { stack.getChoTenId() }.getOrNull()
        val identified = choTenId ?: runCatching { ExternalItemHelper.identify(stack) }.getOrNull()
            ?: "material:${stack.type.name.lowercase()}"
        out.add("<#6fb3b0>identified as: <#e4e4e8>$identified" + if (choTenId == null) " <#6d6d76>(非本插件物品)" else "")
        if (!stack.hasItemMeta()) {
            out.add("<#6d6d76>no item meta")
            return out
        }
        val json = runCatching { stack.getItemTag().toJsonSimplified() }.getOrNull()
        if (json == null) {
            out.add("<#c4797a>ItemTag unavailable on this server")
            return out
        }
        // 简易换行: 只在逗号后断行, 保持 NBT 结构可读
        val pretty = runCatching { stack.getItemTag().toJsonSimplified(3) }.getOrNull() ?: json
        val lines = pretty.split('\n').flatMap { it.split(", ") }.map { it.trim() }.filter { it.isNotEmpty() }
        lines.take(limit).forEach { out.add("<#8a8a92>$it") }
        if (lines.size > limit) out.add("<#6d6d76>... (共 ${lines.size} 段, 已截断)")
        return out
    }

    // ------------------------------------------------------------------ //
    // 插件 / 依赖环境

    /** 只报告与排障相关的那几个插件是否在位。 */
    fun describePlugins(): List<String> {
        val interesting = listOf(
            "CraftEngine", "PlaceholderAPI", "Sertraline", "ItemsAdder", "Oraxen",
            "MMOItems", "NeigeItems", "Vault", "WorldGuard",
        )
        val lines = ArrayList<String>()
        for (name in interesting) {
            val plugin: Plugin? = runCatching { Bukkit.getPluginManager().getPlugin(name) }.getOrNull()
            when {
                plugin == null -> lines.add("<#6d6d76>$name: <#6d6d76>未安装")
                plugin.isEnabled -> lines.add(
                    "<#7fa87a>$name: <#e4e4e8>${runCatching { plugin.description.version }.getOrDefault("?")}"
                )
                else -> lines.add("<#c4797a>$name: <#6d6d76>已安装但未启用")
            }
        }
        return lines
    }
}
