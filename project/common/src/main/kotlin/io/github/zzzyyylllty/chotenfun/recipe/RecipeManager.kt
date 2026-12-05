package io.github.zzzyyylllty.chotenfun.recipe

import io.github.zzzyyylllty.chotenfun.item.ItemKey
import io.github.zzzyyylllty.chotenfun.logger.warningS
import org.bukkit.Material

/**
 * ChoTenFuns 配方类型 (类 Slimefun RecipeType)
 *
 * 仅用于菜单展示, 不实现实际合成逻辑。
 * 由内容注册方通过 [RecipeManager.registerType] 声明, 例如:
 *
 * ```kotlin
 * RecipeManager.registerType(
 *     ChoTenRecipeType(
 *         id = "crafting_table",
 *         name = "<#d6c68a>合成台",
 *         material = "CRAFTING_TABLE",
 *         description = listOf("<#9a9aa2>在工作台中合成"),
 *     )
 * )
 * ```
 */
data class ChoTenRecipeType(
    val id: String,
    val name: String = "",
    val material: String = "CRAFTING_TABLE",
    val customModelData: Int? = null,
    val description: List<String> = emptyList(),
) {
    fun resolvedName(): String = name.ifBlank { "<#9a9aa2>$id" }
}

/**
 * ChoTenFuns 配方 (仅数据, 展示用)
 *
 * @property result      产出物品 ID (ChoTenFuns 物品)
 * @property type        配方类型 ID
 * @property ingredients 9 格原料: 条目为物品 ID (ChoTenFuns ID / material:XXX / 空)
 */
data class ChoTenRecipe(
    val result: String,
    val type: String,
    val ingredients: List<String>, // 长度 9, 行优先
) {
    companion object {
        /** pattern ("XXX/XYX/XXX") + key 映射展开为 9 格 */
        fun fromPattern(pattern: String, keys: Map<String, String>): ChoTenRecipe? {
            val rows = pattern.split('/', '|').map { it.trim() }.filter { it.isNotEmpty() }
            if (rows.isEmpty() || rows.size > 3) return null
            val grid = ArrayList<String>(9)
            rows.forEach { row ->
                val cells = row.toCharArray().map { ch ->
                    if (ch == ' ' || ch == '_') "" else keys[ch.toString()] ?: ""
                }
                // 配方 pattern 行最多 3 格, 超出的字符会被静默截断; 打 warning 暴露配置笔误
                if (cells.size > 3) {
                    warningS("Recipe pattern row '$row' has ${cells.size} cells, only the first 3 are used (pattern='$pattern')")
                }
                // 居中补齐到 3 格
                val pad = (3 - cells.size) / 2
                repeat(pad) { grid.add("") }
                grid.addAll(cells.take(3))
                repeat(3 - cells.size - pad) { grid.add("") }
            }
            while (grid.size < 9) grid.add("")
            return ChoTenRecipe(result = "", type = "", ingredients = grid.take(9))
        }

        /**
         * 从 pattern 构造一份配方 (注册用)。
         *
         * pattern 里未在 [keys] 中声明的字符以及空格/下划线都视为空格子;
         * key 对应的原料走 [RecipeManager.normalizeIngredient] 归一化,
         * 因此 "ruby" / "chotenfuns:ruby" / "minecraft:iron_ingot" 都能用。
         */
        fun ordered(
            result: String,
            type: String,
            pattern: String,
            keys: Map<Char, String>,
        ): ChoTenRecipe {
            val normalized = keys.mapKeys { (c, _) -> c.toString() }
                .mapValues { (_, v) -> RecipeManager.normalizeIngredient(v) }
            val grid = fromPattern(pattern, normalized)
                ?: throw IllegalArgumentException("invalid pattern '$pattern' for recipe '$result'")
            return ChoTenRecipe(result = result, type = type, ingredients = grid.ingredients)
        }

        /**
         * 从 1~9 个原料构造无序 (shapeless) 配方; 不足 9 格补空。
         *
         * 传 null 或空串即为空格子, 便于对齐机床槽位。
         */
        fun shapeless(
            result: String,
            type: String,
            ingredients: List<String?>,
        ): ChoTenRecipe {
            val grid = ArrayList<String>(9)
            ingredients.take(9).forEach { raw ->
                grid.add(if (raw.isNullOrBlank()) "" else RecipeManager.normalizeIngredient(raw))
            }
            while (grid.size < 9) grid.add("")
            return ChoTenRecipe(result = result, type = type, ingredients = grid)
        }
    }
}

/**
 * 配方管理器: 只负责读取与展示, 不实现合成。
 *
 * 配方内容由代码通过 [registerType] / [registerRecipe] 注册
 * (内置内容见 `io.github.zzzyyylllty.chotenfun.content.ChoTenContent`):
 *
 * ```kotlin
 * RecipeManager.registerType(ChoTenRecipeType(id = "crafting_table", material = "CRAFTING_TABLE"))
 * RecipeManager.registerRecipe(
 *     ChoTenRecipe.ordered(
 *         result = "ruby_sword",
 *         type = "crafting_table",
 *         pattern = " R / R / I ",
 *         keys = mapOf('R' to "chotenfuns:ruby", 'I' to "STICK"),
 *     )
 * )
 * ```
 */
object RecipeManager {

    private val lock = Any()

