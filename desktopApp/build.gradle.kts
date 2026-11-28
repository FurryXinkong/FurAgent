
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.io.FileOutputStream
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.compose")
    id("org.jetbrains.kotlin.plugin.compose")
}

group = "net.xinkong.furagent"

// ========== 构建期内置 Python（仅桌面端 windows-x64）===========
// 用 python.org 官方 embeddable 包（PSF License v2）+ 注入 pip。
// 只影响打 Exe 包；gradle run / compile 不触发下载。
// 原先此段在 tool/bundled-python.gradle.kts，用户会清理 tool 目录，故内联合并。
val pythonVersion = "3.12.10"
// 浏览器驱动包随内置运行时一起分发。只装 Python 包，不跑 `playwright install`：
// 浏览器用系统已装的 Edge/Chrome，FurAgent 不分发也不下载浏览器本体。
val playwrightVersion = "1.65.2"
val embedZipName = "python-$pythonVersion-embed-amd64.zip"
val pythonOrgUrl = "https://www.python.org/ftp/python/$pythonVersion/$embedZipName"
val getPipUrl = "https://bootstrap.pypa.io/get-pip.py"

val bundledDir = layout.projectDirectory.dir("resources/windows-x64/python").asFile
val markerFile = File(bundledDir, ".bundled-version")
val markerContent = "python-$pythonVersion-embed-amd64+pip+playwright-$playwrightVersion"

fun downloadBundled(url: String, target: File) {
    target.parentFile.mkdirs()
    URL(url).openStream().use { input ->
        FileOutputStream(target).use { output -> input.copyTo(output) }
    }
}

/** 协议文件下载失败只警告、不阻断打包：GitHub raw 在国内常常连不上。 */
fun downloadLicenseBestEffort(url: String, target: File) {
    if (target.isFile && target.length() > 0) return
    try {
        downloadBundled(url, target)
    } catch (e: Exception) {
        logger.warn("Could not download ${target.name} from $url (${e.message}); " +
            "skipping it. Bundled Python still works; distribute the license separately if required.")
        target.delete()
    }
}

fun unzipBundled(zip: File, dest: File) {
    dest.mkdirs()
    ZipInputStream(zip.inputStream()).use { zis ->
        var entry = zis.nextEntry
        while (entry != null) {
            val out = File(dest, entry.name)
            if (entry.isDirectory) out.mkdirs()
            else {
                out.parentFile.mkdirs()
                FileOutputStream(out).use { zis.copyTo(it) }
            }
            zis.closeEntry()
            entry = zis.nextEntry
        }
    }
}

