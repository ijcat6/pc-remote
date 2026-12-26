import com.android.build.gradle.internal.api.BaseVariantOutputImpl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ==================== 项目基础配置（新项目只需改这里） ====================
val appName = "PcRemote"            // APK 文件名前缀（本地与 CI 通用）
val appId = "com.pcremote.app"
val defaultVersionCode = 1
val defaultVersionName = "2.2.0"
val enableViewBinding = false       // 用到 ViewBinding 时改为 true
// =========================================================================

android {
    namespace = appId
    compileSdk = 36

    defaultConfig {
        applicationId = appId
        minSdk = 33
        targetSdk = 36
        versionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: defaultVersionCode
        versionName = (project.findProperty("appVersionName") as String?) ?: defaultVersionName
    }

    // 仅保留中英文资源，大幅减小多语言体积
    androidResources {
        localeFilters += listOf("zh", "en")
    }

    signingConfigs {
        create("release") {
            // 优先读取 CI 传入的临时路径，其次兼容本地 app/release.jks
            val ksPath = System.getenv("KEYSTORE_FILE")
            val ksFile = if (!ksPath.isNullOrEmpty()) file(ksPath) else file("release.jks")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val relSign = signingConfigs.getByName("release")
            if (relSign.storeFile != null) {
                signingConfig = relSign
            }
        }
    }

    // 自动重命名输出 APK：Release 为 应用名-v版本号.apk，Debug 为 应用名-v版本号-debug.apk
    applicationVariants.all {
        val variant = this
        outputs.all {
            val output = this as BaseVariantOutputImpl
            val suffix = if (variant.buildType.name == "release") "" else "-${variant.buildType.name}"
            output.outputFileName = "${appName}-v${variant.versionName}${suffix}.apk"
        }
    }

    buildFeatures {
        viewBinding = enableViewBinding
        buildConfig = false
        resValues = false
        aidl = false
        renderScript = false
        shaders = false
    }

    packaging {
        dex {
            // false: Android 9+ 直接映射运行，省手机存储、启动更快（推荐）
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "kotlin/**"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions"
        )
    }
}

dependencies {
    // 零第三方依赖，仅使用 Android 13+ Framework 与 Kotlin 标准库
}
