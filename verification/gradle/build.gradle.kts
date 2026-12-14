plugins {
    kotlin("multiplatform") version "2.2.21-1.0.0"
    id("com.android.library") version "8.10.1"
}
val componentVersion = providers.gradleProperty("wechatVersion").orElse("1.1.3").get()
val verifyNativeModule = providers.gradleProperty("verifyNativeModule").orElse("false").get().toBoolean()
val kuiklyRenderFrameworkDir = providers.gradleProperty("kuiklyRenderFrameworkDir").orNull
kotlin {
    androidTarget()
    iosArm64()
    iosX64 { binaries.framework { baseName = "WechatConsumer"; if (verifyNativeModule) kuiklyRenderFrameworkDir?.let { linkerOpts("-F$it", "-framework", "OpenKuiklyIOSRender") } } }
    iosSimulatorArm64 { binaries.framework { baseName = "WechatConsumer"; if (verifyNativeModule) kuiklyRenderFrameworkDir?.let { linkerOpts("-F$it", "-framework", "OpenKuiklyIOSRender") } } }
    ohosArm64()
    sourceSets {
        val iosLoginShare = componentVersion.endsWith("-login-share")
        if (iosLoginShare) {
            // 单独消费 iOS 协议；其他平台继续编译含完整入口的原探针。
            commonMain { kotlin.setSrcDirs(emptyList<String>()) }
            androidMain { kotlin.srcDir("src/commonMain/kotlin") }
            ohosArm64Main { kotlin.srcDir("src/commonMain/kotlin") }
            iosMain { kotlin.srcDir("src/iosLoginShareMain/kotlin") }
            iosMain.dependencies { implementation("com.github.gycrosskit.wechat:wechat-kuikly:$componentVersion") }
        }
        commonMain.dependencies { implementation("com.github.gycrosskit.wechat:wechat-core:$componentVersion") }
        if (verifyNativeModule) {
            if (iosLoginShare) {
                androidMain { kotlin.srcDir("src/receiverCommon/kotlin") }
                ohosArm64Main { kotlin.srcDir("src/receiverCommon/kotlin") }
            } else {
                commonMain { kotlin.srcDir("src/receiverCommon/kotlin") }
            }
            commonMain.dependencies { implementation("com.github.gycrosskit.wechat:wechat-kuikly:$componentVersion") }
            androidMain { kotlin.srcDir("src/receiverAndroid/kotlin") }
        } else {
            ohosArm64Main.dependencies { implementation("com.github.gycrosskit.wechat:wechat-kuikly:$componentVersion") }
        }
    }
}
android { namespace = "io.github.gycrosskit.wechat.consumer"; compileSdk = 36; defaultConfig { minSdk = 24 } }
