plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
// 서명은 저장소 밖(작업 공간)에서 따로 함. 여기서는 서명 안 된 APK를 만듦.
android {
    namespace = "kr.pwinput"
    compileSdk = 35
    defaultConfig {
        applicationId = "kr.pwinput"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false; abortOnError = false }
}
