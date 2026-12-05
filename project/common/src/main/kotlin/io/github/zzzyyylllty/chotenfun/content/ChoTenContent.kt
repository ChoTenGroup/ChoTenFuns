package io.github.zzzyyylllty.chotenfun.content

import io.github.zzzyyylllty.chotenfun.cargo.CargoDefinitionRegistry
import io.github.zzzyyylllty.chotenfun.cargo.CargoFileLoader
import io.github.zzzyyylllty.chotenfun.item.CategoryManager
import io.github.zzzyyylllty.chotenfun.item.ChoTenCategory
import io.github.zzzyyylllty.chotenfun.item.ChoTenItem
import io.github.zzzyyylllty.chotenfun.item.ItemManager
import io.github.zzzyyylllty.chotenfun.logger.infoS
import io.github.zzzyyylllty.chotenfun.machine.MachineApi
import io.github.zzzyyylllty.chotenfun.machine.MachineDefinitionRegistry
import io.github.zzzyyylllty.chotenfun.machine.MachineFileLoader
import io.github.zzzyyylllty.chotenfun.machine.MachineRecipeManager
import io.github.zzzyyylllty.chotenfun.machine.MachineTypeRegistry
import io.github.zzzyyylllty.chotenfun.menu.MenuApi
import io.github.zzzyyylllty.chotenfun.menu.MenuDefaults
import io.github.zzzyyylllty.chotenfun.menu.MenuFileLoader
import io.github.zzzyyylllty.chotenfun.recipe.ChoTenRecipe
import io.github.zzzyyylllty.chotenfun.recipe.ChoTenRecipeType
import io.github.zzzyyylllty.chotenfun.recipe.RecipeManager

/**
 * ChoTenFuns 内置内容。
 *
 * 物品 / 分类 / 配方在这里用 Kotlin 声明并注册; **机器与机器配方走 YML
 * 文件注册** (见 [MachineFileLoader]): ENABLE 与 `/ctf reload` 都会调用
 * [registerAll], 注册接口是幂等的 (同 id 覆盖、重复配方忽略),
 * 因此重复调用安全。
 *
 * 机器支持两种注册形式:
 *
 *  1. **文件注册**: `dataFolder/machines/` 下的 yml (递归扫描, 支持文件夹
 *     嵌套; 每个文件根节点是一台机器)。内置示例机器就是文件注册。
 *  2. **API 注册**: 其它插件可以直接调用注册入口追加内容, 例如
 *
 * ```kotlin
 * ItemManager.register(ChoTenItem(id = "my_item", material = "DIAMOND"))
 * MachineApi.registerMachine(MachineDefinition.consumer(id = "my_machine", name = "我的机器"))
 * MachineApi.registerRecipe(MachineRecipe(
 *     id = "my_machine_recipe",
 *     machineType = "my_machine",
 *     inputs = listOf(RecipeItem.of("material:iron_ore", 2)),
 *     output = "material:iron_ingot",
 *     durationTicks = 40,
 *     energyCost = 160,
 * ))
 * ```
 * API 注册的内容不会被 reload 清掉 (这里也不做全量 clear) —— 见 [registerAll]。
 *
 * 注意注册顺序: 分类 -> 物品 -> 配方类型 -> 配方 -> 机器定义 -> 机器配方。
 * 机器配方注册时会校验机器定义已存在, 顺序颠倒会让配方被静默跳过。
 */
object ChoTenContent {

