import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val releaseSigning = signingProperties()

android {
    namespace = "com.dongpiandi.kuaishoutv"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.earthpanda.kuaishoutv"
        minSdk = 26
        targetSdk = 35
        versionCode = 73
        versionName = "0.1.72"
        ndk { abiFilters += "arm64-v8a" }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSigning != null) {
                signingConfig = signingConfigs.create("release") {
                    storeFile = file(releaseSigning.storeFile)
                    storePassword = releaseSigning.storePassword
                    keyAlias = releaseSigning.keyAlias
                    keyPassword = releaseSigning.keyPassword
                    enableV1Signing = true
                    enableV2Signing = true
                    enableV3Signing = true
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*",
        )
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":player"))
    implementation(project(":player-host"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.leanback:leanback:1.2.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    implementation("com.google.zxing:core:3.5.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}

data class ReleaseSigning(
    val storeFile: String,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
)

fun signingProperties(): ReleaseSigning? {
    val properties = Properties()
    val localFile = rootProject.file("local.properties")
    val localProperties = Properties()
    if (localFile.isFile) localFile.inputStream().use { localProperties.load(it) }
    val envPath = System.getenv("KUAISHOUTV_KEYSTORE_PROPERTIES")
        ?: System.getenv("DOUYINTV_KEYSTORE_PROPERTIES")
    val sources = listOfNotNull(
        envPath?.let { rootProject.file(it) },
        rootProject.file("keystore.properties"),
        localProperties.getProperty("releaseSigningProperties")?.let { rootProject.file(it) },
        localFile,
    )
    val source = sources.firstOrNull { it.isFile } ?: return null
    source.inputStream().use { properties.load(it) }
    val storeFile = properties.getProperty("storeFile") ?: return null
    val storePassword = properties.getProperty("storePassword") ?: return null
    val keyAlias = properties.getProperty("keyAlias") ?: return null
    val keyPassword = properties.getProperty("keyPassword") ?: storePassword
    val keystore = source.absoluteFile.parentFile.resolve(storeFile)
    require(keystore.isFile) { "Release keystore is missing" }
    return ReleaseSigning(
        storeFile = keystore.absolutePath,
        storePassword = storePassword,
        keyAlias = keyAlias,
        keyPassword = keyPassword,
    )
}
