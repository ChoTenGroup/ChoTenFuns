package io.github.zzzyyylllty.chotenfun.menu

import org.bukkit.Material
import org.bukkit.inventory.ItemStack

/** Fixed menu controls share the same pixel artwork; real inventory/recipe stacks stay intact. */
object UiIcons {
    const val PREFIX = "kangelicon:gui/chotenfun/"

    fun model(name: String): String = PREFIX + name

    fun apply(stack: ItemStack, name: String): ItemStack = stack.also {
        val meta = it.itemMeta ?: return@also
        MenuItemFactory.applyItemModel(meta, model(name), "ui-$name")
        it.itemMeta = meta
    }

    fun button(name: String, title: String, lore: List<String> = emptyList()): ItemStack =
        MenuItemFactory.build(MenuItemTemplate(id = "ui-$name", material = "PAPER", name = title,
            lore = lore, itemModel = model(name)), fallbackMaterial = Material.PAPER)

    /** Null means this template decorates a real item and must not replace its appearance. */
    fun forTemplate(id: String): String? = when (id) {
        "border" -> "panel"
        "info", "page-info", "terminal-info" -> "info"
        "category" -> "category"
        "close" -> "close"
        "back" -> "back"
        "prev-page", "prev-page-on" -> "prev"
        "prev-page-off" -> "prev_disabled"
        "next-page", "next-page-on" -> "next"
        "next-page-off" -> "next_disabled"
        "arrow" -> "next"
        "recipe-type" -> "craft"
        "recipe-missing", "unknown" -> "status_error"
        "energy" -> "energy"
        "progress", "progress-running", "progress-idle" -> "progress"
        "progress-off" -> "disabled"
        "status" -> "status_idle"
        "status-running" -> "status_running"
        "status-idle" -> "status_idle"
        "status-no-power" -> "status_no_power"
        "status-no-input" -> "status_no_input"
        "status-output-full" -> "status_output_full"
        "status-blocked" -> "status_blocked"
        "status-error" -> "status_error"
        "pause", "pause-running" -> "pause"
        "pause-paused" -> "play"
        "redstone" -> "redstone"
        "auto-output", "auto-output-off" -> "output_off"
        "auto-output-on" -> "output_on"
        else -> null
    }

    fun forMaterial(material: Material, title: String): String = when (material) {
        Material.BARRIER -> if (title.contains("清")) "clear" else "close"
        Material.ARROW -> if (title.contains("上") || title.contains("返回")) "prev" else "next"
        Material.LIGHT_GRAY_STAINED_GLASS_PANE -> "template"
        Material.GRAY_STAINED_GLASS_PANE, Material.BLACK_STAINED_GLASS_PANE -> "panel"
        Material.CHEST, Material.BARREL -> "storage"
        Material.CRAFTING_TABLE -> "craft"
        Material.MAP, Material.FILLED_MAP -> "blueprint"
        Material.SUNFLOWER -> "refresh"
        Material.PAPER -> "info"
        Material.COMPARATOR -> "limit"
        else -> "info"
    }
}