    /**
     * 注册全部内置内容, 返回各部分数量汇总。
     *
     * 这里**不做 clear()**: 注册表可能已被其它插件的 [MachineApi] 调用追加过内容,
     * 全量清空会连带把它们抹掉。所有注册入口本身是幂等的 (同 id 覆盖),
     * 因此 reload 时重复注册等价于"刷新为代码里的最新值"。
     */
    fun registerAll(): ContentCounts {
        registerCategories()
        registerItems()
        registerRecipeTypes()
        registerRecipes()
        registerMachinesAndRecipes()
        registerCargoNodes()
        registerMenus()

        // 索引收尾: 两张派生索引都只在注册时写、没有删除路径, 因此必须在整轮注册
        // 结束后重建一次, 否则被删掉的物品/被改类型的机器定义会永久驻留在索引里
        // (`ItemManager.get(path)` 仍返回已删除物品; `/ctfmachine types` 恒为 0)。
        ItemManager.rebuildPathIndex()
        // 分类索引同理: itemsIn 直接读索引, 不再每次全量扫描 ItemManager
        CategoryManager.rebuildCategoryIndex()
        MachineTypeRegistry.rebuildIndex(MachineDefinitionRegistry.all)

        val counts = ContentCounts(
            categories = CategoryManager.categoryCount,
            items = ItemManager.size,
            recipes = RecipeManager.recipeCount,
            machines = MachineDefinitionRegistry.size,
            machineRecipes = MachineRecipeManager.size,
            cargoNodes = CargoDefinitionRegistry.size(),
        )
        infoS(
            "Registered built-in content: ${counts.categories} categories, ${counts.items} items, " +
                "${counts.recipes} recipes, ${counts.machines} machines, ${counts.machineRecipes} machine recipes, " +
                "${counts.cargoNodes} cargo nodes"
        )
        return counts
    }

    /** 各注册表内容数量。 */
    data class ContentCounts(
        val categories: Int,
        val items: Int,
        val recipes: Int,
        val machines: Int,
        val machineRecipes: Int,
        val cargoNodes: Int,
    )

    // ------------------------------------------------------------------ //
    // 分类
    // ------------------------------------------------------------------ //

    /**
     * 内置分类定义 (原先 `categories.yml`)。
     *
     * 单独暴露成纯数据是为了可离线测试: 注册入口 [CategoryManager.registerCategory]
     * 会调用 `Material.matchMaterial`, 而单元测试环境没有 Bukkit 运行时。
     * 定义本身是纯数据, 任何环境都能读。
     */
    val categories: List<ChoTenCategory> = listOf(
        ChoTenCategory(
            id = "weapons",
            name = "<gradient:#c4797a:#c2a06a>武器",
            material = "DIAMOND_SWORD",
            slot = 10,
            priority = 1,
            description = listOf(
                "<#9a9aa2>锋利与力量的象征",
                "<#6fb3b0>点击查看该分类下的所有武器",
            ),
        ),
        ChoTenCategory(
            id = "tools",
            name = "<gradient:#6fb3b0:#7289b5>工具",
            material = "IRON_PICKAXE",
            slot = 11,
            priority = 2,
            description = listOf(
                "<#9a9aa2>挖掘与建造的伙伴",
                "<#6fb3b0>点击查看该分类下的所有工具",
            ),
        ),
        ChoTenCategory(
            id = "materials",
            name = "<gradient:#d6c68a:#c2a06a>材料",
            material = "IRON_INGOT",
            slot = 12,
            priority = 3,
            description = listOf(
                "<#9a9aa2>合成的基础素材",
                "<#6fb3b0>点击查看该分类下的所有材料",
            ),
        ),
        ChoTenCategory(
            id = "food",
            name = "<gradient:#c4797a:#d6c68a>食物",
            material = "COOKED_BEEF",
            slot = 13,
            priority = 4,
            description = listOf(
                "<#9a9aa2>美味与恢复",
                "<#6fb3b0>点击查看该分类下的所有食物",
            ),
        ),
        ChoTenCategory(
            id = "other",
            name = "<color:#9a9aa2>其他",
            material = "CHEST",
            slot = 15,
            priority = 99,
            description = listOf(
                "<#9a9aa2>未分类的物品",
                "<#6fb3b0>点击查看该分类下的所有物品",
            ),
        ),
    )

    private fun registerCategories() {
        CategoryManager.registerCategories(categories)
    }

    // ------------------------------------------------------------------ //
    // 物品
    // ------------------------------------------------------------------ //

