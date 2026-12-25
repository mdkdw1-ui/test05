plugins {
id("com.android.application")
id("org.jetbrains.kotlin.android")
}

// 고정 서명 키: GitHub Secrets(KEYSTORE_BASE64 등)가 있으면 그 키로 서명해
// 덮어쓰기 업데이트가 가능하게 하고, 없으면 디버그 키로 폴백합니다.
// 버전은 0.01씩 올립니다 (1.00 -> 1.01 ...), versionCode도 함께 1씩 올립니다.
val ksFile = file(System.getenv("KEYSTORE_PATH") ?: "release.keystore")
val ksPassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
val ksAlias = System.getenv("KEY_ALIAS") ?: ""
val ksKeyPassword = System.getenv("KEY_PASSWORD") ?: ""
val hasKeystore = ksFile.exists()

android {
namespace = "com.dsa.test05"
compileSdk = 35

defaultConfig {
applicationId = "com.dsa.test05"
minSdk = 26
targetSdk = 35
versionCode = 142
versionName = "1.42"
}

signingConfigs {
if (hasKeystore) {
create("release") {
storeFile = ksFile
storePassword = ksPassword
storeType = "PKCS12"
keyAlias = ksAlias
keyPassword = ksKeyPassword
}
}
}

buildTypes {
debug {
if (hasKeystore) {
signingConfig = signingConfigs.getByName("release")
}
}
release {
if (hasKeystore) {
signingConfig = signingConfigs.getByName("release")
}
}
}

buildFeatures {
viewBinding = true
}

compileOptions {
sourceCompatibility = JavaVersion.VERSION_17
targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
}

kotlinOptions {
jvmTarget = "17"
}

testOptions {
unitTests.isReturnDefaultValues = true
}
}

dependencies {
implementation("androidx.core:core-ktx:1.13.1")
implementation("androidx.appcompat:appcompat:1.7.0")
implementation("com.google.android.material:material:1.12.0")
implementation("androidx.recyclerview:recyclerview:1.3.2")
// v1.12: 네이티브 ExoPlayer(Media3) 재생 — 분리 비디오+오디오 MergingMediaSource 재생
implementation("androidx.media3:media3-exoplayer:1.3.1")
implementation("androidx.media3:media3-ui:1.3.1")
    // v1.23: 폰 로컬 signatureCipher / n 파라미터 복호화 (base.js 캐시, 서버 부하 0)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.27.0")
testImplementation("junit:junit:4.13.2")
testImplementation("org.json:json:20240303")
}

// CI가 워크플로우 파일을 바꾸지 않아도 단위 테스트가 빌드와 함께 검증되도록
// assembleDebug 실행 시 testDebugUnitTest를 먼저 실행합니다.
tasks.configureEach {
if (name == "assembleDebug") {
dependsOn("testDebugUnitTest")
}
}
