package io.github.zzzyyylllty.chotenfun.cargo

/** Old/plain-item saves may omit Paper bytes; corrupt snapshots also use the legacy key/count. */
internal fun <T> restoreCargoItem(bytes: ByteArray?, decode: (ByteArray) -> T?, fallback: () -> T?): T? {
    if (bytes == null || bytes.isEmpty()) return fallback()
    return runCatching { decode(bytes) }.getOrNull() ?: fallback()
}
