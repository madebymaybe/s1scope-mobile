import java.io.FileInputStream
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.protobuf")
}

// gRPC/protobuf versions kept in step with relay/ and scooter-service/.
val osmdroidVersion = "6.1.20"
val grpcVersion = "1.85.1"
val grpcKotlinVersion = "1.5.0"
val protobufVersion = "4.36.2"

// Release signing credentials, kept in a git-ignored phone-app/keystore.properties
// (the keystore itself lives outside the repository). Without it, release
// builds are left unsigned rather than failing debug builds.
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}

android {
    namespace = "com.s1scope.mobile"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.s1scope.mobile"
        minSdk = 29
        targetSdk = 35
        versionCode = 11
        versionName = "0.2.4"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // Kadb pulls BouncyCastle 1.86 (bcprov/bcutil/bcpkix), whose jars
            // each carry the same META-INF license files.
            excludes += setOf(
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE.txt",
            )
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    testOptions {
        // org.json comes from the stubbed android.jar in JVM tests; the test
        // dependency below supplies the real implementation.
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    // 2026.09.00 (Compose 1.12.1) is the newest BOM that builds against the
    // installed android-37.0 platform; 1.13.x requires compileSdk 37.1.
    // Shared record schema / dev envelope, substituted from the ../protocol included build.
    // lazysodium-java supplies the JNA bindings (same API on Android); its
    // desktop JNA jar is excluded below in favour of JNA's Android AAR
    // (libjnidispatch.so per ABI). libsodium itself is packaged as a JNI lib in
    // app/src/main/jniLibs so SodiumJava's system-library load finds it.
    implementation("com.olaha:OlaCompanionProtocol") {
        exclude(group = "net.java.dev.jna", module = "jna")
    }
    implementation("net.java.dev.jna:jna:5.12.1@aar") { isTransitive = false }
    // JVM unit tests run on the host and need the desktop JNA jar (with its
    // native dispatch library); the Android AAR only carries Android ABIs.
    testImplementation("net.java.dev.jna:jna:5.12.1") { isTransitive = false }

    // Relay sync: sync.proto stubs (lite runtime) and the OkHttp gRPC transport.
    implementation("com.google.protobuf:protobuf-javalite:$protobufVersion")
    implementation("com.google.protobuf:protobuf-kotlin-lite:$protobufVersion")
    implementation("io.grpc:grpc-okhttp:$grpcVersion")
    implementation("io.grpc:grpc-protobuf-lite:$grpcVersion")
    implementation("io.grpc:grpc-stub:$grpcVersion")
    implementation("io.grpc:grpc-kotlin-stub:$grpcKotlinVersion")

    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Argon2id for encrypted history backups (SECURITY_CONTRACT "History
    // backup"); ChaCha20-Poly1305 itself comes from the platform provider.
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // QR pairing-code scanning (decoded from a camera photo; no camera permission needed).
    implementation("com.google.zxing:core:3.5.3")
    // Phone-side ADB client for installing/updating S1Scope Node on the
    // scooter with no PC (the same library OpenDash Companion uses).
    // Apache-2.0; NOTICE attribution is carried in the app licenses.
    implementation("com.flyfishxu:kadb:2.1.5")

    // In-app OpenStreetMap for the live scooter location (no API key; tiles
    // are fetched from the public OSM tile service and cached on disk).
    // 6.1.20 is the latest published release on Maven Central (Aug 2024).
    // It was built against compileSdk 34 / targetSdk 33 with minSdk 1, so it
    // consumes cleanly under this app's compileSdk 37 / targetSdk 35 /
    // minSdk 29 — an older-compiled library AAR is fine, the reverse would
    // not be. Apache-2.0; the "© OpenStreetMap contributors" attribution
    // (osmdroid CopyrightOverlay, added in LiveLocationMapView) must stay.
    implementation("org.osmdroid:osmdroid-android:$osmdroidVersion")

    debugImplementation(composeBom)
    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for the JVM unit tests instead of the stubbed android.jar.
    testImplementation("org.json:json:20250517")
    // In-process gRPC transport for the fake-relay integration test.
    testImplementation("io.grpc:grpc-inprocess:$grpcVersion")
    // Real SQLite on the JVM so the sync ledger's unique index and watermark
    // query are exercised without Robolectric.
    testImplementation("org.xerial:sqlite-jdbc:3.55.0.0")
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
    plugins {
        create("grpc") { artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion" }
        create("grpckotlin") {
            artifact = "io.grpc:protoc-gen-grpc-kotlin:$grpcKotlinVersion:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins {
                create("grpc") { option("lite") }
                create("grpckotlin") { option("lite") }
            }
            task.builtins {
                create("java") { option("lite") }
                create("kotlin") { option("lite") }
            }
        }
    }
}
