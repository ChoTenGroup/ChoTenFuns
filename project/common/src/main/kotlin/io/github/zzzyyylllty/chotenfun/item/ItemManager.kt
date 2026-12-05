package io.github.zzzyyylllty.chotenfun.item

import io.github.zzzyyylllty.chotenfun.logger.warningS
import io.github.zzzyyylllty.chotenfun.util.toComponent
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import taboolib.module.nms.getItemTag

/**
 * ChoTenFuns 物品管理器
 *
 * 物品由代码通过 [register] 注册
 * (内置物品见 `io.github.zzzyyylllty.chotenfun.content.ChoTenContent`):
 *
 * ```kotlin
 * ItemManager.register(
 *     ChoTenItem(
 *         id = "ruby_sword",
 *         material = "NETHERITE_SWORD",
 *         name = "<#c4797a>红宝石之剑",
 *         lore = listOf("<#6fb3b0>一把锋利的剑"),
 *         category = "weapons",
 *         itemModel = "chotenfuns:item/ruby_sword",
 *     )
 * )
 * ```
 *
 * 物品识别: NBT chotenfuns.id = 完整 ID (ItemTag 深度键 "chotenfuns.id")
 */
object ItemManager {

    /** `setItemModel(Key)` 方法的反射缓存 (只查找一次, 与 MenuItemFactory.applyItemModel 同构)。 */
    @Volatile
    private var itemModelMethod: java.lang.reflect.Method? = null

    /** 是否已确认该服务端不支持 item-model (避免反复告警)。 */
    @Volatile
    private var itemModelUnavailable = false

    private val lock = Any()
    private val items = LinkedHashMap<String, ChoTenItem>()

    /** 以 path (不含命名空间) 为键的快捷索引 */
    private val itemsByPath = HashMap<String, ChoTenItem>()

    val all: List<ChoTenItem>
        get() = synchronized(lock) { items.values.toList() }

    val size: Int
        get() = synchronized(lock) { items.size }

    fun getById(fullId: String): ChoTenItem? = synchronized(lock) { items[fullId] }

    fun getByPath(path: String): ChoTenItem? = synchronized(lock) { itemsByPath[path] }

    /** 兼容带/不带命名空间的查找 */
    fun get(id: String): ChoTenItem? = getById(id) ?: getByPath(id.substringAfter(':'))

    /**
     * 注册/覆盖一件物品。
     *
     * 材质不存在时回退 STONE 并告警: 材质写错不能让物品从注册表里
     * 静默消失 —— 引用它的机器配方仍会注册成功, 最终表现为"机器永远缺输入"。
     * 这里把非法材质降级成可见的 STONE, 让问题在游戏内就能被发现。
     */
    fun register(item: ChoTenItem) {
        val material = Material.matchMaterial(item.material)
        val resolved = if (material != null) {
            item
        } else {
            warningS("Unknown material '${item.material}' for item '${item.id}', fallback to STONE")
            item.copy(material = Material.STONE.name)
        }
        synchronized(lock) {
            items[resolved.fullId] = resolved
            // 跨命名空间同 path 冲突: 默认命名空间 (chotenfuns) 优先, 避免外部
            // 物品源静默劫持内置物品查找
            val existing = itemsByPath[resolved.path]
            val newIsDefault = resolved.fullId.substringBefore(':') == ChoTenItem.DEFAULT_NAMESPACE
            val existingIsDefault = existing?.fullId?.substringBefore(':') == ChoTenItem.DEFAULT_NAMESPACE
            if (existing == null || newIsDefault || !existingIsDefault) {
                itemsByPath[resolved.path] = resolved
            } else {
                warningS("Item path '${resolved.path}' collision: keeping '${existing.fullId}', ignoring '${resolved.fullId}'")
            }
        }
    }

    /** 批量注册物品, 返回最终物品数量。 */
    fun registerItems(batch: Iterable<ChoTenItem>): Int {
        batch.forEach { register(it) }
        return size
    }

