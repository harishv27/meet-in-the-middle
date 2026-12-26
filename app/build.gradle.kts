// Install lines are straight from https://developers.mappls.world/docs/sdk/android-quickstart
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "world.mappls.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "world.mappls.sample"
        minSdk = 26
        targetSdk = 36
        versionCode = 3
        versionName = "1.1"

        val key = providers.gradleProperty("MAPPLS_KEY")
            .orElse(providers.environmentVariable("MAPPLS_KEY"))
            .getOrElse("YOUR_KEY")
        buildConfigField("String", "MAPPLS_KEY", "\"$key\"")
    }

    buildFeatures {
        buildConfig = true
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
    implementation(platform("world.mappls:mappls-bom:0.10.0"))
    implementation("world.mappls:mappls-navigation") // brings mappls-maps and mappls-sdk
    implementation("world.mappls:mappls-immersive") // the 3D World; depends on none of the others

    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.coordinatorlayout:coordinatorlayout:1.2.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // QR code generation and scanning, for handing a Mappls Pin between two phones.
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
}
