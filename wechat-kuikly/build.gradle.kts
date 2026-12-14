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
    iosX64()
    iosArm64()
    iosSimulatorArm64()
    ohosArm64()
    sourceSets.androidMain.dependencies { api("com.tencent.kuikly-open:core-render-android:${libs.versions.kuikly.get()}") }
    sourceSets {
        if (iosLoginShare) {
            // 两组 API 同名且互斥，页面请求队列与回调释放共用同一份源码。
            commonMain { kotlin.setSrcDirs(emptyList<String>()) }
            val fullMain by creating {
                dependsOn(commonMain.get())
                kotlin.srcDirs("src/commonMain/kotlin", "src/shared/kotlin")
            }
            androidMain { dependsOn(fullMain) }
            ohosArm64Main { dependsOn(fullMain) }
            iosMain { kotlin.srcDirs("src/iosLoginShareMain/kotlin", "src/shared/kotlin") }
        } else {
            commonMain { kotlin.srcDir("src/shared/kotlin") }
        }
        commonMain.dependencies {
            api(project(":wechat-core"))
            api(libs.kuikly.core)
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2-1.0.0")
        }
    }
}

android {
    namespace = "io.github.gycrosskit.wechat.kuikly"
    compileSdk = 36
    defaultConfig { minSdk = 24 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