val prepareBundledPython by tasks.registering {
    group = "furagent"
    description = "Download and prepare bundled CPython (with pip) for desktop packaging"
    onlyIf { System.getProperty("os.name").lowercase().contains("windows") }
    doLast {
        if (markerFile.isFile && markerFile.readText().trim() == markerContent) {
            logger.lifecycle("Bundled Python $markerContent already prepared, skip.")
            return@doLast
        }
        val tmpDir = layout.buildDirectory.dir("bundled-python").get().asFile.also { it.mkdirs() }
        val zip = File(tmpDir, embedZipName)
        logger.lifecycle("Downloading bundled Python from $pythonOrgUrl")
        downloadBundled(pythonOrgUrl, zip)
        unzipBundled(zip, bundledDir)

        // 让 embeddable 解释器能看到 site-packages 与 ._pth 追加路径
        val pth = File(bundledDir, "python312._pth")
        val pthTarget = listOf(File(bundledDir, "python312._pth"), File(bundledDir, "python$pythonVersion._pth"))
            .firstOrNull { it.isFile } ?: pth
        if (pthTarget.isFile) {
            val text = pthTarget.readText()
            if (!text.contains("site-packages")) {
                pthTarget.writeText(text + "Lib\\site-packages\nimport site\n")
            }
        }

        // 注入 pip（用内置解释器执行官方 get-pip.py）
        val getPip = File(tmpDir, "get-pip.py")
        logger.lifecycle("Downloading get-pip.py")
        downloadBundled(getPipUrl, getPip)
        val exe = File(bundledDir, "python.exe")
        val pb = ProcessBuilder(exe.absolutePath, getPip.absolutePath, "--no-warn-script-location")
            .directory(bundledDir).inheritIO()
        if (pb.start().waitFor() != 0) throw GradleException("get-pip.py failed")

        // playwright：运行期直接用，用户机器上不需要 pip install
        val sitePackages = File(bundledDir, "Lib/site-packages")
        logger.lifecycle("Installing playwright $playwrightVersion into the bundled Python")
        val pwInstall = ProcessBuilder(
            exe.absolutePath, "-m", "pip", "install",
            "--disable-pip-version-check", "--no-warn-script-location",
            "--target", sitePackages.absolutePath,
            "playwright==$playwrightVersion"
        ).directory(bundledDir).inheritIO()
        if (pwInstall.start().waitFor() != 0) throw GradleException("pip install playwright failed")

        // 协议文件：PSF License v2 + CPython 第三方组件声明
        val licenseDir = File(bundledDir, "LICENSES")
        licenseDir.mkdirs()
        downloadLicenseBestEffort(
            "https://raw.githubusercontent.com/python/cpython/$pythonVersion/LICENSE",
            File(licenseDir, "CPython-LICENSE.txt")
        )
        downloadLicenseBestEffort(
            "https://raw.githubusercontent.com/python/cpython/$pythonVersion/ACKNOWLEDGEMENTS",
            File(licenseDir, "CPython-ACKNOWLEDGEMENTS.txt")
        )
        markerFile.writeText(markerContent)
        logger.lifecycle("Bundled Python ready at ${bundledDir.absolutePath}")
    }
}

// 打原生包前确保 Python 就绪；普通 compile 不触发（避免开发期每次下载）。
tasks.matching { it.name.contains("package", ignoreCase = true) || it.name.contains("jpackage", ignoreCase = true) }
    .configureEach { dependsOn(prepareBundledPython) }
// ========== 内置 Python 结束 ==========

// ========== 构建期内置 scrcpy（仅桌面端 windows-x64）==========
// scrcpy 是 Genymobile 的 Apache License 2.0 项目，允许随包分发（附 LICENSE + 保留版权）。
// 用官方 release 的 win64 zip，只影响打 Exe 包；gradle run / compile 不触发下载。
// 校验官方 SHA-256，避免拿到被篡改的二进制；下载失败只警告不阻断打包，
// 运行时 ScrcpyLocator 仍会回退到 PATH / 用户手工放置。
val scrcpyVersion = "5.0.1"
val scrcpyZipName = "scrcpy-win64-v$scrcpyVersion.zip"
val scrcpyUrl = "https://github.com/Genymobile/scrcpy/releases/download/v$scrcpyVersion/$scrcpyZipName"
// 国内 GitHub 直连常超时；镜像只作为回退，统一用官方 SHA-256 校验内容一致。
val scrcpyMirrorUrls = listOf(
    "https://ghproxy.net/$scrcpyUrl",
    "https://mirror.ghproxy.com/$scrcpyUrl"
)
val scrcpySha256 = "b12a2c4ee8be317422451fc7dcf8ee20a71b5ea7ef9ad73ddd825a25316227a5"
val scrcpyDir = layout.projectDirectory.dir("resources/windows-x64/scrcpy").asFile
val scrcpyMarker = File(scrcpyDir, ".bundled-version")
val scrcpyMarkerContent = "scrcpy-win64-v$scrcpyVersion"

fun sha256Of(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
    }
    return md.digest().joinToString("") { "%02x".format(it) }
}

