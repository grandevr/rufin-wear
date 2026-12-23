plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

fun setting(name: String) = providers.gradleProperty("rufinwear.$name").get()

android {
    namespace = "dev.rufinwear.mobile"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = setting("applicationId")
        minSdk = 26
        targetSdk = 36
        versionCode = setting("versionCode").toInt()
        versionName = setting("versionName")
        // What phones have; Conscrypt brings a library for each.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    signingConfigs.getByName("debug") {
        storeFile = rootProject.file("signing/debug.keystore"); storePassword = "android"
        keyAlias = "androiddebugkey"; keyPassword = "android"
    }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    testOptions.unitTests.isIncludeAndroidResources = true
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}"; pickFirsts += "/META-INF/{LICENSE,NOTICE}.md" } }
    buildTypes.getByName("release") {
        isMinifyEnabled = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "keep.pro")
        signingConfig = signingConfigs.getByName("debug")
    }
}

/** The watch app, which the phone app carries to install it. */
abstract class PackWatchApp : DefaultTask() {
    @get:InputFiles abstract val built: ConfigurableFileCollection
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction fun pack() {
        val apk = built.asFileTree.files.single { it.extension == "apk" }
        apk.copyTo(assets.get().file("watch.apk").asFile, overwrite = true)
    }
}

val watchApp = configurations.create("watchApp") { isCanBeConsumed = false; isTransitive = false }
androidComponents.onVariants { variant ->
    val pack = tasks.register<PackWatchApp>("pack${variant.name.replaceFirstChar(Char::uppercase)}WatchApp") { built.from(watchApp) }
    variant.sources.assets?.addGeneratedSourceDirectory(pack, PackWatchApp::assets)
}

dependencies {
    watchApp(project(":wear", "releaseApk"))
    // Without its SPAKE2, whose place com.flyfish233.crypto.spake2 here takes.
    implementation(libs.kadb) { exclude(group = "com.github.Flyfish233") }
    implementation(libs.kadb.mdns)
    implementation(libs.conscrypt)
    implementation(project(":relay"))
    implementation(libs.serialization.json)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play)
    implementation(libs.play.wearable)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.junit)
}

// Robolectric brings a Conscrypt for this computer, which the one for phones would hide.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach { exclude(group = "org.conscrypt", module = "conscrypt-android") }
