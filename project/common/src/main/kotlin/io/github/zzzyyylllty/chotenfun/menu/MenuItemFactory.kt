package io.github.zzzyyylllty.chotenfun.menu

import io.github.zzzyyylllty.chotenfun.item.ItemKey
import io.github.zzzyyylllty.chotenfun.logger.warningS
import io.github.zzzyyylllty.chotenfun.util.minimessage.legacyToMiniMessage
import io.github.zzzyyylllty.chotenfun.util.toComponent
import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta

/** 文本占位符表 (`%key%` -> value)。 */
typealias Placeholders = Map<String, String>

/**
 * 菜单物品构建器: 把 [MenuItemTemplate] (菜单文件里的 `items` 声明) 变成真实 [ItemStack]。
 *
 * ## 支持的来源 (按 `material` 字段写法)
 *  - `material:diamond` / `diamond` -> 原版材质
 *  - `chotenfuns:ruby_chip`         -> 本插件物品 (走 ItemManager, 带 NBT 标识)
 *  - `itemsadder:ruby_sword`        -> 外部物品源 (ItemBridge)
 *  - `#minecraft:wool`              -> 物品标签 (取第一个可构建材质)
 *
 * ## item-model (1.21.2+)
 * `item-model: "chotenfuns:item/gui/back"` 通过反射调用 `ItemMeta#setItemModel(Key)`,
 * 因此低版本服务端不会因为缺少该方法而崩溃 —— 只记一条 warning 并回退到
 * CustomModelData。这与 [io.github.zzzyyylllty.chotenfun.item.ItemManager] 的策略一致。
 *
 * ## 占位符
 * 文本在构建时按调用方传入的占位符表替换 (`%page%` / `%max%` / `%count%` /
 * `%machine%` / `%status%` ...), 未提供的占位符原样保留。
 */
object MenuItemFactory {

    /** `setItemModel(Key)` 方法的反射缓存 (只查找一次)。 */
    @Volatile
    private var itemModelMethod: java.lang.reflect.Method? = null

    /** 是否已确认该服务端不支持 item-model (避免反复告警)。 */
    @Volatile
    private var itemModelUnavailable = false

    /** `Damageable#setDamage(int)` 方法的反射缓存 (只查找一次)。 */
    @Volatile
    private var damageMethod: java.lang.reflect.Method? = null

    /** `Damageable` 类缓存 (instanceof 判断用, 避免每次调用 Class.forName)。 */
    @Volatile
    private var damageableClass: Class<*>? = null

    /** 是否已确认该服务端不支持 setDamage (避免反复告警)。 */
    @Volatile
    private var damageUnavailable = false

    // ------------------------------------------------------------------ //
    // 构建
    // ------------------------------------------------------------------ //

    /**
     * 按模板构建物品。
     *
     * @param template 声明
     * @param placeholders 文本占位符 (`%key%` -> value)
     * @param player 用于解析外部物品源中的玩家相关占位 (可为 null)
     * @param fallbackMaterial 模板 `material` 无法构建时的兜底材质
     */
    fun build(
        template: MenuItemTemplate,
        placeholders: Placeholders = emptyMap(),
        player: Player? = null,
        fallbackMaterial: Material = Material.STONE,
    ): ItemStack {
        val stack = buildBase(template, player) ?: ItemStack(fallbackMaterial)
        return apply(stack, template, placeholders)
    }

    /** 只按材质构建底物 (不带名字/lore); 失败返回 null。 */
    private fun buildBase(template: MenuItemTemplate, player: Player?): ItemStack? {
        val raw = template.material.trim()
        if (raw.isEmpty()) return null

        // 1) 物品标签: 取第一个可构建的成员
        if (raw.startsWith("#")) {
            return buildFromTag(raw) ?: run {
                warningS("Menu item '${template.id}': tag '$raw' is not buildable, fallback to STONE")
                null
            }
        }

        // 2) 带前缀 (或裸 id) 的统一 key 解析
        ItemKey.parse(raw)?.let { key ->
            val built = runCatching { key.build(1, player) }.getOrNull()
            if (built != null) return built
            // 明确是未知 key (拼错的前缀) 时告警一次, 便于发现配置笔误
            if (key is ItemKey.Unknown) {
                warningS("Menu item '${template.id}': unknown item key '$raw' (fallback to STONE)")
            }
        }

        // 3) 纯原版材质名 (大小写不敏感)
        Material.matchMaterial(raw)?.let { return ItemStack(it) }
        return null
    }

