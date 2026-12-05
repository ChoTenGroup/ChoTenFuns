import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import io.izzel.taboolib.gradle.*
import io.izzel.taboolib.gradle.Basic
import io.izzel.taboolib.gradle.Bukkit
import io.izzel.taboolib.gradle.BukkitFakeOp
import io.izzel.taboolib.gradle.BukkitHook
import io.izzel.taboolib.gradle.BukkitUI
import io.izzel.taboolib.gradle.BukkitUtil
import io.izzel.taboolib.gradle.BukkitNMS
import io.izzel.taboolib.gradle.BukkitNMSUtil
import io.izzel.taboolib.gradle.BukkitNMSItemTag
import io.izzel.taboolib.gradle.BukkitNMSEntityAI
import io.izzel.taboolib.gradle.BukkitNMSDataSerializer
import io.izzel.taboolib.gradle.I18n
import io.izzel.taboolib.gradle.Metrics
import io.izzel.taboolib.gradle.MinecraftChat
import io.izzel.taboolib.gradle.MinecraftEffect
import io.izzel.taboolib.gradle.CommandHelper
import io.izzel.taboolib.gradle.Database
import io.izzel.taboolib.gradle.DatabasePlayer
import io.izzel.taboolib.gradle.Ptc
import io.izzel.taboolib.gradle.PtcObject


plugins {
    java
    id("io.izzel.taboolib") version "2.0.40"
    id("org.jetbrains.kotlin.jvm") version "2.2.0"
    kotlin("plugin.serialization") version "2.2.0"
    id("maven-publish")
}

allprojects {

    apply(plugin = "java")
    apply(plugin = "java-library")
    apply(plugin = "io.izzel.taboolib")
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "org.jetbrains.kotlin.plugin.serialization")
    apply(plugin = "maven-publish")
    taboolib {
        env {
            repoTabooLib = "https://repo.tabooproject.org/repository/releases"
            fileLibs = "libraries"
            fileAssets = "assets"
            enableIsolatedClassloader = false
            install(
                Basic, Bukkit, BukkitHook, BukkitNMSUtil, Database,
                CommandHelper, BukkitNMSItemTag, JavaScript, BukkitUI,
                BukkitUtil, Jexl, Metrics, DatabasePlayer, BukkitNMS, Kether,
                PtcObject, BukkitNMSDataSerializer
                // 不需要 Ptc
            )
        }
        version {
            taboolib = "6.3.0-8f586e4"
            coroutines = "1.8.1"
            // 跳过 Kotlin 加载
            skipKotlin = false
            // 跳过 Kotlin 重定向
            skipKotlinRelocate = false
            // 跳过 TabooLib 重定向
            skipTabooLibRelocate = false

        }
    }
    repositories {
        // CraftEngine 官方 snapshot 仓库 (26.9.2 目前仅发布 SNAPSHOT)
        maven("https://repo.momirealms.net/snapshots/")
        mavenCentral()
        maven {
            // 枫溪的仓库
            url = uri("https://nexus.maplex.top/repository/maven-public/")
            // TODO: 未验证该仓库是否支持 https; 确认支持后改用 https 并移除下面的 isAllowInsecureProtocol
            isAllowInsecureProtocol = true
        }
        maven("https://repo.gtemc.net/releases/")
        maven {
            name = "adyeshach"
            url = uri("https://repo.tabooproject.org/repository/releases/")
        }
        maven {
            name = "mythicmobs"
            url = uri("https://mvn.lumine.io/repository/maven-public/")
        }
        maven("https://repo.extendedclip.com/content/repositories/placeholderapi/")
        maven("https://repo.fancyinnovations.com/releases")
        maven("https://repo.codemc.org/repository/maven-public")
        maven("https://repo.rosewooddev.io/repository/public/")
        maven("https://repo.opencollab.dev/main/")
        maven("https://repo.oraxen.com/releases")
        maven("https://nexus.phoenixdevt.fr/repository/maven-public/")
        maven("https://jitpack.io")
        maven("https://r.irepo.space/maven/")
        maven("https://repo.auxilor.io/repository/maven-public/")
        maven("https://repo.hibiscusmc.com/releases/")
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.papermc.io/repository/maven-snapshots/")
    }

    dependencies {

        compileOnly("net.momirealms:craft-engine-core:26.11-SNAPSHOT")
        compileOnly("net.momirealms:craft-engine-bukkit:26.11-SNAPSHOT")
        compileOnly("net.momirealms:craft-engine-bukkit-proxy:26.11-SNAPSHOT")
        taboo("io.github.almighty-satan:XSeries:13.6.0+26.1")
        // ItemBridge 1.0.31: 与 Sertraline 3.13.0.0 使用同一版本, 保证双方对 Sertraline
        // provider 的行为一致。注意 1.0.31 移除了 Builder.onHookSuccess/onHookFailure,
        // 改用 detectSupportedPlugins(Consumer, BiConsumer, Predicate)。
        taboo("cn.gtemc:itembridge:1.0.31")
        compileOnly("me.clip:placeholderapi:2.12.2")
        compileOnly("com.google.code.gson:gson:2.10.1")
        implementation("net.kyori:adventure-text-serializer-legacy:4.19.0")
        implementation("net.kyori:adventure-api:4.19.0")
        implementation("net.kyori:adventure-text-minimessage:4.19.0")
        taboo("io.github.zzzyyylllty:EmbianComponent:1.0.5")
        implementation("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
        taboo("com.fasterxml.jackson.module:jackson-module-kotlin:2.16.1")
        taboo("com.fasterxml.jackson.core:jackson-databind:2.16.1")
        taboo("com.fasterxml.jackson.core:jackson-annotations:2.16.1")
        taboo("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.16.1")
        taboo("com.fasterxml.jackson.dataformat:jackson-dataformat-toml:2.16.1")
        taboo("top.maplex.arim:Arim:1.3.2")
        compileOnly("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
        // Sertraline 3.13.0.0 —— 可选软依赖, 编译期只取事件与 API 类型, 不打包 (运行时由 Sertraline 提供)。
        // 上游未发布到任何 Maven 仓库, 因此以 libs/Sertraline-3.13.0.0-api.jar 本地提供。
        // 未放置该 jar 时项目仍可编译: SertralineItemSource 全部走反射, 不引用其类型。
        compileOnly(files(rootProject.file("libs/Sertraline-3.13.0.0-api.jar")))
        compileOnly(kotlin("stdlib"))
        testImplementation(kotlin("test"))
        testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
        compileOnly(fileTree("libs"))

    }

    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
        compilerOptions {
            freeCompilerArgs.add("-Xskip-metadata-version-check")
        }
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }

}