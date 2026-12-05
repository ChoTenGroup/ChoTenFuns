package io.github.zzzyyylllty.chotenfun.util

import taboolib.common.platform.function.info
import taboolib.module.nms.MinecraftVersion
import taboolib.module.nms.MinecraftVersion.versionId

class VersionHelper {
    fun getVer(): Int {
        return versionId
    }
    val isUniversal: Boolean by lazy {
        MinecraftVersion.isUniversal
    }
    val isLi2CO3Premium by lazy {
        try {
            // 使用插件自身 ClassLoader, 确保能找到子模块注入的类
            val classInstance = Class.forName(
                "io.github.zzzyyylllty.chotenfun.premium.PremiumHelper",
                true,
                this::class.java.classLoader
            )
            (classInstance != null)
        } catch (e: ClassNotFoundException) {
            // premium 模块未安装属于正常情况, 记录一次 info 而非静默返回 false
            info("[ChoTenFuns] Premium module not found, running in standard mode")
            false
        } catch (e: Exception) {
            throw RuntimeException("An error occurred while enabling PremiumHelper.", e)
        }
    }
    fun isOrAbove12005(): Boolean{
        return versionId >= 12005
    }
    fun isLegacy(): Boolean{
        return versionId < 12005
    }
    fun isOrAbove12100(): Boolean{
        return versionId >= 12100
    }
    fun isOrAbove12101(): Boolean{
        return versionId >= 12101
    }
    fun isOrAbove12102(): Boolean{
        return versionId >= 12102
    }
    fun isOrAbove12103(): Boolean{
        return versionId >= 12103
    }
    fun isOrAbove12104(): Boolean{
        return versionId >= 12104
    }
    fun isOrAbove12105(): Boolean{
        return versionId >= 12105
    }
}