    /** `#namespace:tag` -> 该标签下第一个能构建的材质。 */
    private fun buildFromTag(raw: String): ItemStack? {
        val body = raw.removePrefix("#")
        val full = if (body.contains(':')) body else "minecraft:$body"
        val namespaced = runCatching {
            NamespacedKey(full.substringBefore(':'), full.substringAfter(':'))
        }.getOrNull() ?: return null
        val tag = runCatching {
            org.bukkit.Bukkit.getTag(org.bukkit.Tag.REGISTRY_ITEMS, namespaced, Material::class.java)
        }.getOrNull() ?: return null
        return tag.values
            .asSequence()
            .filter { it.isItem && !it.isAir }
            .map { ItemStack(it) }
            .firstOrNull()
    }

    /**
     * 应用名称/描述/数值到已构建的物品上。
     *
     * 文本走 MiniMessage (`legacyToMiniMessage` 兼容 `&c` 与 `§c`)。
     * 名称与描述一律关闭斜体 (与原 `MenuIcons` 的行为保持一致)。
     */
    fun apply(
        stack: ItemStack,
        template: MenuItemTemplate,
        placeholders: Placeholders = emptyMap(),
    ): ItemStack {
        val meta = stack.itemMeta ?: return stack

        // 名字与 lore: 先占位符, 再 MiniMessage
        if (template.name.isNotBlank()) {
            meta.displayName(noItalic(render(template.name, placeholders)))
        }
        if (template.lore.isNotEmpty()) {
            meta.lore(template.lore.map { noItalic(render(it, placeholders)) })
        }

        // 数值
        if (template.amount > 1) {
            stack.amount = template.amount.coerceAtMost(stack.maxStackSize.coerceAtLeast(1))
        }
        template.customModelData?.let { cmd ->
            runCatching { meta.setCustomModelData(cmd) }
                .onFailure { warningS("custom-model-data not supported for '${template.id}' (${it.message})") }
        }
        if (template.unbreakable) runCatching { meta.isUnbreakable = true }
        if (template.glint) runCatching { meta.setEnchantmentGlintOverride(true) }
        if (template.damage > 0) {
            // 状态分档: 靠耐久损耗值切换资源包贴图 (1.21.2+ 也可用 item-model)
            applyDamage(meta, template.damage)
        }
        val chosenModel = template.itemModel?.takeIf { it.isNotBlank() }
            ?: UiIcons.forTemplate(template.id)?.let(UiIcons::model)
        chosenModel?.let { applyItemModel(meta, it, template.id) }

        stack.itemMeta = meta
        return stack
    }

    /** 在已有物品上设置 item-model (动态图标分档时用)。 */
    fun applyItemModel(meta: ItemMeta, model: String, label: String = "menu") {
        val method = itemModelMethod ?: run {
            if (itemModelUnavailable) return
            val found = runCatching {
                ItemMeta::class.java.getMethod("setItemModel", NamespacedKey::class.java)
            }.getOrNull() ?: runCatching {
                ItemMeta::class.java.getMethod("setItemModel", Key::class.java)
            }.getOrNull()
            if (found == null) {
                itemModelUnavailable = true
                warningS("item-model is not supported on this server (needs 1.21.2+); '$label' falls back to custom-model-data")
                return
            }
            itemModelMethod = found
            found
        }
        runCatching {
            val argument = if (method.parameterTypes.single() == NamespacedKey::class.java) {
                requireNotNull(NamespacedKey.fromString(model)) { "Invalid item model: $model" }
            } else Key.key(model)
            method.invoke(meta, argument)
        }.onFailure { warningS("Failed to set item-model '$model' on '$label': ${it.message}") }
    }

