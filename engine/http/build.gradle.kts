plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.shunt.engine.http"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":engine:api"))
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    // Used by the UniFFI-generated bindings (android = true cleaner selection).
    implementation("androidx.annotation:annotation:1.11.0")
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// libshunt_http.so for every ABI is produced from engine/http/rust by build-native.sh (cargo-ndk).
// Gradle re-runs it only when the Rust sources, manifests or the script change; cargo is incremental too.
// Pass -Pshunt.skipRust=true to reuse whatever is already in src/main/jniLibs.
val rustCrate = layout.projectDirectory.dir("rust")
val buildRustNative by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds libshunt_http.so (arm64-v8a, armeabi-v7a, x86_64) with cargo-ndk into src/main/jniLibs."
    workingDir = layout.projectDirectory.asFile
    commandLine("bash", "build-native.sh")
    inputs.files(
        fileTree(rustCrate) {
            include("src/**", "Cargo.toml", "Cargo.lock", ".cargo/config.toml", "uniffi.toml")
        },
    ).withPropertyName("rustSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(layout.projectDirectory.file("build-native.sh")).withPropertyName("script")
    inputs.property("ndk", providers.environmentVariable("ANDROID_NDK_HOME").orElse("default"))
    inputs.property("abis", providers.environmentVariable("SHUNT_ABIS").orElse("default"))
    outputs.dir(layout.projectDirectory.dir("src/main/jniLibs")).withPropertyName("jniLibs")
    val skip = providers.gradleProperty("shunt.skipRust").map { it.toBoolean() }.orElse(false)
    onlyIf("shunt.skipRust is not set") { !skip.get() }
}

tasks.named("preBuild") {
    dependsOn(buildRustNative)
}
