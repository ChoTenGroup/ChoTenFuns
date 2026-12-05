package io.github.zzzyyylllty.chotenfun

import org.bukkit.command.CommandSender
import taboolib.common.LifeCycle
import taboolib.common.env.RuntimeDependencies
import taboolib.common.env.RuntimeDependency
import taboolib.common.platform.Awake
import taboolib.common.platform.Plugin
import taboolib.common.platform.event.SubscribeEvent
import taboolib.common.platform.function.console
import taboolib.common.platform.function.submit
import taboolib.common.platform.function.warning
import taboolib.module.configuration.Config
import taboolib.module.configuration.Configuration
import io.github.zzzyyylllty.chotenfun.util.ExternalItemHelper
import io.github.zzzyyylllty.chotenfun.util.LoreFormatManager
import io.github.zzzyyylllty.chotenfun.item.ItemPredicate
import io.github.zzzyyylllty.chotenfun.item.SertralineItemSource
import io.github.zzzyyylllty.chotenfun.power.PowerBlockBehaviors
import io.github.zzzyyylllty.chotenfun.power.PowerGridEnergyManager
import io.github.zzzyyylllty.chotenfun.power.PowerNetworkManager
import io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge
import io.github.zzzyyylllty.chotenfun.power.PowerTopologyService
import taboolib.module.lang.event.PlayerSelectLocaleEvent
import taboolib.module.lang.event.SystemSelectLocaleEvent
import java.time.format.DateTimeFormatter


object ChoTenFun : Plugin() {

    @Config("config.yml")
    lateinit var config: Configuration

    val console by lazy { console() }
    val consoleSender: CommandSender by lazy {
        // castSafely 可能在个别平台上返回 null, `!!` 会让所有日志调用直接崩溃;
        // 回退到 Bukkit 控制台发送器保证日志链路永不抛 NPE。
        console.castSafely<CommandSender>() ?: org.bukkit.Bukkit.getConsoleSender()
    }
    private val reloadTimesCounter = java.util.concurrent.atomic.AtomicInteger(0)
    val reloadTimes: Int
        get() = reloadTimesCounter.get()

    /** Debug switch; defaults to config so release builds do not spam debug logs. */
    @Volatile
    var devMode = false
    var powerTopology: PowerTopologyService? = null
        private set
    /** 当前电力服务的重算周期 (用于 reload 检测周期变化; 0 = 未运行) */
    var powerPeriod: Long = 0L
        private set
    /** 电网能量池 (跨 reload 共享; 纯运行时数据) */
    val powerGridEnergy = PowerGridEnergyManager()

    /**
     * Behavior types must be registered before CraftEngine parses block configs.
     * Bukkit runs every plugin's LOAD phase before any ENABLE phase, and CE
     * (a hard dependency) finishes its own enable before ours, so LOAD is the
     * only phase that is guaranteed to run first.
     */
    @Awake(LifeCycle.LOAD)
    fun registerPowerBehaviorType() {
        val defaultDistance = runCatching { config.getInt("power.default-power-distance", 0) }
            .onFailure {
                warning("[ChoTenFuns] Failed to read power.default-power-distance from config.yml (${it.message}) - falling back to 0; nodes without an explicit power_distance will never connect")
            }.getOrNull() ?: 0
        val enabled = runCatching { config.getBoolean("power.enabled", true) }
            .onFailure {
                warning("[ChoTenFuns] Failed to read power.enabled from config.yml (${it.message}) - falling back to true")
            }.getOrNull() ?: true
        devMode = runCatching { config.getBoolean("dev-mode", false) }
            .onFailure {
                warning("[ChoTenFuns] Failed to read dev-mode from config.yml (${it.message}) - falling back to false")
            }.getOrNull() ?: false
        // 调试子系统跟随 dev-mode (只影响诊断命令的输出详略, 不影响业务逻辑)
        io.github.zzzyyylllty.chotenfun.debug.DebugCore.devMode = devMode
        PowerBlockBehaviors.register(defaultDistance, enabled)
        registerMachineBehaviorType()
        // 物流行为类型 (同样 LOAD 阶段, 先于 CE 解析方块配置)
        io.github.zzzyyylllty.chotenfun.cargo.CargoFileLoader.loadDefault()
        io.github.zzzyyylllty.chotenfun.cargo.CargoBlockBehaviors.register()
    }

    /**
     * 机器行为类型注册 (必须与 power_node 一样在 LOAD 阶段,
     * 先于 CE 解析方块配置)。
     */
    private fun registerMachineBehaviorType() {
        io.github.zzzyyylllty.chotenfun.machine.MachineBlockBehaviors.register()
    }

