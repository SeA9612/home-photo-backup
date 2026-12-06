import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

/** 앱 버전. 올릴 때 여기만 바꾼다(versionCode는 자동: 0.1.2 → 102). PC 프로그램의 Directory.Build.props와 같은 값으로 맞춘다. */
val appVersion = "0.1.0"

/**
 * 배포용 서명 키. 저장소에 올리지 않고 이 컴퓨터의 사용자 폴더(~/.photobackup-signing)에 따로 둔다.
 * 파일이 없으면 배포용(release) APK는 서명되지 않은 채로 만들어진다.
 */
val signingProps = Properties().apply {
    val f = file("${System.getProperty("user.home")}/.photobackup-signing/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.homephotobackup.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 } // Compose 최신판이 37.1 이상을 요구한다.
    }

    defaultConfig {
        applicationId = "com.homephotobackup.app"
        minSdk = 33 // Android 13
        targetSdk = 36
        versionName = appVersion
        versionCode = appVersion.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }
    }

    signingConfigs {
        if (signingProps.containsKey("storeFile")) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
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
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
}