val prepareBundledScrcpy by tasks.registering {
    group = "furagent"
    description = "Download and verify official scrcpy win64 zip for desktop packaging"
    onlyIf {
        System.getProperty("os.name").lowercase().contains("windows") &&
            !System.getProperties().containsKey("furagent.skipScrcpyBundle")
    }
    doLast {
        if (scrcpyMarker.isFile && scrcpyMarker.readText().trim() == scrcpyMarkerContent &&
            File(scrcpyDir, "scrcpy.exe").isFile
        ) {
            logger.lifecycle("Bundled scrcpy $scrcpyMarkerContent already prepared, skip.")
            return@doLast
        }
        try {
            val tmpDir = layout.buildDirectory.dir("bundled-scrcpy").get().asFile.also { it.mkdirs() }
            val zip = File(tmpDir, scrcpyZipName)
            var downloaded = false
            for (url in listOf(scrcpyUrl) + scrcpyMirrorUrls) {
                try {
                    logger.lifecycle("Downloading scrcpy from $url")
                    downloadBundled(url, zip)
                    downloaded = true
                    break
                } catch (e: Exception) {
                    logger.warn("scrcpy download from $url failed: ${e.message}")
                    zip.delete()
                }
            }
            if (!downloaded) throw GradleException("All scrcpy download sources failed")
            val actual = sha256Of(zip)
            if (!actual.equals(scrcpySha256, ignoreCase = true)) {
                throw GradleException(
                    "scrcpy SHA-256 mismatch: expected $scrcpySha256 but got $actual. " +
                    "Refusing to bundle a possibly tampered binary."
                )
            }
            scrcpyDir.mkdirs()
            // 清空旧版本残留，避免新旧 dll 混用导致启动失败；保留 NOTICE.txt（本项目的合规声明）。
            scrcpyDir.listFiles()?.filter { it.name != "NOTICE.txt" }?.forEach { it.deleteRecursively() }
            // 官方 zip 带一层顶层目录（scrcpy-win64-vX.Y.Z/），解压到临时目录后上移一层，
            // 让 scrcpy.exe 直接落在 scrcpyDir 下，与 ScrcpyLocator 的期望一致。
            val unpackDir = File(layout.buildDirectory.get().asFile, "bundled-scrcpy-unpack")
            unpackDir.deleteRecursively()
            unzipBundled(zip, unpackDir)
            val top = unpackDir.listFiles()?.singleOrNull { it.isDirectory }
                ?: throw GradleException("Unexpected scrcpy zip layout: no single top-level directory")
            top.copyRecursively(scrcpyDir, overwrite = true)
            unpackDir.deleteRecursively()
            // LICENSE.txt 由官方 zip 自带（Apache 2.0 全文），无需额外下载。
            if (!File(scrcpyDir, "LICENSE.txt").isFile) {
                downloadLicenseBestEffort(
                    "https://raw.githubusercontent.com/Genymobile/scrcpy/v$scrcpyVersion/LICENSE",
                    File(scrcpyDir, "LICENSE.txt")
                )
            }
            // 合规声明随二进制自动生成（二进制不入库，NOTICE 也不单独入库）。
            File(scrcpyDir, "NOTICE.txt").writeText(
                "scrcpy $scrcpyVersion is distributed under the Apache License, Version 2.0.\n" +
                    "Full license text: see LICENSE.txt in this directory.\n" +
                    "Source: https://github.com/Genymobile/scrcpy\n" +
                    "FurAgent uses the official unmodified release binary and invokes it as a\n" +
                    "separate child process. No scrcpy source code was modified.\n" +
                    "\"scrcpy\" is a trademark of its respective owners; FurAgent is not affiliated.\n"
            )
            scrcpyMarker.writeText(scrcpyMarkerContent)
            logger.lifecycle("Bundled scrcpy $scrcpyMarkerContent ready at ${scrcpyDir.absolutePath}")
        } catch (e: Exception) {
            logger.warn(
                "Could not prepare bundled scrcpy (${e.message}); skipping it. " +
                "Packaging continues without scrcpy; runtime falls back to PATH / manual install. " +
                "Re-run with -Dfuragent.skipScrcpyBundle to suppress this task."
            )
            scrcpyMarker.delete()
        }
    }
}

tasks.matching { it.name.contains("package", ignoreCase = true) || it.name.contains("jpackage", ignoreCase = true) }
    .configureEach { dependsOn(prepareBundledScrcpy) }
// 开发期 gradle run 也准备 scrcpy（marker 命中时瞬间跳过；ScrcpyLocator 开发期读这个目录）。
tasks.matching { it.name == "run" }.configureEach { dependsOn(prepareBundledScrcpy) }
// 必须让资源复制发生在下载之后，否则首次构建会先复制空目录再下载，打进安装包的就是空壳。
tasks.matching { it.name.contains("prepareAppResources", ignoreCase = true) }
    .configureEach { dependsOn(prepareBundledScrcpy) }