    /**
     * ENABLE 唯一入口: 显式保证启动顺序。
     *
     * 过去 [initializeExternalItems] 与 [initializeContent] 各自 @Awake(ENABLE),
     * 同一阶段内的先后由 TabooLib 决定, 无法保证外部物品源先于内容加载挂好。
     */
    @Awake(LifeCycle.ENABLE)
    fun startup() {
        // uptime 从插件 enable 起算, 而不是 object 类加载时刻
        io.github.zzzyyylllty.chotenfun.debug.DebugCore.resetSessionStart()
        initializeExternalItems()
        initializeContent()
    }

    /**
     * 挂钩外部物品源 (ItemBridge)。
     *
     * 必须在内容加载 (initializeContent) 之前跑: 配方/槽位过滤解析时会用到 provider
     * 可用性 (裸 ID 回退查找)。ENABLE 阶段所有插件已加载, 满足 provider 检测前提。
     */
    fun initializeExternalItems() {
        initializeItemPredicate()
        initializeSertralineSource()
        val enabled = runCatching { config.getBoolean("external-items.enabled", true) }.getOrDefault(true)
        val priority = runCatching { config.getStringList("external-items.priority") }.getOrDefault(emptyList())
        runCatching { ExternalItemHelper.init(enabled, priority) }
            .onFailure { warning("[ChoTenFuns] Failed to initialize external item sources: ${it.message}") }
    }

    /**
     * 载入 Sertraline 物品源配置 (config.yml `sertraline`)。
     *
     * 真正的物品清单由 `SertralineAllFileLoadPostEvent` 触发同步, 这里只应用开关;
     * Sertraline 在 ChoTenFuns 之前完成加载时, 事后再主动同步一次 (幂等)。
     */
    private fun initializeSertralineSource() {
        runCatching {
            val enabled = config.getBoolean("sertraline.enabled", true)
            val includePrivate = config.getBoolean("sertraline.include-private", false)
            SertralineItemSource.configure(enabled, includePrivate)
            // 事件在 Sertraline 加载时可能早于本插件注册监听器, 主动补一次
            if (enabled) SertralineItemSource.sync("enable")
        }.onFailure {
            warning("[ChoTenFuns] Failed to read sertraline settings from config.yml (${it.message})")
        }
    }

    /**
     * 载入物品判定规则 (config.yml `item-predicate`)。
     *
     * 必须在内容加载之前跑: 物品识别 (getChoTenId) 是配方匹配、物流、图鉴的基础。
     */
    private fun initializeItemPredicate() {
        runCatching {
            val keys = config.getStringList("item-predicate.id")
            val writeBuiltinId = config.getBoolean("item-predicate.write-builtin-id", true)
            ItemPredicate.load(keys, writeBuiltinId)
        }.onFailure {
            warning("[ChoTenFuns] Failed to read item-predicate from config.yml (${it.message}) - falling back to defaults")
            ItemPredicate.reset()
        }
    }

    /**
     * 启动电力服务。ENABLE 阶段由 [initializeContent] 调用 (不再单独 @Awake),
     * 存量节点扫描统一在那里做一次; reload 重建服务时 [scanExisting] 为 true。
     */
    fun initializePowerSystem(scanExisting: Boolean = true) {
        if (!config.getBoolean("power.enabled", true)) return
        val period = config.getLong("power.recompute-period", 20L).coerceAtLeast(1L)
        val hubCapacity = runCatching { config.getLong("power.hub-base-capacity", 0L) }.getOrDefault(0L).coerceAtLeast(0L)
        powerGridEnergy.setHubBaseCapacity(hubCapacity)
        powerTopology = PowerTopologyService(
            manager = PowerNetworkManager(hubBaseCapacity = hubCapacity),
            periodTicks = period,
            gridEnergy = powerGridEnergy
        )
        powerPeriod = period
        powerTopology?.start()
        // World/chunk load (and CE's onLoad callbacks) ran before we enabled;
        // re-register nodes that already exist in loaded chunks.
        if (scanExisting) PowerNodeBridge.registerExistingNodes()
    }

