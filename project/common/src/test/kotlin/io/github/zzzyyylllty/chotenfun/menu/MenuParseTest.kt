package io.github.zzzyyylllty.chotenfun.menu

import io.github.zzzyyylllty.chotenfun.machine.MemoryConfigurationSection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * 菜单配置解析测试 (纯离线, 不触碰 Bukkit / TabooLib 平台 API)。
 *
 * 覆盖:
 *  - 布局展开 (同字符多格、空格留白、row-offset)
 *  - 角色别名解析
 *  - 动作字符串/段/链式解析
 *  - 子菜单继承
 *  - **随插件发布的默认 `menus/` 资源** 能被正确解析 (防止改 yml 改坏)
 */
class MenuParseTest {

    // ------------------------------------------------------------------ //
    // 布局
    // ------------------------------------------------------------------ //

    @Test
    fun `layout expands chars to slots`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf(
                "layout" to listOf("#########", "#IIIII#OO#"),
                "chars" to mapOf("#" to "border", "I" to "machine-slot", "O" to "machine-slot"),
            )
        )
        val layout = MenuLayout.parse(section)

        assertEquals(2, layout.requiredRows())
        // 第一行 9 个边框 + 第二行的第 1 与第 7 个字符 (绝对槽位 9 与 15)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 15), layout.slotsOf('#'))
        // 第二行: 10..14 是 I (机器容器槽), 16..17 是 O
        assertEquals(listOf(10, 11, 12, 13, 14), layout.slotsOf('I'))
        assertEquals(listOf(16, 17), layout.slotsOf('O'))
    }

    @Test
    fun `spaces leave slots out`() {
        val layout = MenuLayout.parse(
            MemoryConfigurationSection.fromMap(
                mapOf(
                    "layout" to listOf("A A A A A"),
                    "chars" to mapOf("A" to "decoration"),
                )
            )
        )
        // 只有奇数位有内容
        assertEquals(listOf(0, 2, 4, 6, 8), layout.slotsOf('A'))
        assertNull(layout.charAt(1))
        assertEquals('A', layout.charAt(2))
    }

    @Test
    fun `row offset shifts the layout`() {
        val layout = MenuLayout.parse(
            MemoryConfigurationSection.fromMap(
                mapOf(
                    "layout" to listOf("CCC"),
                    "row-offset" to 2,
                    "chars" to mapOf("C" to "border"),
                )
            )
        )
        assertEquals(listOf(18, 19, 20), layout.slotsOf('C'))
    }

    @Test
    fun `numeric slots override layout chars`() {
        val layout = MenuLayout.parse(
            MemoryConfigurationSection.fromMap(
                mapOf(
                    "layout" to listOf("CCC"),
                    "chars" to mapOf("C" to "border"),
                    "slots" to mapOf(
                        "1" to mapOf("role" to "close", "item" to "close"),
                    ),
                )
            )
        )
        val slots = layout.resolveSlots()
        assertEquals(3, slots.size)
        val second = slots.first { it.index == 1 }
        assertEquals(MenuSlotRole.CLOSE, second.role)
        assertEquals("close", second.item)
    }

    @Test
    fun `inline slot section can override role and add action`() {
        val layout = MenuLayout.parse(
            MemoryConfigurationSection.fromMap(
                mapOf(
                    "layout" to listOf("XX"),
                    "slots" to mapOf(
                        "X" to mapOf(
                            "role" to "decoration",
                            "item" to "sword",
                            "name" to "<red>剑",
                            "item-model" to "chotenfuns:item/gui/sword",
                            "action" to "menu: shop_detail",
                        )
                    ),
                )
            )
        )
        val slot = layout.resolveSlots().first()
        assertEquals(MenuSlotRole.DECORATION, slot.role)
        assertEquals("sword", slot.item)
        assertEquals("<red>剑", slot.inlineName)
        assertEquals("chotenfuns:item/gui/sword", slot.inlineItemModel)
        assertEquals(MenuActionType.OPEN, slot.action?.type)
        assertEquals("shop_detail", slot.action?.menu)
    }

    // ------------------------------------------------------------------ //
    // 角色
    // ------------------------------------------------------------------ //

    @Test
    fun `role aliases resolve`() {
        assertEquals(MenuSlotRole.BORDER, MenuSlotRole.parse("border"))
        assertEquals(MenuSlotRole.BORDER, MenuSlotRole.parse("FRAME"))
        assertEquals(MenuSlotRole.BORDER, MenuSlotRole.parse("glass"))
        assertEquals(MenuSlotRole.PREV_PAGE, MenuSlotRole.parse("prev"))
        assertEquals(MenuSlotRole.NEXT_PAGE, MenuSlotRole.parse("next_page"))
        assertEquals(MenuSlotRole.CLOSE, MenuSlotRole.parse("exit"))
        assertEquals(MenuSlotRole.MACHINE_SLOT, MenuSlotRole.parse("input"))
        assertEquals(MenuSlotRole.MACHINE_PROGRESS, MenuSlotRole.parse("progress"))
        assertEquals(MenuSlotRole.GUIDE_ITEM, MenuSlotRole.parse("guide-item"))
        assertEquals(MenuSlotRole.CARGO_ITEM, MenuSlotRole.parse("terminal-item"))
        assertNull(MenuSlotRole.parse("definitely-not-a-role"))
    }

    @Test
    fun `dynamic roles are flagged`() {
        assertTrue(MenuSlotRole.MACHINE_PROGRESS.dynamic)
        assertTrue(MenuSlotRole.MACHINE_SLOT.dynamic)
        assertTrue(MenuSlotRole.CARGO_ITEM.dynamic)
        assertFalse(MenuSlotRole.BORDER.dynamic)
        assertFalse(MenuSlotRole.CLOSE.dynamic)
    }

    // ------------------------------------------------------------------ //
    // 动作
    // ------------------------------------------------------------------ //

    @Test
    fun `action lines parse`() {
        assertEquals(MenuActionType.CLOSE, MenuLayout.parseActionLine("close")?.type)
        assertEquals(MenuActionType.BACK, MenuLayout.parseActionLine("back")?.type)
        assertEquals(MenuActionType.NEXT_PAGE, MenuLayout.parseActionLine("next-page")?.type)
        assertEquals(MenuActionType.REFRESH, MenuLayout.parseActionLine("refresh")?.type)

        val open = MenuLayout.parseActionLine("menu: shop_main")
        assertEquals(MenuActionType.OPEN, open?.type)
        assertEquals("shop_main", open?.menu)

        val player = MenuLayout.parseActionLine("player-command: spawn")
        assertEquals(MenuActionType.PLAYER_COMMAND, player?.type)
        assertEquals(listOf("spawn"), player?.commands)

        val console = MenuLayout.parseActionLine("console-command: say hi")
        assertEquals(MenuActionType.CONSOLE_COMMAND, console?.type)
        assertEquals(listOf("say hi"), console?.commands)

        // 简写 command: = 玩家身份
        assertEquals(MenuActionType.PLAYER_COMMAND, MenuLayout.parseActionLine("command: spawn")?.type)

        val give = MenuLayout.parseActionLine("give: material:diamond 4")
        assertEquals(MenuActionType.GIVE, give?.type)
        assertEquals("material:diamond", give?.item)
        assertEquals(4, give?.amount)

        val message = MenuLayout.parseActionLine("message: <green>你好")
        assertEquals(MenuActionType.NONE, message?.type)
        assertEquals("<green>你好", message?.message)

        assertNull(MenuLayout.parseActionLine("totally unknown"))
    }

    @Test
    fun `action section parses typed fields`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf(
                "action" to mapOf(
                    "type" to "player-command",
                    "commands" to listOf("spawn", "hat"),
                    "message" to "<green>ok",
                    "sound" to "minecraft:ui.button.click",
                    "permission" to "chotenfuns.shop",
                )
            )
        )
        val action = MenuLayout.parseActionOf(section)
        assertNotNull(action)
        assertEquals(MenuActionType.PLAYER_COMMAND, action?.type)
        assertEquals(listOf("spawn", "hat"), action?.commands)
        assertEquals("<green>ok", action?.message)
        assertEquals("chotenfuns.shop", action?.permission)
    }

    @Test
    fun `multi line action becomes a chain`() {
        val action = MenuLayout.parseActionList(
            listOf("message: <green>已购买", "player-command: spawn", "close")
        )
        assertNotNull(action)
        assertEquals(MenuActionType.NONE, action?.type)
        assertEquals("<green>已购买", action?.message)
        // 指令链按顺序记录 (宿主逐条执行)
        assertEquals(listOf("player:spawn", "close:"), action?.commands)
    }

    // ------------------------------------------------------------------ //
    // 定义
    // ------------------------------------------------------------------ //

    @Test
    fun `definition rows follow layout when not declared`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf(
                "id" to "demo",
                "layout" to listOf("###", "###"),
                "chars" to mapOf("#" to "border"),
            )
        )
        val definition = MenuDefinition.parse("demo", section)
        assertEquals(2, definition.resolvedRows)
        assertEquals("demo", definition.id)
        assertEquals(6, definition.slots.size)
    }

    @Test
    fun `definition rows are clamped`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf("id" to "demo", "rows" to 99, "layout" to listOf("#"))
        )
        assertEquals(6, MenuDefinition.parse("demo", section).resolvedRows)
    }

    @Test
    fun `item template parses item model and craft engine style data`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf(
                "id" to "demo",
                "items" to mapOf(
                    "back" to mapOf(
                        "material" to "arrow",
                        "item-model" to "chotenfuns:item/gui/back",
                        "custom-model-data" to 1001,
                        "name" to "<#6fb3b0>返回",
                        "lore" to listOf("<#9a9aa2>点击返回"),
                    ),
                    "ce-style" to mapOf(
                        "material" to "paper",
                        "data" to mapOf(
                            "item_name" to "<green>纸",
                            "lore" to listOf("<gray>来自 CE 写法"),
                        ),
                    ),
                ),
            )
        )
        val definition = MenuDefinition.parse("demo", section)
        val back = definition.itemTemplate("back")
        assertEquals("chotenfuns:item/gui/back", back?.itemModel)
        assertEquals(1001, back?.customModelData)
        assertEquals(listOf("<#9a9aa2>点击返回"), back?.lore)

        val ce = definition.itemTemplate("ce-style")
        assertEquals("<green>纸", ce?.name)
        assertEquals(listOf("<gray>来自 CE 写法"), ce?.lore)
    }

    @Test
    fun `bar length and options are kept`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf(
                "id" to "machine_demo",
                "bar-length" to 30,
                "status" to mapOf(
                    "idle" to mapOf("status-name" to "待机中"),
                ),
            )
        )
        val definition = MenuDefinition.parse("machine_demo", section)
        assertEquals(30, definition.barLength)
        assertEquals("待机中", definition.optionString("status.idle.status-name"))
    }

    // ------------------------------------------------------------------ //
    // 子菜单
    // ------------------------------------------------------------------ //

    @Test
    fun `sub menus inherit parent items and get prefixed ids`() {
        val section = MemoryConfigurationSection.fromMap(
            mapOf(
                "id" to "shop",
                "items" to mapOf(
                    "border" to mapOf("material" to "black_stained_glass_pane", "name" to " "),
                    "close" to mapOf("material" to "barrier", "name" to "关闭"),
                ),
                "sub-menus" to mapOf(
                    "detail" to mapOf(
                        "title" to "详情",
                        "layout" to listOf("###"),
                        "chars" to mapOf("#" to "border"),
                    ),
                ),
            )
        )
        val parsed = MenuFileParser.parseFile(section, "test.yml")
        assertTrue(parsed.containsKey("shop"))
        assertTrue(parsed.containsKey("shop_detail"))
        val detail = parsed.getValue("shop_detail")
        // 继承父级 items
        assertNotNull(detail.itemTemplate("border"))
        assertNotNull(detail.itemTemplate("close"))
        assertEquals("shop_detail", detail.id)
    }

    // ------------------------------------------------------------------ //
    // 随插件发布的默认资源
    // ------------------------------------------------------------------ //

    /** 定位随插件发布的 `menus/` 目录 (Gradle 的工作目录是模块根)。 */
    private fun bundledMenusDir(): File {
        val candidates = listOf(
            File("src/main/resources/menus"),
            File("project/common/src/main/resources/menus"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("bundled menus/ folder not found; cwd=${File(".").absolutePath}")
    }

    @Test
    fun `bundled menu files parse into expected menus`() {
        val menusDir = bundledMenusDir()

        val loaded = LinkedHashMap<String, MenuDefinition>()
        menusDir.walkTopDown()
            .filter { it.isFile && it.extension == "yml" && !it.name.startsWith("_") }
            .forEach { file ->
                val relative = file.relativeTo(menusDir).path.replace('\\', '/')
                val defaultId = MenuDefinition.normalizeId(relative.removeSuffix(".yml"))
                MenuFileParser.parseFile(
                    MemoryConfigurationSection.fromFile(file),
                    relative,
                ) { defaultId }.forEach { (id, def) -> loaded[id] = def }
            }

        // 五个内置界面必须都在
        listOf(
            MenuDefaults.GUIDE_MAIN,
            MenuDefaults.GUIDE_CATEGORY,
            MenuDefaults.GUIDE_ITEM,
            MenuDefaults.MACHINE,
            MenuDefaults.CARGO_TERMINAL,
        ).forEach { id ->
            assertTrue(loaded.containsKey(id), "bundled menu '$id' missing; got ${loaded.keys}")
        }

        // 图鉴主菜单: 21 个分类格 + 翻页 + 关闭, 且铺满 54 格 (没有空洞)
        val main = loaded.getValue(MenuDefaults.GUIDE_MAIN)
        assertEquals(21, main.slotsOfRole(MenuSlotRole.GUIDE_CATEGORY).size)
        assertTrue(main.firstSlotOfRole(MenuSlotRole.PREV_PAGE) >= 0)
        assertTrue(main.firstSlotOfRole(MenuSlotRole.NEXT_PAGE) >= 0)
        assertTrue(main.firstSlotOfRole(MenuSlotRole.CLOSE) >= 0)
        assertEquals(6, main.resolvedRows)
        assertEquals(
            54, main.slots.size,
            "guide_main must cover all 54 slots (unused slots stay empty in-game): " +
                "missing=${(0..53).filter { i -> main.slots.none { it.index == i } }}",
        )

        // 分类菜单: 27 个物品格
        val category = loaded.getValue(MenuDefaults.GUIDE_CATEGORY)
        assertEquals(27, category.slotsOfRole(MenuSlotRole.GUIDE_ITEM).size)
        assertTrue(category.firstSlotOfRole(MenuSlotRole.BACK) >= 0)

        // 详情菜单: 9 个配方格 + 产物 + 箭头 + 类型
        val item = loaded.getValue(MenuDefaults.GUIDE_ITEM)
        assertEquals(9, item.slotsOfRole(MenuSlotRole.RECIPE_SLOT).size)
        assertTrue(item.firstSlotOfRole(MenuSlotRole.RECIPE_RESULT) >= 0)
        assertTrue(item.firstSlotOfRole(MenuSlotRole.ARROW) >= 0)
        assertTrue(item.firstSlotOfRole(MenuSlotRole.GUIDE_ITEM_DISPLAY) >= 0)

        // 机器菜单: 全部动态角色 + bar-length
        val machine = loaded.getValue(MenuDefaults.MACHINE)
        listOf(
            MenuSlotRole.MACHINE_INFO,
            MenuSlotRole.MACHINE_PROGRESS,
            MenuSlotRole.MACHINE_ENERGY,
            MenuSlotRole.MACHINE_STATUS,
            MenuSlotRole.MACHINE_PAUSE,
            MenuSlotRole.MACHINE_REDSTONE,
            MenuSlotRole.MACHINE_AUTO_OUTPUT,
        ).forEach { role ->
            assertTrue(machine.firstSlotOfRole(role) >= 0, "machine menu missing role $role")
        }
        assertEquals(20, machine.barLength)
        // 状态名覆盖表
        assertEquals("运行中", machine.optionString("status.running.status-name"))

        // 物流终端: 36 个物品格
        val cargo = loaded.getValue(MenuDefaults.CARGO_TERMINAL)
        assertEquals(36, cargo.slotsOfRole(MenuSlotRole.CARGO_ITEM).size)
    }

    @Test
    fun `bundled menus cover every slot`() {
        val menusDir = bundledMenusDir()
        menusDir.walkTopDown()
            .filter { it.isFile && it.extension == "yml" && !it.name.startsWith("_") }
            .forEach { file ->
                val relative = file.relativeTo(menusDir).path.replace('\\', '/')
                val defaultId = MenuDefinition.normalizeId(relative.removeSuffix(".yml"))
                val parsed = MenuFileParser.parseFile(MemoryConfigurationSection.fromFile(file), relative) { defaultId }
                parsed.values.forEach { definition ->
                    // 空槽会让玩家看到"没画满"的界面; 布局应显式铺满整页
                    val covered = definition.slots.map { it.index }.toSet()
                    val missing = (0 until definition.resolvedRows * 9).filter { it !in covered }
                    assertTrue(
                        missing.isEmpty(),
                        "${definition.id} (${definition.source}) leaves slots $missing empty - " +
                            "fill them with border/empty chars in the layout",
                    )
                }
            }
    }

    @Test
    fun `bundled menus have no out of range slots`() {
        val menusDir = bundledMenusDir()
        menusDir.walkTopDown()
            .filter { it.isFile && it.extension == "yml" && !it.name.startsWith("_") }
            .forEach { file ->
                val relative = file.relativeTo(menusDir).path.replace('\\', '/')
                val defaultId = MenuDefinition.normalizeId(relative.removeSuffix(".yml"))
                val parsed = MenuFileParser.parseFile(MemoryConfigurationSection.fromFile(file), relative) { defaultId }
                parsed.values.forEach { definition ->
                    val max = definition.resolvedRows * 9 - 1
                    definition.slots.forEach { slot ->
                        assertTrue(
                            slot.index in 0..max,
                            "${definition.id} (${definition.source}): slot ${slot.index} out of range 0..$max",
                        )
                    }
                }
            }
    }
}
