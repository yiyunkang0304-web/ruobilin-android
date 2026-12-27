plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 固定签名：CI 从 GitHub Secrets 还原 keystore（环境变量 RB_KEYSTORE_FILE / RB_KEYSTORE_PASSWORD），
// 保证每次云端构建签名一致，后续版本可以直接覆盖安装与 App 内自更新；
// 本地没有该环境变量时回退默认 debug 签名（仅供本地调试）。
val fixedStorePath: String? = System.getenv("RB_KEYSTORE_FILE")?.takeIf { it.isNotBlank() && file(it).exists() }

android {
    namespace = "com.ruobilin.remote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ruobilin.remote"
        minSdk = 26
        targetSdk = 34
        versionCode = 50
        versionName = "3.29"
    }

    signingConfigs {
        if (fixedStorePath != null) {
            create("fixed") {
                storeFile = file(fixedStorePath)
                storePassword = System.getenv("RB_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("RB_KEY_ALIAS") ?: "ruobilin"
                keyPassword = System.getenv("RB_KEY_PASSWORD") ?: storePassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            if (fixedStorePath != null) signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            isMinifyEnabled = false
            if (fixedStorePath != null) signingConfig = signingConfigs.getByName("fixed")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.core:core:1.12.0")
}