    /**
     * 注册内置内容 (物品/分类/配方/机器/机器配方)。
     * 在 ENABLE 阶段与 reload 时调用。
     */
    fun initializeContent() {
        // 电力服务先起 (不扫描), 末尾的 registerExistingNodes 一次性扫 power/machine/cargo;
        // 过去 initializePowerSystem 自己也 @Awake 扫一遍, 启动时全量扫描两次。
        runCatching { initializePowerSystem(scanExisting = false) }
            .onFailure { warning("[ChoTenFuns] Failed to initialize power system: ${it.message}") }
        // lore 模板: 过去只在 reloadCustomConfig 里加载, 启动后必须先 /ctf reload 才生效
        runCatching { LoreFormatManager.loadTemplates(taboolib.common.platform.function.getDataFolder()) }
            .onFailure { warning("[ChoTenFuns] Failed to load lore templates: ${it.message}") }
        loadContent()
        // 机器调度器 + 菜单刷新 (只启动一次)
        if (!io.github.zzzyyylllty.chotenfun.machine.MachineScheduler.isRunning()) {
            val budget = runCatching { config.getInt("machine.tick-budget", 256) }.getOrDefault(256).coerceAtLeast(1)
            val asyncMatch = runCatching { config.getBoolean("machine.async-recipe-match", true) }.getOrDefault(true)
            // ChoTen tick: 机器运算周期 (MC tick), 默认 10 游戏刻一轮
            val ctickInterval = runCatching { config.getLong("machine.ctick-interval", 10L) }.getOrDefault(10L).coerceAtLeast(1L)
            io.github.zzzyyylllty.chotenfun.machine.MachineScheduler.configure(budget, asyncMatch, ctickInterval)
            io.github.zzzyyylllty.chotenfun.machine.MachineScheduler.start()
            io.github.zzzyyylllty.chotenfun.machine.MachineMenus.startRefreshTask()
        }
        // 物流拓扑心跳 (独立于 power.enabled; 物流系统单独可用)
        val cargoPeriod = runCatching { config.getLong("cargo.recompute-period", 20L) }.getOrDefault(20L).coerceAtLeast(1L)
        io.github.zzzyyylllty.chotenfun.cargo.CargoScheduler.start(cargoPeriod)
        // 机器自动输出 -> 物流桥 (auto-output 面板开关生效)
        io.github.zzzyyylllty.chotenfun.cargo.MachineAutoOutputBridge.install()
        // 物流存量节点补注册: registerExistingNodes 同时扫 power/machine/cargo,
        // 但电力未启用时 PowerNodeBridge.manager 为空, 方法开头会提前返回,
        // 因此无论电力开关都要跑一次扫描 (内部各分支已判空)。
        runCatching { PowerNodeBridge.registerExistingNodes() }
            .onFailure { warning("[ChoTenFuns] Failed to scan existing cargo/power nodes: ${it.message}") }
    }

    /**
     * 注册所有内置内容, 返回是否成功。
     *
     * 物品/分类/配方来自代码 (见 `content.ChoTenContent`); 机器与机器配方读取
     * dataFolder 下 `machines/` 的 yml 文件 (递归扫描, 见 `machine.MachineFileLoader`);
     * 所有界面 (图鉴/机器/物流) 读取 `menus/` 下的 yml (见 `menu.MenuFileLoader`)。
     * 注册入口幂等, 因此 reload 时重复调用安全: 同 id 覆盖, 重复配方忽略,
     * 且不会清掉其它插件通过 [io.github.zzzyyylllty.chotenfun.machine.MachineApi] 追加的内容。
     */
    fun loadContent(): Boolean = runCatching {
        io.github.zzzyyylllty.chotenfun.content.ChoTenContent.registerAll()
    }.onFailure {
        warning("[ChoTenFuns] Failed to register built-in content: ${it.message}")
        if (devMode) it.printStackTrace()
    }.isSuccess

    /**
     * DISABLE 唯一入口: 显式保证停机顺序。
     *
     * 过去 [shutdownPowerSystem] 与 [shutdownCargoSystem] 各自 @Awake(DISABLE),
     * 同一阶段内的先后由 TabooLib 决定, 无法保证机器/电力先于物流停 (机器的
     * 自动输出还依赖物流桥, 先停物流会把最后一次输出丢掉)。
     * 这里统一为: 机器/电力 -> 物流。
     */
    @Awake(LifeCycle.DISABLE)
    fun shutdown() {
        // 调试浮空文字先清 (无业务依赖, 越早回收实体越好)
        io.github.zzzyyylllty.chotenfun.debug.DebugCore.cleanupHolograms()
        shutdownMachineAndPower()
        shutdownCargoSystem()
    }