    /** 内置物品定义 (原先 `items/example.yml`)。纯数据, 可离线断言。 */
    val items: List<ChoTenItem> = listOf(
        // 武器
        ChoTenItem(
            id = "ruby_sword",
                    material = "NETHERITE_SWORD",
                    name = "<gradient:#c4797a:#c2a06a>红宝石之剑",
                    lore = listOf(
                        "<#9a9aa2>由稀有红宝石锻造的利刃",
                        "",
                        "<#c4797a>▸ 攻击伤害 <#d6c68a>+9",
                        "<#c4797a>▸ 攻击速度 <#d6c68a>+15%",
                    ),
                    category = "weapons",
                    itemModel = "chotenfuns:item/ruby_sword",
                    customModelData = 1001,
                    glint = true,
                    unbreakable = true,
                ),
                ChoTenItem(
                    id = "ruby",
                    material = "RED_DYE",
                    name = "<#c4797a>红宝石",
                    lore = listOf(
                        "<#9a9aa2>散发出灼热气息的稀有宝石",
                        "",
                        "<#6d6d76>可合成红宝石装备",
                    ),
                    category = "materials",
                    itemModel = "chotenfuns:item/ruby",
                ),

                // 工具
                ChoTenItem(
                    id = "ruby_pickaxe",
                    material = "NETHERITE_PICKAXE",
                    name = "<gradient:#6fb3b0:#7289b5>红宝石镐",
                    lore = listOf(
                        "<#9a9aa2>可以高效采集矿物",
                        "",
                        "<#6fb3b0>▸ 效率 <#d6c68a>V",
                    ),
                    category = "tools",
                    itemModel = "chotenfuns:item/ruby_pickaxe",
                    glint = true,
                ),

                // 食物
                ChoTenItem(
                    id = "ruby_stew",
                    material = "SUSPICIOUS_STEW",
                    name = "<gradient:#d6c68a:#c2a06a>红宝石炖汤",
                    lore = listOf(
                        "<#9a9aa2>热气腾腾的宝石炖汤 (?)",
                        "",
                        "<#c4797a>食用后恢复 <#d6c68a>10 点饱食度",
                    ),
                    category = "food",
                    amount = 1,
                ),

                // 材料: 宝石
                ChoTenItem(
                    id = "ruby_chunk",
                    material = "REDSTONE",
                    name = "<#c4797a>红宝石碎块",
                    lore = listOf("<#9a9aa2>破碎的红宝石碎片"),
                    category = "materials",
                ),

                // 材料: 粉
                ChoTenItem(
                    id = "iron_dust",
                    material = "GUNPOWDER",
                    name = "<#e4e4e8>铁粉",
                    lore = listOf("<#9a9aa2>磨碎的铁矿石粉末"),
                    category = "materials",
                ),
                ChoTenItem(
                    id = "gold_dust",
                    material = "GLOWSTONE_DUST",
                    name = "<#d6c68a>金粉",
                    lore = listOf("<#9a9aa2>磨碎的金矿石粉末"),
                    category = "materials",
                ),
                ChoTenItem(
                    id = "dust_dust",
                    material = "SUGAR",
                    name = "<#9a9aa2>石英粉",
                    category = "materials",
                ),
                ChoTenItem(
                    id = "copper_dust",
                    material = "RED_SAND",
                    name = "<#c4797a>铜粉",
                    category = "materials",
                ),
                ChoTenItem(
                    id = "netherite_scrap_dust",
                    material = "BROWN_DYE",
                    name = "<#6d6d76>远古碎屑粉",
                    category = "materials",
                ),

                // 材料: 板
                ChoTenItem(
                    id = "iron_plate",
                    material = "IRON_INGOT",
                    name = "<#e4e4e8>铁板",
                    lore = listOf("<#9a9aa2>压制而成的铁板"),
                    category = "materials",
                ),
                ChoTenItem(
                    id = "gold_plate",
                    material = "GOLD_INGOT",
                    name = "<#d6c68a>金板",
                    category = "materials",
                ),
                ChoTenItem(
                    id = "copper_plate",
                    material = "COPPER_INGOT",
                    name = "<#c4797a>铜板",
                    category = "materials",
                ),

                // 材料: 零件
                ChoTenItem(
                    id = "iron_gear",
                    material = "SHEARS",
                    name = "<#9a9aa2>铁齿轮",
                    lore = listOf("<#9a9aa2>机器传动的基本零件"),
                    category = "materials",
                ),
                ChoTenItem(
                    id = "advanced_gear",
                    material = "FLOWER_BANNER_PATTERN",
                    name = "<gradient:#6fb3b0:#d6c68a>强化齿轮",
                    lore = listOf("<#9a9aa2>装配台生产的精密零件"),
                    category = "materials",
                    glint = true,
                ),

                // 材料: 电路
                ChoTenItem(
                    id = "circuit_basic",
                    material = "REPEATER",
                    name = "<#7fa87a>基础电路",
                    lore = listOf("<#9a9aa2>装配台产出的电子元件"),
                    category = "materials",
                ),
            ChoTenItem(
                id = "circuit_advanced",
                material = "COMPARATOR",
                name = "<gradient:#7fa87a:#6fb3b0>高级电路",
                lore = listOf("<#9a9aa2>以红宝石为核心的高级电路"),
                category = "materials",
                glint = true,
            ),
    )