    /** 耐久损耗值 (用于资源包 durability 模型); 探针式反射, 类/方法均缓存。 */
    private fun applyDamage(meta: ItemMeta, damage: Int) {
        if (damageUnavailable) return
        val cls = damageableClass ?: run {
            val found = runCatching { Class.forName("org.bukkit.inventory.meta.Damageable") }.getOrNull()
            if (found == null) { damageUnavailable = true; return }
            damageableClass = found
            found
        }
        if (!cls.isInstance(meta)) return
        val method = damageMethod ?: run {
            val found = runCatching { cls.getMethod("setDamage", Int::class.javaPrimitiveType) }.getOrNull()
            if (found == null) {
                damageUnavailable = true
                warningS("damage is not supported on this server (Damageable#setDamage not found)")
                return
            }
            damageMethod = found
            found
        }
        runCatching { method.invoke(meta, damage) }
            .onFailure { warningS("damage is not supported on this server (${it.message})") }
    }

    /** 文本渲染: 占位符 -> MiniMessage (兼容 legacy `&`/`§`) + 关闭斜体。 */
    fun render(text: String, placeholders: Placeholders = emptyMap()): Component =
        noItalic(applyPlaceholders(text, placeholders).legacyToMiniMessage().toComponent())

    /** 仅替换占位符, 不做颜色解析。 */
    fun applyPlaceholders(text: String, placeholders: Placeholders): String {
        if (placeholders.isEmpty()) return text
        var out = text
        for ((key, value) in placeholders) {
            out = out.replace("%$key%", value)
        }
        return out
    }

    /** 关闭斜体 (标题/描述在菜单里一律正体)。 */
    fun noItalic(component: Component): Component =
        component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE)

    // ------------------------------------------------------------------ //
    // 便捷构造 (动态图标用: 代码里直接给材质 + 文本, 不必先造模板)
    // ------------------------------------------------------------------ //

    /**
     * 用代码给"原生图标"套上菜单文件里的外观声明。
     *
     * 语义: **菜单文件是外观的唯一真相** —— 运行时代码只决定"语义/状态",
     * 图标材质与文本优先取菜单配置; 菜单没配才用代码里的兜底文案。
     *
     * 例如机器进度图标: 代码知道进度 42%, 但材质/文案模板来自菜单文件的
     * `items.progress`, 因此服主不改代码就能换图标与描述。
     */
    fun decorate(
        stack: ItemStack,
        template: MenuItemTemplate?,
        placeholders: Placeholders = emptyMap(),
    ): ItemStack {
        if (template == null) return stack
        val meta = stack.itemMeta ?: return stack
        if (template.name.isNotBlank()) meta.displayName(noItalic(render(template.name, placeholders)))
        if (template.lore.isNotEmpty()) meta.lore(template.lore.map { noItalic(render(it, placeholders)) })
        template.customModelData?.let { runCatching { meta.setCustomModelData(it) } }
        if (template.glint) runCatching { meta.setEnchantmentGlintOverride(true) }
        val chosenModel = template.itemModel?.takeIf { it.isNotBlank() }
            ?: UiIcons.forTemplate(template.id)?.let(UiIcons::model)
        chosenModel?.let { applyItemModel(meta, it, template.id) }
        stack.itemMeta = meta
        return stack
    }

    /**
     * 取模板的材质 (无法构建时回退 [fallback])。
     *
     * 给"需要换材质但保留菜单配置名字"的动态图标用。
     */
    fun materialOf(template: MenuItemTemplate?, fallback: Material): Material {
        if (template == null) return fallback
        val raw = template.material.trim()
        if (raw.isEmpty()) return fallback
        if (raw.startsWith("#")) return buildFromTag(raw)?.type ?: fallback
        ItemKey.parse(raw)?.let { key ->
            runCatching { key.build(1) }.getOrNull()?.let { return it.type }
        }
        return Material.matchMaterial(raw) ?: fallback
    }
}
