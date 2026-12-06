import java.net.HttpURLConnection
import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}
// sherpa-onnx (on-device speech recognition for Local live mode). The AAR (~50 MB) is downloaded once at build time.
val sherpaVersion = "2.0.3"
val sherpaAar = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaVersion.aar").asFile
val fetchSherpa by tasks.registering {
    outputs.file(sherpaAar)
    onlyIf { !sherpaAar.exists() || sherpaAar.length() < 1_000_000 }
    doLast {
        sherpaAar.parentFile.mkdirs()
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"
        val tmp = File(sherpaAar.parentFile, sherpaAar.name + ".part")
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 30_000; c.readTimeout = 120_000; c.instanceFollowRedirects = true
        c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        check(tmp.length() > 1_000_000) { "sherpa-onnx download looks incomplete" }
        tmp.renameTo(sherpaAar)
    }
}
tasks.named("preBuild") { dependsOn(fetchSherpa) }

val verCode = (project.findProperty("verCode") as String?)?.toIntOrNull() ?: 1
val verName = (project.findProperty("verName") as String?) ?: "1.0.0"

android {
    signingConfigs {
        create("release") {
            val ks = file("dev-signing.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "selfpatch123"
                keyAlias = "selfpatch"
                keyPassword = "selfpatch123"
            }
        }
    }

    namespace = "com.vani.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.vani.app"
        minSdk = 26
        targetSdk = 35
        versionCode = verCode
        versionName = verName
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    flavorDimensions += "dist"
    productFlavors {
        create("play") { dimension = "dist"; applicationIdSuffix = ".play"; buildConfigField("boolean", "ALL_PACKAGES", "false") }
        create("personal") { dimension = "dist"; buildConfigField("boolean", "ALL_PACKAGES", "true") }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
        buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    testOptions { unitTests.isReturnDefaultValues = true }
}
dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.vm)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons)
    implementation(libs.compose.tooling)
    implementation(libs.hilt.android); ksp(libs.hilt.compiler); implementation(libs.hilt.nav)
    implementation(libs.room.runtime); implementation(libs.room.ktx); ksp(libs.room.compiler)
    implementation(libs.datastore)
    implementation(libs.coroutines)
    implementation(libs.serialization)
    implementation(libs.okhttp)
    implementation(libs.porcupine)
    implementation(libs.tflite)
    implementation(libs.mlkit.text)
    implementation(files(sherpaAar))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
}
