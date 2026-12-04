import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

// 카카오맵 네이티브 앱 키는 git에 올라가지 않는 local.properties의 KAKAO_NATIVE_APP_KEY에 둔다.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}
val kakaoNativeAppKey = localProperties.getProperty("KAKAO_NATIVE_APP_KEY").orEmpty()
// 서울시 버스도착정보는 앱이 직접 부르지 않는다. Vercel 프록시(bus-proxy/)가 서버에 둔 서비스키를 붙여 대신 부르므로
// 키는 APK에 들어가지 않는다. local.properties의 BUS_PROXY_URL로 바꿀 수 있고, 비우면 버스 막차를 계산하지 않는다.
val busProxyUrl = localProperties.getProperty("BUS_PROXY_URL") ?: "https://makcha-bus.vercel.app/api/bus"
// 공공데이터 파일(시간표·역 좌표·버스 노선)을 받는 Firebase Hosting 주소. 끝은 /data/. 비우면 서버에서 받지 않는다.
// local.properties의 DATA_BASE_URL로 바꿀 수 있다. 서버 파일은 firebase/scripts/build-data.mjs로 만든다.
val dataBaseUrl = localProperties.getProperty("DATA_BASE_URL") ?: "https://makcha-signal.web.app/data/"

android {
    namespace = "com.example.nocode"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.nocode"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "KAKAO_NATIVE_APP_KEY", "\"$kakaoNativeAppKey\"")
        buildConfigField("String", "BUS_PROXY_URL", "\"$busProxyUrl\"")
        buildConfigField("String", "DATA_BASE_URL", "\"$dataBaseUrl\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.kakao.map)
    testImplementation(libs.junit)
    // 단위 테스트(JVM)에는 Android의 org.json 구현이 없어 따로 넣는다.
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}