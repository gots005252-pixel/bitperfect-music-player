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
        // 37 にすると、裏から始めた再生（車につながったら続きを再生）を OS が無音にする（Android 17 の Background audio hardening）。版191
        targetSdk = 36
        versionCode = 196
        versionName = "1.4"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") } // 古い 32bit 機・Chromebook にも入るように
        // ライブラリ（Google Play 開発者サービスなど）に含まれる、アプリが対応していない言語の文字を入れない（容量削減）
        resourceConfigurations += listOf("en", "ja", "es", "fr", "de", "pt", "it", "zh-rCN", "zh-rTW", "zh-rHK", "zh", "ko", "hi", "bn", "ur", "ar", "fa", "iw", "he",
            "tr", "ru", "uk", "pl", "cs", "ro", "hu", "el", "nl", "sv", "da", "nb", "no", "fi", "in", "id", "ms", "vi", "th", "tl", "fil", "sw")
        // Genius の API の鍵（曲のページを探すだけ。歌詞の本文は取らない）。GitHub のリポジトリの秘密 GENIUS_ACCESS_TOKEN に入れる
        buildConfigField("String", "GENIUS_TOKEN", "\"${System.getenv("GENIUS_ACCESS_TOKEN")?.trim().orEmpty()}\"")
    }

    // MP3 の float 復号（minimp3）
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }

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
    testOptions.unitTests.all { it.testLogging.showStandardStreams = true }
    buildFeatures {
        compose = true
        buildConfig = true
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
    // ニュース番組の記事の本文の抜き出しと RSS の読み取り（OS には壊れた HTML を読む仕組みが無い）
    implementation("org.jsoup:jsoup:1.21.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    // MP3 エンコーダー（LAME の Java 移植、LGPL-2.1）。CD 取り込みで MP3 を選んだときだけ使う
    implementation("de.sciss:jump3r:1.0.5")
    // Android Auto の一覧と検索（OS 標準の MediaBrowserService には検索が無い）
    implementation("androidx.media:media:1.7.0")
    // 文字読み取りの部品を後から入れる仕組み（ModuleInstall）。広告ライブラリを外したので明示する（版182）
    implementation("com.google.android.gms:play-services-base:18.5.0")
    // ジャケット・歌詞カードの写真から文字を読む（端末内で処理。日本語・英語）。読み取り用のデータ（約 30MB）はアプリに入れず、
    // Google Play 開発者サービスが端末に 1 回だけ用意する（ほかのアプリと共用。アプリの容量を小さくするため）
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-japanese:16.0.1")
    // ジャケットのバーコード（JAN・UPC）を読む画面（Google Play 開発者サービスが用意。カメラの許可は不要）
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
