import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

fun resolveReleaseProp(propKey: String, envKey: String): String? =
    localProps.getProperty(propKey)?.trim()?.takeIf { it.isNotEmpty() }
        ?: providers.environmentVariable(envKey).orNull?.trim()?.takeIf { it.isNotEmpty() }

base {
    archivesName.set("VoxFigura")
}

android {
    namespace = "com.voxfigura.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.voxfigura.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 120000
        versionName = "1.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val relStoreFilePath = resolveReleaseProp("voxfigura.release.storeFile", "VOXFIGURA_RELEASE_STORE_FILE")
    val relStorePassword = resolveReleaseProp("voxfigura.release.storePassword", "VOXFIGURA_RELEASE_STORE_PASSWORD")
    val relKeyAlias = resolveReleaseProp("voxfigura.release.keyAlias", "VOXFIGURA_RELEASE_KEY_ALIAS")
    val relKeyPassword = resolveReleaseProp("voxfigura.release.keyPassword", "VOXFIGURA_RELEASE_KEY_PASSWORD")
    val relStoreFile = relStoreFilePath?.let { file(it) }?.takeIf { it.isFile }
    val hasReleaseSigning = relStoreFile != null && !relStorePassword.isNullOrEmpty() && !relKeyAlias.isNullOrEmpty() && !relKeyPassword.isNullOrEmpty()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = relStoreFile
                storePassword = relStorePassword
                keyAlias = relKeyAlias
                keyPassword = relKeyPassword
            }
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("offlineFull") {
            dimension = "distribution"
            buildConfigField("boolean", "BUNDLED_OFFLINE_MODELS", "true")
        }
        create("lite") {
            dimension = "distribution"
            applicationIdSuffix = ".lite"
            versionNameSuffix = "-lite"
            buildConfigField("boolean", "BUNDLED_OFFLINE_MODELS", "false")
        }
    }

    buildTypes {
        debug {
            ndk {
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/native-image/**",
                "org/fusesource/jansi/**",
            )
        }
        jniLibs {
            excludes += listOf("**/libjansi.*")
            // Sideload APK defaults to compressed native libs (~32 MiB lite / ~180 MiB offlineFull)
            // while remaining 16 KB page-size compliant (all arm64-v8a ELF PT_LOAD aligns = 0x4000).
            // Play AAB builds can pass -Pvoxfigura.compressNativeLibs=false.
            useLegacyPackaging = providers
                .gradleProperty("voxfigura.compressNativeLibs")
                .map { it.toBoolean() }
                .getOrElse(true)
        }
    }

    androidResources {
        // .vfgz (dicts/catalog), .vfpack, .f32, .mp3, .webp, .woff2 are already binary/compressed;
        // .onnx stays DEFLATE-compressed in offlineFull APK and extracted once to noBackupFilesDir on first use.
        noCompress += listOf("vfpack", "vfgz", "f32", "mp3", "webp", "woff2")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:design"))
    implementation(project(":core:assets"))
    implementation(project(":core:g2p"))
    implementation(project(":core:engine"))
    implementation(project(":core:server"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
}
