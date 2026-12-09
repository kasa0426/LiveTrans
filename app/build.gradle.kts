plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }

android {
    namespace = "com.example.livetrans"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.example.livetrans"
        minSdk = 29
        targetSdk = 34
        versionCode = 7
        versionName = "1.7"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    // 毎回同じ鍵で署名 → 次回から上書きインストールできる
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += listOf("onnx") }
    // 容量削減：ネイティブライブラリを圧縮して格納し、使わないものは入れない
    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += listOf("**/libsherpa-onnx-c-api.so", "**/libsherpa-onnx-cxx-api.so")
        }
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar")))) // sherpa-onnx（CIで取得）
    implementation("com.google.mlkit:translate:17.0.3")          // Google翻訳エンジン（無料・端末内）
}
