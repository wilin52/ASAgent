plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val traceOnly = providers.gradleProperty("traceOnly").isPresent
if (traceOnly) require(providers.gradleProperty("isolatedBench").isPresent)

android {
    if (traceOnly) {
        // Trace only exercises Android orchestration. Compile the real Kotlin bridge
        // without packaging the ARM-only native engine on x86_64 CI emulators.
        sourceSets.getByName("main").kotlin.srcDir(rootProject.file("third_party/llama.cpp/examples/llama.android/lib/src/main/java"))
    }
    namespace = "com.wilin.asagent"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.wilin.asagent"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            if (providers.gradleProperty("isolatedBench").isPresent) applicationIdSuffix = ".bench"
        }
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

if (traceOnly) {
    androidComponents.beforeVariants(androidComponents.selector().withBuildType("release")) { it.enable = false }
}

dependencies {
    if (traceOnly) implementation(libs.kotlinx.coroutines.android)
    else implementation(project(":llamaAndroid"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
