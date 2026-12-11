import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 비밀값: 프로젝트 폴더의 secret.properties(깃에 안 올림) 또는 환경변수에서 읽음
val secret = Properties().apply {
    val f = rootProject.file("secret.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun sec(key: String): String = secret.getProperty(key) ?: System.getenv(key) ?: ""
android {
    namespace = "kr.boxphoto"
    compileSdk = 35
    defaultConfig {
        applicationId = "kr.boxphoto"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "1.4"
    }
    // 서명 키가 폴더에 있을 때만 서명함. 없으면(GitHub 빌드) 서명 안 된 APK를 만들고 따로 서명.
    val ks = rootProject.file("keystore/boxphoto.jks")
    val hasKey = ks.exists() && sec("KS_PASS").isNotEmpty()
    signingConfigs {
        if (hasKey) create("own") {
            storeFile = ks
            storePassword = sec("KS_PASS")
            keyAlias = "boxphoto"
            keyPassword = sec("KS_PASS")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasKey) signingConfig = signingConfigs.getByName("own")
        }
        if (hasKey) debug { signingConfig = signingConfigs.getByName("own") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.core:core-ktx:1.13.1")
}
