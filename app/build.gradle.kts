import java.util.Properties
import com.android.build.gradle.internal.api.BaseVariantOutputImpl

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val gitShortSha: String = runCatching {
    providers.exec {
        commandLine("git", "rev-parse", "--short=6", "HEAD")
        workingDir(rootProject.projectDir)
    }.standardOutput.asText.get().trim()
}.getOrNull().orEmpty().ifBlank { "nogit" }

val gitCommitCount: Int = runCatching {
    providers.exec {
        commandLine("git", "rev-list", "--count", "HEAD")
        workingDir(rootProject.projectDir)
    }.standardOutput.asText.get().trim().toInt()
}.getOrDefault(0)

val gitDirty: Boolean = runCatching {
    providers.exec {
        commandLine("git", "status", "--porcelain", "--untracked-files=no")
        workingDir(rootProject.projectDir)
    }.standardOutput.asText.get().isNotBlank()
}.getOrDefault(false)

val keystoreProperties = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace  = "tv.telegram"
    compileSdk = 35

    val localProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun credential(name: String): String =
        (
            providers.gradleProperty(name).orNull
                ?: System.getenv(name)
                ?: localProps.getProperty(name, "")
            ).trim()

    val tgApiId   = credential("TG_API_ID")
    val tgApiHash = credential("TG_API_HASH")

    val proxyHost = localProps.getProperty("PROXY_HOST", "")
    val proxyPort = localProps.getProperty("PROXY_PORT", "")
    val proxyType = localProps.getProperty("PROXY_TYPE", "socks5")
    val proxyUser = localProps.getProperty("PROXY_USER", "")
    val proxyPass = localProps.getProperty("PROXY_PASS", "")

    val baseVersion = "1.3.8"

    val versionParts = baseVersion.split(".").mapNotNull { it.toIntOrNull() }
    require(versionParts.isNotEmpty()) { "baseVersion must look like 1.2.3" }
    val derivedVersionCode = versionParts[0] * 10000 +
        (versionParts.getOrNull(1) ?: 0) * 100 +
        (versionParts.getOrNull(2) ?: 0)

    val debugVersionName = buildString {
        append(baseVersion).append('-').append(gitShortSha)
        if (gitDirty) append("-dirty")
    }
    val debugVersionCode = derivedVersionCode * 10000 + (gitCommitCount % 10000)
    require(debugVersionCode in 1..2_100_000_000) {
        "debug versionCode $debugVersionCode is outside the Android versionCode range"
    }

    val requestedAbi = providers.gradleProperty("abi").orNull?.trim().orEmpty()
    val singleAbi = requestedAbi.isNotEmpty() && requestedAbi != "universal"

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    androidComponents {
        onVariants { variant ->
            if (variant.buildType == "debug") {
                variant.outputs.forEach { output ->
                    output.versionCode.set(debugVersionCode)
                    output.versionName.set(debugVersionName)
                }
            }
        }
    }

    applicationVariants.all {
        if (buildType.name == "debug") {
            outputs.forEach { output ->
                val impl = output as BaseVariantOutputImpl
                val abi = impl.getFilter("ABI")?.takeIf { it.isNotEmpty() } ?: "universal"
                impl.outputFileName = "$debugVersionName-$abi.apk"
            }
        }
    }

    defaultConfig {
        applicationId = "app.tellygram"
        minSdk        = 21
        targetSdk     = 34
        versionCode   = derivedVersionCode
        versionName   = baseVersion

        buildConfigField("int",    "TG_API_ID",   tgApiId)
        buildConfigField("String", "TG_API_HASH", "\"$tgApiHash\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }

        // TV universal builds carry only the ARM ABIs. x86 / x86_64 are still
        // reachable through an explicit single-ABI build (-Pabi=x86_64).
        if (!singleAbi) {
            ndk {
                abiFilters.add("arm64-v8a")
                abiFilters.add("armeabi-v7a")
            }
        }
    }

    splits {
        abi {
            isEnable        = requestedAbi != "universal"
            reset()
            if (singleAbi) {
                include(requestedAbi)
                isUniversalApk = false
            } else {
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk  = true
            }
        }
    }

    signingConfigs {
        if (keystoreProperties.isNotEmpty()) {
            create("release") {
                keyAlias      = keystoreProperties["keyAlias"]      as String?
                keyPassword   = keystoreProperties["keyPassword"]   as String?
                storeFile     = (keystoreProperties["storeFile"]    as String?)
                    ?.let { rootProject.file(it) }
                storePassword = keystoreProperties["storePassword"] as String?
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"

            buildConfigField("String", "PROXY_HOST", "\"$proxyHost\"")
            buildConfigField("int",    "PROXY_PORT", if (proxyPort.isNotBlank()) proxyPort else "0")
            buildConfigField("String", "PROXY_TYPE", "\"$proxyType\"")
            buildConfigField("String", "PROXY_USER", "\"$proxyUser\"")
            buildConfigField("String", "PROXY_PASS", "\"$proxyPass\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystoreProperties.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }

            buildConfigField("String", "PROXY_HOST", "\"\"")
            buildConfigField("int",    "PROXY_PORT", "0")
            buildConfigField("String", "PROXY_TYPE", "\"\"")
            buildConfigField("String", "PROXY_USER", "\"\"")
            buildConfigField("String", "PROXY_PASS", "\"\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/DEPENDENCIES",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*",
        )
        jniLibs {
            useLegacyPackaging = false
        }
    }

}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling.preview)

    implementation(libs.androidx.tv.foundation)
    implementation(libs.androidx.tv.material)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.ui.compose)
    implementation(libs.nextlib.media3ext)
    implementation(libs.androidx.work.runtime.ktx)

    implementation(libs.coil.compose)

    implementation(project(":libtd"))

    implementation(libs.zxing.core)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
