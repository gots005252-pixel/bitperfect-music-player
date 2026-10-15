plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "jp.tokan.bitperfect"
    compileSdk = 37

    defaultConfig {
        applicationId = "jp.tokan.bitperfect"
        // Android 8.0 以上で動く。DAC 直結（BIT_PERFECT）は Android 14 以上でのみ有効（実行時に分岐）
        minSdk = 26
        targetSdk = 37
        versionCode = 57
        versionName = "1.1"
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") } // 古い 32bit 機・Chromebook にも入るように
    }

    // CI でビルドのたびに署名鍵が変わると上書きインストールできないため、固定鍵を使う（個人検証用）
    signingConfigs {
        create("fixed") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            // R8 で未使用コード・リソースを削除して APK を小さくする
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("fixed")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = false
    }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin", "kotlin-tooling-metadata.json")
    }
    // 新しい OS の API を古い OS で呼んでいないかをビルド時に検査（漏れがあればビルド失敗）
    lint {
        checkOnly += setOf("NewApi")
        abortOnError = true
        checkReleaseBuilds = false
    }
        dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    // MP3 エンコーダー（LAME の Java 移植、LGPL-2.1）。CD 取り込みで MP3 を選んだときだけ使う
    implementation("de.sciss:jump3r:1.0.5")
}
