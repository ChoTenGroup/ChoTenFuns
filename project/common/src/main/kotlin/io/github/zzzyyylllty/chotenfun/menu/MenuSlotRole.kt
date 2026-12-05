package io.github.zzzyyylllty.chotenfun.menu

import io.github.zzzyyylllty.chotenfun.machine.SlotRole

/**
 * 菜单槽位角色 (一个字符 = 多个格子的共同语义)。
 *
 * 设计原则 (对齐 taboowiki `chest-menu` 的 `map()` + `set()` + `onClick()` 心智模型):
 * 布局字符串只描述"这个格子是哪一类", 具体物品与行为由 `items` / `actions` 补上。
 *
 * 两类角色:
 *  - **静态角色**: 由菜单文件 `items` 声明外观, 由 `actions` 声明点击行为。
 *  - **动态角色** ([MACHINE_SLOT] / [MACHINE_PROGRESS] 等): 物品由运行时代码构建
 *    (机器/物流状态), 菜单文件仍可覆盖其中的文本模板。
 */
enum class MenuSlotRole(val key: String) {
    /** 空槽位 (不填任何物品, 点击落空)。也用于"留白"。 */
    EMPTY("empty"),

    /** 装饰边框 (默认玻璃板)。 */
    BORDER("border"),

    /** 纯展示图标 (不可点击 / 不可放入)。 */
    DECORATION("decoration"),

    /** 下一页按钮。 */
    NEXT_PAGE("next-page"),

    /** 上一页按钮。 */
    PREV_PAGE("prev-page"),

    /** 页码指示器。 */
    PAGE_INFO("page-info"),

    /** 返回上一级菜单。 */
    BACK("back"),

    /** 关闭菜单。 */
    CLOSE("close"),

    /** 打开另外一个菜单 (动作参数 `menu: <id>`)。 */
    OPEN("open"),

    /** 玩家指令/控制台指令。 */
    COMMAND("command"),

    /** 分类入口 (图鉴主菜单: 本页第 n 个分类)。 */
    GUIDE_CATEGORY("guide-category"),

    /** 分类菜单里的物品入口 (本页第 n 件物品)。 */
    GUIDE_ITEM("guide-item"),

    /** 详情页里的单个物品图标 (动作参数 `item: <key>`)。 */
    GUIDE_ITEM_DISPLAY("guide-item-display"),

    /** 3x3 配方格 (第 n 格)。 */
    RECIPE_SLOT("recipe-slot"),

    /** 配方结果格。 */
    RECIPE_RESULT("recipe-result"),

    /** 配方类型图标。 */
    RECIPE_TYPE("recipe-type"),

    /** 箭头/分隔符。 */
    ARROW("arrow"),

    /** 无配方占位。 */
    RECIPE_MISSING("recipe-missing"),

    // ---------------------------------------------------------------- //
    // 机器菜单 (动态)
    // ---------------------------------------------------------------- //

    /** 机器容器槽 (放入/取出; 动作参数 `role: input|output|fuel|...`)。 */
    MACHINE_SLOT("machine-slot"),

    /** 进度图标。 */
    MACHINE_PROGRESS("machine-progress"),

    /** 能量条图标。 */
    MACHINE_ENERGY("machine-energy"),

    /** 状态图标。 */
    MACHINE_STATUS("machine-status"),

    /** 信息面板。 */
    MACHINE_INFO("machine-info"),

    /** 暂停/继续按钮。 */
    MACHINE_PAUSE("machine-pause"),

    /** 红石模式循环按钮。 */
    MACHINE_REDSTONE("machine-redstone"),

    /** 自动输出开关按钮。 */
    MACHINE_AUTO_OUTPUT("machine-auto-output"),

    // ---------------------------------------------------------------- //
    // 物流终端 (动态)
    // ---------------------------------------------------------------- //

    /** 终端物品格 (第 n 格)。 */
    CARGO_ITEM("cargo-item"),

    /** 终端信息按钮。 */
    CARGO_INFO("cargo-info");

    /** 是否为"由运行时代码构建物品"的动态角色。 */
    val dynamic: Boolean
        get() = this in DYNAMIC

    /** 是否可以被玩家放入/取出 (只有它需要走容器槽逻辑)。 */
    val interactive: Boolean
        get() = this == MACHINE_SLOT

