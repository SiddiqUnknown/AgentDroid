import org.gradle.internal.os.OperatingSystem

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val coreDir = rootProject.projectDir.parentFile.resolve("core")
val generatedNormalKotlinDir = layout.buildDirectory.dir("generated/uniffi/normal/kotlin")
val generatedOfflineKotlinDir = layout.buildDirectory.dir("generated/uniffi/offlineTest/kotlin")
val normalJniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
val offlineJniLibsDir = layout.buildDirectory.dir("generated/rustJni/offlineTest")
val includeX8664 = (findProperty("includeX86_64")?.toString()?.toBoolean() == true)
val skipRustBuild = (findProperty("skipRustBuild")?.toString()?.toBoolean() == true)
val skipCargoNdk = (findProperty("skipCargoNdk")?.toString()?.toBoolean() == true)

fun resolveCargoTargetDir(): File {
    val envTarget = System.getenv("CARGO_TARGET_DIR")
    return if (!envTarget.isNullOrBlank()) File(envTarget) else coreDir.resolve("target")
}

fun hostCdylibFile(): File {
    val os = OperatingSystem.current()
    val name = when {
        os.isWindows -> "agentdroid_core.dll"
        os.isMacOsX -> "libagentdroid_core.dylib"
        else -> "libagentdroid_core.so"
    }
    return resolveCargoTargetDir().resolve("debug").resolve(name)
}

base {
    archivesName.set("AgentDroid")
}

android {
    namespace = "dev.agentdroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.agentdroid"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-phase1"

        ndk {
            abiFilters += "arm64-v8a"
            if (includeX8664) {
                abiFilters += "x86_64"
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        create("offlineTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".offlinetest"
            matchingFallbacks += listOf("debug")
        }
        create("offlineDiag") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".offlinediag"
            matchingFallbacks += listOf("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            // Isolate native .so per buildType so normal debug/release and offlineTest never mix.
            jniLibs.setSrcDirs(emptyList<File>())
        }
        getByName("debug") {
            java.srcDir(generatedNormalKotlinDir)
            jniLibs.srcDir(normalJniLibsDir)
        }
        getByName("release") {
            java.srcDir(generatedNormalKotlinDir)
            jniLibs.srcDir(normalJniLibsDir)
        }
        getByName("offlineTest") {
            java.srcDir(generatedOfflineKotlinDir)
            jniLibs.srcDir(offlineJniLibsDir)
        }
        getByName("offlineDiag") {
            java.srcDir(generatedOfflineKotlinDir)
            jniLibs.srcDir(offlineJniLibsDir)
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.maxHeapSize = "1024m"
            }
        }
    }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

val buildHostCoreForBindgen by tasks.registering(Exec::class) {
    group = "rust"
    description = "Builds default host agentdroid_core cdylib (without offline test provider)."
    workingDir = coreDir
    commandLine("cargo", "build", "--lib", "--locked", "-j", "2")
    onlyIf { !skipRustBuild }
}

val generateUniFFIBindings by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generates normal Kotlin UniFFI bindings via host uniffi-bindgen binary."
    dependsOn(buildHostCoreForBindgen)
    workingDir = coreDir
    val outDir = generatedNormalKotlinDir.get().asFile
    doFirst {
        outDir.deleteRecursively()
        outDir.mkdirs()
    }
    commandLine(
        "cargo",
        "run",
        "--locked",
        "-j",
        "2",
        "--features",
        "bindgen-cli",
        "--bin",
        "uniffi-bindgen",
        "--",
        "generate",
        "--library",
        hostCdylibFile().absolutePath,
        "--language",
        "kotlin",
        "--config",
        coreDir.resolve("uniffi.toml").absolutePath,
        "--no-format",
        "--out-dir",
        outDir.absolutePath
    )
    onlyIf { !skipRustBuild }
}

val buildRustAndroidLibs by tasks.registering(Exec::class) {
    group = "rust"
    description = "Cross-compiles default agentdroid_core release .so for Android via cargo-ndk."
    workingDir = coreDir
    val outJni = normalJniLibsDir.asFile
    doFirst {
        outJni.mkdirs()
    }
    val args = mutableListOf(
        "cargo",
        "ndk",
        "-t",
        "arm64-v8a"
    )
    if (includeX8664) {
        args.addAll(listOf("-t", "x86_64"))
    }
    args.addAll(
        listOf(
            "--platform",
            "29",
            "-o",
            outJni.absolutePath,
            "build",
            "--release",
            "--locked",
            "-j",
            "2"
        )
    )
    commandLine(args)
    onlyIf { !skipRustBuild && !skipCargoNdk }
}

val buildOfflineTestHostCoreForBindgen by tasks.registering(Exec::class) {
    group = "rust"
    description = "Builds offlineTest host agentdroid_core cdylib with offline-test-provider feature."
    workingDir = coreDir
    commandLine(
        "cargo",
        "build",
        "--lib",
        "--locked",
        "--features",
        "offline-test-provider",
        "-j",
        "2"
    )
    onlyIf { !skipRustBuild }
}

val generateOfflineTestUniFFIBindings by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generates offlineTest Kotlin UniFFI bindings (with offline-test-provider)."
    dependsOn(buildOfflineTestHostCoreForBindgen)
    workingDir = coreDir
    val outDir = generatedOfflineKotlinDir.get().asFile
    doFirst {
        outDir.deleteRecursively()
        outDir.mkdirs()
    }
    commandLine(
        "cargo",
        "run",
        "--locked",
        "-j",
        "2",
        "--features",
        "bindgen-cli,offline-test-provider",
        "--bin",
        "uniffi-bindgen",
        "--",
        "generate",
        "--library",
        hostCdylibFile().absolutePath,
        "--language",
        "kotlin",
        "--config",
        coreDir.resolve("uniffi.toml").absolutePath,
        "--no-format",
        "--out-dir",
        outDir.absolutePath
    )
    onlyIf { !skipRustBuild }
}

val buildOfflineTestRustAndroidLibs by tasks.registering(Exec::class) {
    group = "rust"
    description = "Cross-compiles offlineTest agentdroid_core .so with offline-test-provider."
    workingDir = coreDir
    val outJni = offlineJniLibsDir.get().asFile
    doFirst {
        outJni.deleteRecursively()
        outJni.mkdirs()
    }
    val args = mutableListOf(
        "cargo",
        "ndk",
        "-t",
        "arm64-v8a"
    )
    if (includeX8664) {
        args.addAll(listOf("-t", "x86_64"))
    }
    args.addAll(
        listOf(
            "--platform",
            "29",
            "-o",
            outJni.absolutePath,
            "build",
            "--release",
            "--locked",
            "--features",
            "offline-test-provider",
            "-j",
            "2"
        )
    )
    commandLine(args)
    onlyIf { !skipRustBuild && !skipCargoNdk }
}

tasks.configureEach {
    when (name) {
        "preDebugBuild", "preReleaseBuild" -> {
            dependsOn(generateUniFFIBindings)
            dependsOn(buildRustAndroidLibs)
        }
        "preOfflineTestBuild", "preOfflineDiagBuild" -> {
            dependsOn(generateOfflineTestUniFFIBindings)
            dependsOn(buildOfflineTestRustAndroidLibs)
        }
    }
}
