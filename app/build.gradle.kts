import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// BACKEND_URL و APP_TOKEN بينقروا من local.properties (ما بينرفعوا على git)
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// حماية: مفتاح المزوّد مكانه السيرفر بس، مو التطبيق
if (localProps.stringPropertyNames().any { it.startsWith("AI_") }) {
    throw GradleException("لا تحط AI_API_KEY أو أي AI_* بـ local.properties: المفتاح مكانه Cloudflare secret فقط.")
}

android {
    namespace = "com.mosaed.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mosaed.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 29
        versionName = "0.9.20"
        buildConfigField("String", "BACKEND_URL", "\"${localProps.getProperty("BACKEND_URL", "")}\"")
        buildConfigField("String", "APP_TOKEN", "\"${localProps.getProperty("APP_TOKEN", "")}\"")
    }

    buildTypes {
        release {
            // R8 بيصغّر ويحسّن الكود: التطبيق بيفتح وبيتنقل أسرع بكتير من نسخة debug
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // توقيع بمفتاح debug: كافي للتثبيت على موبايلك، مو للنشر على Play Store
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    // org.json الحقيقي لاختبارات JVM (نسخة Android بالاختبارات فاضية)
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
