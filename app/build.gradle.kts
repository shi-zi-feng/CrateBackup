import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wechatpro.phonebackup"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.wechatpro.phonebackup"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }

    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/rustJniLibs").get().asFile)

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // TODO: formal release needs a real keystore. Do NOT ship with debug signing.
            signingConfig = signingConfigs["debug"]
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
            keepDebugSymbols += setOf("**/libphone_backup.so", "**/libphone_backup_worker.so")
            excludes += setOf("**/armeabi/**", "**/armeabi-v7a/**", "**/x86/**", "**/x86_64/**")
        }
        resources {
            excludes += "META-INF/*.version"
            excludes += "META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.documentfile:documentfile:1.1.0")
    implementation("com.tencent.wcdb:wcdb-android:1.1-19")
    implementation("com.squareup.okhttp3:okhttp:4.12.0") // WebDAV sync
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.9") // NAS sync over SMB
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20260814")
}

val buildRustBackup by tasks.registering(Exec::class) {
    group = "build"
    description = "Build the ARM64 backup JNI library and worker (no APK)."
    inputs.dir(rootProject.file("native/rust-phone-backup/src"))
    inputs.files(rootProject.file("native/rust-phone-backup/Cargo.toml"))
    outputs.dir(layout.buildDirectory.dir("generated/rustJniLibs"))
    commandLine(
        "powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass",
        "-File", rootProject.file("tools/build-rust-backup.ps1"),
        "-OutputDir", layout.buildDirectory.dir("generated/rustJniLibs/arm64-v8a").get().asFile.absolutePath
    )
}
tasks.configureEach {
    if (name.startsWith("merge") && (name.endsWith("NativeLibs") || name.endsWith("JniLibFolders"))) {
        dependsOn(buildRustBackup)
    }
}
