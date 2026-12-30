plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "gg.ogzkl.musehand"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "gg.ogzkl.musehand"
        // 26: notification channels, startForegroundService and continued gestures (DESIGN.md "SDK levels").
        minSdk = 26
        targetSdk = 36
        versionCode = 169
        versionName = "15.13"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            vcsInfo.include = false
            ndk {
                abiFilters += "arm64-v8a"
            }
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    testOptions {
        // Robolectric screenshot tests need the merged resources.
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core"))
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation(project(":avatar"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation("com.squareup.okhttp3:okhttp-tls:5.4.0")
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    implementation("androidx.concurrent:concurrent-futures-ktx:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("com.google.zxing:core:3.5.4")
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

tasks.withType<Test>().configureEach {
    dependsOn(":avatar:buildHostPixel")
    inputs.files(rootProject.fileTree("avatar/build/host"))
    systemProperty("musehand.avatar.hostLibrary",
        rootProject.file("avatar/build/host/" + System.mapLibraryName("musepixel")).absolutePath)
}
