import org.gradle.internal.os.OperatingSystem

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val coreDir = rootProject.projectDir.parentFile.resolve("core")
val generatedKotlinDir = layout.buildDirectory.dir("generated/uniffi/kotlin")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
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
            java.srcDir(generatedKotlinDir)
            jniLibs.srcDir(jniLibsDir)
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.14.0@aar")
}

val buildHostCoreForBindgen by tasks.registering(Exec::class) {
    group = "rust"
    description = "Builds host agentdroid_core cdylib so uniffi-bindgen can inspect scaffolding metadata."
    workingDir = coreDir
    commandLine("cargo", "build", "--lib", "--locked", "-j", "2")
    onlyIf { !skipRustBuild }
}

val generateUniFFIBindings by tasks.registering(Exec::class) {
    group = "rust"
    description = "Generates Kotlin UniFFI bindings via host uniffi-bindgen binary."
    dependsOn(buildHostCoreForBindgen)
    workingDir = coreDir
    val outDir = generatedKotlinDir.get().asFile
    doFirst {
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
    description = "Cross-compiles agentdroid_core release .so for Android via cargo-ndk."
    workingDir = coreDir
    val outJni = jniLibsDir.asFile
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

tasks.named("preBuild") {
    dependsOn(generateUniFFIBindings)
    dependsOn(buildRustAndroidLibs)
}
