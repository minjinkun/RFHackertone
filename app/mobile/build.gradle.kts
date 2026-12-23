import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "com.nyangi.proctor"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.nyangi.proctor"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        // 발표용. 디버그판보다 화면이 부드럽다. 스토어에 올리지 않으므로 디버그 키로 서명한다.
        release { signingConfig = signingConfigs.getByName("debug") }
        // 시험판을 자주 새로 깔 때 어느 것인지 알아보게 번호를 붙인다. -Ptrial=3이면 앱 이름이 앱v3, 실v3(실시간), 사v3(사진)이다.
        // 번호를 붙인 시험판은 실시간 스캔이 본 장면을 앱 폴더에 남긴다. 얼굴이 나올 수 있으니 시험이 끝나면 지운다.
        debug {
            val trial = providers.gradleProperty("trial").orNull
            manifestPlaceholders["appName"] = trial?.let { "앱v$it" } ?: "@string/app_name"
            manifestPlaceholders["liveName"] = trial?.let { "실v$it" } ?: "실시간 인식 시험"
            manifestPlaceholders["photoName"] = trial?.let { "사v$it" } ?: "책상 인식 시험"
            manifestPlaceholders["keepLooks"] = (trial != null).toString()
        }
    }

    buildFeatures { compose = true }
    androidResources { noCompress += "onnx" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // 예시 데이터는 복사하지 않고 팀 규격 폴더의 파일을 그대로 쓴다.
    sourceSets["main"].assets.srcDir("../../contracts/examples")
    sourceSets["test"].resources.srcDir("../../contracts/examples")

    testOptions { unitTests.isIncludeAndroidResources = true }
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

dependencies {
    implementation(project(":scan"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.coroutines.android)

    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.onnxruntime)
    implementation(libs.arcore)

    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)

    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.compose.ui.test.junit4)
}
