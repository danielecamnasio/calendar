plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "it.calendar.app"; compileSdk = 35
    defaultConfig { applicationId = "it.calendar.app"; minSdk = 31; targetSdk = 35; versionCode = System.getenv("CALENDAR_VERSION_CODE")?.toIntOrNull() ?: 1; versionName = "1.0.25-next" }
    signingConfigs { create("release") { val ks = rootProject.file("calendar.jks"); if (ks.exists()) { storeFile = ks; storePassword = "calendar-next"; storeType = "PKCS12"; keyAlias = "calendar"; keyPassword = "calendar-next" } } }
    buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("release"); isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation("androidx.core:core-ktx:1.15.0"); implementation("com.squareup.okhttp3:okhttp:4.12.0") }