    private fun registerItems() {
        ItemManager.registerItems(items)
    }

    // ------------------------------------------------------------------ //
    // 配方类型
    // ------------------------------------------------------------------ //

    /** 内置配方类型定义 (原先 `recipe_types.yml`)。纯数据, 可离线断言。 */
    val recipeTypes: List<ChoTenRecipeType> = listOf(
        ChoTenRecipeType(
            id = "crafting_table",
            name = "<#d6c68a>工作台",
            material = "CRAFTING_TABLE",
            description = listOf(
                "<#9a9aa2>在工作台中合成",
            ),
        ),
        ChoTenRecipeType(
            id = "furnace",
            name = "<#c4797a>熔炉",
            material = "FURNACE",
            description = listOf(
                "<#9a9aa2>在熔炉中烧炼",
            ),
        ),
        ChoTenRecipeType(
            id = "smithing_table",
            name = "<#9a9aa2>锻造台",
            material = "SMITHING_TABLE",
            description = listOf(
                "<#9a9aa2>在锻造台中升级",
            ),
        ),
        ChoTenRecipeType(
            id = "ruby_forge",
            name = "<gradient:#c4797a:#c2a06a>红宝石锻造炉",
            material = "BLAST_FURNACE",
            description = listOf(
                "<#9a9aa2> ChoTenFuns 专属机器 (即将推出)",
                "<#6d6d76>目前仅作展示",
            ),
        ),
    )

    private fun registerRecipeTypes() {
        recipeTypes.forEach { RecipeManager.registerType(it) }
    }

    // ------------------------------------------------------------------ //
    // 物品配方 (图鉴展示用)
    // ------------------------------------------------------------------ //

    /**
     * 内置图鉴配方规格 (原先 `recipes/example.yml`)。纯数据, 可离线断言。
     *
     * 这里存的是**未归一化**的原始字符串: [ChoTenRecipe.ordered] / [ChoTenRecipe.shapeless]
     * 会走 [RecipeManager.normalizeIngredient], 而它依赖 `ItemKey.parse`
     * (最终需要 Bukkit 运行时)。把归一化推迟到 [registerRecipes], 数据表本身
     * 就能在离线单测里读取与断言。
     */
    val recipes: List<RecipeSpec> = listOf(
        RecipeSpec.Ordered(
            result = "ruby_sword",
            type = "crafting_table",
            pattern = " R / R / I ",
            keys = mapOf('R' to "chotenfuns:ruby", 'I' to "material:stick"),
        ),
        RecipeSpec.Ordered(
            result = "ruby_pickaxe",
            type = "crafting_table",
            pattern = "RRR/ I / I ",
            keys = mapOf('R' to "chotenfuns:ruby", 'I' to "material:stick"),
        ),
        // ruby_forge 是无序配方: 4 个红宝石碎块
        RecipeSpec.Shapeless(
            result = "ruby",
            type = "ruby_forge",
            ingredients = listOf(
                "chotenfuns:ruby_chunk", "chotenfuns:ruby_chunk",
                "chotenfuns:ruby_chunk", "chotenfuns:ruby_chunk",
            ),
        ),
        RecipeSpec.Shapeless(
            result = "ruby_stew",
            type = "furnace",
            ingredients = listOf("chotenfuns:ruby_chunk", "material:bowl"),
        ),
    )

