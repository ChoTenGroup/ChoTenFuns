package io.github.zzzyyylllty.chotenfun.machine

import io.github.zzzyyylllty.chotenfun.item.ItemTagMatcher

/**
 * 机器槽位角色。所有槽位都在机器定义里动态声明, 一个角色可以对应多个槽位。
 */
enum class SlotRole(val key: String) {
    /** 原料输入 */
    INPUT("input"),
    /** 成品输出 */
    OUTPUT("output"),
    /** 燃料槽 (燃烧类机器或可烧燃料发电的机器) */
    FUEL("fuel"),
    /** 电池/能量槽 (可装入能量物品为机器充电, 预留) */
    ENERGY("energy"),
    /** 升级槽 (速度/能效升级, 预留) */
    UPGRADE("upgrade"),
    /** 催化剂槽 (不消耗或低消耗的辅助物品) */
    CATALYST("catalyst"),
    /** 副产物槽 */
    BYPRODUCT("byproduct"),
    /** 容器槽 (大容量附加仓储, 不参与配方) */
    CONTAINER("container"),
    /** 展示槽 (纯装饰, 不可放入物品) */
    DISPLAY("display"),
    /** 锁定槽 (禁止玩家放入/取出) */
    LOCKED("locked");

    companion object {
        fun parse(value: String?): SlotRole? =
            value?.trim()?.lowercase()?.let { v -> entries.firstOrNull { it.key == v || it.name.equals(v, ignoreCase = true) } }
    }
}

/**
 * 单个槽位声明。
 *
 * @param index 在机器库存 (Bukkit Inventory) 中的绝对槽位号 (0 基)
 * @param role 槽位角色
 * @param filter 允许放入的物品描述 (chotenfuns:xxx / material:XXX / <provider>:<id>), 空列表 = 不限
 * @param canInput 是否允许 (玩家/漏斗等) 放入
 * @param canOutput 是否允许取出
 */
data class MachineSlot(
    val index: Int,
    val role: SlotRole,
    val filter: List<String> = emptyList(),
    val canInput: Boolean = true,
    val canOutput: Boolean = true,
) {
    /** 玩家是否可以把物品放进这个槽 (display/locked 恒否)。 */
    fun mayInsert(): Boolean = canInput && role != SlotRole.DISPLAY && role != SlotRole.LOCKED

    /** 玩家是否可以从这个槽取走物品。 */
    fun mayExtract(): Boolean = canOutput && role != SlotRole.DISPLAY && role != SlotRole.LOCKED

    /** 物品描述是否通过过滤 (无过滤则通过)。 */
    fun accepts(itemKey: String?): Boolean {
        if (filter.isEmpty()) return true
        if (itemKey.isNullOrBlank()) return true
        val normalized = normalizeKey(itemKey)
        return filter.any {
            val f = normalizeKey(it)
            // 标签过滤 (`#tag`) 需要真实物品比对; 纯字符串相等的快速路径先走
            if (f == normalized) true
            else if (f.startsWith("#")) ItemTagMatcher.matches(normalized, f)
            else false
        }
    }

    companion object {
        /**
         * key 规范化:
         *   minecraft:xxx -> material:xxx
         *   其余 (chotenfuns:xxx / material:xxx / <provider>:<id>) 小写原样保留。
         *   `#tag` (物品标签) 原样小写保留 —— 标签只在匹配时解析, 不做前缀改写。
         *
         * 注意: 只做字符串规范化, **不做** provider 可用性校验 —— 过滤表在插件
         * 加载早期解析, 那时 ItemBridge 可能还没挂钩; 若此处把未挂钩源的 key 判为
         * 非法, reload 顺序不同会导致同一份配置行为不一致。真正的可用性在构建时判定。
         */
        fun normalizeKey(key: String): String {
            val s = key.trim().lowercase()
            return when {
                s.startsWith("#") -> s
                s.startsWith("minecraft:") -> "material:${s.substringAfter(':')}"
                else -> s
            }
        }
    }
}

/**
 * 机器的动态槽位表: 角色到槽位集合的映射。
 * 由机器定义的 UI 布局字符或显式 slots 配置构建。
 */
class SlotMap private constructor(
    val slots: List<MachineSlot>,
    /** 布局字符 -> 槽位号 (UI 渲染用)。 */
    val charToSlot: Map<Char, Int>
) {
    private val byRole: Map<SlotRole, List<MachineSlot>> =
        slots.groupBy { it.role }

    fun byRole(role: SlotRole): List<MachineSlot> = byRole[role] ?: emptyList()

    fun firstSlot(role: SlotRole): MachineSlot? = byRole(role).firstOrNull()

    fun slotAt(index: Int): MachineSlot? = slots.firstOrNull { it.index == index }

    /** 是否为已知槽位 (未知槽位 = 边框装饰等非容器格)。 */
    fun isKnownSlot(index: Int): Boolean = slots.any { it.index == index }

    /** 输入槽位号列表。 */
    val inputIndexes: List<Int> get() = byRole(SlotRole.INPUT).map { it.index }
    val outputIndexes: List<Int> get() = byRole(SlotRole.OUTPUT).map { it.index }
    val byproductIndexes: List<Int> get() = byRole(SlotRole.BYPRODUCT).map { it.index }

    /** 玩家可交互 (放入或取出) 的槽位。 */
    val interactableSlots: List<MachineSlot> get() = slots.filter { it.mayInsert() || it.mayExtract() }

    companion object {
        /**
         * 从显式槽位声明构建。
         * @param slots 槽位列表 (index 重复时后者覆盖前者)
         * @param charToSlot 布局字符映射, 可为空
         */
        fun of(slots: List<MachineSlot>, charToSlot: Map<Char, Int> = emptyMap()): SlotMap {
            val deduped = slots.sortedBy { it.index }.distinctBy { it.index }
            return SlotMap(deduped, charToSlot)
        }

        /**
         * 从 UI 字符布局构建槽位表 (TabooLib map() 风格, 每行 9 格)。
         *
         * @param rows 布局行, 每行 ≤9 字符, 不足右侧补空
         * @param charRoles 字符 -> 角色映射 (如 I -> INPUT, O -> OUTPUT)
         * @param rowOffset 布局首行对应的库存行 (0 基)
         */
        fun fromLayout(
            rows: List<String>,
            charRoles: Map<Char, SlotRole>,
            charFilters: Map<Char, List<String>> = emptyMap(),
            rowOffset: Int = 0
        ): SlotMap {
            val slots = ArrayList<MachineSlot>()
            val charToSlot = HashMap<Char, Int>()
            rows.forEachIndexed { rowIdx, line ->
                line.take(9).forEachIndexed { colIdx, ch ->
                    val index = (rowOffset + rowIdx) * 9 + colIdx
                    // 图标和按钮字符也需要定位, 但不因此成为可存放物品的槽位。
                    charToSlot.putIfAbsent(ch, index)
                    val role = charRoles[ch]
                    if (role != null) {
                        slots += MachineSlot(
                            index = index,
                            role = role,
                            filter = charFilters[ch] ?: emptyList()
                        )
                    }
                }
            }
            return of(slots, charToSlot)
        }
    }
}
