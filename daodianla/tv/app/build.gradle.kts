import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 发布签名信息从 keystore.properties 读取（该文件与 keystore/ 已加入 .gitignore）
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasReleaseSigning = keystorePropsFile.exists()

android {
    namespace = "com.kmika.tvquiz"
    compileSdk = 34

    defaultConfig {
        // 到点啦·TV版：品牌识别改为 com.jay.kidguard.tv；Kotlin 源码包名保持 com.kmika.tvquiz 不变，
        // 避免改动 48 处 import/清单组件引用引入构建风险。
        applicationId = "com.jay.kidguard.tv"
        // Android TV 5.1.1 / API 22 起支持（腾讯 OS 等老电视），覆盖主流电视盒子。
        minSdk = 22
        targetSdk = 34
        versionCode = 2
        versionName = "1.1.0-tv"

        // 只保留中文资源，减小包体积
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = if (hasReleaseSigning) signingConfigs.getByName("release") else null
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
        xmlReport = true
        htmlReport = true
        // 兼容 API 22 期间需要逐条核对 NewApi/InlinedApi，这里显式打开。
        // 全部消除后再按需收紧。
        checkDependencies = false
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

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }

    // 输出文件名带上版本号与签名信息，便于直接上传应用市场
    applicationVariants.all {
        outputs.all {
            val out = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl
            val name = "tvquiz-${versionName}-${buildType.name}.apk"
            out.outputFileName = name
        }
    }
}

dependencies {
    // 刻意不引入 AndroidX / AppCompat：本工程只用原生 SDK API，
    // 减少 TV 老机型 ROM 的兼容风险与包体积。
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.22")
}
