plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.library)
    `maven-publish`
}

val iosLoginShare = version.toString().endsWith("-login-share")

kotlin {
    applyDefaultHierarchyTemplate()
    androidTarget {
        publishLibraryVariants("release")
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11) }
    }
    jvm()
    iosX64()
    iosArm64()
    iosSimulatorArm64 { binaries.framework { baseName = "WechatCore" } }
    ohosArm64()
    sourceSets {
        if (iosLoginShare) {
            // 该版本只替换 iOS 的 API，Android、JVM、鸿蒙继续编译完整协议。
            commonMain { kotlin.setSrcDirs(listOf("src/shared/kotlin")) }
            val fullMain by creating {
                dependsOn(commonMain.get())
                kotlin.srcDir("src/commonMain/kotlin")
            }
            androidMain { dependsOn(fullMain) }
            jvmMain { dependsOn(fullMain) }
            ohosArm64Main { dependsOn(fullMain) }
            iosMain { kotlin.setSrcDirs(listOf("src/iosLoginShareMain/kotlin")) }
            commonTest { kotlin.setSrcDirs(emptyList<String>()) }
            androidUnitTest { kotlin.srcDir("src/commonTest/kotlin") }
            jvmTest { kotlin.srcDir("src/commonTest/kotlin") }
        } else {
            commonMain { kotlin.srcDir("src/shared/kotlin") }
        }
        androidMain.dependencies {
            implementation("com.tencent.mm.opensdk:wechat-sdk-android:6.8.40")

        }
        androidUnitTest.dependencies {
            implementation("org.robolectric:robolectric:4.16.1")
            implementation("com.tencent.kuikly-open:core-render-android:${libs.versions.kuikly.get()}")
        }
        androidUnitTest { kotlin.srcDir(rootProject.file("wechat-kuikly/src/androidMain/kotlin")) }
        commonTest.dependencies { implementation(kotlin("test")) }
        // JVM 测试用薄 Kuikly transport stub 执行实际 Module，避免复制取消协议。
        jvmTest {
            kotlin.srcDir(rootProject.file("wechat-kuikly/src/commonMain/kotlin"))
            kotlin.srcDir(rootProject.file("wechat-kuikly/src/shared/kotlin"))
            dependencies { implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2-1.0.0") }
        }
    }
}

android {
    namespace = "io.github.gycrosskit.wechat"
    compileSdk = 36
    defaultConfig { minSdk = 24 }
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
