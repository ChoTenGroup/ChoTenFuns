package io.github.zzzyyylllty.chotenfun.cargo

import org.yaml.snakeyaml.Yaml
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CargoResourceTest {
    private val directions = setOf("north", "south", "east", "west", "up", "down")
    @Suppress("UNCHECKED_CAST")
    private fun yaml(path: String): Map<String, Any> = Yaml().load(javaClass.classLoader.getResourceAsStream(path)!!)

    @Test fun `every bundled cargo definition has a usable CE block and transport appearances match six directions`() {
        val root = yaml("craftengine/chotenfuns/configuration/blocks/cargo.yml")
        val items = root["items"] as Map<*, *>
        val supported = mutableSetOf<String>()
        for ((_, raw) in items) {
            val block = ((raw as Map<*, *>)["behavior"] as Map<*, *>)["block"] as Map<*, *>
            val behavior = block["behavior"] as Map<*, *>
            val id = behavior["cargo"] as String
            supported += id
            val directional = id.contains("point") || id.contains("chain") || id.contains("coordinate")
            if (directional) {
                val states = assertNotNull(block["states"] as? Map<*, *>, id)
                val facing = (states["properties"] as Map<*, *>)["facing"] as Map<*, *>
                assertEquals("6-direction", facing["type"], id)
                assertEquals(directions.toSet(), (states["appearances"] as Map<*, *>).keys.toSet(), id)
                assertEquals(directions.map { "facing=$it" }.toSet(), (states["variants"] as Map<*, *>).keys.toSet(), id)
            }
        }
        val folder = File(javaClass.classLoader.getResource("cargo")!!.toURI())
        val expected = folder.listFiles()!!.filter { it.extension == "yml" }
            .flatMap { Yaml().load<Map<String, Any>>(it.readText()).keys }.toSet()
        assertEquals(expected, supported)
    }

    @Test fun `blueprint and all management tools have item definitions and recipes`() {
        val root = yaml("craftengine/chotenfuns/configuration/items/cargo_tools.yml")
        val ids = setOf("cargo_blueprint", "cargo_configurator", "cargo_painter", "cargo_recorder").map { "chotenfuns:$it" }.toSet()
        assertEquals(ids, (root["items"] as Map<*, *>).keys.toSet())
        assertEquals(ids, (root["recipes"] as Map<*, *>).keys.toSet())
        assertTrue((root["items"] as Map<*, *>).values.all { (it as Map<*, *>)["model"] != null })
    }
}
