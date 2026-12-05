package io.github.zzzyyylllty.chotenfun.menu

import io.github.zzzyyylllty.chotenfun.item.CategoryManager
import io.github.zzzyyylllty.chotenfun.item.ChoTenCategory
import io.github.zzzyyylllty.chotenfun.item.ChoTenItem
import io.github.zzzyyylllty.chotenfun.item.ItemManager
import io.github.zzzyyylllty.chotenfun.logger.warningS
import io.github.zzzyyylllty.chotenfun.recipe.RecipeManager
import io.github.zzzyyylllty.chotenfun.recipe.RecipeTypeIcon
import io.github.zzzyyylllty.chotenfun.util.minimessage.legacyToMiniMessage
import io.github.zzzyyylllty.chotenfun.util.mmUtil
import io.github.zzzyyylllty.chotenfun.util.toComponent
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import taboolib.module.ui.openMenu
import taboolib.module.ui.type.Chest

/**
 * ChoTenFuns 物品图鉴菜单 (完全由 menu 文件驱动, 见 plugins/ChoTenFuns/menus/)。
 *
 * ## 配置在哪
 *  - 主菜单:      菜单 id `guide_main`   (默认文件 `menus/guide/main.yml`)
 *  - 分类菜单:    菜单 id `guide_category`
 *  - 物品详情:    菜单 id `guide_item`
 *
 * 三个界面共用的图标 (`border` / `prev-page` / `next-page` / `page-info` /
 * `back` / `close`) 在 `menus/guide/common.yml` 里声明, 由三个菜单各自的
 * `items` 段继承 (子菜单会自动继承父菜单的 `items`)。`/ctf reload` 重读。
 *
 * ## 角色 -> 代码行为
 * 菜单文件只描述"哪个格子是什么", 动态内容由本类填充:
 *
 * | 角色 | 内容 | 点击 |
 * | --- | --- | --- |
 * | `guide-category` | 本页第 n 个分类图标 | 打开该分类 (`guide_category`) |
 * | `guide-item` | 本页第 n 件物品 | 打开物品详情 (`guide_item`) |
 * | `guide-item-display` | 当前物品图标 | - |
 * | `recipe-type` / `recipe-slot` / `recipe-result` / `arrow` | 配方展示 | - |
 * | `prev-page` / `next-page` / `page-info` | 手写翻页 | 翻页 |
 * | `back` / `close` | 返回/关闭 | 宿主动作 |
 *
 * 不使用 `PageableChest` (其虚拟化在若干版本上关闭回调行为不一致), 全部手写翻页,
 * 与 taboowiki 建议的"手写翻页"一致。
 */

object GuideMenus {

    // ------------------------------------------------------------------ //
    // 入口
    // ------------------------------------------------------------------ //

    /** 兼容旧调用 (图鉴主入口)。 */
    fun open(player: Player) = openMainMenu(player, 0)

    /** 打开图鉴主菜单。 */
    fun openMainMenu(player: Player, page: Int = 0) {
        val definition = resolve(MenuDefaults.GUIDE_MAIN)
        if (definition == null) {
            fail(player, MenuDefaults.GUIDE_MAIN)
            return
        }
        val categories = CategoryManager.all
        val contentSlots = definition.slotsOfRole(MenuSlotRole.GUIDE_CATEGORY)
        val pageSize = contentSlots.size.coerceAtLeast(1)
        val maxPage = MenuContentIndex.pageCount(categories.size, pageSize)
        val safePage = page.coerceIn(0, maxPage - 1)
        val state = MenuRenderer.PageState(safePage, maxPage - 1)

        val visible = categories.drop(safePage * pageSize).take(pageSize)

        // 分类图标可以显式指定槽位 (ChoTenCategory.slot 落在内容区时优先),
        // 其余按顺序铺满剩余内容格。映射表在这里算一次, 渲染与点击共用同一份,
        // 避免两次调用之间内容变化导致"点到的不是看到的"。
        val fixedSlotSet = HashSet<Int>()
        val slotToCategory = LinkedHashMap<Int, ChoTenCategory>()
        visible.filter { it.slot in contentSlots }.forEach { category ->
            slotToCategory[category.slot] = category
            fixedSlotSet.add(category.slot)
        }
        val autoSlots = contentSlots.filter { it !in fixedSlotSet }
        visible.filter { it.slot !in contentSlots }
            .forEachIndexed { idx, category -> autoSlots.getOrNull(idx)?.let { slotToCategory[it] = category } }

        val title = MenuRenderer.title(definition, mapOf("category" to "", "count" to categories.size.toString()))

        player.openMenu<Chest>(title) {
            rows(definition.resolvedRows)
            onBuild { _, inv ->
                MenuRenderer.paint(
                    player = player,
                    inventory = inv,
                    definition = definition,
                    page = state,
                    placeholders = mapOf("count" to categories.size.toString()),
                    onDynamic = null,
                )
                slotToCategory.forEach { (slot, category) ->
                    if (slot !in 0 until inv.size) return@forEach
                    inv.setItem(slot, categoryIcon(definition, category, CategoryManager.itemsIn(category.id).size, state))
                }
            }
            onClick(lock = true) { event ->
                val slot = event.rawSlot
                val category = slotToCategory[slot]
                if (category != null) {
                    openCategoryMenu(player, category.id, 0)
                    return@onClick
                }
                handleStaticClick(player, definition, slot, state) {
                    openMainMenu(player, it)
                }
            }
        }
    }

