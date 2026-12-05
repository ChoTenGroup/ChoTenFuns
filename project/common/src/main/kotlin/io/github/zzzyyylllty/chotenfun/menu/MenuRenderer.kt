package io.github.zzzyyylllty.chotenfun.menu

import io.github.zzzyyylllty.chotenfun.item.ItemManager
import io.github.zzzyyylllty.chotenfun.logger.warningS
import io.github.zzzyyylllty.chotenfun.util.minimessage.legacyToMiniMessage
import io.github.zzzyyylllty.chotenfun.util.mmLegacySectionUtil
import io.github.zzzyyylllty.chotenfun.util.mmUtil
import io.github.zzzyyylllty.chotenfun.util.toComponent
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import taboolib.common.platform.function.submit

/**
 * 菜单的通用绘制与动作执行。
 *
 * 把"菜单文件怎么描述"与"菜单怎么画/怎么响应点击"分开:
 *  - [MenuItemFactory] 负责把声明变成 [ItemStack];
 *  - [MenuRenderer] 负责把整页画进 [org.bukkit.inventory.Inventory], 并把点击翻译成动作;
 *  - 宿主代码 (`GuideMenus` / `MachineMenus` / `CargoTerminalMenu`) 只提供
 *    "动态角色的数据源" 与 "控件回调"。
 *
 * ## 为什么静态图标与动态图标分开
 * 静态图标 (边框/按钮/装饰) 完全来自菜单文件, 一页画一次即可;
 * 动态图标 (机器进度/物品列表) 需要每次刷新重算, 由宿主回调注入。
 * 因此 [paint] 先画静态层, 再调用 [onDynamic] 覆盖动态层。
 */
object MenuRenderer {

    /** 绘制时需要知道的页码信息 (标题与翻页图标都用得上)。 */
    data class PageState(val page: Int, val maxPage: Int) {
        /** 1 基页码 (展示用)。 */
        val displayPage: Int get() = page + 1

        /** 1 基最大页。 */
        val displayMax: Int get() = maxPage + 1

        val hasPrev: Boolean get() = page > 0
        val hasNext: Boolean get() = page < maxPage
    }

    // ------------------------------------------------------------------ //
    // 标题
    // ------------------------------------------------------------------ //

    /**
     * 解析菜单标题: 应用占位符并转成 legacy 字符串 (Chest 菜单标题是 String)。
     */
    fun title(
        definition: MenuDefinition,
        placeholders: Map<String, String> = emptyMap(),
    ): String {
        val merged = LinkedHashMap<String, String>().apply {
            put("menu", definition.id)
            putAll(placeholders)
        }
        return MenuItemFactory.applyPlaceholders(definition.title, merged)
            .legacyTitle()
    }

    // ------------------------------------------------------------------ //
    // 绘制
    // ------------------------------------------------------------------ //

    /**
     * 把菜单的**静态层**画进库存。
     *
     * 只画有静态图标的格子 (边框/装饰/按钮), 以及空槽位 (显式清空)。
     * 动态角色由 [onDynamic] 负责。
     *
     * @param page 页码信息 (翻页按钮/页码指示器用)
     * @param placeholders 文本占位符
     * @param onDynamic 动态角色回调: `(slot, definition, placeholders) -> ItemStack?`,
     *   返回 null 表示该格由宿主自己处理 (或留空)
     */
    fun paint(
        player: Player,
        inventory: org.bukkit.inventory.Inventory,
        definition: MenuDefinition,
        page: PageState? = null,
        placeholders: Map<String, String> = emptyMap(),
        onDynamic: ((MenuSlot) -> ItemStack?)? = null,
    ) {
        val merged = LinkedHashMap<String, String>().apply {
            put("menu", definition.id)
            put("player", player.name)
            page?.let {
                put("page", it.displayPage.toString())
                put("max", it.displayMax.toString())
                put("has-prev", it.hasPrev.toString())
                put("has-next", it.hasNext.toString())
            }
            putAll(placeholders)
        }

        for (slot in definition.slots) {
            if (slot.index < 0 || slot.index >= inventory.size) continue

            // 1) 空槽位: 显式清空
            if (slot.role == MenuSlotRole.EMPTY) {
                inventory.setItem(slot.index, null)
                continue
            }

            // 2) 动态角色: 交给宿主
            if (slot.role.dynamic) {
                val item = onDynamic?.invoke(slot)
                if (item != null) inventory.setItem(slot.index, item)
                continue
            }

            // 3) 翻页按钮的可用状态
            if (page != null) {
                when (slot.role) {
                    MenuSlotRole.PREV_PAGE -> {
                        inventory.setItem(slot.index, pageButton(definition, slot, page.hasPrev, merged, prev = true))
                        continue
                    }
                    MenuSlotRole.NEXT_PAGE -> {
                        inventory.setItem(slot.index, pageButton(definition, slot, page.hasNext, merged, prev = false))
                        continue
                    }
                    else -> Unit
                }
            }

            // 4) 静态图标
            val item = staticIcon(definition, slot, merged)
            if (item != null) inventory.setItem(slot.index, item)
        }
    }

