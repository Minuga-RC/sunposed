import java.net.URI

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

val loaderVersion = rootProject.file("loader-version").readText().trim()

// Derive a strictly increasing Android versionCode from the loader timestamp
// (e.g. "2026.12.27.2058-c0b1d4a34" -> 612272058, valid through year 2041).
fun computeVersionCode(version: String): Int {
    val parts = version.substringBefore('-').split('.')
    if (parts.size == 4) {
        val year = parts[0].toIntOrNull()
        val month = parts[1].toIntOrNull()
        val day = parts[2].toIntOrNull()
        val hhmm = parts[3].toIntOrNull()
        if (year != null && month != null && day != null && hhmm != null) {
            return ((year - 2020).coerceAtLeast(0)) * 100_000_000 +
                month * 1_000_000 +
                day * 10_000 +
                hhmm
        }
    }
    return 1
}

android {
    namespace = "tools.sunbird.xposed"
    compileSdk = 36

    defaultConfig {
        applicationId = "tools.sunbird.xposed"
        minSdk = 26
        targetSdk = 36
        versionCode = computeVersionCode(loaderVersion)
        versionName = loaderVersion

        buildConfigField("String", "LOADER_VERSION", "\"$loaderVersion\"")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        val keystoreFile = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let(::file)
        if (keystoreFile != null && keystoreFile.isFile) {
            create("release") {
                storeFile = keystoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Use configured release keystore in CI when provided; fall back to debug key locally.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    compileOnly(libs.xposed.api)
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}

val fetchLoaders by tasks.registering {
    description = "Downloads the Sunbird native loader and ShadowHook probe binaries into jniLibs."
    group = "sunbird"

    val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs").asFile
    val baseUrl = "https://assets.sunbird.tools/plugins"
    val downloads = mapOf(
        "arm64-v8a/libplm.so" to "$baseUrl/libphoenix-android-arm64.so",
        "armeabi-v7a/libplm.so" to "$baseUrl/libphoenix-android-armv7.so",
        "arm64-v8a/libshadowhook_nothing.so" to "$baseUrl/libshadowhook_nothing-arm64.so",
        "armeabi-v7a/libshadowhook_nothing.so" to "$baseUrl/libshadowhook_nothing-armv7.so",
    )

    outputs.files(downloads.keys.map { File(jniLibsDir, it) })

    doLast {
        for ((relativePath, url) in downloads) {
            val target = File(jniLibsDir, relativePath)
            if (target.exists() && target.length() > 0 && !project.hasProperty("forceFetchLoaders")) {
                continue
            }
            target.parentFile.mkdirs()
            logger.lifecycle("Fetching $url -> ${target.relativeTo(projectDir)}")
            val tmp = File(target.parentFile, "${target.name}.tmp")
            URI(url).toURL().openStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }
}

tasks.named("preBuild") {
    dependsOn(fetchLoaders)
}
