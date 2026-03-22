plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
}

android {
  namespace = "com.yingfanqaq.gptsovits.offline"
  compileSdk = 34

  defaultConfig {
    applicationId = "com.yingfanqaq.gptsovits.offline"
    minSdk = 26
    targetSdk = 34
    versionCode = 1
    versionName = "0.1.0"

    // Keep only arm64 to reduce APK size on real devices.
    ndk {
      abiFilters += listOf("arm64-v8a")
    }

  }

  buildTypes {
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

  kotlinOptions {
    jvmTarget = "17"
  }

  buildFeatures {
    compose = true
  }

  composeOptions {
    kotlinCompilerExtensionVersion = "1.5.8"
  }

  androidResources {
    // Huge model assets should stay uncompressed to avoid OOM in compressDebugAssets.
    noCompress += listOf(
      "pt",
      "json",
      "bin",
      "dic",
      "def",
      "htsvoice",
      "txt",
    )
  }

  packaging {
    resources {
      excludes += setOf(
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
        "META-INF/DEPENDENCIES",
        "META-INF/CONTRIBUTORS.md",
      )
    }
  }

  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
    }
  }
}

dependencies {
  val composeBom = platform("androidx.compose:compose-bom:2024.02.02")
  implementation(composeBom)
  androidTestImplementation(composeBom)

  implementation("androidx.activity:activity-compose:1.8.2")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.ui:ui-tooling-preview")
  debugImplementation("androidx.compose.ui:ui-tooling")
  implementation("androidx.navigation:navigation-compose:2.7.7")

  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

  // Offline inference (full JIT, safest op coverage). If you want smaller APK, try pytorch_android_lite.
  implementation("org.pytorch:pytorch_android:2.1.0")
}
