plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.example.sgodiary"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.sgodiary"
        minSdk = 24
        targetSdk = 34
        versionCode = 6
        versionName = "1.5.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    // Наш локальный HTTP-сервер
    implementation("org.nanohttpd:nanohttpd:2.3.1")

    // Сетевые запросы
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.10.1")

    // Логгер HTTP-обмена намеренно не подключаем: он писал бы в logcat
    // сессионную cookie и токен СГО.

    implementation("org.jsoup:jsoup:1.17.2") // <--- ДОБАВИТЬ
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
}