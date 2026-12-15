plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "io.github.jiang990.mimir"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.jiang990.mimir"
        minSdk = 26
        targetSdk = 35
        versionCode = 108
        versionName = "0.11.5"
    }

    lint {
        // 未使用代码/资源由 CI 的 tools/check_lint_unused.py 判定（解析 lint-results-debug.xml），
        // 这里只要求 lint 一定产出报告，不让它在 assemble 阶段直接中断构建。
        abortOnError = false
        checkReleaseBuilds = false
        xmlReport = true
        htmlReport = false
    }

    // JVM 单测里 HttpGatewayServer 只用到 SystemClock.elapsedRealtime() 与 android.util.Log，
    // 用默认返回值即可跑起真实监听；AndroidKeyStore / Keystore 仍不可用（测试用 TokenStore 反射注入令牌）。
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    signingConfigs {
        // 固定 debug 密钥（随仓库提交）：GitHub Actions runner 每次都是新机器，
        // 默认的 ~/.android/debug.keystore 每次重建，签名会变导致无法覆盖安装。
        // 改用仓库里这把固定密钥后，所有构建签名一致，可以直接盖装。
        getByName("debug") {
            storeFile = file("mimir-debug.jks")
            storePassword = "mimir-debug"
            keyAlias = "mimir"
            keyPassword = "mimir-debug"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // AGP 8.x 仍支持 kotlinOptions；等切到 Kotlin 2.1 再迁移 compilerOptions DSL
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // Ktor / coroutines 会带入这些重复的 META-INF 文件
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
            excludes += "/META-INF/DEPENDENCIES"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // 显式声明：statusBarsPadding / LazyColumn / verticalScroll 都来自 foundation，避免只靠 material3 传递依赖
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Ktor 3.x + CIO：比 Netty 轻，Android 上启动快、依赖少
    implementation("io.ktor:ktor-server-core:3.0.1")
    implementation("io.ktor:ktor-server-cio:3.0.1")

    // libsu：Root 后端（uid 0）
    implementation("com.github.topjohnwu.libsu:core:5.2.2")

    // Shizuku：Binder 探测（pingBinder）与 uid 2000 后端；provider 负责注册 ShizukuProvider
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
}

// CI 只执行 gradle assembleDebug / lintDebug，不单独跑 test 任务；
// 把 JVM 单测挂到 assembleDebug 前置，让 HTTP 韧性回归随每次构建执行，失败则不出包。
tasks.matching { it.name == "assembleDebug" }.configureEach {
    dependsOn("testDebugUnitTest")
}
