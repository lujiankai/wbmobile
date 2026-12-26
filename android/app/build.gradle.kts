import java.util.Properties

plugins {
    id("com.android.application")
    // Flutter 的 Gradle 插件必须在 Android 插件之后应用
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    namespace = "com.ljk.wbmobile"
    compileSdk = 35
    // 不要 ndkVersion：本项目没有任何 C/C++ 编译，原生库都是预编译产物。
    // 模板默认会拉 flutter.ndkVersion（27.x，1GB+），在弱网下纯粹是浪费。
    // 将来真要编译 native 代码，再把 ndkVersion 加回来。

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "com.ljk.wbmobile"
        minSdk = 26
        // 与 1.5.x 线保持一致：targetSdk 停在 34。
        // targetSdk>=35 在 Android 15/16 上强制 edge-to-edge，adjustResize 失效、
        // 键盘盖住输入框；原生接管 insets 又会打乱 WebView 内的 safe-area。
        targetSdk = 34
        versionCode = 186
        versionName = "2.0.0-alpha84"

        // 注意：这里不要再写 ndk { abiFilters } —— 它和 --split-per-abi 冲突
        // （AGP 会直接报 "Conflicting configuration"）。
        // 发布用 --target-platform android-arm64，不拆分 ABI，避免 Flutter 为版本号加 2000。
    }

    signingConfigs {
        create("release") {
            // 签名口令不写进仓库：优先环境变量（WB_KEYSTORE_PASSWORD / WB_KEY_ALIAS / WB_KEY_PASSWORD），
            // 其次仓库外的 keystore.properties（已在 .gitignore；keystore.properties 与 keystore/ 同级）。
            val signingProps = Properties()
            val signingFile = rootProject.file("../keystore.properties")
            if (signingFile.exists()) signingFile.inputStream().use { signingProps.load(it) }
            val storePwd = System.getenv("WB_KEYSTORE_PASSWORD")
                ?: signingProps.getProperty("storePassword") ?: ""
            // Gradle 的 rootProject 是 android/ 这一层，签名放在工程根目录，
            // 所以这里要往上走一级
            storeFile = rootProject.file("../keystore/wbmobile.jks")
            storePassword = storePwd
            keyAlias = System.getenv("WB_KEY_ALIAS") ?: signingProps.getProperty("keyAlias") ?: "wbmobile"
            keyPassword = System.getenv("WB_KEY_PASSWORD") ?: signingProps.getProperty("keyPassword") ?: storePwd
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
        debug {
            // 与 release 同签名：可直接覆盖安装到已装 1.5.x 的机器上
            signingConfig = signingConfigs.getByName("release")
        }
    }

    packaging {
        // ★ 内置 node 是以 libnode.so 名义放进来的，必须解压到 nativeLibraryDir，
        //   只有那个目录可执行（Android 10 起应用数据目录禁止 exec）。
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    // Shizuku：api 提供门面，provider 提供授权用的 ContentProvider（Manifest 里已声明）
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}

flutter {
    source = "../.."
}