    /** 打开某分类的物品列表。 */
    fun openCategoryMenu(player: Player, categoryId: String, page: Int = 0) {
        val definition = resolve(MenuDefaults.GUIDE_CATEGORY)
        if (definition == null) {
            fail(player, MenuDefaults.GUIDE_CATEGORY)
            return
        }
        val items = CategoryManager.itemsIn(categoryId)
        val category = CategoryManager.get(categoryId)
        val categoryName = category?.name?.ifBlank { categoryId } ?: categoryId
        val contentSlots = definition.slotsOfRole(MenuSlotRole.GUIDE_ITEM)
        val pageSize = contentSlots.size.coerceAtLeast(1)
        val maxPage = MenuContentIndex.pageCount(items.size, pageSize)
        val safePage = page.coerceIn(0, maxPage - 1)
        val state = MenuRenderer.PageState(safePage, maxPage - 1)

        val pageItems = MenuContentIndex.slice(items, safePage, pageSize)
        val slotToItem = LinkedHashMap<Int, ChoTenItem>()
        pageItems.forEachIndexed { idx, item -> contentSlots.getOrNull(idx)?.let { slotToItem[it] = item } }

        val title = MenuRenderer.title(
            definition,
            mapOf(
                "category" to MenuRenderer.stripTags(categoryName),
                "count" to items.size.toString(),
                "page" to state.displayPage.toString(),
                "max" to state.displayMax.toString(),
            )
        )

        player.openMenu<Chest>(title) {
            rows(definition.resolvedRows)
            onBuild { _, inv ->
                MenuRenderer.paint(
                    player = player,
                    inventory = inv,
                    definition = definition,
                    page = state,
                    placeholders = mapOf(
                        "category" to MenuRenderer.stripTags(categoryName),
                        "count" to items.size.toString(),
                    ),
                )
                slotToItem.forEach { (slot, item) ->
                    if (slot !in 0 until inv.size) return@forEach
                    inv.setItem(slot, itemIcon(definition, item, state, categoryName))
                }
            }
            onClick(lock = true) { event ->
                val slot = event.rawSlot
                val item = slotToItem[slot]
                if (item != null) {
                    openItemMenu(player, item.id)
                    return@onClick
                }
                handleStaticClick(player, definition, slot, state) { openCategoryMenu(player, categoryId, it) }
            }
        }
    }