// ========== 内置 scrcpy 结束 ==========


// 版本号：构建时刻的 yyyy.MM.dd.HHmm（Windows 安装包要求点分数字格式）
val furagentVersion: String = rootProject.extra["buildVersionNameDotted"] as String
version = furagentVersion

dependencies {
    implementation(compose.desktop.currentOs)
    // MiSans 全局字体：compose resources 资源访问器（Res.font.*）
    implementation(compose.components.resources)
    implementation("org.jetbrains.compose.material3:material3:1.9.0")
    implementation(project(":shared"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.java-websocket:Java-WebSocket:1.6.0")
    implementation("org.json:json:20260814")

    // JNA：Windows 原生能力直调（输入注入 / 注册表 / 窗口管理 / 热键）。
    // jna-platform 提供 Advapi32Util(注册表)、User32(窗口/光标) 等高层封装；
    // keybd_event/mouse_event 因 platform 未直接暴露，在 Win32Native 里自定义接口声明。
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("net.java.dev.jna:jna-platform:5.19.1")

    // Haze 2：Compose Multiplatform 的实时背景模糊（桌面端真毛玻璃）。
    // 必须保持 core 与 effect 模块同一版本；blur 模块单独引入，glass 暂不用。
    implementation("dev.chrisbanes.haze:haze:2.1.0")
    implementation("dev.chrisbanes.haze:haze-blur:2.1.0")
    implementation("dev.chrisbanes.haze:haze-blur-materials:2.1.0")
    // 修改历史 SQLite 存储：历史一条表（元数据+patch+改前备份），替代 manifest.jsonl
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")

// 单测：验证 document 工具确实产出内容，而不是「成功 + 空模板」。
testImplementation("junit:junit:4.13.2")
testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

// 文档生成 Apache POI：纯 Java，无外部依赖，同时支持 docx / xlsx / pptx。
    // 仅桌面端引入（Android 端不引，POI 在 Android 上兼容性差且体积大）。
    implementation("org.apache.poi:poi-ooxml:6.0.0")
}

kotlin {
    jvmToolchain(21)
}

// 把版本号写进 jar Manifest 的 Implementation-Version，
// 运行时 DesktopVersion.current() 通过 Package.implementationVersion 读出来，
// 用于检查更新时和 GitHub Release 的 tag 比较。
tasks.jar {
    manifest {
        attributes["Implementation-Version"] = furagentVersion
        attributes["Implementation-Title"] = "FurAgent"
        attributes["Implementation-Vendor"] = "Xinkong"
    }
}

// 开发期直接 gradle run 时没有 Manifest，用系统属性兜底
tasks.withType<JavaExec>().configureEach {
    systemProperty("furagent.version", furagentVersion)
}

compose.desktop {
    application {
        mainClass = "net.xinkong.furagent.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Exe)

            // 内置 Python 运行时随安装包分发（resources/windows-x64/python/）
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))

            packageName = "FurAgent"
            packageVersion = furagentVersion
            description = "FurAgent"
            vendor = "Xinkong"

            modules(
                "java.base",
                "java.sql",
                "java.logging",
                "java.desktop",
                "java.management",
                "java.naming",
                "java.net.http",
                "jdk.crypto.ec",
                "jdk.crypto.cryptoki",
                "jdk.httpserver",
                "jdk.zipfs",
                "java.xml",
                "jdk.unsupported",
                "jdk.charsets",
                "java.security.jgss",
                "java.security.sasl"
            )

            windows {
                // 安装包 / exe / 快捷方式 / 任务栏图标
                // 必须是 .ico（jpackage 不支持 png）
                iconFile.set(project.file("src/main/resources/icon.ico"))

                // 开始菜单
                menu = true
                menuGroup = "FurAgent"

                // 桌面快捷方式
                shortcut = true

                // 允许用户选择安装目录
                dirChooser = true

                // 升级标识。定了就不要改
                upgradeUuid = "0fffffff-ffff-ffff-ffff-fffffffffff0"
            }
        }
    }
}