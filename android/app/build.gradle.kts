plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.photosend.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.badships.photosend"
        minSdk = 29
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("direct") {
            dimension = "distribution"
            buildConfigField("boolean", "ALLOW_SELF_UPDATE", "true")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"direct\"")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ALLOW_SELF_UPDATE", "false")
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"play\"")
        }
    }

    val signingEnvNames = listOf(
        "ANDROID_KEYSTORE_PATH",
        "ANDROID_KEYSTORE_PASSWORD",
        "ANDROID_KEY_ALIAS",
        "ANDROID_KEY_PASSWORD",
    )
    val signingEnvValues = signingEnvNames.associateWith { name ->
        System.getenv(name)?.takeIf { it.isNotBlank() }
    }
    val configuredSigningCount = signingEnvValues.values.count { it != null }
    if (configuredSigningCount in 1..3) {
        val missingNames = signingEnvNames.filter { signingEnvValues[it] == null }
        throw GradleException(
            "Incomplete Android signing configuration: set all 4 env vars or none. Missing: ${missingNames.joinToString(", ")}",
        )
    }

    signingConfigs {
        if (configuredSigningCount == 4) {
            val keystorePath = signingEnvValues.getValue("ANDROID_KEYSTORE_PATH")!!
            val keystoreFile = file(keystorePath)
            if (!keystoreFile.isFile) {
                throw GradleException("ANDROID_KEYSTORE_PATH does not point to an existing file.")
            }
            create("release") {
                storeFile = keystoreFile
                storePassword = signingEnvValues.getValue("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = signingEnvValues.getValue("ANDROID_KEY_ALIAS")
                keyPassword = signingEnvValues.getValue("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (configuredSigningCount == 4) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.01.01")
    implementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.5")

    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

val manifestVerificationTasks = listOf(
    "processPlayDebugManifest",
    "processPlayReleaseManifest",
    "processDirectDebugManifest",
    "processDirectReleaseManifest",
)

tasks.register("verifyPlayManifestNoInstallPackages") {
    group = "verification"
    description = "Verifies Play merged manifests omit REQUEST_INSTALL_PACKAGES and FileProvider, and Direct manifests declare them."
    dependsOn(manifestVerificationTasks)

    val playDebugFiles = tasks.named("processPlayDebugManifest").map { it.outputs.files }
    val playReleaseFiles = tasks.named("processPlayReleaseManifest").map { it.outputs.files }
    val directDebugFiles = tasks.named("processDirectDebugManifest").map { it.outputs.files }
    val directReleaseFiles = tasks.named("processDirectReleaseManifest").map { it.outputs.files }

    inputs.files(playDebugFiles).withPropertyName("playDebugManifests")
    inputs.files(playReleaseFiles).withPropertyName("playReleaseManifests")
    inputs.files(directDebugFiles).withPropertyName("directDebugManifests")
    inputs.files(directReleaseFiles).withPropertyName("directReleaseManifests")

    doLast {
        fun readMergedManifest(taskName: String, files: org.gradle.api.file.FileCollection): String {
            val candidates = files.files.flatMap { root ->
                when {
                    root.isFile && root.name == "AndroidManifest.xml" -> listOf(root)
                    root.isDirectory -> root.walkTopDown()
                        .filter { it.isFile && it.name == "AndroidManifest.xml" }
                        .toList()
                    else -> emptyList()
                }
            }.distinct()
            if (candidates.isEmpty()) {
                throw GradleException("No merged AndroidManifest.xml found in outputs of task '$taskName'.")
            }
            return candidates.first().readText(Charsets.UTF_8)
        }

        val expectedPackageAttr = """package="com.badships.photosend""""

        val playChecks = listOf(
            "processPlayDebugManifest" to playDebugFiles.get(),
            "processPlayReleaseManifest" to playReleaseFiles.get(),
        )
        for ((taskName, files) in playChecks) {
            val xml = readMergedManifest(taskName, files)
            if (!xml.contains(expectedPackageAttr)) {
                throw GradleException("$taskName manifest missing $expectedPackageAttr")
            }
            if (xml.contains("REQUEST_INSTALL_PACKAGES", ignoreCase = true)) {
                throw GradleException("$taskName manifest must NOT contain REQUEST_INSTALL_PACKAGES")
            }
            if (xml.contains("FileProvider", ignoreCase = true)) {
                throw GradleException("$taskName manifest must NOT contain FileProvider")
            }
            if (xml.contains(".fileprovider", ignoreCase = true)) {
                throw GradleException("$taskName manifest must NOT contain .fileprovider")
            }
        }

        val directChecks = listOf(
            "processDirectDebugManifest" to directDebugFiles.get(),
            "processDirectReleaseManifest" to directReleaseFiles.get(),
        )
        for ((taskName, files) in directChecks) {
            val xml = readMergedManifest(taskName, files)
            if (!xml.contains(expectedPackageAttr)) {
                throw GradleException("$taskName manifest missing $expectedPackageAttr")
            }
            if (!xml.contains("android.permission.REQUEST_INSTALL_PACKAGES")) {
                throw GradleException("$taskName manifest must declare android.permission.REQUEST_INSTALL_PACKAGES")
            }
            if (!xml.contains("com.badships.photosend.fileprovider")) {
                throw GradleException("$taskName manifest must declare com.badships.photosend.fileprovider")
            }
        }
    }
}
