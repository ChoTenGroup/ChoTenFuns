package io.github.zzzyyylllty.chotenfun.menu

import org.bukkit.NamespacedKey
import org.bukkit.inventory.meta.ItemMeta
import org.yaml.snakeyaml.Yaml
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UiIconsTest {
    @Test fun `item model setter uses Paper NamespacedKey signature`() {
        var assigned: NamespacedKey? = null
        val meta = Proxy.newProxyInstance(ItemMeta::class.java.classLoader, arrayOf(ItemMeta::class.java)) { _, method, args ->
            when (method.name) {
                "setItemModel" -> { assigned = args!![0] as NamespacedKey; null }
                else -> error("Unexpected meta operation ${method.name}")
            }
        } as ItemMeta
        MenuItemFactory.applyItemModel(meta, UiIcons.model("energy"))
        assertEquals(NamespacedKey("kangelicon", "gui/chotenfun/energy"), assigned)
    }

    @Test fun `fixed controls have matching assets and real item templates retain their appearance`() {
        val keys = listOf("border", "info", "category", "prev-page-on", "prev-page-off", "next-page-on",
            "next-page-off", "close", "back", "recipe-type", "recipe-missing", "energy", "status-idle",
            "status-running", "status-no-power", "status-no-input", "status-output-full", "status-blocked",
            "status-error", "pause-running", "pause-paused", "auto-output-on", "auto-output-off")
        for (key in keys) {
            val icon = assertNotNull(UiIcons.forTemplate(key), key)
            assertNotNull(javaClass.classLoader.getResource("craftengine/kangelicon/resourcepack/assets/kangelicon/items/gui/chotenfun/$icon.json"), key)
        }
        listOf("item", "item-display", "recipe-slot", "recipe-result").forEach { assertNull(UiIcons.forTemplate(it), it) }
        assertTrue(UiIcons.forTemplate("auto-output-on") != UiIcons.forTemplate("auto-output-off"))
        assertTrue(UiIcons.forTemplate("prev-page-on") != UiIcons.forTemplate("prev-page-off"))
    }

    @Test fun `all declared bundled menu models resolve to generated modern item definitions`() {
        val paths = listOf("guide/main.yml", "guide/category.yml", "guide/item.yml", "machine/default.yml", "cargo/terminal.yml")
        for (path in paths) {
            val root = Yaml().load<Map<String, Any>>(javaClass.classLoader.getResourceAsStream("menus/$path")!!)
            val items = root["items"] as Map<*, *>
            for ((id, declaration) in items) {
                val model = (declaration as Map<*, *>)["item-model"] as? String ?: continue
                assertTrue(model.startsWith(UiIcons.PREFIX), "$path:$id")
                val name = model.removePrefix(UiIcons.PREFIX)
                assertNotNull(javaClass.classLoader.getResource("craftengine/kangelicon/resourcepack/assets/kangelicon/items/gui/chotenfun/$name.json"), "$path:$id")
            }
        }
    }
}
