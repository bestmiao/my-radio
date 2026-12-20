plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mm.radio"
    compileSdk = 35

    buildFeatures {
        buildConfig = true // 顶栏版本号读 BuildConfig.VERSION_NAME
    }

    defaultConfig {
        applicationId = "com.mm.radio"
        minSdk = 26
        targetSdk = 35
        versionCode = 29
        versionName = "1.0.28"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
        }
    }

    // APK 文件名：mx-<版本号>.apk（2026-12-08 用户要求，今后每个版本都如此）
    applicationVariants.all {
        val ver = versionName
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl)
                .outputFileName = "mx-$ver.apk"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            // lifecycle-common 与 annotation 两个 jar 都带同名 Kotlin 多平台元数据文件
            excludes += "nonJvmMain/**"
            excludes += "commonMain/**"
            excludes += "META-INF/kotlin-project-structure-metadata.json"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Media3 (ExoPlayer)：播放 HLS (.m3u8) 与 MP3/AAC 流
    implementation("androidx.media3:media3-exoplayer:1.7.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.7.1")
    implementation("androidx.media3:media3-session:1.7.1")
    // MediaStyle 用 media3-session 自带的 MediaStyleNotificationHelper，
    // 不再引 androidx.media（其 setMediaSession 类型对不上 platformToken）
}
