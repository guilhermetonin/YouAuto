import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Optional external release signing credentials (never commit keystores or secrets).
val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}
fun signingValue(prop: String, env: String): String? =
    System.getenv(env)?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty(prop)?.takeIf { it.isNotBlank() }

val releaseStoreFile = signingValue("storeFile", "YOUAUTO_KEYSTORE_PATH")
val releaseStorePassword = signingValue("storePassword", "YOUAUTO_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "YOUAUTO_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "YOUAUTO_KEY_PASSWORD")
val hasExternalReleaseSigning = listOf(releaseStoreFile, releaseStorePassword, releaseKeyAlias, releaseKeyPassword).all { it != null }
val allowDebugSigning = (project.findProperty("allowDebugSigning") as? String)?.toBoolean() == true
val requireReleaseSigning = (project.findProperty("requireReleaseSigning") as? String)?.toBoolean() == true
val enableR8 = (project.findProperty("enableR8") as? String)?.toBoolean() == true

if (requireReleaseSigning && !hasExternalReleaseSigning) {
    throw GradleException(
        "External release signing is required (-PrequireReleaseSigning=true). " +
            "Set YOUAUTO_KEYSTORE_PATH, YOUAUTO_KEYSTORE_PASSWORD, YOUAUTO_KEY_ALIAS, and YOUAUTO_KEY_PASSWORD " +
            "or provide an untracked keystore.properties file."
    )
}

android {
    namespace = "io.github.guilhermetonin.youauto"
    compileSdk = 35
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "io.github.guilhermetonin.youauto"
        minSdk = 29
        targetSdk = 35
        versionCode = 22
        versionName = "1.0.0"
    }
    signingConfigs {
        if (hasExternalReleaseSigning) {
            create("releaseExternal") {
                storeFile = file(releaseStoreFile!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            // Prevents accidental release APKs signed with the debug key:
            // - Uses external keystore when configured (env vars or untracked keystore.properties).
            // - Uses debug key ONLY when explicitly opted in via -PallowDebugSigning=true (local testing).
            // - Otherwise produces an unsigned release APK so it cannot be accidentally published as signed.
            signingConfig = when {
                hasExternalReleaseSigning -> signingConfigs.getByName("releaseExternal")
                allowDebugSigning -> {
                    logger.warn("[YouAuto] WARNING: signing release APK with debug key (-PallowDebugSigning=true). Do NOT publish this APK.")
                    signingConfigs.getByName("debug")
                }
                else -> {
                    logger.warn("[YouAuto] Release APK is UNSIGNED (no external keystore configured). Use -PrequireReleaseSigning=true for release CI.")
                    null
                }
            }
            isMinifyEnabled = enableR8
            isShrinkResources = enableR8
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Lists the values-* languages for Android 13+'s per-app language setting (Settings > Apps > YouAuto > Language);
    // the default language is in res/resources.properties.
    androidResources { generateLocaleConfig = true }
}

// APK named YouAuto-<version>-<buildType>.apk
base.archivesName = "YouAuto-" + android.defaultConfig.versionName

// One line per passed test: the spec checks are proven by these lines.
tasks.withType<Test>().configureEach {
    testLogging { events("passed", "failed", "skipped") }
}

dependencies {
    constraints {
        implementation("com.google.guava:guava:33.8.0-android") {
            because("Fixes CVE-2023-2976, CVE-2026-102554, and CVE-2026-118042 in transitive Guava 31.1-android")
        }
    }
    // 1.7.0 fixes CVE-2024-10382 (insecure deserialization in CarAppService).
    implementation("androidx.car.app:app:1.7.0")
    // Document-start script (ad data stripped before the page reads it).
    implementation("androidx.webkit:webkit:1.12.1")
    testImplementation("junit:junit:4.13.2")
    // android.jar's org.json is a throwing stub on the JVM; the real one runs the feed parser in tests.
    testImplementation("org.json:json:20240303")
}
