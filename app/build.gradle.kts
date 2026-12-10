plugins {
    id("com.android.application")
}

android {
    namespace = "top.yuxingyizhou.reader"
    compileSdk = 36

    defaultConfig {
        applicationId = "top.yuxingyizhou.reader"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.activity:activity:1.10.1")
}
