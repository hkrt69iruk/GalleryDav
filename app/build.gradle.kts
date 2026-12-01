import java.io.FileInputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.application")
}

// 复用本机已有的签名配置（E:\AI\keystore.properties + E:\AI\MT.jks）。
// CI（GitHub Actions）上没有这个文件，改由环境变量注入，见 signingConfigs 里的 GDAV_*。
val keystorePropsFile = file("E:\\AI\\keystore.properties")
val keystoreProps = Properties()
if (keystorePropsFile.exists()) {
    FileInputStream(keystorePropsFile).use { keystoreProps.load(it) }
}

fun envOr(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

val isWindows = System.getProperty("os.name").lowercase().contains("win")

android {
    namespace = "com.muort.gallerydav"

    // libxposed api 102.0.0 的 aar-metadata 要求 minCompileSdk=37
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        // 发布到 Xposed-Modules-Repo 要求包名可自证：com.* 需要域名 TXT 记录，
        // 没有域名就走 io.github.<用户名> 前缀。namespace 保持不变，Java 包名/资源 id 都不动。
        applicationId = "io.github.muort521.gallerydav"
        minSdk = 29
        targetSdk = 37
        versionCode = 170
        versionName = "1.7.0"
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
            // CI 走环境变量（GDAV_KEYSTORE_FILE 指向 workflow 里 decode 出来的 jks），
            // 本机走 E:\AI\keystore.properties，两条路互不干扰。
            storeFile = file(
                envOr("GDAV_KEYSTORE_FILE")
                    ?: keystoreProps.getProperty("storeFile", "E:\\AI\\MT.jks")
            )
            storePassword = envOr("GDAV_STORE_PASSWORD")
                ?: keystoreProps.getProperty("storePassword", "")
            keyAlias = envOr("GDAV_KEY_ALIAS")
                ?: keystoreProps.getProperty("keyAlias", "")
            keyPassword = envOr("GDAV_KEY_PASSWORD")
                ?: keystoreProps.getProperty("keyPassword", "")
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

// 纯 Java 模块：把 AGP 9 内置 Kotlin 带进来的 stdlib 只从运行时依赖里摘掉，
// 编译类路径保留，否则 javac 解析 libxposed 的 Kotlin 注解时会报 unknown enum constant
configurations.configureEach {
    if (name.endsWith("RuntimeClasspath")) {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
        exclude(group = "org.jetbrains", module = "annotations")
    }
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
        // Windows 带 .exe/.bat，Linux/macOS 没有后缀
        val zipalign = file("$btDir/" + if (isWindows) "zipalign.exe" else "zipalign")
        val apksigner = file("$btDir/" + if (isWindows) "apksigner.bat" else "apksigner")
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
            val signArgs = arrayOf(
                "sign",
                "--ks", signing.storeFile!!.absolutePath,
                "--ks-pass", "pass:${signing.storePassword!!}",
                "--ks-key-alias", signing.keyAlias!!,
                "--key-pass", "pass:${signing.keyPassword!!}",
                "--out", apk.absolutePath,
                aligned.absolutePath
            )
            if (isWindows) {
                runCommand(apksigner.absolutePath, *signArgs)
            } else {
                // Linux/macOS 上 apksigner 是 shell 脚本，用 sh 起最稳（不依赖仓库里的可执行位）
                runCommand("sh", apksigner.absolutePath, *signArgs)
            }
        } finally {
            stripped.delete()
            aligned.delete()
        }

        logger.lifecycle("已从 APK 中移除 AGP 构建元数据: ${metadataToStrip.joinToString()}")
    }
}