    /** 机器/电力停机: 停调度器 + 落盘 + 清注册表。 */
    private fun shutdownMachineAndPower() {
        stopPowerService(clearEnergy = true)
        // 停机时同步把所有机器实例落盘状态交给 CE 保存流程 (区块保存会调用
        // saveCustomData); 这里只负责停掉调度器并清理运行时注册表。
        // 注意: 这些清理只在真正 DISABLE 时做 —— reload 走到这里会把机器
        // 全部注销且无人重建, 导致机器永久静默停摆。
        io.github.zzzyyylllty.chotenfun.machine.MachineScheduler.shutdown()
        io.github.zzzyyylllty.chotenfun.machine.MachineMenus.stopRefreshTask()
        io.github.zzzyyylllty.chotenfun.machine.MachineRegistry.clear()
        io.github.zzzyyylllty.chotenfun.machine.MachineMenus.openMenus.clear()
        // 物流: 只在插件 DISABLE 时停 (本方法也会被 power.enabled 切换调用,
        // 那里不能停物流 —— 物流与电力开关解耦)。
    }

    /**
     * 仅停止电力服务本身 (不动机器调度器/注册表/菜单)。
     * reload 时切换 power.enabled 或 recompute-period 走这里。
     */
    private fun stopPowerService(clearEnergy: Boolean = false) {
        // reload 重建服务时保留电网池存量 (powerGridEnergy 跨 reload 共享)
        powerTopology?.stop(clearEnergy)
        powerTopology = null
        powerPeriod = 0L
    }

    /** 插件停机 (由 [shutdown] 调用): 物流调度停止 + 注册表清空。 */
    private fun shutdownCargoSystem() {
        io.github.zzzyyylllty.chotenfun.cargo.CargoScheduler.stop()
        io.github.zzzyyylllty.chotenfun.cargo.CargoNetworkManager.clear()
        io.github.zzzyyylllty.chotenfun.cargo.CargoBlockBehaviorRegistry.clearAll()
    }


    @SubscribeEvent
    fun lang(event: PlayerSelectLocaleEvent) {
        // 配置未初始化 (如平台在 @Config 注入前派发事件) 时不能让 `!!` 抛 NPE
        event.locale = runCatching { config.getString("lang", "en_US") }.getOrNull() ?: "en_US"
    }

    @SubscribeEvent
    fun lang(event: SystemSelectLocaleEvent) {
        event.locale = runCatching { config.getString("lang", "en_US") }.getOrNull() ?: "en_US"
    }

    fun reloadCustomConfig(async: Boolean = true) {
        // `config.reload()` replaces the underlying section map; running it on
        // an async thread while the main thread is reading values risks torn
        // reads (TabooLib Configuration is not thread-safe). Do the reload on
        // the main thread and only keep the optional pre-work async.
        // `async` is forwarded so callers that already run on the main thread
        // (async=false) avoid an unnecessary task submission round-trip.
        submit(async = async) {
            reloadTimesCounter.incrementAndGet()
            // reload 时重置 uptime 计时, 避免显示"插件启动到现在"而非"上次 reload 到现在"
            io.github.zzzyyylllty.chotenfun.debug.DebugCore.resetSessionStart()
            config.reload()
            // Re-apply values that were captured at startup.
            devMode = runCatching { config.getBoolean("dev-mode", false) }.getOrDefault(false)
            io.github.zzzyyylllty.chotenfun.debug.DebugCore.devMode = devMode
            initializeItemPredicate()
            // 仅重载配置时不重建 ItemBridge (避免重复挂钩), 只应用 Sertraline 开关
            runCatching { initializeSertralineSource() }
                .onFailure { warning("[ChoTenFuns] Failed to reload Sertraline item source: ${it.message}") }
            val dataFolder = runCatching {
                taboolib.common.platform.function.getDataFolder()
            }.getOrNull()
            if (dataFolder != null) {
                runCatching { LoreFormatManager.loadTemplates(dataFolder) }
                    .onFailure { warning("[ChoTenFuns] Failed to reload lore templates: ${it.message}") }
            }
            // 重新注册内置内容 (物品/分类/配方/机器/机器配方/物流节点/菜单)
            // menus/ 的重读也在里面 (ChoTenContent.registerMenus), 因此改完
            // 菜单文件执行 /ctf reload 即生效, 不必重启服务器。
            runCatching { loadContent() }
                .onFailure { warning("[ChoTenFuns] Failed to reload content: ${it.message}") }
            PowerBlockBehaviors.register(
                runCatching { config.getInt("power.default-power-distance", 0) }.getOrDefault(0),
                runCatching { config.getBoolean("power.enabled", true) }.getOrDefault(true)
            )
            // power.enabled / recompute-period 变更即时生效:
            // 关闭 -> 停止服务; 开启(未运行) -> 启动; 周期变化 -> 重启任务。
            val powerEnabled = runCatching { config.getBoolean("power.enabled", true) }.getOrDefault(true)
            val period = runCatching { config.getLong("power.recompute-period", 20L) }.getOrDefault(20L).coerceAtLeast(1L)
            val hubCapacity = runCatching { config.getLong("power.hub-base-capacity", 0L) }.getOrDefault(0L).coerceAtLeast(0L)
            powerGridEnergy.setHubBaseCapacity(hubCapacity)
            // 拓扑服务复用时同步中枢基础容量 (否则 reload 不重建服务时配置不生效)
            io.github.zzzyyylllty.chotenfun.power.PowerNodeBridge.manager?.setHubBaseCapacity(hubCapacity)
            if (!powerEnabled) {
                if (powerTopology != null) stopPowerService()
            } else if (powerTopology == null || powerPeriod != period) {
                if (powerTopology != null) stopPowerService()
                initializePowerSystem()
            } else {
                // 未显式配置 power_distance 的节点实时读默认值 (见
                // PowerNodeBlockBehavior.powerDistance); 重新注册让新距离进入拓扑。
                PowerNodeBridge.registerExistingNodes()
            }
            // 幂等兜底: 保证机器调度器/菜单刷新在跑 (外部或旧版本代码误停后可自愈)。
            ensureMachineRuntime()
            // 物流心跳兜底: 与电力开关无关, 任何 reload 后都保证在跑
            // (shutdownPowerSystem 不再停物流, 此处防外部误停)。
            val cargoPeriod = runCatching { config.getLong("cargo.recompute-period", 20L) }.getOrDefault(20L).coerceAtLeast(1L)
            io.github.zzzyyylllty.chotenfun.cargo.CargoScheduler.start(cargoPeriod)
        }
    }

