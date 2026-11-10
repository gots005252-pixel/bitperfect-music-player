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
        versionCode = 150
        versionName = "1.1"
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") } // 古い 32bit 機・Chromebook にも入るように
        // ライブラリ（Google Play 開発者サービスなど）に含まれる、アプリが対応していない言語の文字を入れない（容量削減）
        resourceConfigurations += listOf("en", "ja", "es", "fr", "de", "pt", "it", "zh-rCN", "zh-rTW", "zh-rHK", "zh", "ko", "hi", "bn", "ur", "ar", "fa", "iw", "he",
            "tr", "ru", "uk", "pl", "cs", "ro", "hu", "el", "nl", "sv", "da", "nb", "no", "fi", "in", "id", "ms", "vi", "th", "tl", "fil", "sw")
        // 起動時の広告（AdMob）。自分の ID は GitHub のリポジトリ変数 ADMOB_APP_ID・ADMOB_OPEN_AD_UNIT に入れる。
        // 無ければ Google のテスト用 ID（テスト広告が出るだけで収益は発生しない）
        val admobApp = System.getenv("ADMOB_APP_ID")?.takeIf { it.isNotBlank() } ?: "ca-app-pub-3940256099942544~3347511713"
        val admobUnit = System.getenv("ADMOB_OPEN_AD_UNIT")?.takeIf { it.isNotBlank() } ?: "ca-app-pub-3940256099942544/9257395921"
        manifestPlaceholders["admobAppId"] = admobApp
        buildConfigField("String", "ADMOB_OPEN_AD_UNIT", "\"$admobUnit\"")
        // Genius の API の鍵（曲のページを探すだけ。歌詞の本文は取らない）。GitHub のリポジトリの秘密 GENIUS_ACCESS_TOKEN に入れる
        buildConfigField("String", "GENIUS_TOKEN", "\"${System.getenv("GENIUS_ACCESS_TOKEN")?.trim().orEmpty()}\"")
        buildConfigField("boolean", "ADMOB_TEST", (admobApp.startsWith("ca-app-pub-3940256099942544")).toString())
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
        buildConfig = true
    }
    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin", "kotlin-tooling-metadata.json")
        // 歌詞の訳の部品（libtranslate_jni.so、1 つ 12〜17 MB）を APK の中で圧縮する（インストール時に展開。APK が約 26 MB 小さくなる）
        jniLibs.useLegacyPackaging = true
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
    // 起動時の広告（Google AdMob のアプリ起動広告）
    implementation("com.google.android.gms:play-services-ads:23.6.0")
    // ジャケット・歌詞カードの写真から文字を読む（端末内で処理。日本語・英語）。読み取り用のデータ（約 30MB）はアプリに入れず、
    // Google Play 開発者サービスが端末に 1 回だけ用意する（ほかのアプリと共用。アプリの容量を小さくするため）
    implementation("com.google.android.gms:play-services-mlkit-text-recognition-japanese:16.0.1")
    // ジャケットのバーコード（JAN・UPC）を読む画面（Google Play 開発者サービスが用意。カメラの許可は不要）
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // 歌詞の訳：言語の判定（Play 開発者サービス提供・非同梱）と端末内の翻訳（翻訳データは初回に言語ごとにダウンロード）
    implementation("com.google.android.gms:play-services-mlkit-language-id:17.0.0")
    implementation("com.google.mlkit:translate:17.0.3")
}