    /** 静态图标 (模板 -> 内联覆盖 -> 兜底材质)。 */
    fun staticIcon(
        definition: MenuDefinition,
        slot: MenuSlot,
        placeholders: Map<String, String> = emptyMap(),
    ): ItemStack? {
        val template = definition.itemTemplate(slot.item)
        // 没有任何声明: 按角色给一个"安全默认" (边框给玻璃板, 其余空)
        val base = template ?: defaultTemplateOf(slot)
        if (base == null) return null
        val merged = if (slot.hasStaticIcon) base.overlay(
            name = slot.inlineName,
            lore = slot.inlineLore,
            itemModel = slot.inlineItemModel,
            customModelData = slot.inlineCustomModelData,
            amount = slot.inlineAmount,
        ) else base
        return MenuItemFactory.build(
            template = merged,
            placeholders = placeholders,
            fallbackMaterial = CommonItems.fallbackMaterial(slot.item ?: ""),
        )
    }

    /** 没声明模板时按角色给一个合理默认 (保证菜单"空着也不丑")。 */
    private fun defaultTemplateOf(slot: MenuSlot): MenuItemTemplate? = when (slot.role) {
        MenuSlotRole.BORDER -> CommonItems.border
        MenuSlotRole.PREV_PAGE -> CommonItems.prevPage
        MenuSlotRole.NEXT_PAGE -> CommonItems.nextPage
        MenuSlotRole.PAGE_INFO -> CommonItems.pageInfo
        MenuSlotRole.BACK -> CommonItems.back
        MenuSlotRole.CLOSE -> CommonItems.close
        MenuSlotRole.ARROW -> MenuItemTemplate(id = "arrow", material = "SPECTRAL_ARROW", name = "<#6fb3b0>➜")
        MenuSlotRole.RECIPE_MISSING ->
            MenuItemTemplate(id = "recipe-missing", material = "BARRIER", name = "<#c4797a>暂无配方")
        else -> null
    }

    /** 翻页按钮 (可用/不可用两套外观, 都可在菜单文件里覆盖)。 */
    private fun pageButton(
        definition: MenuDefinition,
        slot: MenuSlot,
        enabled: Boolean,
        placeholders: Map<String, String>,
        prev: Boolean,
    ): ItemStack {
        val baseName = if (prev) "prev-page" else "next-page"
        val stateSuffix = if (enabled) "on" else "off"

        // 顺序: `<模板>-on/off` -> 模板本身 -> `<角色>-on/off` -> 角色 -> 内置兜底
        val candidates = listOfNotNull(
            slot.item?.let { definition.itemTemplate("$it-$stateSuffix") },
            definition.itemTemplate(slot.item),
            definition.itemTemplate("$baseName-$stateSuffix"),
            definition.itemTemplate(baseName),
        )
        val base: MenuItemTemplate = candidates.firstOrNull()
            ?: if (prev) CommonItems.prevPage else CommonItems.nextPage

        val template = if (enabled) {
            base
        } else {
            // 不可用: 名字去色 + 灰色提示 (配置里给了 `-off` 模板时不会被走到)
            base.overlay(
                name = base.name.takeIf { it.isNotBlank() }?.let { "<#6d6d76>" + stripTags(it) },
                lore = disabledLore(),
            )
        }

        return MenuItemFactory.build(
            template = template,
            placeholders = placeholders,
            fallbackMaterial = if (prev) org.bukkit.Material.ARROW else org.bukkit.Material.SPECTRAL_ARROW,
        )
    }

    private fun disabledLore(): List<String> = listOf("<#6d6d76>没有更多页面了")

    /** 去掉 MiniMessage 标签 (标题字符串用)。 */
    fun stripTags(text: String): String = text.replace(Regex("<[^>]+>"), "")

    /** MiniMessage -> legacy section 字符串 (Chest 菜单标题为 String)。 */
    fun String.legacyTitle(): String {
        val component = mmUtil.deserialize(this.legacyToMiniMessage())
        return mmLegacySectionUtil.serialize(component)
    }

