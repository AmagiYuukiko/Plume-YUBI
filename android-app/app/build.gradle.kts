plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.yg.frenchasr"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yg.frenchasr"
        minSdk = 26
        targetSdk = 35
        versionCode = 9
        versionName = "1.6.1"
        // 只交付 arm64-v8a（骁龙 8 Elite），控制安装包体积
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            isDebuggable = true
        }
        release {
            isMinifyEnabled = false
            // 允许直接安装：release 也用 debug 签名（仅本地评测用）
            signingConfig = signingConfigs.getByName("debug")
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
        buildConfig = true
    }

    packaging {
        // sherpa-onnx AAR 与 onnxruntime-android 都带 libonnxruntime.so。
        // 取 src/main/jniLibs 里 ORT 官方那份（27.31 MB，导出 OrtGetApiBase），
        // 让 ai.onnxruntime 的 JNI 桥与 sherpa 共用同一个运行库。
        jniLibs {
            useLegacyPackaging = false
            pickFirsts += setOf("lib/arm64-v8a/libonnxruntime.so")
        }
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation(files("libs/sherpa-onnx-2.0.3.aar"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.2.0")
    // registerForActivityResult 需要较新的 activity（appcompat 1.2.0 只带 activity 1.1.0）
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.apache.commons:commons-compress:1.21")
    // 本地离线翻译（OPUS-MT / NLLB 的 ONNX 推理）。
    // 只引 ai.onnxruntime 的 Java 类，不引 AAR：sherpa-onnx 的 AAR 里已自带
    // libonnxruntime.so（1.28.x），再引 onnxruntime-android 会撞
    // DuplicateRelativeFileException: lib/arm64-v8a/libonnxruntime.so。
    implementation(files("libs/onnxruntime-java-1.32.0.jar"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.0.21")
}
