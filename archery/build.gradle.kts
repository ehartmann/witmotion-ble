plugins {
    id("com.android.library")
}

android {
    namespace = "fr.eande.witmotion.archery"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    explicitApi()
    jvmToolchain(21)
}

dependencies {
    api(project(":ble"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.google.truth:truth:1.4.5")
}
