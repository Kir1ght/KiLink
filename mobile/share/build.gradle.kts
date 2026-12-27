plugins {
    id("com.android.application")
}

android {
    namespace = "com.kilink.next.share"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.kilink.next.share"
        minSdk = 29
        targetSdk = 37
        versionCode = 249
        versionName = "2.4.9"
    }
    buildFeatures { compose = false }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies { testImplementation("junit:junit:4.13.2") }
