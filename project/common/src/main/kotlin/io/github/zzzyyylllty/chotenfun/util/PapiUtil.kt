package io.github.zzzyyylllty.chotenfun.util

import io.github.zzzyyylllty.chotenfun.logger.severeS
import me.clip.placeholderapi.PlaceholderAPI
import org.bukkit.entity.Player
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 最多记录一次 PAPI 缺失日志, 之后静默返回原文 */
private val papiMissingLogged = AtomicBoolean(false)

/** 已记录过的 expansion 失败 (按异常类名), 防止每条文本都刷一次 severe 造成日志风暴;
 *  按类名而不是消息去重, 保证集合大小有界 (不会随消息内容无限增长)。 */
private val expansionFailuresLogged = ConcurrentHashMap.newKeySet<String>()

private fun logPapiMissingOnce() {
    if (papiMissingLogged.compareAndSet(false, true)) {
        severeS("PlaceholderAPI Not Found")
    }
}

/** 同一类异常只记录一次; 返回 true 表示本次应记日志。 */
private fun shouldLogExpansionFailure(ex: Throwable): Boolean =
    expansionFailuresLogged.add(ex.javaClass.name)

fun String.replacePlaceholderSafety(player: Player?): String {
    if (!DependencyHelper.papi) {
        logPapiMissingOnce()
        return this
    }
    return try {
        PlaceholderAPI.setPlaceholders(player, this)
    } catch (ex: NoClassDefFoundError) {
        logPapiMissingOnce()
        this
    } catch (ex: Throwable) {
        // Placeholder expansions run third-party code; a broken expansion must
        // not take down the calling feature. Return the original text.
        if (shouldLogExpansionFailure(ex)) {
            severeS("PlaceholderAPI expansion failed: ${ex.javaClass.simpleName}: ${ex.message}")
        }
        this
    }
}
fun List<String>.replacePlaceholderSafety(player: Player?): List<String> {
    if (!DependencyHelper.papi) {
        logPapiMissingOnce()
        return this
    }
    return try {
        PlaceholderAPI.setPlaceholders(player, this)
    } catch (ex: NoClassDefFoundError) {
        logPapiMissingOnce()
        this
    } catch (ex: Throwable) {
        if (shouldLogExpansionFailure(ex)) {
            severeS("PlaceholderAPI expansion failed: ${ex.javaClass.simpleName}: ${ex.message}")
        }
        this
    }
}