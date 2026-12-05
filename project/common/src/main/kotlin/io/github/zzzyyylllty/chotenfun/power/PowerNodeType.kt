package io.github.zzzyyylllty.chotenfun.power

/**
 * The topology role declared by an externally supplied CraftEngine block.
 *
 * HUB / BASIC_CONNECTOR 用距离边互联；GENERATOR / CAPACITOR / CONSUMER 同样用
 * 距离边接入电网（机器通过 consumer 角色取电，发电机电容为电网池供能/扩容）。
 * PLANAR / SOLID MATRIX 与 REMOTE 仍保留给未来的几何扩展。
 */
enum class PowerNodeType(
    val usesBasicDistanceEdges: Boolean
) {
    HUB(true),
    BASIC_CONNECTOR(true),
    PLANAR_MATRIX_CONNECTOR(false),
    SOLID_MATRIX_CONNECTOR(false),
    REMOTE_CONNECTOR(false),
    GENERATOR(true),
    CAPACITOR(true),
    CONSUMER(true),
    NONE(false);

    companion object {
        fun parse(value: String?): PowerNodeType {
            if (value == null) return NONE
            return values().firstOrNull { it.name.equals(value.trim().replace('-', '_'), ignoreCase = true) }
                ?: NONE
        }
    }
}
