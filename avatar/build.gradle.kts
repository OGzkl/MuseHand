plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "gg.ogzkl.musehand.avatar"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.foundation)

    testImplementation(libs.junit4)
}

val pixelBash = providers.environmentVariable("MUSE_BASH").getOrElse("bash")
val fetchPixel = tasks.register<Exec>("fetchPixel") {
    commandLine(pixelBash, "fetch.sh", gradle.startParameter.isOffline.toString())
}

val buildHostPixel = tasks.register<Exec>("buildHostPixel") {
    dependsOn(fetchPixel)
    commandLine(pixelBash, "build-pixel.sh", "host", System.getProperty("java.home"))
}

val sdkPath = androidComponents.sdkComponents.sdkDirectory
val buildAndroidPixel = tasks.register<Exec>("buildAndroidPixel") {
    dependsOn(fetchPixel)
    commandLine(pixelBash, "build-pixel.sh", "jni", sdkPath.get().asFile.absolutePath)
}

android.sourceSets["main"].jniLibs.srcDir("build/jni")
tasks.named("preBuild") { dependsOn(buildAndroidPixel) }

tasks.withType<Test>().configureEach {
    dependsOn(buildHostPixel)
    inputs.files(layout.buildDirectory.dir("host").map { it.asFileTree })
    systemProperty("musehand.avatar.hostLibrary", layout.buildDirectory.file("host/" + System.mapLibraryName("musepixel")).get().asFile.absolutePath)
}
