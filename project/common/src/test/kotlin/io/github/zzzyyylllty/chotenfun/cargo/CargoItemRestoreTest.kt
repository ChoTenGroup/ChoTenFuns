package io.github.zzzyyylllty.chotenfun.cargo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CargoItemRestoreTest {
    @Test fun `plain item without paper bytes restores legacy item and count`() {
        val result = restoreCargoItem<String>(null,
            decode = { error("missing bytes must not be decoded") },
            fallback = { "material:stone*64" })
        assertEquals("material:stone*64", result)
    }

    @Test fun `empty bytes restore legacy item`() {
        assertEquals("legacy", restoreCargoItem(byteArrayOf(),
            decode = { error("empty bytes must not be decoded") }, fallback = { "legacy" }))
    }

    @Test fun `valid snapshot takes priority without rebuilding metadata`() {
        val bytes = byteArrayOf(1, 2, 3)
        assertEquals("named-enchanted-stack", restoreCargoItem(bytes,
            decode = { assertEquals(bytes.toList(), it.toList()); "named-enchanted-stack" },
            fallback = { error("valid full item must not be rebuilt") }))
    }

    @Test fun `corrupt snapshot falls back without aborting inventory loading`() {
        assertEquals("legacy", restoreCargoItem(byteArrayOf(9),
            decode = { throw IllegalArgumentException("bad snapshot") }, fallback = { "legacy" }))
        assertEquals("legacy", restoreCargoItem(byteArrayOf(9), decode = { null }, fallback = { "legacy" }))
    }

    @Test fun `unresolvable legacy item can be skipped without aborting later items`() {
        assertNull(restoreCargoItem<String>(null, decode = { "unexpected" }, fallback = { null }))
        val loaded = listOf<ByteArray?>(null, byteArrayOf(1)).mapNotNull { bytes ->
            restoreCargoItem(bytes, decode = { "next item" }, fallback = { null })
        }
        assertEquals(listOf("next item"), loaded)
    }
}