    // ------------------------------------------------------------------ //
    // 动作
    // ------------------------------------------------------------------ //

    /**
     * 执行一个菜单动作。
     *
     * @param action 动作声明
     * @param player 点击者
     * @param handlers 宿主回调 (翻页/返回/打开菜单/刷新), 未提供时对应动作被忽略
     * @return true 表示已被消费 (调用方无需再处理)
     */
    fun run(
        action: MenuAction?,
        player: Player,
        handlers: ActionHandlers = ActionHandlers.NONE,
    ): Boolean {
        if (action == null) return false

        // 权限: 不满足时只提示, 不执行
        val permission = action.permission
        if (!permission.isNullOrBlank() && !player.hasPermission(permission)) {
            player.sendMessage(io.github.zzzyyylllty.chotenfun.util.mmUtil.deserialize("<#c4797a>你没有权限: <#9a9aa2>$permission"))
            return true
        }

        playSound(player, action.sound)
        action.message?.takeIf { it.isNotBlank() }?.let { raw ->
            player.sendMessage(MenuItemFactory.applyPlaceholders(raw, emptyMap()).legacyMiniToComponent())
        }

        return when (action.type) {
            MenuActionType.NONE -> action.message != null || action.sound != null
            MenuActionType.CLOSE -> {
                player.closeInventory()
                true
            }
            MenuActionType.NEXT_PAGE -> {
                handlers.nextPage?.invoke(player) ?: false
            }
            MenuActionType.PREV_PAGE -> {
                handlers.prevPage?.invoke(player) ?: false
            }
            MenuActionType.BACK -> {
                handlers.back?.invoke(player) ?: false
            }
            MenuActionType.REFRESH -> {
                handlers.refresh?.invoke(player) ?: false
            }
            MenuActionType.OPEN -> {
                val target = action.menu ?: return false
                handlers.open?.invoke(player, target, action.page) ?: false
            }
            MenuActionType.PLAYER_COMMAND -> {
                for (line in action.commands) {
                    val cmd = line.trim().removePrefix("/")
                    if (cmd.isEmpty()) continue
                    runCatching { player.performCommand(cmd) }
                        .onFailure { warningS("Menu command '$cmd' failed for ${player.name}: ${it.message}") }
                }
                handlers.afterCommand?.invoke(player)
                true
            }
            MenuActionType.CONSOLE_COMMAND -> {
                for (line in action.commands) {
                    val cmd = line.trim().removePrefix("/")
                    if (cmd.isEmpty()) continue
                    runCatching { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd) }
                        .onFailure { warningS("Menu console command '$cmd' failed: ${it.message}") }
                }
                handlers.afterCommand?.invoke(player)
                true
            }
            MenuActionType.GIVE -> {
                val key = action.item ?: return false
                val stack = ItemManager.buildItem(key, player)
                if (stack == null) {
                    warningS("Menu action give: unknown item '$key'")
                    return true
                }
                stack.amount = action.amount.coerceIn(1, stack.maxStackSize.coerceAtLeast(1))
                val leftover = player.inventory.addItem(stack)
                leftover.values.forEach { player.world.dropItemNaturally(player.location, it) }
                true
            }
            MenuActionType.HOST -> false
        }
    }

    /** 解析点击音效并播放; 已在主线程时直接调用, 否则提交到主线程。 */
    fun playSound(player: Player, raw: String?) {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val parts = value.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val key = parts.getOrNull(0) ?: return
        val volume = parts.getOrNull(1)?.toFloatOrNull() ?: 1.0F
        val pitch = parts.getOrNull(2)?.toFloatOrNull() ?: 1.0F
        val play = {
            runCatching {
                player.playSound(Sound.sound(Key.key(key.replace('|', ':')), Sound.Source.MASTER, volume, pitch))
            }
        }
        if (Bukkit.isPrimaryThread()) play() else submit { play() }
    }

    /** 宿主动作回调集合 (缺省 = 该动作不支持)。 */
    data class ActionHandlers(
        val open: ((Player, String, Int) -> Boolean)? = null,
        val back: ((Player) -> Boolean)? = null,
        val nextPage: ((Player) -> Boolean)? = null,
        val prevPage: ((Player) -> Boolean)? = null,
        val refresh: ((Player) -> Boolean)? = null,
        val afterCommand: ((Player) -> Unit)? = null,
    ) {
        companion object {
            val NONE = ActionHandlers()
        }
    }

    /** legacy/MiniMessage 混合文本 -> Component (消息提示用)。 */
    fun String.legacyMiniToComponent() = toComponent()
}
