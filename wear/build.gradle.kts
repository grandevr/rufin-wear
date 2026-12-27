import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun setting(name: String) = providers.gradleProperty("rufinwear.$name").get()

android {
    namespace = "dev.rufinwear.wear"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = setting("applicationId")
        minSdk = 30
        targetSdk = 36
        // Both apps share an application ID, so a store tells them apart by the version code.
        versionCode = 100_000 + setting("versionCode").toInt()
        versionName = setting("versionName")
    }
    // The published apps' key, which is not in the repository. Without it a build is signed with this computer's debug key.
    val published = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
        val key = Properties().apply { file.inputStream().use(::load) }
        signingConfigs.create("published") {
            storeFile = rootProject.file(key.getProperty("storeFile")); storePassword = key.getProperty("storePassword")
            keyAlias = key.getProperty("keyAlias"); keyPassword = key.getProperty("keyPassword")
        }
    }
    // The apps speak English only, so their libraries' words in other languages are dead weight.
    androidResources { localeFilters += "en" }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    // Kotlin's are for reflection and debuggers, neither of which is in here.
    packaging { resources.excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "**/*.kotlin_builtins", "DebugProbesKt.bin", "/play-services-*.properties") }
    buildTypes.getByName("release") {
        isMinifyEnabled = true
        isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = published ?: signingConfigs.getByName("debug")
    }
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            it.maxHeapSize = "2g"
            it.outputs.upToDateWhen { System.getenv("RUFIN_LIVE_URL") == null }
            it.testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
        }
    }
}

// What the phone tells never changes once it is here, which the compiler can't see in another module.
composeCompiler { stabilityConfigurationFiles.add(layout.projectDirectory.file("stable.conf")) }

// The phone app carries the release build.
val releaseApk = configurations.create("releaseApk") { isCanBeResolved = false }
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    artifacts.add(releaseApk.name, variant.artifacts.get(com.android.build.api.artifact.SingleArtifact.APK))
}

dependencies {
    implementation(project(":protocol"))
    implementation(libs.serialization.json)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    // For the way to the headphones when none are connected.
    implementation(libs.media3.ui)
    implementation(libs.work)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play)
    implementation(libs.play.wearable)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.wear.material3)
    implementation(libs.wear.foundation)
    implementation(libs.wear.navigation)
    implementation(libs.wear.ambient)
    implementation(libs.wear.input)
    implementation(libs.wear.remote)
    implementation(libs.tiles)
    implementation(libs.protolayout.material3)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(project(":relay"))
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test)
    debugImplementation(libs.tiles.renderer)
    testImplementation(libs.robolectric)
    testImplementation(libs.junit)
}
