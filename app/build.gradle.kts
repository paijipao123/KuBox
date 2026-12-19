plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "simple.hook.kubox"
    compileSdk = 34

    defaultConfig {
        applicationId = "simple.hook.kubox"
        minSdk = 26
        targetSdk = 34
        versionCode = 22
        versionName = "0.3.9"
    }

    buildTypes {
        release {
            // LSPosed 模块不开混淆,保证反射/类名定位完整。
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 个人自用模块:debug 签名使 release 产物可直接安装。
            signingConfig = signingConfigs.getByName("debug")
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
            excludes += setOf(
                // 注意:不能排除 META-INF/**,现代 API 的 META-INF/xposed/* 在其中
                "**.kotlin_module",
                "kotlin/**",
                "kotlin-tooling-metadata.json"
            )
        }
    }
}

dependencies {
    // 编译期依赖:libxposed API 102(不打包进 APK)。UI 全用框架控件,无其它依赖。
    compileOnly(libs.libxposed.api)
}