    /** 产出物品 ID -> 配方列表 */
    private val recipes = HashMap<String, MutableList<ChoTenRecipe>>()

    private val types = LinkedHashMap<String, ChoTenRecipeType>()

    /**
     * 原料 ID -> 引用该原料的配方总数。
     * 注册/移除配方时同步维护, 供 isIngredient/usageCount O(1) 查询。
     */
    private val ingredientIndex = HashMap<String, Int>()

    /**
     * 产出物品 ID -> 已注册配方的去重指纹集合 (type|ingredients 字符串)。
     * 把 O(n²) 重复检测降为 O(1) 哈希查找。
     */
    private val recipeFingerprints = HashMap<String, HashSet<String>>()

    val allTypes: List<ChoTenRecipeType>
        get() = synchronized(lock) { types.values.toList() }

    fun getRecipeType(id: String): ChoTenRecipeType? = synchronized(lock) { types[id] }

    fun getRecipes(itemId: String): List<ChoTenRecipe> =
        synchronized(lock) { recipes[itemId]?.toList() ?: emptyList() }

    /** 物品是否被任何配方引用为原料 (O(1) 索引查询) */
    fun isIngredient(itemId: String): Boolean = synchronized(lock) {
        (ingredientIndex[itemId] ?: 0) > 0
    }

    /** 用途数量 (O(1) 索引查询) */
    fun usageCount(itemId: String): Int = synchronized(lock) {
        ingredientIndex[itemId] ?: 0
    }

    fun clear() = synchronized(lock) {
        recipes.clear()
        types.clear()
        ingredientIndex.clear()
        recipeFingerprints.clear()
    }

    // ------------------------------------------------------------------ //
    // 注册入口 (唯一的内容写入路径; 全部线程安全且幂等)
    // ------------------------------------------------------------------ //

    /**
     * 注册/覆盖一个配方类型。
     *
     * 材质不存在时回退 CRAFTING_TABLE 并告警 —— 图标材质写错不应该让
     * 整个类型从图鉴里消失。
     */
    fun registerType(type: ChoTenRecipeType) {
        val resolved = if (Material.matchMaterial(type.material) != null) {
            type
        } else {
            warningS("Unknown material '${type.material}' for recipe type '${type.id}', fallback to CRAFTING_TABLE")
            type.copy(material = "CRAFTING_TABLE")
        }
        synchronized(lock) { types[resolved.id] = resolved }
    }

    /**
     * 注册一份配方 (挂到其 [ChoTenRecipe.result] 下)。
     *
     * 相同 [ChoTenRecipe.result] + 相同九宫格内容的重复注册会被忽略,
     * 因此内容注册方重复调用 (例如 reload) 不会让图鉴出现重复条目。
     */
    fun registerRecipe(recipe: ChoTenRecipe) {
        synchronized(lock) { addRecipeLocked(recipe) }
    }

    /** 批量注册配方, 返回实际新增数量。 */
    fun registerRecipes(batch: Iterable<ChoTenRecipe>): Int {
        var added = 0
        synchronized(lock) {
            for (recipe in batch) {
                if (addRecipeLocked(recipe)) added++
            }
        }
        return added
    }

    /**
     * 已持锁的注册实现: 指纹去重 + 原料索引维护。
     * 返回 true 表示本次实际新增。
     */
    private fun addRecipeLocked(recipe: ChoTenRecipe): Boolean {
        val fps = recipeFingerprints.getOrPut(recipe.result) { HashSet() }
        if (!fps.add(fingerprintOf(recipe))) return false
        recipes.getOrPut(recipe.result) { mutableListOf() } += recipe
        // 维护原料索引: 每个非空原料格计入一次
        for (ingredient in recipe.ingredients) {
            if (ingredient.isNotEmpty()) {
                ingredientIndex[ingredient] = (ingredientIndex[ingredient] ?: 0) + 1
            }
        }
        return true
    }

    /** 配方去重指纹: type + 九宫格内容 (用不可见分隔符避免 ID 内的逗号造成碰撞)。 */
    private fun fingerprintOf(recipe: ChoTenRecipe): String =
        recipe.type + '\u0001' + recipe.ingredients.joinToString("\u0001")

    /** 当前已注册的配方总数。 */
    val recipeCount: Int
        get() = synchronized(lock) { recipes.values.sumOf { it.size } }

    /**
     * 原料归一化。
     *
     *   minecraft:xxx / material:xxx -> material:xxx
     *   chotenfuns:xxx               -> 原样保留
     *   <provider>:<id>              -> 原样保留 (外部物品源, 见 ExternalItemHelper)
     *   裸 ID                        -> 交给 ItemKey 解析: 命中本插件物品则用其 fullId,
     *                                   命中外部源则用 provider:id, 否则按原版材质
     *
     * 裸 ID 这里做一次解析而不是无脑加 `material:` 前缀, 是为了让图鉴里的
     * "ruby" / "itemsadder:ruby_sword" 之类简写能落到正确的源上。
     */
    fun normalizeIngredient(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        return ItemKey.parse(s)?.canonical ?: "material:${s.lowercase()}"
    }

    /** 原料条目前缀: ChoTenFuns 物品 */
    const val PREFIX_CHOTEN = "chotenfuns:"

    /** 原料条目前缀: 原版材质 */
    const val PREFIX_MATERIAL = "material:"
}
