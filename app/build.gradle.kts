plugins { id("com.android.application") }
android {
    namespace = "it.calendar.app"; compileSdk = 37
    defaultConfig { applicationId = "it.calendar.app"; minSdk = 31; targetSdk = 35; versionCode = System.getenv("CALENDAR_VERSION_CODE")?.toIntOrNull() ?: 1; versionName = "1.0.57-next" }
    signingConfigs { create("release") { val ks = rootProject.file("calendar.jks"); if (ks.exists()) { storeFile = ks; storePassword = "calendar-next"; storeType = "PKCS12"; keyAlias = "calendar"; keyPassword = "calendar-next" } } }
    buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("release"); isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
dependencies { implementation("androidx.core:core-ktx:1.15.0"); implementation("sesl.androidx.appcompat:appcompat:1.8.0+1.0.38-sesl9+rev8") { exclude(group="sesl.androidx.core") }; implementation("sesl.com.google.android.material:material:1.14.0+1.0.47-sesl9+rev14") { exclude(group="sesl.androidx.core"); exclude(group="androidx.core") }; implementation("com.squareup.okhttp3:okhttp:4.12.0") }
configurations.all { exclude(group = "androidx.customview", module = "customview") }
