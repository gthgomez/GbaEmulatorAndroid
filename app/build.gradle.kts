plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val coreOverride = providers.environmentVariable("GBA_CORE_OVERRIDE").orNull?.takeIf { it.isNotBlank() }
val coreEnvironment = providers.environmentVariable("GBA_EMULATOR_ROOT").orNull?.takeIf { it.isNotBlank() }
val coreBootstrap = rootProject.file("tools/bootstrap-core.py")
val localPinnedCore = rootProject.file("deps/GBA_Emulator")
val localPinnedCoreExists = localPinnedCore.resolve(".git").exists()
val coreDevelopment = coreOverride != null || (coreEnvironment == null && !localPinnedCoreExists)
// Separate package and data directory for explicitly requested local trial builds.
val isolatedPreview = providers.gradleProperty("gbaIsolatedPreview").orNull?.toBooleanStrict() ?: false
require(!isolatedPreview || coreOverride != null) { "Set GBA_CORE_OVERRIDE to the preview engine checkout" }
val coreSource = when {
    coreOverride != null -> rootProject.file(coreOverride)
    coreEnvironment != null -> rootProject.file(coreEnvironment)
    localPinnedCoreExists -> localPinnedCore
    else -> rootProject.file("../GBA_Emulator")
}
val verifyGbaCore by tasks.registering(Exec::class) {
    val python = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    val args = listOf(python, coreBootstrap.absolutePath, "--build-identity", "--dest", coreSource.absolutePath)
    commandLine(if (coreDevelopment) args + "--development" else args)
}
tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(verifyGbaCore)
}

android {
    namespace = "com.gba.emulator.shell"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.gba.emulator.shell"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.environmentVariable("GBA_VERSION_CODE").orNull?.toInt() ?: 1
        val revision = providers.environmentVariable("GBA_APP_REVISION").orNull ?: "local"
        require(revision == "local" || revision.matches(Regex("[0-9a-f]{40}")))
        buildConfigField("String", "APP_REVISION", "\"$revision\"")
        versionName = "0.1.0-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
                if (providers.gradleProperty("serialNativeBuild").orNull == "true") {
                    arguments += "-DFLOWFRAME_SERIAL_COMPILE=ON"
                }
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                    "-DGBA_CORE_ROOT=${coreSource.invariantSeparatorsPath}",
                    "-DGBA_CORE_DEVELOPMENT=$coreDevelopment",
                )
            }
        }

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    if (isolatedPreview) {
        sourceSets.getByName("debug").res.srcDir("src/isolatedPreview/res")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = if (isolatedPreview) ".debug.preview" else ".debug"
            versionNameSuffix = if (isolatedPreview) "-debug-preview" else "-debug"
        }
        create("lab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".lab"
            versionNameSuffix = "-lab"
            externalNativeBuild.cmake.arguments += "-DFLOWFRAME_LAB=ON"
            matchingFallbacks += "debug"
        }
        release {
            isMinifyEnabled = false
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
        prefab = true
        buildConfig = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.core)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.oboe)

    testImplementation(libs.junit)
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