    /**
     * 保证机器调度器与菜单刷新任务处于运行状态 (幂等)。
     *
     * [ensureMachineRuntime] 不再重建机器注册表 —— reload 已改为不做破坏性清理,
     * 已加载区块里的机器实例始终有效。
     */
    private fun ensureMachineRuntime() {
        val scheduler = io.github.zzzyyylllty.chotenfun.machine.MachineScheduler
        // 生命周期纪律: 先停旧任务再起新任务。
        //
        // 三个常驻任务的启动点都有幂等守卫 (AtomicBoolean / refreshTaskStarted /
        // running), 但停止点过去只在 DISABLE 调用。reload 路径只"启动"不"停止",
        // 于是每次 /ctf reload 都会:
        //   1. 守卫挡住新任务 (start() 直接 return) —— 所以不会并发出两套调度器;
        //   2. 旧任务闭包永不 cancel, 继续按自己的周期跑。
        // MachineMenus 的刷新闭包完全没有 running 自检, MachineScheduler 的心跳
        // 闭包 check 的是恒为 true 的 running —— 两者都停不下来。N 次 reload 后
        // 每 MC tick 有 N 份心跳同时自增各世界 elapsed, 到期判定
        // (elapsed >= (ctick+1)*interval) 被 N 倍加速, 机器产出速率随之变成 N 倍,
        // 同时 tick 耗时线性增长。因此这里显式 stop -> start 配对。
        // 用 stop() 而非 shutdown(): shutdown 会 worlds.clear(), 已 off/paused 但
        // 持有 job / pendingOutput 的机器从此再无入队机会 (见 MachineScheduler.stop 注释)。
        scheduler.stop()
        io.github.zzzyyylllty.chotenfun.machine.MachineMenus.stopRefreshTask()
        io.github.zzzyyylllty.chotenfun.cargo.CargoScheduler.stop()
        runCatching {
            val budget = runCatching { config.getInt("machine.tick-budget", 256) }.getOrDefault(256).coerceAtLeast(1)
            val asyncMatch = runCatching { config.getBoolean("machine.async-recipe-match", true) }.getOrDefault(true)
            val ctickInterval = runCatching { config.getLong("machine.ctick-interval", 10L) }.getOrDefault(10L).coerceAtLeast(1L)
            scheduler.configure(budget, asyncMatch, ctickInterval)
            scheduler.start()
        }.onFailure { warning("[ChoTenFuns] Failed to restart machine scheduler: ${it.message}") }
        io.github.zzzyyylllty.chotenfun.machine.MachineMenus.startRefreshTask()
    }

}