    /** 打开物品详情 (配方展示)。 */
    fun openItemMenu(player: Player, itemId: String) {
        val item = ItemManager.get(itemId) ?: return
        val definition = resolve(MenuDefaults.GUIDE_ITEM)
        if (definition == null) {
            fail(player, MenuDefaults.GUIDE_ITEM)
            return
        }
        // 按 fullId 与 path 两路取配方后去重 (data class, distinct 按值去重)
        val recipes = (RecipeManager.getRecipes(item.fullId) + RecipeManager.getRecipes(item.path))
            .distinct()
        val category = CategoryManager.resolve(item.fullId)
        val itemName = MenuRenderer.stripTags(item.name.ifBlank { item.path })

        val state = MenuRenderer.PageState(0, 0)
        val placeholders = mapOf(
            "item" to itemName,
            "category" to MenuRenderer.stripTags(category.name.ifBlank { category.id }),
        )
        val title = MenuRenderer.title(definition, placeholders)

        // 配方格与结果格的槽位全部来自菜单文件, 代码只按顺序填内容
        val recipeSlots = definition.slotsOfRole(MenuSlotRole.RECIPE_SLOT)
        val displaySlot = definition.firstSlotOfRole(MenuSlotRole.GUIDE_ITEM_DISPLAY)
        val typeSlot = definition.firstSlotOfRole(MenuSlotRole.RECIPE_TYPE)
        val arrowSlot = definition.firstSlotOfRole(MenuSlotRole.ARROW)
        val resultSlot = definition.firstSlotOfRole(MenuSlotRole.RECIPE_RESULT)
        val missingSlots = definition.slotsOfRole(MenuSlotRole.RECIPE_MISSING)

        player.openMenu<Chest>(title) {
            rows(definition.resolvedRows)
            onBuild { _, inv ->
                MenuRenderer.paint(
                    player = player,
                    inventory = inv,
                    definition = definition,
                    page = state,
                    placeholders = placeholders,
                )
                val recipe = recipes.firstOrNull()
                val slots = inv.size
                if (displaySlot in 0 until slots) {
                    inv.setItem(displaySlot, iconOfSlot(definition, displaySlot, item))
                }
                if (recipe != null) {
                    val type = RecipeManager.getRecipeType(recipe.type)
                    if (typeSlot in 0 until slots) {
                        inv.setItem(typeSlot, decorateRecipeType(definition, type, placeholders))
                    }
                    if (arrowSlot in 0 until slots) {
                        inv.setItem(arrowSlot, decorateArrow(definition, placeholders))
                    }
                    recipeSlots.forEachIndexed { idx, slot ->
                        if (slot !in 0 until slots) return@forEachIndexed
                        val ingredient = recipe.ingredients.getOrNull(idx).orEmpty()
                        inv.setItem(slot, decorateIngredient(definition, ingredient, placeholders))
                    }
                    if (resultSlot in 0 until slots) {
                        inv.setItem(resultSlot, iconOfSlot(definition, resultSlot, item))
                    }
                } else {
                    val missing = missingIcon(definition, placeholders)
                    for (slot in recipeSlots + resultSlot + missingSlots) {
                        if (slot in 0 until slots) inv.setItem(slot, missing.clone())
                    }
                    if (arrowSlot in 0 until slots) {
                        inv.setItem(arrowSlot, decorateArrow(definition, placeholders))
                    }
                }
            }
            onClick(lock = true) { event ->
                handleStaticClick(player, definition, event.rawSlot, state) { openCategoryMenu(player, category.id, it) }
            }
        }
    }

    // ------------------------------------------------------------------ //
    // 内部: 定义解析
    // ------------------------------------------------------------------ //

    /**
     * 解析一个图鉴菜单: 优先用注册表里的定义, 缺失时用同 id 的兜底。
     *
     * 同时完成一次"父菜单 items 继承": `guide_category` / `guide_item` 若自身没有
     * 声明 `border` 等通用图标, 会回退到 `guide_main` 的同名模板, 这样服主只改
     * `menus/guide/main.yml` 就能统一改整套图鉴的外观。
     */
    private fun resolve(id: String): MenuDefinition? {
        val own = MenuRegistry.getOrFallback(id) ?: return null
        val parent = MenuRegistry.getOrFallback(MenuDefaults.GUIDE_MAIN)
        if (parent == null || parent.id == own.id) return own
        if (own.items.keys.containsAll(parent.items.keys)) return own
        val merged = LinkedHashMap(own.items)
        parent.items.forEach { (key, value) -> merged.putIfAbsent(key, value) }
        return own.copy(items = merged)
    }

    private fun fail(player: Player, id: String) {
        warningS("Guide menu '$id' is not loaded - check the 'menus/' folder")
        player.sendMessage(
            mmUtil.deserialize("<#c4797a>菜单 <#9a9aa2>$id<#c4797a> 未加载, 请检查 <#9a9aa2>plugins/ChoTenFuns/menus/")
        )
    }

