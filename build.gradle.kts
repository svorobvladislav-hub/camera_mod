import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val downloadOnnxModels by tasks.registering {
    val modelsDir = file("src/main/assets/models")
    val modelUrls = mapOf(
        "exposure_under.onnx" to "https://huggingface.co/huggingworld/onnx-image-models/resolve/main/1xUnderExposureCorrection_compact.onnx",
        "exposure_over.onnx" to "https://huggingface.co/huggingworld/onnx-image-models/resolve/main/1xOverExposureCorrection_compact2.onnx",
        "clear_reality_4x.onnx" to "https://huggingface.co/huggingworld/onnx-image-models/resolve/main/4x-ClearRealityV1-fp32-opset17.onnx",
        "swinir_denoise.onnx" to "https://huggingface.co/Heliosoph/swinir-onnx/resolve/main/swinir_denoising_color_25.onnx",
        "realesrgan_x2plus.onnx" to "https://huggingface.co/huggingworld/onnx-image-models/resolve/main/2x-realesrgan-x2plus.onnx",
        "ultrasharp_4x.onnx" to "https://huggingface.co/huggingworld/onnx-image-models/resolve/main/4x-UltraSharp-fp32-opset17.onnx"
    )
    outputs.dir(modelsDir)
    doLast {
        modelsDir.mkdirs()
        modelUrls.forEach { (fileName, urlStr) ->
            val target = File(modelsDir, fileName)
            if (!target.exists() || target.length() < 500_000L) {
                println("Downloading $fileName ...")
                URL(urlStr).openStream().use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                println("Ready: $fileName (${target.length() / (1024 * 1024)} MB)")
            }
        }
    }
}

tasks.named("preBuild") {
    dependsOn(downloadOnnxModels)
}

android {
    namespace = "com.ultracam50x"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.ultracam50x"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "3.0.0-ULTRA-186MB"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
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

    androidResources {
        noCompress += listOf("onnx")
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.18.0")
}
