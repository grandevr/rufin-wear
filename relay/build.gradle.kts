plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}
kotlin { jvmToolchain(21); compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
java { targetCompatibility = JavaVersion.VERSION_17; sourceCompatibility = JavaVersion.VERSION_17 }
dependencies {
    api(project(":protocol"))
    api(libs.coroutines.core)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.smbj)
    testImplementation(libs.junit)
}
tasks.test {
    // The live tests run only when they are pointed at a Rufin; see README.
    inputs.property("live", providers.environmentVariable("RUFIN_LIVE_URL").orElse(""))
    outputs.upToDateWhen { System.getenv("RUFIN_LIVE_URL") == null }
    testLogging { events("passed", "failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