    /** 图鉴配方规格: 有序 (pattern + keys) 或无序 (ingredients)。 */
    sealed interface RecipeSpec {
        val result: String
        val type: String

        data class Ordered(
            override val result: String,
            override val type: String,
            val pattern: String,
            val keys: Map<Char, String>,
        ) : RecipeSpec

        data class Shapeless(
            override val result: String,
            override val type: String,
            val ingredients: List<String>,
        ) : RecipeSpec
    }

    /** 把 [recipes] 的规格归一化后注册进 [RecipeManager]。 */
    private fun registerRecipes() {
        RecipeManager.registerRecipes(
            recipes.map { spec ->
                when (spec) {
                    is RecipeSpec.Ordered -> ChoTenRecipe.ordered(
                        result = spec.result,
                        type = spec.type,
                        pattern = spec.pattern,
                        keys = spec.keys,
                    )
                    is RecipeSpec.Shapeless -> ChoTenRecipe.shapeless(
                        result = spec.result,
                        type = spec.type,
                        ingredients = spec.ingredients,
                    )
                }
            }
        )
    }

    // ------------------------------------------------------------------ //
    // 机器定义与机器配方 (YML 文件注册)
    // ------------------------------------------------------------------ //

    /**
     * 加载内置机器与机器配方。
     *
     * 机器走 **YML 文件注册**: 递归扫描 `dataFolder/machines/` 下全部 yml
     * (目录首次启动时从插件 jar 释放, 支持文件夹嵌套; 每个文件的根节点是
     * 一台机器, 一个文件可声明多台)。文件内容由 [MachineFileLoader] 全量
     * 重读并差量注销已删除的条目 (删文件 = 删机器)。
     *
     * 外部插件也可以继续用 API 形式注册 ([MachineApi.registerMachine] /
     * [MachineApi.registerRecipe]); 两种形式混用时, 文件与 API 同 id 以
     * 文件为准 (reload 覆盖回文件配置)。
     */
    private fun registerMachinesAndRecipes() {
        MachineFileLoader.loadDefault()
    }

    // ------------------------------------------------------------------ //
    // 物流节点定义 (YML 文件注册)
    // ------------------------------------------------------------------ //

    /**
     * 加载内置物流节点。
     *
     * 物流节点走 **YML 文件注册**: 递归扫描 `dataFolder/cargo/` 下全部 yml
     * (目录首次启动时从插件 jar 释放, 支持文件夹嵌套; 每个文件的根节点是
     * 一个物流节点, 一个文件可声明多个)。文件内容由 [CargoFileLoader] 全量
     * 重读并差量注销已删除的条目 (删文件 = 删节点)。
     *
     * CE 方块用 `behavior.cargo: <节点id>` 引用定义; 定义类别决定行为类型
     * (`chotenfun:cargo_hub` / `cargo_link` / `cargo_transport` /
     * `cargo_storage` / `cargo_machine`), 纯拓扑/交互类别不挂 ticker 以节约性能。
     */
    private fun registerCargoNodes() {
        CargoFileLoader.loadDefault()
    }

    // ------------------------------------------------------------------ //
    // 菜单定义 (YML 文件注册)
    // ------------------------------------------------------------------ //

    /**
     * 加载 `menus/` 下的全部界面定义。
     *
     * 顺序很重要:
     *  1. [MenuDefaults.registerAll] 先注册内置兜底 —— 即使 `menus/` 被清空,
     *     `/chotenfun` 与机器界面也永远打不开白屏;
     *  2. [MenuFileLoader.loadDefault] 再读文件, 同 id 直接接管兜底;
     *  3. [MenuApi.validateAndWarn] 对最终结果做一次静态校验 (槽位越界/未知模板),
     *     把配置错误在 reload 时一次性喊出来, 而不是等玩家点开菜单才发现。
     */
    private fun registerMenus() {
        MenuDefaults.registerAll()
        MenuFileLoader.loadDefault()
        MenuApi.validateAndWarn()
    }
}
