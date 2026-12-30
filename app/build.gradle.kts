plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "pl.sp9mli.aprshftracker"
    compileSdk = 36
    defaultConfig {
        applicationId = "pl.sp9mli.aprshftracker"
        minSdk = 26
        targetSdk = 36
        versionCode = 55
        versionName = "0.9.10-radio-frequency-controls"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
}