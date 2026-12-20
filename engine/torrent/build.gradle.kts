plugins {
    alias(libs.plugins.android.library)
}

val libtorrent4jVersion = "2.1.0-39"

android {
    namespace = "app.shunt.engine.torrent"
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
    testOptions {
        unitTests {
            // android.util.Log is the only framework class touched by the engine on the JVM test path.
            isReturnDefaultValues = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// The desktop build of libtorrent4j lets the JVM unit tests run two real sessions against each other.
// Only hosts that libtorrent4j ships a native library for get one; elsewhere those tests are skipped.
val hostOs = System.getProperty("os.name").lowercase()
val hostArch = System.getProperty("os.arch").lowercase()
val hostNative: Pair<String, String>? = when {
    hostOs.contains("mac") && hostArch == "aarch64" -> "macos" to "lib/arm64/libtorrent4j.dylib"
    hostOs.contains("linux") && (hostArch == "amd64" || hostArch == "x86_64") -> "linux" to "lib/x86_64/libtorrent4j.so"
    else -> null
}

val libtorrentHostNative: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    api(project(":engine:api"))
    implementation(libs.kotlinx.coroutines.android)
    implementation("org.libtorrent4j:libtorrent4j:$libtorrent4jVersion")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:$libtorrent4jVersion")
    implementation("org.libtorrent4j:libtorrent4j-android-arm:$libtorrent4jVersion")
    implementation("org.libtorrent4j:libtorrent4j-android-x86_64:$libtorrent4jVersion")
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    hostNative?.let { (artifact, _) ->
        libtorrentHostNative("org.libtorrent4j:libtorrent4j-$artifact:$libtorrent4jVersion")
    }
}

val hostNativeDir = layout.buildDirectory.dir("libtorrent4j-host")

val extractLibtorrentHostNative by tasks.registering(Sync::class) {
    from({ libtorrentHostNative.map { zipTree(it) } })
    include("lib/**")
    into(hostNativeDir)
}

tasks.withType<Test>().configureEach {
    dependsOn(extractLibtorrentHostNative)
    hostNative?.let { (_, path) ->
        systemProperty("libtorrent4j.jni.path", hostNativeDir.get().file(path).asFile.absolutePath)
    }
}
