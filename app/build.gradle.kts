import java.util.Properties

plugins {
    id("com.android.application")
}

// 本机私有默认值（local.properties 不入库）。开源仓库里不含任何真实地址或密码。
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.zytv.client"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        // ZYTV 是 DpadTV 的二次发行版：按上游要求换掉包名，和原版可以并存安装
        applicationId = "com.zytv.client"
        // hg_d 分支：红果短剧的上游核心（com.hongguo.api）用到 java.nio.file 等 Android 8.0 才有的接口，
        // 上游自己也是 minSdk 26。所以这个分支最低 Android 8.0（主线仍是 23 / Android 6.0）
        minSdk = 26
        targetSdk = 37
        versionCode = 202
        versionName = "2.2.0"
    }

    // release 签名从 local.properties 读（keystore 与密码都不入库）；
    // 没配置时退回未签名构建，不阻塞流水线
    // local.properties 的键用 zytv.*；旧的 dpadtv.* 仍然认
    fun prop(key: String): String? = localProps.getProperty("zytv.$key") ?: localProps.getProperty("dpadtv.$key")
    val ksPath = prop("keystore")
    val ksStorePass = prop("storePassword")
    val ksKeyAlias = prop("keyAlias")
    val ksKeyPass = prop("keyPassword")
    val hasSigning = !ksPath.isNullOrBlank() && !ksStorePass.isNullOrBlank() &&
        !ksKeyAlias.isNullOrBlank() && !ksKeyPass.isNullOrBlank() &&
        rootProject.file(ksPath).exists()

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = rootProject.file(ksPath)
                storePassword = ksStorePass
                keyAlias = ksKeyAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        debug {
            // local.properties 配了固定 keystore 时 debug 包也用它签名：
            // install-tv.sh / release.sh 都编 debug 包，换电脑后只要用同一把 keystore 就能直接覆盖安装，
            // 不会因为各台电脑自动生成的 ~/.android/debug.keystore 不同而签名对不上、被迫卸载丢数据
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
        release {
            optimization {
                enable = false
            }
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        // 上游 Java 源码按 17 写；desugaring 与上游一致（java.time 等在老系统上补齐）
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        buildConfig = true
    }

    // 加 -Pzytv.release=true 构建就不带"测试版"字样；平时构建默认是测试版
    defaultConfig {
        buildConfigField(
            "boolean",
            "TEST_BUILD",
            if (project.findProperty("zytv.release") == "true" || project.findProperty("dpadtv.release") == "true") "false" else "true",
        )
    }

    defaultConfig {
        buildConfigField("String", "DEFAULT_URL", "\"${(localProps.getProperty("zytv.defaultUrl") ?: localProps.getProperty("dpadtv.defaultUrl")) ?: ""}\"")
        // 媒体库刮削用的 TMDB Key：local.properties 里写 zytv.tmdbKey=…，装上就能用（App 里也能改）
        // 在线字幕（OpenSubtitles）：local.properties 里写 zytv.osKey=…
        buildConfigField("String", "OS_KEY", "\"${localProps.getProperty("zytv.osKey") ?: ""}\"")
        buildConfigField("String", "TMDB_KEY", "\"${localProps.getProperty("zytv.tmdbKey") ?: ""}\"")
        buildConfigField("String", "DEFAULT_PASSWORD", "\"${(localProps.getProperty("zytv.defaultPassword") ?: localProps.getProperty("dpadtv.defaultPassword")) ?: ""}\"")
    }

    packaging {
        resources {
            // smbj 带的 BouncyCastle 等库里重复的元数据文件
            excludes += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/DEPENDENCIES",
                "META-INF/INDEX.LIST",
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
            )
        }
    }

    testOptions {
        // 单元测试在 JVM 上跑：android.* 的桩方法返回默认值，不抛「not mocked」
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // 红果短剧上游核心的网络层与弹幕绘制（PathParser）所需
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.core:core:1.13.1")
    // 上游 ProgressiveVideoDataSource 用 @androidx.annotation.OptIn 标注 Media3 的 UnstableApi
    implementation("androidx.annotation:annotation-experimental:1.4.1")
    // 原生播放：ExoPlayer 对 HLS 的容错远好于 MediaPlayer，H.265 取决于 SoC 硬解
    implementation("androidx.media3:media3-exoplayer:1.9.4")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.4")
    // 哔哩哔哩：音视频分离的 DASH（Bili.kt 现场生成清单）
    implementation("androidx.media3:media3-exoplayer-dash:1.9.4")
    implementation("androidx.media3:media3-ui:1.9.4")
    // 二维码生成 + 手机端扫码解码（纯 Java，仅 core，不含 Android 集成包）
    implementation("com.google.zxing:core:3.5.3")
    // 手机端「扫码同步电视」：相机预览与逐帧分析；ScanActivity 继承 ComponentActivity 拿到 LifecycleOwner
    implementation("androidx.activity:activity:1.10.1")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")
    implementation("androidx.camera:camera-view:1.4.2")
    // 媒体库：局域网 / 网络共享
    implementation("com.hierynomus:smbj:0.14.0")          // SMB 2/3
    implementation("commons-net:commons-net:3.11.1")      // FTP / FTPS
    implementation("com.github.mwiede:jsch:0.2.22")       // SFTP（JSch 的维护分支）
    // FFmpeg 音频软解：DTS / DTS-HD / TrueHD / AC3 等电视解不了、又不能直出时由 App 自己解（Jellyfin 打包的 Media3 扩展）
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