    /**
     * 重建 path 索引 (清除已不存在物品的 path 条目)。
     *
     * `items` 与 `itemsByPath` 是两张独立索引, 只有 [register] 一个写入点, 没有删除路径。
     * 于是 `/ctf reload` 删掉某件物品后, `items` 里已经没有了, `itemsByPath` 里还留着 ——
     * `get(path)` 仍能查到"已不存在"的定义, 引用它的配方/菜单永远拿不到 Unknown,
     * 表现为"物品删了但机器还在等它"。
     *
     * 内容加载收尾时调用一次即可 (O(n))。
     */
    fun rebuildPathIndex() {
        synchronized(lock) {
            itemsByPath.clear()
            // 默认命名空间优先: 先铺非默认, 再让默认覆盖, 保持原冲突规则
            items.values
                .filter { it.fullId.substringBefore(':') != ChoTenItem.DEFAULT_NAMESPACE }
                .forEach { itemsByPath[it.path] = it }
            items.values
                .filter { it.fullId.substringBefore(':') == ChoTenItem.DEFAULT_NAMESPACE }
                .forEach { itemsByPath[it.path] = it }
        }
    }

    fun clear() {
        synchronized(lock) {
            items.clear()
            itemsByPath.clear()
        }
    }

    /**
     * 构建 ItemStack, 并写入 chotenfuns.id NBT
     */
    fun buildItem(item: ChoTenItem, player: Player? = null): ItemStack {
        val material = Material.matchMaterial(item.material) ?: Material.STONE
        val stack = ItemStack(material, item.amount.coerceIn(1, material.maxStackSize))
        val meta = stack.itemMeta ?: return finalize(stack, item)

        if (item.name.isNotBlank()) {
            meta.displayName(item.name.toComponent().decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE))
        }
        if (item.lore.isNotEmpty()) {
            meta.lore(item.lore.map { line ->
                line.toComponent().decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE)
            })
        }
        item.customModelData?.let { meta.setCustomModelData(it) }
        if (item.unbreakable) meta.isUnbreakable = true
        if (item.glint) {
            // Paper 1.20.5+: setEnchantmentGlintOverride(true)
            runCatching { meta.setEnchantmentGlintOverride(true) }
        }
        // 1.21.2+ item-model (反射缓存, 兼容低版本服务端)
        if (item.itemModel != null) {
            val method = itemModelMethod ?: run {
                if (!itemModelUnavailable) {
                    val found = runCatching {
                        meta.javaClass.getMethod("setItemModel", Key::class.java)
                    }.getOrNull()
                    if (found == null) {
                        itemModelUnavailable = true
                        warningS("item-model not supported on this server for '${item.id}' (needs 1.21.2+)")
                    } else {
                        itemModelMethod = found
                    }
                    found
                } else null
            }
            if (method != null) {
                runCatching { method.invoke(meta, Key.key(item.itemModel)) }
                    .onFailure { warningS("Failed to set item-model '${item.itemModel}' for '${item.id}': ${it.message}") }
            }
        }
        stack.itemMeta = meta
        return finalize(stack, item)
    }

    /** 写入 ChoTenFuns NBT 标识 (受 item-predicate.write-builtin-id 控制) */
    private fun finalize(stack: ItemStack, item: ChoTenItem): ItemStack {
        if (!ItemTagKeys.writeBuiltinId) return stack
        return runCatching {
            val tag = stack.getItemTag()
            tag.putDeep(ItemTagKeys.ITEM_ID, item.fullId)
            tag.saveTo(stack)
        }.getOrElse {
            warningS("Failed to write ItemTag for '${item.id}': ${it.message}")
            stack
        }
    }

    /** 按 ID 构建物品 (兼容带/不带命名空间) */
    fun buildItem(id: String, player: Player? = null): ItemStack? = get(id)?.let { buildItem(it, player) }

    /** 从已有 ItemStack 识别对应的 ChoTenItem 定义 */
    fun matchItem(stack: ItemStack): ChoTenItem? = stack.getChoTenId()?.let { get(it) }
}
