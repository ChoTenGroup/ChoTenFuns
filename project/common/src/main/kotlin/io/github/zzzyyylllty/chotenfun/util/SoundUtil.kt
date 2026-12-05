package io.github.zzzyyylllty.chotenfun.util

import io.github.zzzyyylllty.chotenfun.ChoTenFun.config
import net.kyori.adventure.key.Key
import net.kyori.adventure.sound.Sound
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import taboolib.common.platform.function.submit
import taboolib.library.xseries.XSound.play

object SoundUtil {
    fun playSound(player: Player, soundName: String, source: Sound.Source, volume: Float, pitch: Float) {
        val action = Runnable {
            player.playSound(Sound.sound(
                Key.key(soundName),
                source,
                volume,
                pitch
            ))
        }
        // 主线程直接播放, 避免 1-tick 延迟; 其他线程调度到主线程执行
        if (Bukkit.isPrimaryThread()) {
            action.run()
        } else {
            submit { action.run() }
        }
    }

    fun playConfiguredSound(player: Player, soundName: String) {
        val split = config.getString("sounds.$soundName")?.trim()?.split(Regex("\\s+"))?.filter { it.isNotEmpty() } ?: return
        if (split.isEmpty()) return
        val sound = split[0]
        // Malformed config values must not crash the calling gameplay code:
        // fall back to defaults per component and warn once per call site.
        val volume = split.getOrNull(1)?.let { runCatching { it.toFloat() }.getOrNull() } ?: 1.0F
        val pitch = split.getOrNull(2)?.let { runCatching { it.toFloat() }.getOrNull() } ?: 1.0F
        val source = split.getOrNull(3)
            ?.let { runCatching { Sound.Source.valueOf(it.uppercase()) }.getOrNull() }
            ?: Sound.Source.MASTER
        playSound(player, sound, source, volume, pitch)
    }
}