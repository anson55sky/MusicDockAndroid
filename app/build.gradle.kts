plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ruic.musicdock"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ruic.musicdock"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "2.1.1-android"

        // 本地服务端口。与原项目保持一致，前端代码里写死的相对路径才能直接工作。
        buildConfigField("int", "LOCAL_PORT", "8765")
    }

    signingConfigs {
        // 固定使用工程内自带的 debug keystore（密码 android，别名 androiddebugkey）。
        // 不固定的话，keystore 在 ANDROID_USER_HOME 里，清理构建缓存后重建会换密钥，
        // 新包就装不上旧包（INSTALL_FAILED_UPDATE_INCOMPATIBLE）。
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            // 自用/侧载场景：复用 AGP 自动管理的 debug 签名，省去手动建 keystore。
            // 若要上架或分发，请换成自己的 signingConfig 并妥善保管 keystore。
            // 注意：keystore 不存在时 AGP 会自动生成到 ~/.android/debug.keystore。
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    }

    // 前端资源是无构建步骤的原生文件，不要压缩，否则 WebView 里可能出现异常
    androidResources {
        noCompress += listOf("html", "js", "css", "svg", "mp3", "lrc")
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")

    // 协程：替代原项目的 asyncio
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // HTTP 客户端：替代 httpx
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 音频标签读写：替代 mutagen
    implementation("net.jthink:jaudiotagger:3.0.1")

    // 说明：JSON 解析使用 Android 内置的 org.json，不引入额外库；
    //       本地 HTTP 服务基于 java.net.ServerSocket 自实现，不引入 Ktor/NanoHTTPD；
    //       曲库使用 SQLiteOpenHelper，不引入 Room（原项目本就是裸 SQL）。
}
