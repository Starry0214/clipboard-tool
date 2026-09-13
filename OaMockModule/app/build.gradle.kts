import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
}

android {
    namespace = "com.tools.commutesync"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.tools.commutesync"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Xposed API 存根仅编译期使用（compileOnly），运行时由 LSPatch 提供真实实现，
    // 绝不可打进 APK——否则会与 LSPatch 的 de.robv.android.xposed.* 冲突。
    compileOnly(files("libs/xposed-api-stub.jar"))
}