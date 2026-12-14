plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val enableNativeDsp: Boolean = providers
    .gradleProperty("voxfigura.enableNativeDsp")
    .map { it.toBoolean() }
    .getOrElse(true)

android {
    namespace = "com.voxfigura.android.core.nativedsp"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        buildConfigField("boolean", "NATIVE_DSP_ENABLED", enableNativeDsp.toString())
        if (enableNativeDsp) {
            externalNativeBuild {
                cmake {
                    cppFlags += listOf("-ffp-contract=off")
                    arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_USE_LEGACY_TOOLCHAIN_FILE=OFF")
                }
            }
        }
    }

    if (enableNativeDsp) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.31.6"
                if (projectDir.absolutePath.any { it.code > 127 }) {
                    buildStagingDirectory = file("${System.getProperty("java.io.tmpdir")}/voxfigura-android-cxx")
                }
            }
        }
    }

    buildFeatures {
        buildConfig = true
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
    api(project(":core:domain"))
    testImplementation(libs.junit)
}
