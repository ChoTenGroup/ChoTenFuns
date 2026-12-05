package io.github.zzzyyylllty.chotenfun.cargo

import net.momirealms.craftengine.core.plugin.config.ConfigSection
import java.util.concurrent.ConcurrentHashMap

/**
 * 物流节点定义: 一类物流方块的全部参数 (与机器 [MachineDefinition] 同构)。
 *
 * 支持两种注册形式 (与机器一致):
 *
 *  1. **文件注册**: `dataFolder/cargo/` 下 `*.yml`/`*.yaml` (递归嵌套),
 *     每个文件根节点 = 一个物流节点 id (见 [CargoFileLoader])。
 *  2. **API 注册**: `CargoDefinitionRegistry.register(definition)`。
 *
 * CE 方块接入: behavior 段写 `cargo: <id>` 引用定义, 参数全部来自定义;
 * 行为类型按类别细分 (见 [CargoCategory]), 纯拓扑类别不挂 ticker。
 *
 * @property params 透传给行为构造器的参数段 (rate/facing/filter/energy-* 等),
 *   key 与既有 CE behavior 段完全一致
 */
data class CargoDefinition(
    val id: String,
    /** 行为实现类型 (hub/bridge/unit/injector/point/mesh/...; 见 [createFull]) */
    val cargoType: String,
    /** 网络节点类型 (省略时从 cargoType 推断, 推断不出回退 UNIT) */
    val nodeType: CargoNodeType,
    /** 行为类别 (决定 CE 行为类型与是否 tick; 省略时从 cargoType 推断) */
    val category: CargoCategory,
    /** 拓扑连接距离 */
    val linkDistance: Int = 8,
    /** 储存单元变体 (仅 unit) */
    val variant: CargoUnitVariant = CargoUnitVariant(),
    /** 透传给行为构造器的参数 (rate/facing/filter/energy-per-item/...) */
    val params: Map<String, Any> = emptyMap(),
) {
    /** 该类别是否需要 CE ticker (纯拓扑节点不 tick, 节约性能)。 */
    // 储存单元一律 tick: 靠 ticker 检测内容变化并请求区块保存 (见 CargoBlockEntityController.onTick)
    fun ticking(): Boolean = category.ticking || category == CargoCategory.STORAGE
}

/**
 * 物流行为类别: CE 侧按类别注册多个方块行为类型, 非 tick 类别不创建
 * 方块实体 ticker ([BlockEntityController.createBlockEntityTicker] 返回 null)。
 *
 * CE 行为类型 id: `chotenfun:cargo_hub` / `chotenfun:cargo_link` /
 * `chotenfun:cargo_transport` / `chotenfun:cargo_storage` / `chotenfun:cargo_machine`;
 * `chotenfun:cargo` 保留为兼容入口 (按定义类别自动决定 tick)。
 */
enum class CargoCategory(
    /** CE 行为类型 id (chotenfun: 后的部分) */
    val behaviorId: String,
    /** 类别默认是否 tick (储存单元另按变体细分, 见 [CargoDefinition.ticking]) */
    val ticking: Boolean,
) {
    /** 货运中心 (计费入口): 无节拍逻辑 */
    HUB("cargo_hub", false),
    /** 链接用 (连接桥/注入器/终端): 纯拓扑/交互, 无节拍逻辑 */
    LINK("cargo_link", false),
    /** 传输用 (对点/网状/链式/坐标/无线): 每 ChoTen tick 搬运 */
    TRANSPORT("cargo_transport", true),
    /** 储存单元: 仅分层/堆叠变体需要节拍 */
    STORAGE("cargo_storage", true),
    /** 加工用 (配方编码/自动合成/清除器): 每 ChoTen tick 工作 */
    MACHINE("cargo_machine", true);

    companion object {
        /** cargo-type -> 默认类别。 */
        fun of(cargoType: String): CargoCategory = when (cargoType.lowercase()) {
            "hub" -> HUB
            "bridge", "injector", "terminal", "access", "crafting_terminal" -> LINK
            "unit", "storage" -> STORAGE
            "point_single", "point-transporter", "point", "point_transporter",
            "advanced_point", "advanced_mesh", "advanced_chain", "advanced_coordinate",
            "mesh", "chain", "coordinate", "wireless_tx", "wireless_rx" -> TRANSPORT
            "recipe_encoder", "auto_crafter", "auto_crafter_reserve", "destroyer" -> MACHINE
            else -> LINK
        }

        fun parse(raw: String?): CargoCategory? = when (raw?.lowercase()?.removePrefix("chotenfun:")) {
            "hub", "cargo_hub" -> HUB
            "link", "cargo_link" -> LINK
            "transport", "cargo_transport" -> TRANSPORT
            "storage", "cargo_storage" -> STORAGE
            "machine", "cargo_machine" -> MACHINE
            else -> null
        }

        fun byBehaviorId(id: String): CargoCategory? = entries.firstOrNull { it.behaviorId == id }
    }
}

/** 物流节点定义注册表 (与 MachineDefinitionRegistry 同纪律: LinkedHashMap + 覆盖式注册)。 */
object CargoDefinitionRegistry {

    private val definitions = LinkedHashMap<String, CargoDefinition>()

    // 读写统一锁 definitions: 原先写方法 @Synchronized 锁的是 object 本身,
    // 与读方法的 synchronized(definitions) 互不互斥。
    fun register(definition: CargoDefinition) {
        synchronized(definitions) { definitions[definition.id] = definition }
    }

    /** 注销定义 (文件 reload 时删除已消失的 id)。返回是否真的移除。 */
    fun unregister(id: String): Boolean = synchronized(definitions) { definitions.remove(id) != null }

    fun clear() = synchronized(definitions) { definitions.clear() }

    fun get(id: String): CargoDefinition? = synchronized(definitions) { definitions[id] }

    fun all(): List<CargoDefinition> = synchronized(definitions) { definitions.values.toList() }

    fun size(): Int = synchronized(definitions) { definitions.size }
}

/**
 * 把 [CargoDefinition] 转成 CE [ConfigSection] (行为构造器读取的参数段):
 * 定义参数为底, CE 方块 behavior 段内联 key 覆盖 (保持旧方块写法兼容)。
 */
fun CargoDefinition.toConfigSection(overrides: ConfigSection? = null): ConfigSection {
    val map = LinkedHashMap<String, Any>(params)
    overrides?.let { o ->
        for (key in o.keySet()) {
            if (key == "type" || key == "cargo" || key == "cargo-type" || key == "category") continue
            o.get(key)?.let { map[key] = it }
        }
    }
    return ConfigSection.ofRoot(map)
}
