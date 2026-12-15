plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ai.deepseek.dsh.android"
    compileSdk = 35
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "ai.deepseek.dsh.android"
        minSdk = 28
        targetSdk = 35
        versionCode = 2
        versionName = "0.1.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "DEFAULT_HOST_URL", "\"http://127.0.0.1:3080\"")
    }

    /**
     * 固定签名配置。
     *
     * 默认的 debug 签名路径由 AGP 隐式决定，换机器 / 换 SDK 目录后会变成另一把
     * 密钥，导致 `adb install -r` 报 INSTALL_FAILED_UPDATE_INCOMPATIBLE。
     * 这里把 keystore 显式钉死在工程的 `keystore/` 下，release 与 debug 共用，
     * 保证任何一次构建出的 APK 都能覆盖安装同一份。
     */
    signingConfigs {
        create("fixed") {
            // 直接用本机既有的 debug.keystore：设备上当前安装的包就是这把 key
            // 签的，沿用它才能 `install -r` 覆盖安装而不必卸载。
            storeFile = file("${System.getProperty("user.home")}/.android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("fixed")
        }
        debug {
            isDebuggable = true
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
        buildConfig = true
        viewBinding = true
    }
    packaging {
        resources.excludes += setOf("META-INF/*")
        // app-uid 原生运行时：node/python 以 lib*.so 打进 jniLibs，系统安装时解压到
        // nativeLibraryDir（0755 / apk_data_file，untrusted_app 可 exec——Android 10+
        // W^X 只禁 app_data_file）。默认的 useLegacyPackaging=false 会让库留在 APK 内
        // 不落盘，exec 就无从谈起，必须强制解压。
        jniLibs { useLegacyPackaging = true }
    }
    androidResources {
        // VFS 镜像必须是原始 gzip 字节；aapt 默认会解压 .gz 并改名，导致 Worker 加载失败。
        noCompress += listOf("gz", "tar")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // 移植 Shizuku 的无线调试 ADB 协议栈：bouncycastle 用于生成 adbd 认可的自签证书。
    // 三个 jar 均已在本地 Gradle 缓存中，离线构建不需要额外下载。
    implementation("org.bouncycastle:bcprov-jdk18on:1.77")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.77")
    implementation("org.bouncycastle:bcutil-jdk18on:1.77")
}







