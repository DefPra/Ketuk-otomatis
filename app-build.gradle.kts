plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Membuat resource yang dibutuhkan layanan aksesibilitas (supaya repo tetap datar).
file("src/main/res/xml").mkdirs()
file("src/main/res/xml/accessibility_config.xml").writeText(
    """<?xml version="1.0" encoding="utf-8"?>
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:canPerformGestures="true"
    android:description="@string/autotap_desc"
    android:notificationTimeout="100" />
"""
)
file("src/main/res/values").mkdirs()
file("src/main/res/values/autotap_strings.xml").writeText(
    """<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="autotap_desc">Hanya dipakai untuk mengetuk produk yang disorot di game warung.</string>
</resources>
"""
)

android {
    namespace = "com.warung.hint"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.warung.hint"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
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
    implementation("com.google.mlkit:text-recognition:16.0.0")
}
