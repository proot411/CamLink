plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.branowl.uvc"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // CamLink vendoring note: upstream resolves dev.branowl:android-usb-iso
    // from a sibling composite build or a prebuilt AAR. In this repo the
    // module is included directly as :usb-iso (see settings.gradle.kts).
    api(project(":usb-iso"))

    testImplementation("junit:junit:4.13.2")
}
