plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.hongguo.android"
    compileSdk = 36

    /**
     * 更新检查指向的仓库。优先级：`-PupdateRepository=` > 环境变量 `UPDATE_REPOSITORY` > 本项目仓库。
     *
     * CI 里用 `-PupdateRepository=${{ github.repository }}` 传入，fork 后无需改代码即可指向自己的发布页。
     */
    val updateRepository = providers.gradleProperty("updateRepository")
        .orElse(providers.environmentVariable("UPDATE_REPOSITORY"))
        .getOrElse("consoleaiden/hongguo-android")

    defaultConfig {
        applicationId = "com.hongguo.android"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("appVersionCode").orElse("67").get().toInt()
        versionName = providers.gradleProperty("appVersionName").orElse("0.9.4-beta.3").get()
        buildConfigField("String", "UPDATE_REPOSITORY", "\"$updateRepository\"")
        buildConfigField(
            "String",
            "UPDATE_MANIFEST_URL",
            "\"https://github.com/$updateRepository/releases/latest/download/update.json\"",
        )
        testInstrumentationRunner = "com.hongguo.android.HongguoTestRunner"
    }

    /**
     * 按 CPU 架构拆包：真机 arm64/armv7 + 模拟器 x86_64，另出一份 universal 兜底。
     * 默认关闭，CI 用 `-PabiSplits=true` 打开，本机调试仍是单包以便直接安装。
     */
    val abiSplits = providers.gradleProperty("abiSplits").orNull == "true"
    splits {
        abi {
            isEnable = abiSplits
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86_64")
            isUniversalApk = abiSplits
        }
    }

    signingConfigs {
        // CI 通过 Secrets 注入正式证书；缺失时回退 debug 证书，保证产物始终可直接安装。
        val ciStore = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
        if (!ciStore.isNullOrBlank() && file(ciStore).exists()) {
            create("ci") {
                storeFile = file(ciStore)
                storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").orNull
            }
        }
    }

    buildTypes {
        release {
            // Only the opt-in distribution build uses the historical installation certificate.
            val distribution = providers.gradleProperty("useDistributionSigning").orNull == "true"
            val ciStore = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
            signingConfig = when {
                !ciStore.isNullOrBlank() && file(ciStore).exists() -> signingConfigs.getByName("ci")
                distribution -> signingConfigs.getByName("debug")
                // 无正式证书时也用 debug 证书签名，否则产物无法安装。
                else -> signingConfigs.getByName("debug")
            }
            isDebuggable = false
            isMinifyEnabled = !distribution
            isShrinkResources = !distribution
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation(platform("androidx.compose:compose-bom:2025.08.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.08.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
