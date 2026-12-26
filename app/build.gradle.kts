plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.jimmy0933.myplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jimmy0933.myplayer"
        minSdk = 30
        targetSdk = 35
        versionCode = 11076
        versionName = "1.1.76"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { compose = true }
    // The app itself is Chinese only; libraries bring some eighty languages.
    androidResources { localeFilters += listOf("en", "zh-rTW", "zh-rHK", "zh-rCN") }
    signingConfigs {
        create("actions") {
            val keystore = System.getenv("MYPLAYER_KEYSTORE_PATH")
            if (!keystore.isNullOrBlank()) {
                storeFile = file(keystore)
                storePassword = System.getenv("MYPLAYER_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("MYPLAYER_KEY_ALIAS")
                keyPassword = System.getenv("MYPLAYER_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            // Removes unused library code (mostly icons); see proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (!System.getenv("MYPLAYER_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("actions")
            }
        }
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.09.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")
    // Google Drive backup: sign-in/consent only; Drive REST calls use plain HTTP.
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    testImplementation("junit:junit:4.13.2")
    // Android's own org.json is only a stub in unit tests.
    testImplementation("org.json:json:20240303")
}