    // ------------------------------------------------------------------ //
    // 内部: 图标构建
    // ------------------------------------------------------------------ //

    /** 分类图标 (名称/描述取分类定义, 图标材质可在 `items.category` 里改)。 */
    private fun categoryIcon(
        definition: MenuDefinition,
        category: ChoTenCategory,
        count: Int,
        page: MenuRenderer.PageState,
    ): ItemStack {
        val template = definition.itemTemplate("category")
        val placeholders = mapOf(
            "category" to MenuRenderer.stripTags(category.name.ifBlank { category.id }),
            "id" to category.id,
            "count" to count.toString(),
            "page" to page.displayPage.toString(),
            "max" to page.displayMax.toString(),
        )
        // 分类自带图标材质/CMD 时优先, 否则用菜单模板的材质
        val material = category.material.takeIf { Material.matchMaterial(it) != null }
            ?.let { Material.matchMaterial(it)!! }
            ?: MenuItemFactory.materialOf(template, Material.CHEST)

        val lore = ArrayList<String>()
        lore.addAll(category.description)
        if (lore.isEmpty()) lore.add("<#9a9aa2>共 <#6fb3b0>%count%<#9a9aa2> 件物品")
        lore.add("<#6d6d76>点击打开分类")

        val effective = MenuItemTemplate(
            id = "category",
            material = material.name,
            name = category.name.ifBlank { template?.name ?: "<#e4e4e8>${category.id}" },
            lore = lore,
            itemModel = category.itemModel ?: template?.itemModel,
            customModelData = category.customModelData ?: template?.customModelData,
        )
        return MenuItemFactory.build(effective, placeholders)
    }

    /** 物品列表里的一件物品 (真实物品图标 + 可配置的尾部提示)。 */
    private fun itemIcon(
        definition: MenuDefinition,
        item: ChoTenItem,
        page: MenuRenderer.PageState,
        categoryName: String,
    ): ItemStack {
        val stack = ItemManager.buildItem(item)
        val template = definition.itemTemplate("item")
        val placeholders = mapOf(
            "item" to MenuRenderer.stripTags(item.name.ifBlank { item.path }),
            "id" to item.path,
            "category" to MenuRenderer.stripTags(categoryName),
            "page" to page.displayPage.toString(),
            "max" to page.displayMax.toString(),
        )
        // 菜单文件的可配置提示 (name 覆盖物品名, lore 追加到真实 lore 之后)
        return appendHint(stack, template, placeholders, defaultHint = "<#6d6d76>左键查看配方")
    }

    /** 详情页里的物品图标 (真实物品 + 提示)。 */
    private fun iconOfSlot(definition: MenuDefinition, slot: Int, item: ChoTenItem): ItemStack {
        val stack = ItemManager.buildItem(item)
        val decl = definition.slots.firstOrNull { it.index == slot }
        val template = definition.itemTemplate(decl?.item) ?: definition.itemTemplate("item-display")
        return appendHint(stack, template, mapOf("item" to MenuRenderer.stripTags(item.name.ifBlank { item.path })), defaultHint = null)
    }

    /**
     * 把菜单模板的 `name`/`lore` 叠加到真实物品上。
     *
     * 与"整套替换"不同: 真实物品的 lore 保留, 模板 lore 追加在后面 ——
     * 图鉴里最不该发生的事就是自定义物品的描述被菜单吞掉。
     * 模板 `name` 为空时保留物品原名。
     */
    private fun appendHint(
        stack: ItemStack,
        template: MenuItemTemplate?,
        placeholders: Map<String, String>,
        defaultHint: String?,
    ): ItemStack {
        val meta = stack.itemMeta ?: return stack
        if (template != null) {
            if (template.name.isNotBlank()) {
                meta.displayName(MenuItemFactory.noItalic(MenuItemFactory.render(template.name, placeholders)))
            }
            if (template.lore.isNotEmpty()) {
                val lore = ArrayList(meta.lore() ?: emptyList())
                template.lore.forEach { line ->
                    lore.add(MenuItemFactory.noItalic(MenuItemFactory.render(line, placeholders)))
                }
                meta.lore(lore)
            }
            template.customModelData?.let { runCatching { meta.setCustomModelData(it) } }
            template.itemModel?.takeIf { it.isNotBlank() }?.let {
                MenuItemFactory.applyItemModel(meta, it, template.id)
            }
        } else if (defaultHint != null) {
            val lore = ArrayList(meta.lore() ?: emptyList())
            lore.add(MenuItemFactory.noItalic(defaultHint.legacyToComponent()))
            meta.lore(lore)
        }
        stack.itemMeta = meta
        return stack
    }

