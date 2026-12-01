import java.time.Duration
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.gradle.jvm.tasks.Jar
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

@OptIn(ExperimentalKotlinGradlePluginApi::class)
kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    applyDefaultHierarchyTemplate {
        common {
            group("jvmCommon") {
                withAndroidTarget()
                withJvm()
            }
        }
    }

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val desktopMain by getting
        val desktopTest by getting

        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
        }

        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }

        val jvmCommonMain by getting {
            dependencies {
                implementation(libs.ktor.network.tls.certificates)
            }
        }

        androidMain.dependencies {
            implementation(compose.preview)
            implementation(libs.androidx.activity.compose)
            implementation(libs.kotlinx.coroutines.android)
        }

        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.logback.classic)
        }

        desktopTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.ktor.server.test.host)
        }
    }
}

fun resolveReleaseVersion(): String {
    val raw = (project.findProperty("kshareVersion") as? String)
        ?.trim()
        ?.removePrefix("v")
        ?.substringBefore("-")
        .orEmpty()
    return when {
        Regex("""\d+\.\d+\.\d+""").matches(raw) -> raw
        Regex("""\d+\.\d+""").matches(raw) -> "$raw.0"
        else -> "1.1.0"
    }
}

val ksharePackageVersion = resolveReleaseVersion()
val kshareVersionCode = (project.findProperty("kshareVersionCode") as? String)
    ?.trim()
    ?.toIntOrNull()
    ?: 2

android {
    namespace = "br.edu.fileshare"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "br.edu.fileshare"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = kshareVersionCode
        versionName = ksharePackageVersion
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

compose.desktop {
    application {
        // Entrypoint do aplicativo grafico Desktop (Cliente GUI)
        mainClass = "br.edu.fileshare.desktop.MainKt"

        val activeJavaHome = file(System.getProperty("java.home"))
        if (!activeJavaHome.resolve("bin/jlink").exists() && !activeJavaHome.resolve("bin/jlink.exe").exists()) {
            val jdk17Fallback = file("/usr/lib/jvm/java-17-openjdk-amd64")
            if (jdk17Fallback.resolve("bin/jlink").exists()) {
                javaHome = jdk17Fallback.absolutePath
            }
        }

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "KShare"
            packageVersion = ksharePackageVersion
            description = "Transferencia P2P de arquivos na rede local (FSAP/1.0)"
            vendor = "KShare Project"
            includeAllModules = true

            linux {
                shortcut = true
                menuGroup = "Network;FileTransfer;"
                appCategory = "Network"
                iconFile.set(project.file("src/desktopMain/resources/kshare-icon.png"))
            }
            windows {
                iconFile.set(project.file("src/desktopMain/resources/kshare-icon.ico"))
                dirChooser = true
                perUserInstall = true
                menu = true
                menuGroup = "KShare"
                shortcut = true
                upgradeUuid = "8f7a4f70-2e38-4b75-b2c8-9a4e7c10d402"
            }
            macOS {
                iconFile.set(project.file("src/desktopMain/resources/kshare-icon.icns"))
            }
        }
    }
}

// Task dedicada para executar o Servidor Desktop de forma independente (headless/CLI),
// atendendo ao requisito arquitetural 4.1 (separacao entre interface grafica e servico de rede).
tasks.register<JavaExec>("runDesktopServer") {
    group = "application"
    description = "Executa o servidor de rede Desktop de forma independente da interface grafica."
    mainClass.set("br.edu.fileshare.desktop.server.ServerMainKt")
    val desktopCompilation = kotlin.targets.getByName("desktop").compilations.getByName("main")
    classpath = files(
        desktopCompilation.output.allOutputs,
        configurations.getByName("desktopRuntimeClasspath")
    )
    standardInput = System.`in`
}

// Gera JAR executavel independente para o Servidor Desktop (Headless/CLI).
tasks.register<Jar>("packageDesktopServerJar") {
    group = "distribution"
    description = "Empacota o Servidor Desktop Independente em um JAR executavel."
    archiveBaseName.set("fileshare-server")
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes["Main-Class"] = "br.edu.fileshare.desktop.server.ServerMainKt"
    }
    val desktopCompilation = kotlin.targets.getByName("desktop").compilations.getByName("main")
    from(desktopCompilation.output.allOutputs)
    from({
        configurations.getByName("desktopRuntimeClasspath")
            .filter { it.name.endsWith(".jar") }
            .map { zipTree(it) }
    })
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/INDEX.LIST")
}

tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(10))
    testLogging {
        events(
            TestLogEvent.PASSED,
            TestLogEvent.SKIPPED,
            TestLogEvent.FAILED,
            TestLogEvent.STANDARD_ERROR,
        )
        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}

