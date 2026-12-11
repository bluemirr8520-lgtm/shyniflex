plugins {
    id("com.android.library")
}

android {
    namespace = "androidx.media3.decoder.ffmpeg"
    compileSdk = 36
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("proguard-rules.txt")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs.useLegacyPackaging = false }
}

dependencies {
    constraints {
        implementation("androidx.annotation:annotation-experimental:1.4.1")
        implementation("org.jetbrains.kotlin:kotlin-stdlib:2.3.10")
    }
    api("androidx.media3:media3-exoplayer:1.10.1")
    implementation("androidx.media3:media3-decoder:1.10.1")
    compileOnly("androidx.annotation:annotation-jvm:1.10.0")
    compileOnly("org.checkerframework:checker-qual:3.43.0")
}
