plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "app.noisecut"
    compileSdk = 34
    defaultConfig { applicationId = "app.noisecut"; minSdk = 26; targetSdk = 34; versionCode = 3; versionName = "0.3.0-audio-route" }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { testImplementation("junit:junit:4.13.2") }
