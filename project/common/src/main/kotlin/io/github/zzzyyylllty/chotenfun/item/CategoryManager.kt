package io.github.zzzyyylllty.chotenfun.item

import io.github.zzzyyylllty.chotenfun.logger.warningS
import org.bukkit.Material

/**
 * ChoTenFuns 物品分类
 *
 * @property id          分类 ID, 如 "weapons"
 * @property name        分类显示名称 (MiniMessage)
 * @property material    分类图标材质
 * @property customModelData 分类图标 CMD
 * @property itemModel   分类图标 item-model (1.21.2+)
 * @property slot        在主菜单中的槽位 (0-53, -1 表示自动排列)
 * @property priority    排序优先级 (越小越靠前)
 * @property description 分类描述 (显示在图标 lore)
 */
data class ChoTenCategory(
    val id: String,
    val name: String = "",
    val material: String = "CHEST",
    val customModelData: Int? = null,
    val itemModel: String? = null,
    val slot: Int = -1,
    val priority: Int = 0,
    val description: List<String> = emptyList(),
)

/**
 * 分类管理器。
 *
 * 分类由代码通过 [registerCategory] 注册
 * (内置分类见 `io.github.zzzyyylllty.chotenfun.content.ChoTenContent`):
 *
 * ```kotlin
 * CategoryManager.registerCategory(
 *     ChoTenCategory(
 *         id = "weapons",
 *         name = "<#c4797a>武器",
 *         material = "DIAMOND_SWORD",
 *         slot = 10,
 *         priority = 1,
 *         description = listOf("<#9a9aa2>查看所有武器"),
 *     )
 * )
 * ```
 */
object CategoryManager {

    private val lock = Any()
    private val categories = LinkedHashMap<String, ChoTenCategory>()

    /** 分类 -> 物品列表索引 (rebuildCategoryIndex 维护, itemsIn 读取) */
    @Volatile
    private var categoryIndex: Map<String, List<ChoTenItem>> = emptyMap()

    val all: List<ChoTenCategory>
        get() = synchronized(lock) { categories.values.sortedWith(compareBy({ it.priority }, { it.id })) }

    fun get(id: String): ChoTenCategory? = synchronized(lock) { categories[id] }

    /** 物品实际使用的分类 (未定义时归入 other) */
    fun resolve(itemId: String): ChoTenCategory {
        val item = ItemManager.get(itemId)
        val catId = item?.resolvedCategory() ?: ChoTenItem.DEFAULT_CATEGORY
        return get(catId) ?: get(ChoTenItem.DEFAULT_CATEGORY) ?: ChoTenCategory(
            id = ChoTenItem.DEFAULT_CATEGORY,
            name = "<#9a9aa2>其他",
            material = "CHEST"
        )
    }

    /** 某分类下的所有物品 (读分类索引, 不再每次全量扫描) */
    fun itemsIn(categoryId: String): List<ChoTenItem> =
        categoryIndex[categoryId] ?: emptyList()

    /**
     * 重建分类索引 (categoryId -> 该分类物品, 按物品 id 排序)。
     *
     * ItemManager 的物品集合变化后调用 (内容加载收尾 / reload)。
     */
    fun rebuildCategoryIndex() {
        val index = LinkedHashMap<String, MutableList<ChoTenItem>>()
        for (item in ItemManager.all) {
            index.getOrPut(item.resolvedCategory()) { ArrayList() }.add(item)
        }
        categoryIndex = index.mapValues { (_, list) -> list.sortedBy { it.id } }
    }

    fun clear() = synchronized(lock) {
        categories.clear()
        categoryIndex = emptyMap()
    }

    // ------------------------------------------------------------------ //
    // 注册入口 (唯一的内容写入路径; 线程安全且幂等)
    // ------------------------------------------------------------------ //

    /**
     * 注册/覆盖一个分类。
     *
     * 材质不存在时回退 CHEST 并告警 —— 图标材质写错不应该让整个分类
     * 从主菜单里消失 (那会让该分类下的物品也无处可查)。
     */
    fun registerCategory(category: ChoTenCategory) {
        val resolved = if (Material.matchMaterial(category.material) != null) {
            category
        } else {
            warningS("Unknown material '${category.material}' for category '${category.id}', fallback to CHEST")
            category.copy(material = "CHEST")
        }
        synchronized(lock) { categories[resolved.id] = resolved }
    }

    /** 批量注册分类, 返回最终分类数量。 */
    fun registerCategories(batch: Iterable<ChoTenCategory>): Int {
        batch.forEach { registerCategory(it) }
        return synchronized(lock) { categories.size }
    }

    /** 当前已注册的分类数量。 */
    val categoryCount: Int
        get() = synchronized(lock) { categories.size }
}
