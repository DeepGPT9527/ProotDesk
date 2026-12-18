plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
// -PuiShots enables JVM screenshot rendering of the Compose UI (Robolectric + Roborazzi).
// It is a design-review aid only: default builds, tests and the shipped APK never see these dependencies.
val uiShots = providers.gradleProperty("uiShots").isPresent
android {
 namespace = "dev.prootdesk"
 compileSdk = 34
 defaultConfig { applicationId = "dev.prootdesk"; minSdk = 26; targetSdk = 34; versionCode = 20; versionName = "0.0.2"; ndk { abiFilters += "arm64-v8a" } }
 buildTypes { getByName("debug") { applicationIdSuffix = ".beta" } }
 buildFeatures { compose = true; buildConfig = true }
 composeOptions { kotlinCompilerExtensionVersion = "1.5.14" }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
 testOptions { unitTests.isReturnDefaultValues = true }
 if (uiShots) {
  sourceSets.getByName("test").java.srcDir("src/uiShots/java")
  testOptions.unitTests.isIncludeAndroidResources = true
  testOptions.unitTests.all {
   it.maxHeapSize = "2g"
   it.systemProperty("roborazzi.test.record", "true")
   it.systemProperty("robolectric.graphicsMode", "NATIVE")
   // Robolectric downloads its Android runtime jar from the test JVM; forward Gradle's proxy to it.
   listOf("http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort").forEach { key -> System.getProperty(key)?.let { value -> it.systemProperty(key, value) } }
   System.getProperty("https.proxyHost")?.let { host -> it.systemProperty("robolectric.dependency.proxy.host", host) }
   System.getProperty("https.proxyPort")?.let { port -> it.systemProperty("robolectric.dependency.proxy.port", port) }
   providers.gradleProperty("uiShotsFonts").orNull?.let { dir -> it.systemProperty("robolectric.nativeruntime.fontdir", dir) }
  }
 }
 packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/*.so" }; resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}
dependencies {
 implementation("androidx.core:core-ktx:1.13.1")
 implementation("androidx.activity:activity-compose:1.9.1")
 implementation(platform("androidx.compose:compose-bom:2024.06.00"))
 implementation("androidx.compose.ui:ui")
 implementation("androidx.compose.foundation:foundation")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.4")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
 implementation("org.nanohttpd:nanohttpd:2.3.1") // BSD-3-Clause; bounded local MCP HTTP transport
 testImplementation("junit:junit:4.13.2")
 testImplementation("org.json:json:20240303")
 if (uiShots) {
  testImplementation("org.robolectric:robolectric:4.18.1")
  testImplementation("io.github.takahirom.roborazzi:roborazzi:1.82.0")
  testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.82.0")
  testImplementation("androidx.compose.ui:ui-test-junit4")
 }
}