    /** 该角色绑定的机器容器槽位角色 (非机器容器返回 [SlotRole.INPUT])。 */
    fun toMachineRole(): SlotRole? = if (this == MACHINE_SLOT) SlotRole.INPUT else null

    companion object {

        private val DYNAMIC: Set<MenuSlotRole> = setOf(
            MACHINE_SLOT, MACHINE_PROGRESS, MACHINE_ENERGY, MACHINE_STATUS, MACHINE_INFO,
            MACHINE_PAUSE, MACHINE_REDSTONE, MACHINE_AUTO_OUTPUT,
            CARGO_ITEM, CARGO_INFO,
        )

        /** 别名表 (大小写不敏感)。 */
        private val ALIASES: Map<String, MenuSlotRole> = HashMap<String, MenuSlotRole>().also { map ->
            for (role in values()) {
                map[role.key] = role
                map[role.name.lowercase()] = role
            }
            // 常见别名 (兼容 SlotRole 名字与直觉写法)
            map["none"] = EMPTY
            map["empty-slot"] = EMPTY
            map["blank"] = EMPTY
            map["frame"] = BORDER
            map["fill"] = BORDER
            map["glass"] = BORDER
            map["display"] = DECORATION
            map["icon"] = DECORATION
            map["locked"] = DECORATION
            map["next"] = NEXT_PAGE
            map["nextpage"] = NEXT_PAGE
            map["next_page"] = NEXT_PAGE
            map["previous"] = PREV_PAGE
            map["prev"] = PREV_PAGE
            map["prevpage"] = PREV_PAGE
            map["prev_page"] = PREV_PAGE
            map["page"] = PAGE_INFO
            map["pageinfo"] = PAGE_INFO
            map["page_info"] = PAGE_INFO
            map["return"] = BACK
            map["exit"] = CLOSE
            map["quit"] = CLOSE
            map["category"] = GUIDE_CATEGORY
            map["item"] = GUIDE_ITEM
            map["guide-category-icon"] = GUIDE_CATEGORY
            map["guide-item-icon"] = GUIDE_ITEM
            map["item-icon"] = GUIDE_ITEM_DISPLAY
            map["recipe"] = RECIPE_SLOT
            map["ingredient"] = RECIPE_SLOT
            map["result"] = RECIPE_RESULT
            map["recipe_type"] = RECIPE_TYPE
            map["recipe-type-icon"] = RECIPE_TYPE
            map["no-recipe"] = RECIPE_MISSING
            // 机器: 容器槽与图标槽
            map["input"] = MACHINE_SLOT
            map["output"] = MACHINE_SLOT
            map["fuel"] = MACHINE_SLOT
            map["catalyst"] = MACHINE_SLOT
            map["byproduct"] = MACHINE_SLOT
            map["container"] = MACHINE_SLOT
            map["energy-slot"] = MACHINE_SLOT
            map["upgrade"] = MACHINE_SLOT
            map["progress"] = MACHINE_PROGRESS
            map["energy"] = MACHINE_ENERGY
            map["status"] = MACHINE_STATUS
            map["info"] = MACHINE_INFO
            map["pause"] = MACHINE_PAUSE
            map["redstone"] = MACHINE_REDSTONE
            map["auto"] = MACHINE_AUTO_OUTPUT
            map["auto-output"] = MACHINE_AUTO_OUTPUT
            map["auto_output"] = MACHINE_AUTO_OUTPUT
            map["terminal-item"] = CARGO_ITEM
            map["cargo"] = CARGO_ITEM
        }

        /**
         * 解析角色名 (大小写不敏感)。
         *
         * @return 无法识别返回 null (调用方按 [DECORATION] 处理并告警)
         */
        fun parse(raw: String?): MenuSlotRole? {
            val normalized = raw?.trim()?.lowercase()?.replace('_', '-')
            if (normalized.isNullOrEmpty()) return null
            ALIASES[normalized]?.let { return it }
            // 再退一步: 还原下划线形态再查一次
            return ALIASES[normalized.replace('-', '_')]
        }

        /** 该角色是否是机器容器槽 (需要放进/取出物品)。 */
        fun machineContainer(role: MenuSlotRole): Boolean = role == MACHINE_SLOT
    }
}