    /** 配方类型图标 (材质/文本来自 `items.recipe-type`, 未配置则用类型自身材质)。 */
    private fun decorateRecipeType(
        definition: MenuDefinition,
        type: io.github.zzzyyylllty.chotenfun.recipe.ChoTenRecipeType?,
        placeholders: Map<String, String>,
    ): ItemStack {
        val template = definition.itemTemplate("recipe-type")
        val base = if (type != null) RecipeTypeIcon.recipeTypeIcon(type) else ItemStack(Material.BOOK)
        if (template == null) return base
        val merged = template.overlay(
            name = if (type == null) template.name else type.name.ifBlank { template.name },
            lore = if (type == null) template.lore else type.description.ifEmpty { template.lore },
        )
        return MenuItemFactory.decorate(base, merged, placeholders)
    }

    /** 箭头图标 (`items.arrow`)。 */
    private fun decorateArrow(definition: MenuDefinition, placeholders: Map<String, String>): ItemStack {
        val template = definition.itemTemplate("arrow")
        if (template == null) return RecipeTypeIcon.arrow()
        return MenuItemFactory.build(template, placeholders, fallbackMaterial = Material.SPECTRAL_ARROW)
    }

    /** 配方原料图标 (`items.recipe-slot` 的外观 + 真实原料物品)。 */
    private fun decorateIngredient(
        definition: MenuDefinition,
        ingredient: String,
        placeholders: Map<String, String>,
    ): ItemStack {
        val template = definition.itemTemplate("recipe-slot")
        val base = RecipeTypeIcon.ingredientIcon(ingredient)
        if (template == null || ingredient.isBlank()) return base
        // 原料为空时 base 是占位玻璃板, 直接套模板名字
        return MenuItemFactory.decorate(base, template, placeholders)
    }

    /** 无配方占位 (`items.recipe-missing`)。 */
    private fun missingIcon(definition: MenuDefinition, placeholders: Map<String, String>): ItemStack {
        val template = definition.itemTemplate("recipe-missing")
            ?: MenuItemTemplate(id = "recipe-missing", material = "BARRIER", name = "<#c4797a>暂无配方")
        return MenuItemFactory.build(template, placeholders, fallbackMaterial = Material.BARRIER)
    }

    // ------------------------------------------------------------------ //
    // 内部: 点击分发
    // ------------------------------------------------------------------ //

    /**
     * 处理"静态声明"的点击 (翻页/返回/关闭/指令/跳菜单)。
     *
     * @param onPage 翻页回调: 接收目标页码 (0 基)
     */
    private fun handleStaticClick(
        player: Player,
        definition: MenuDefinition,
        rawSlot: Int,
        page: MenuRenderer.PageState,
        onPage: (Int) -> Unit,
    ) {
        val slot = definition.slots.firstOrNull { it.index == rawSlot } ?: return
        when (slot.role) {
            MenuSlotRole.PREV_PAGE -> if (page.hasPrev) onPage(page.page - 1)
            MenuSlotRole.NEXT_PAGE -> if (page.hasNext) onPage(page.page + 1)
            MenuSlotRole.BACK -> MenuRenderer.run(
                slot.action ?: definition.defaultAction(MenuSlotRole.BACK) ?: MenuAction(MenuActionType.BACK),
                player,
                MenuRenderer.ActionHandlers(back = { p ->
                    // 默认返回主菜单; 详情页/分类页都可以由菜单文件改成 `menu: xxx`
                    openMainMenu(p, 0)
                    true
                }, open = { p, menuId, targetPage -> openById(p, menuId, targetPage) }),
            )

            MenuSlotRole.CLOSE -> MenuRenderer.run(
                slot.action ?: definition.defaultAction(MenuSlotRole.CLOSE) ?: MenuAction(MenuActionType.CLOSE),
                player,
            )

            else -> {
                // 其余静态角色: 允许菜单文件自定义动作 (指令/跳菜单/给物品)
                val action = slot.action ?: definition.defaultAction(slot.role)
                if (action != null) {
                    MenuRenderer.run(
                        action,
                        player,
                        MenuRenderer.ActionHandlers(
                            open = { p, menuId, targetPage -> openById(p, menuId, targetPage) },
                            back = { p ->
                                openMainMenu(p, 0)
                                true
                            },
                            nextPage = { p ->
                                if (page.hasNext) onPage(page.page + 1)
                                page.hasNext
                            },
                            prevPage = { p ->
                                if (page.hasPrev) onPage(page.page - 1)
                                page.hasPrev
                            },
                        ),
                    )
                }
            }
        }
    }

