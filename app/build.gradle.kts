import java.io.FileInputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
}

// 复用本机已有的签名配置（E:\AI\keystore.properties + E:\AI\MT.jks）
val keystorePropsFile = file("E:\\AI\\keystore.properties")
val keystoreProps = Properties()
if (keystorePropsFile.exists()) {
    FileInputStream(keystorePropsFile).use { keystoreProps.load(it) }
}

android {
    namespace = "com.muort.gallerydav"

    // libxposed api 102.0.0 的 aar-metadata 要求 minCompileSdk=37
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "com.muort.gallerydav"
        minSdk = 29
        targetSdk = 37
        versionCode = 169
        versionName = "1.6.9"
        // 发布版默认关日志；要抓现场就 -PverboseLogs=true 打一个测试包（签名不变，可覆盖安装）
        buildConfigField(
            "boolean",
            "VERBOSE_LOGS",
            providers.gradleProperty("verboseLogs").getOrElse("false")
        )
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            storeFile = file(keystoreProps.getProperty("storeFile", "E:\\AI\\MT.jks"))
            storePassword = keystoreProps.getProperty("storePassword", "")
            keyAlias = keystoreProps.getProperty("keyAlias", "")
            keyPassword = keystoreProps.getProperty("keyPassword", "")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            // AGP 8.3+ 会把 Git revision 写进 META-INF/version-control-info.textproto
            vcsInfo {
                include = false
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            isMinifyEnabled = false
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/DEPENDENCIES"
            excludes += "/META-INF/LICENSE*"
            excludes += "/META-INF/NOTICE*"
            excludes += "/META-INF/*.version"
        }
    }
}

dependencies {
    // API 102 的 libxposed 桩：compileOnly，绝不能打进 APK
    compileOnly("io.github.libxposed:api:102.0.0")
    // 仅编译期注解，同样不进 APK
    compileOnly("androidx.annotation:annotation:1.10.0")
}

// 纯 Java 模块：把 AGP 9 内置 Kotlin 带进来的 stdlib 从运行时依赖里摘掉
configurations.configureEach {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    exclude(group = "org.jetbrains", module = "annotations")
}

// =============================================================================
// 移除 AGP 强制注入的构建元数据（app-metadata.properties）
// =============================================================================
private val metadataToStrip = setOf(
    "META-INF/com/android/build/gradle/app-metadata.properties"
)

fun runCommand(vararg args: String) {
    val process = ProcessBuilder(*args)
        .redirectErrorStream(true)
        .start()
    val exitCode = process.waitFor()
    if (exitCode != 0) {
        val output = process.inputStream.bufferedReader().readText()
        throw GradleException("命令执行失败 (exit=$exitCode): ${args.joinToString(" ")}\n$output")
    }
}

fun findSdkDir(): java.io.File {
    val localProps = file("${rootDir}/local.properties")
    if (localProps.exists()) {
        val props = Properties()
        FileInputStream(localProps).use { props.load(it) }
        val sdkDir = props.getProperty("sdk.dir")
        if (sdkDir != null) {
            return file(sdkDir.replace("\\:", ":"))
        }
    }
    val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (env != null) {
        return file(env)
    }
    throw GradleException("找不到 Android SDK 路径，请设置 local.properties 中的 sdk.dir 或 ANDROID_HOME")
}

tasks.matching { it.name == "packageRelease" }.configureEach {
    doLast {
        val apk = outputs.files.asFileTree.files.first { it.extension == "apk" }
        val sdkDir = findSdkDir()
        val btDir = file("$sdkDir/build-tools/${android.buildToolsVersion}")
        val zipalign = file("$btDir/zipalign.exe")
        val apksigner = file("$btDir/apksigner.bat")
        val signing = android.signingConfigs.getByName("release")

        val stripped = file("${apk.parentFile}/${apk.nameWithoutExtension}-stripped.apk")
        val aligned = file("${apk.parentFile}/${apk.nameWithoutExtension}-aligned.apk")

        try {
            val zipIn = ZipFile(apk)
            try {
                val zipOut = ZipOutputStream(stripped.outputStream())
                try {
                    val entries = zipIn.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.name !in metadataToStrip) {
                            val newEntry = ZipEntry(entry.name)
                            newEntry.time = entry.time
                            // resources.arsc 必须保持 STORED，否则 Android 11+ 安装失败
                            if (entry.method == ZipEntry.STORED) {
                                newEntry.method = ZipEntry.STORED
                                newEntry.size = entry.size
                                newEntry.crc = entry.crc
                                newEntry.compressedSize = entry.size
                            } else {
                                newEntry.method = ZipEntry.DEFLATED
                            }
                            zipOut.putNextEntry(newEntry)
                            if (!entry.isDirectory) {
                                zipIn.getInputStream(entry).copyTo(zipOut)
                            }
                            zipOut.closeEntry()
                        }
                    }
                } finally {
                    zipOut.close()
                }
            } finally {
                zipIn.close()
            }

            runCommand(zipalign.absolutePath, "-f", "4", stripped.absolutePath, aligned.absolutePath)
            runCommand(
                apksigner.absolutePath, "sign",
                "--ks", signing.storeFile!!.absolutePath,
                "--ks-pass", "pass:${signing.storePassword!!}",
                "--ks-key-alias", signing.keyAlias!!,
                "--key-pass", "pass:${signing.keyPassword!!}",
                "--out", apk.absolutePath,
                aligned.absolutePath
            )
        } finally {
            stripped.delete()
            aligned.delete()
        }

        logger.lifecycle("已从 APK 中移除 AGP 构建元数据: ${metadataToStrip.joinToString()}")
    }
}