    /**
     * 按菜单 id 打开任意菜单 (支持 `guide_main` / `guide_category#weapons` 形式)。
     *
     * 参数分隔符优先用 `#`; 仅当 `#` 不存在且 `:` 前半段**不是**已知菜单 id 时
     * 才把 `:` 视为分隔符 —— 避免命名空间冒号被误切 (如 `chotenfuns:item/x`)。
     */
    private fun openById(player: Player, menuId: String, page: Int): Boolean {
        val raw = menuId.trim()
        val (id, arg) = when {
            raw.contains('#') ->
                raw.substringBefore('#') to raw.substringAfter('#')
            raw.contains(':') -> {
                val head = raw.substringBefore(':')
                when {
                    // 整串本身就是已注册菜单 id (冒号属于 id/命名空间), 不切割
                    MenuRegistry.getOrFallback(raw) != null -> raw to ""
                    // 冒号前半段是已知菜单 id 时才把 ':' 当参数分隔符
                    head == MenuDefaults.GUIDE_MAIN ||
                        head == MenuDefaults.GUIDE_CATEGORY ||
                        head == MenuDefaults.GUIDE_ITEM ||
                        MenuRegistry.getOrFallback(head) != null ->
                        head to raw.substringAfter(':')
                    else -> raw to ""
                }
            }
            else -> raw to ""
        }
        return when (id) {
            MenuDefaults.GUIDE_MAIN -> {
                openMainMenu(player, page.coerceAtLeast(0))
                true
            }
            MenuDefaults.GUIDE_CATEGORY -> {
                if (arg.isBlank()) {
                    warningS("Menu 'guide_category' needs a category: use 'menu: guide_category#<category-id>'")
                    false
                } else {
                    openCategoryMenu(player, arg, page.coerceAtLeast(0))
                    true
                }
            }
            MenuDefaults.GUIDE_ITEM -> {
                if (arg.isBlank()) false else {
                    openItemMenu(player, arg)
                    true
                }
            }
            else -> {
                val target = MenuRegistry.getOrFallback(id)
                if (target == null) {
                    warningS("Menu action: unknown menu '$raw'")
                    false
                } else {
                    // 其他菜单由通用渲染器打开 (无动态内容), 便于服主做纯配置菜单
                    MenuOpener.open(player, target)
                    true
                }
            }
        }
    }

    // ------------------------------------------------------------------ //
    // 小工具
    // ------------------------------------------------------------------ //

    /** `String` -> Component (legacy `&`/`§` 与 MiniMessage 都兼容)。 */
    private fun String.legacyToComponent() = mmUtil.deserialize(this.legacyToMiniMessage())

    /** 组件构建 (关闭斜体)。 */
    internal fun noItalic(text: String) = MenuItemFactory.noItalic(text.toComponent())

    /** 通用图标构建 (供 `RecipeTypeIcon` 等旧调用方复用)。 */
    internal fun buildIcon(
        material: taboolib.library.xseries.XMaterial,
        name: String,
        lore: List<String>,
        cmd: Int? = null,
    ): ItemStack = MenuItemFactory.build(
        MenuItemTemplate(
            id = "internal",
            material = material.name,
            name = name,
            lore = lore,
            customModelData = cmd,
        ),
        fallbackMaterial = Material.STONE,
    )

    /** 去除 MiniMessage 标签。 */
    internal fun stripTags(text: String): String = MenuRenderer.stripTags(text)

    /** 旧版内部工具 (兼容保留): 判断槽位是否落在区间内。 */
    private fun upTo(size: Int): IntRange = 0 until size
}
