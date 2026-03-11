package dev.pocketlinux.core

import android.content.Context
import android.system.Os
import android.util.Log
import dev.pocketlinux.BuildConfig
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import dev.pocketlinux.data.model.Distro
import dev.pocketlinux.data.model.DesktopEnvironment
import dev.pocketlinux.data.model.InstallMode
import dev.pocketlinux.data.model.MirrorSource
import dev.pocketlinux.data.model.MirrorSources
import dev.pocketlinux.data.model.PackageManager
import dev.pocketlinux.data.model.PrebuiltImage
import dev.pocketlinux.data.repository.DistroRepository
import dev.pocketlinux.data.repository.InstallInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream

private const val TAG = "DistroInstaller"

/**
 * Handles complete distribution installation flow
 */
class DistroInstaller(private val context: Context) {

    private val downloadManager = DownloadManager(context)
    private val distroRepository = DistroRepository(context)
    private val json = Json { prettyPrint = true }

    private val _installState = MutableStateFlow<InstallState>(InstallState.Idle)
    val installState: StateFlow<InstallState> = _installState.asStateFlow()

    /**
     * Install a distribution
     *
     * @param installMode PREBUILT_DESKTOP 会下载含桌面的预构建镜像，解压即用；
     *                    MINIMAL 保留原有流程（下载最小 rootfs，桌面包首次启动在线安装）
     */
    suspend fun install(
        distro: Distro,
        desktop: DesktopEnvironment = distro.defaultDesktop,
        configureChineseSupport: Boolean = false,
        mirrorSource: MirrorSource? = null,
        systemId: String? = null,
        installMode: InstallMode = InstallMode.MINIMAL
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "Starting installation of ${distro.name} (mode=$installMode)")

            // 预构建模式：委托专用方法
            if (installMode == InstallMode.PREBUILT_DESKTOP) {
                val prebuilt = distro.getPrebuiltImage(desktop)
                if (prebuilt != null) {
                    return@withContext installPrebuilt(
                        distro = distro,
                        desktop = desktop,
                        prebuilt = prebuilt,
                        configureChineseSupport = configureChineseSupport,
                        mirrorSource = mirrorSource,
                        systemId = systemId
                    )
                }
                Log.w(TAG, "No prebuilt image for ${distro.id}/${desktop.name}, falling back to minimal")
            }

            val normalizedSystemId = systemId?.takeIf { it.isNotBlank() }
            val installDir = if (normalizedSystemId != null) {
                Config.getSystemDir(context, distro.id, normalizedSystemId)
            } else {
                Config.getDistroDir(context, distro.id)
            }
            val rootfsDir = if (normalizedSystemId != null) {
                Config.getSystemRootfs(context, distro.id, normalizedSystemId)
            } else {
                Config.getLegacyDistroRootfs(context, distro.id)
            }
            val downloadDir = Config.getDownloadsDir(context)
            val setupMarkerFile = File(rootfsDir, "root/.pocketlinux_setup_complete")

            // 已存在可用 rootfs 时直接复用，避免多实例安装时误删已有系统。
            if (isRootfsReady(rootfsDir)) {
                Log.i(TAG, "Reusing existing rootfs for ${distro.id}: ${rootfsDir.absolutePath}")
                val installedDesktop = getInstalledDesktopName(installDir)

                _installState.value = InstallState.Configuring("检测到已安装系统，复用现有 rootfs...")
                installDir.mkdirs()

                configureRootfs(distro, rootfsDir)

                if (desktop != DesktopEnvironment.CLI) {
                    _installState.value = InstallState.Configuring("更新桌面安装脚本...")
                    configureDesktop(distro, rootfsDir, desktop)
                    createDesktopSetupScripts(distro, rootfsDir, desktop)
                    // 请求新桌面时，清理标记以便下次启动自动安装新桌面包
                    if (installedDesktop != desktop.name) {
                        setupMarkerFile.delete()
                    }
                }

                if (configureChineseSupport) {
                    _installState.value = InstallState.Configuring("配置中文支持...")
                    configureChineseSupport(distro, rootfsDir)
                }
                saveInstallInfo(distro, desktop, installDir)
                _installState.value = InstallState.Completed
                return@withContext Result.success(Unit)
            }

            // Step 1: Download rootfs
            _installState.value = InstallState.Downloading(0f)

            val mirror = mirrorSource ?: distroRepository.getMirrorSource().first()
            val downloadUrls = MirrorSources.getDownloadUrls(mirror, distro.downloadUrl)
            val archiveExt = if (distro.downloadUrl.endsWith(".tar.xz")) ".tar.xz" else ".tar.zst"
            val archiveFile = File(downloadDir, "${distro.id}$archiveExt")

            // Try primary URL and fallbacks
            var downloadResult: Result<File>? = null
            var lastError: String? = null

            for ((index, downloadUrl) in downloadUrls.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index > 0) {
                    Log.i(TAG, "Trying fallback mirror ${index}: $downloadUrl")
                    _installState.value = InstallState.Downloading(0f, "切换备用线路 ${index}...")
                    // Clean up partial download from failed attempt
                    archiveFile.delete()
                    delay(500)
                }

                // Observe download progress
                val downloadJob = launch {
                    downloadManager.downloadState.collect { state ->
                        when (state) {
                            is DownloadState.Downloading -> {
                                _installState.value = InstallState.Downloading(state.progress)
                            }
                            is DownloadState.Error -> {
                                Log.e(TAG, "Download error: ${state.message}")
                            }
                            else -> {}
                        }
                    }
                }

                downloadResult = downloadManager.download(
                    url = downloadUrl,
                    destFile = archiveFile,
                    expectedSize = distro.downloadSize,
                    expectedSha256 = distro.sha256.ifEmpty { null }
                )

                downloadJob.cancelAndJoin()

                if (downloadResult.isSuccess) {
                    break
                }

                lastError = downloadResult.exceptionOrNull()?.message ?: "Download failed"
                Log.w(TAG, "Download failed from $downloadUrl: $lastError")

                // Don't try fallbacks for cancellation
                if (downloadResult.exceptionOrNull() is CancellationException) {
                    break
                }
            }

            if (downloadResult?.isFailure == true) {
                val error = lastError ?: "Download failed"
                Log.e(TAG, "All download attempts failed: $error")
                _installState.value = InstallState.Error(error)
                return@withContext Result.failure(
                    downloadResult.exceptionOrNull() ?: Exception(error)
                )
            }

            // Step 2: Extract rootfs
            _installState.value = InstallState.Extracting(0f)
            installDir.mkdirs()
            rootfsDir.mkdirs()

            // Extract based on archive type
            if (archiveFile.name.endsWith(".tar.xz")) {
                extractTarXz(archiveFile, rootfsDir) { progress ->
                    _installState.value = InstallState.Extracting(progress)
                }
            } else {
                extractTarZst(archiveFile, rootfsDir) { progress ->
                    _installState.value = InstallState.Extracting(progress)
                }
            }

            // Step 3: Configure system
            _installState.value = InstallState.Configuring("配置基础系统...")

            configureRootfs(distro, rootfsDir)

            // Step 4: Configure desktop environment if needed
            if (desktop != DesktopEnvironment.CLI) {
                _installState.value = InstallState.Configuring("配置桌面环境...")
                configureDesktop(distro, rootfsDir, desktop)
            }

            // Step 5: Create desktop setup scripts (for automatic installation on first boot)
            _installState.value = InstallState.Configuring("创建桌面安装脚本...")
            createDesktopSetupScripts(distro, rootfsDir, desktop)

            // Step 6: Configure Chinese support if needed
            if (configureChineseSupport) {
                _installState.value = InstallState.Configuring("配置中文支持...")
                configureChineseSupport(distro, rootfsDir)
            }

            // Step 7: Cleanup
            archiveFile.delete()

            // Save installation info
            saveInstallInfo(distro, desktop, installDir)

            _installState.value = InstallState.Completed
            Result.success(Unit)

        } catch (e: CancellationException) {
            Log.i(TAG, "Installation cancelled: ${distro.id}")
            _installState.value = InstallState.Cancelled
            Result.failure(e)
        } catch (e: Exception) {
            _installState.value = InstallState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }

    /**
     * Extract tar archive with given decompressor
     * proot-distro archives have a top-level directory like "ubuntu-plucky-aarch64/"
     * We need to strip this prefix to extract directly to destDir
     */
    private suspend fun extractTar(
        tarIn: TarArchiveInputStream,
        destDir: File,
        totalSize: Long,
        progressCallback: (Float) -> Unit
    ) {
        val progressDenominator = (totalSize.coerceAtLeast(1L) * 10).toFloat()
        val safeDestPath = destDir.absoluteFile.normalize().path
        var extractedSize = 0L
        var entry = tarIn.nextEntry as? TarArchiveEntry
        var topLevelDir: String? = null
        var firstEntry = true
        
        while (entry != null) {
            currentCoroutineContext().ensureActive()
            var entryName = entry.name
            
            // Detect top-level directory from first entry
            if (firstEntry) {
                firstEntry = false
                // proot-distro format: "ubuntu-plucky-aarch64/..." or similar
                val slashIndex = entryName.indexOf('/')
                if (slashIndex > 0) {
                    topLevelDir = entryName.substring(0, slashIndex + 1)
                }
            }
            
            // Strip top-level directory prefix if present
            if (topLevelDir != null && entryName.startsWith(topLevelDir)) {
                entryName = entryName.substring(topLevelDir.length)
                // Skip the top-level directory entry itself
                if (entryName.isEmpty()) {
                    entry = tarIn.nextEntry as? TarArchiveEntry
                    continue
                }
            }
            
            val outputFile = File(destDir, entryName).absoluteFile.normalize()
            val isWithinDestination = outputFile.path == safeDestPath ||
                outputFile.path.startsWith("$safeDestPath${File.separator}")
            if (!isWithinDestination) {
                Log.w(TAG, "Skipping unsafe tar entry outside destination: $entryName")
                entry = tarIn.nextEntry as? TarArchiveEntry
                continue
            }

            if (entry.isDirectory) {
                outputFile.mkdirs()
            } else {
                outputFile.parentFile?.mkdirs()

                if (entry.isSymbolicLink) {
                    // 创建真正的符号链接
                    try {
                        // 删除已存在的文件/链接
                        outputFile.delete()
                        Os.symlink(entry.linkName, outputFile.absolutePath)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to create symlink ${outputFile.name} -> ${entry.linkName}: ${e.message}")
                        // 回退：创建标记文件
                        val linkFile = File(outputFile.path + ".symlink")
                        linkFile.writeText(entry.linkName)
                    }
                } else {
                    outputFile.outputStream().use { out ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
                        while (tarIn.read(buffer).also { bytesRead = it } != -1) {
                            currentCoroutineContext().ensureActive()
                            out.write(buffer, 0, bytesRead)
                            extractedSize += bytesRead
                        }
                    }

                    // Set permissions
                    val mode = entry.mode
                    if (mode and 0b001_000_000 != 0) {
                        outputFile.setExecutable(true, false)
                    }
                }
            }

            // Update progress (approximate - compressed ratio ~10x)
            progressCallback(minOf(extractedSize.toFloat() / progressDenominator, 0.99f))
            entry = tarIn.nextEntry as? TarArchiveEntry
        }
        
        progressCallback(1f)
    }

    /**
     * Extract tar.xz archive (proot-distro format)
     */
    private suspend fun extractTarXz(
        archiveFile: File,
        destDir: File,
        progressCallback: (Float) -> Unit
    ) {
        val totalSize = archiveFile.length()

        FileInputStream(archiveFile).use { fis ->
            BufferedInputStream(fis).use { bis ->
                XZCompressorInputStream(bis).use { xzIn ->
                    TarArchiveInputStream(xzIn).use { tarIn ->
                        extractTar(tarIn, destDir, totalSize, progressCallback)
                    }
                }
            }
        }
    }

    /**
     * Extract tar.zst archive
     */
    private suspend fun extractTarZst(
        archiveFile: File,
        destDir: File,
        progressCallback: (Float) -> Unit
    ) {
        val totalSize = archiveFile.length()

        FileInputStream(archiveFile).use { fis ->
            BufferedInputStream(fis).use { bis ->
                ZstdCompressorInputStream(bis).use { zstdIn ->
                    TarArchiveInputStream(zstdIn).use { tarIn ->
                        extractTar(tarIn, destDir, totalSize, progressCallback)
                    }
                }
            }
        }
    }

    /**
     * Configure basic rootfs settings
     */
    private fun configureRootfs(distro: Distro, rootfsDir: File) {
        // Ensure /etc directory exists
        val etcDir = File(rootfsDir, "etc")
        etcDir.mkdirs()

        // Create /etc/resolv.conf for DNS (use domestic DNS for China)
        val resolvConf = File(etcDir, "resolv.conf")
        resolvConf.writeText("""
            nameserver 223.5.5.5
            nameserver 119.29.29.29
            nameserver 8.8.8.8
        """.trimIndent())

        // Create /etc/hosts
        val hosts = File(etcDir, "hosts")
        hosts.writeText("""
            127.0.0.1   localhost
            ::1         localhost
        """.trimIndent())
        
        // Pre-configure Chinese mirror sources for faster package downloads
        configureChineseMirror(distro, rootfsDir)

        // Configure root home directory
        val rootHome = File(rootfsDir, "root")
        rootHome.mkdirs()

        // Create .bashrc for root
        val bashrc = File(rootHome, ".bashrc")
        bashrc.writeText("""
            # PocketLinux bashrc
            export PS1='\[\033[01;31m\]\u@pocketlinux\[\033[00m\]:\[\033[01;34m\]\w\[\033[00m\]# '
            export TERM=xterm-256color
            export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            alias ls='ls --color=auto'
            alias ll='ls -la'
            alias grep='grep --color=auto'
        """.trimIndent())

        // Create XDG directories
        listOf(".config", ".local/share", ".cache").forEach {
            File(rootHome, it).mkdirs()
        }
    }
    
    /**
     * Pre-configure Chinese mirror sources for faster package downloads.
     * Uses HTTPS (required by all major Chinese mirrors).
     * Primary: USTC (中科大), Fallback configured in setup script: TUNA, Aliyun.
     */
    private fun configureChineseMirror(distro: Distro, rootfsDir: File) {
        val etcDir = File(rootfsDir, "etc")
        val isDebian = distro.id.contains("debian", ignoreCase = true)
        
        when (distro.packageManager) {
            PackageManager.APT -> {
                val aptDir = File(etcDir, "apt")
                aptDir.mkdirs()
                val sourcesList = File(aptDir, "sources.list")
                
                // Detect Ubuntu version from /etc/os-release or use default
                val osRelease = File(etcDir, "os-release")
                val codename = if (osRelease.exists()) {
                    val content = osRelease.readText()
                    val match = Regex("VERSION_CODENAME=(\\w+)").find(content)
                    match?.groupValues?.get(1) ?: if (isDebian) "trixie" else "noble"
                } else {
                    if (isDebian) "trixie" else "noble"
                }
                
                if (isDebian) {
                    sourcesList.writeText("""
                        # PocketLinux 预置镜像源 - 中科大 USTC
                        deb https://mirrors.ustc.edu.cn/debian $codename main contrib non-free non-free-firmware
                        deb https://mirrors.ustc.edu.cn/debian $codename-updates main contrib non-free non-free-firmware
                        deb https://mirrors.ustc.edu.cn/debian-security $codename-security main contrib non-free non-free-firmware
                    """.trimIndent())
                } else {
                    // Ubuntu - use ubuntu-ports for ARM64
                    sourcesList.writeText("""
                        # PocketLinux 预置镜像源 - 中科大 USTC
                        deb https://mirrors.ustc.edu.cn/ubuntu-ports $codename main restricted universe multiverse
                        deb https://mirrors.ustc.edu.cn/ubuntu-ports $codename-updates main restricted universe multiverse
                        deb https://mirrors.ustc.edu.cn/ubuntu-ports $codename-security main restricted universe multiverse
                    """.trimIndent())
                }
                
                // APT configuration for PRoot: longer timeout and automatic retries
                val aptConf = File(aptDir, "apt.conf.d")
                aptConf.mkdirs()
                File(aptConf, "99pocketlinux").writeText("""
                    Acquire::http::Timeout "120";
                    Acquire::https::Timeout "120";
                    Acquire::Retries "3";
                    Acquire::https::Verify-Peer "false";
                """.trimIndent())
            }
            
            PackageManager.PACMAN -> {
                val pacmanDir = File(etcDir, "pacman.d")
                pacmanDir.mkdirs()
                val mirrorlist = File(pacmanDir, "mirrorlist")
                mirrorlist.writeText("""
                    # PocketLinux 预置镜像源 - 中科大 USTC / 清华 TUNA
                    Server = https://mirrors.ustc.edu.cn/archlinuxarm/${'$'}arch/${'$'}repo
                    Server = https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/${'$'}arch/${'$'}repo
                """.trimIndent())
            }
            
            PackageManager.APK -> {
                val apkDir = File(etcDir, "apk")
                apkDir.mkdirs()
                val repositories = File(apkDir, "repositories")
                repositories.writeText("""
                    # PocketLinux 预置镜像源 - 中科大 USTC
                    https://mirrors.ustc.edu.cn/alpine/edge/main
                    https://mirrors.ustc.edu.cn/alpine/edge/community
                """.trimIndent())
            }
            
            PackageManager.DNF -> {
                // Fedora: configure baseurl with Chinese mirrors
                val yumReposDir = File(etcDir, "yum.repos.d")
                yumReposDir.mkdirs()
                File(yumReposDir, "pocketlinux-fedora.repo").writeText("""
                    [fedora-ustc]
                    name=Fedora - USTC Mirror
                    baseurl=https://mirrors.ustc.edu.cn/fedora/releases/${'$'}releasever/Everything/${'$'}basearch/os/
                    enabled=1
                    gpgcheck=0
                    sslverify=0
                """.trimIndent())
            }
            
            PackageManager.ZYPPER -> { /* openSUSE uses zypper ar, configured during setup */ }
        }
    }

    /**
     * Generate shell script fragment for testing and switching mirrors.
     * Mirrors are tested in order: USTC -> TUNA -> Aliyun.
     */
    private fun generateMirrorSwitchScript(
        pm: PackageManager,
        isDebian: Boolean,
        codename: String
    ): String {
        return when (pm) {
            PackageManager.APT -> {
                val distroPath = if (isDebian) "debian" else "ubuntu-ports"
                val components = if (isDebian) {
                    "main contrib non-free non-free-firmware"
                } else {
                    "main restricted universe multiverse"
                }

                val sourcesBody = if (isDebian) {
                    """
                    deb ${'$'}MIRROR/$distroPath $codename $components
                    deb ${'$'}MIRROR/$distroPath ${codename}-updates $components
                    deb ${'$'}MIRROR/debian-security ${codename}-security $components
                    """.trimIndent()
                } else {
                    """
                    deb ${'$'}MIRROR/$distroPath $codename $components
                    deb ${'$'}MIRROR/$distroPath ${codename}-updates $components
                    deb ${'$'}MIRROR/$distroPath ${codename}-security $components
                    """.trimIndent()
                }

                """
                MIRROR_USTC="https://mirrors.ustc.edu.cn"
                MIRROR_TUNA="https://mirrors.tuna.tsinghua.edu.cn"
                MIRROR_ALIYUN="https://mirrors.aliyun.com"

                # Ensure CA certificates are available for HTTPS
                if [ ! -f /etc/ssl/certs/ca-certificates.crt ] && command -v apt-get >/dev/null 2>&1; then
                    echo "  安装 CA 证书..."
                    apt-get update -o Acquire::https::Verify-Peer=false 2>/dev/null
                    DEBIAN_FRONTEND=noninteractive apt-get install -y -o Acquire::https::Verify-Peer=false ca-certificates 2>/dev/null
                fi

                test_mirror_release() {
                    base="${'$'}1"
                    # If wget/curl is missing, skip probing and accept the current mirror.
                    if command -v wget >/dev/null 2>&1; then
                        wget -q --timeout=10 --no-check-certificate --spider "${'$'}base/$distroPath/dists/$codename/Release" 2>/dev/null
                        return ${'$'}?
                    fi
                    if command -v curl >/dev/null 2>&1; then
                        curl -sfk --connect-timeout 10 --max-time 15 "${'$'}base/$distroPath/dists/$codename/Release" >/dev/null 2>&1
                        return ${'$'}?
                    fi
                    # No wget or curl, try apt-get update directly
                    return 0
                }

                set_apt_sources() {
                    MIRROR="${'$'}1"
                    echo "  使用镜像源: ${'$'}MIRROR"
                    cat > /etc/apt/sources.list << SRCEOF
                # PocketLinux 镜像源 (自动选择)
                $sourcesBody
                SRCEOF
                }

                MIRROR_FOUND=0
                for m in "${'$'}MIRROR_USTC" "${'$'}MIRROR_TUNA" "${'$'}MIRROR_ALIYUN"; do
                    echo "  测试 ${'$'}m ..."
                    if test_mirror_release "${'$'}m"; then
                        echo "  ✓ ${'$'}m 可用"
                        set_apt_sources "${'$'}m"
                        MIRROR_FOUND=1
                        break
                    else
                        echo "  ✗ ${'$'}m 不可用"
                    fi
                done

                if [ ${'$'}MIRROR_FOUND -eq 0 ]; then
                    echo "  所有镜像源测试失败，继续使用当前配置"
                fi
                """.trimIndent()
            }

            PackageManager.PACMAN -> {
                """
                echo "  Pacman 已预置多镜像源 (USTC/TUNA)"
                """.trimIndent()
            }

            PackageManager.APK -> {
                """
                MIRROR_USTC="https://mirrors.ustc.edu.cn"
                MIRROR_TUNA="https://mirrors.tuna.tsinghua.edu.cn"
                for m in "${'$'}MIRROR_USTC" "${'$'}MIRROR_TUNA"; do
                    echo "  测试 ${'$'}m ..."
                    if command -v wget >/dev/null 2>&1; then
                        wget -q --timeout=10 --spider "${'$'}m/alpine/edge/main/aarch64/APKINDEX.tar.gz" 2>/dev/null || continue
                        echo "  ✓ ${'$'}m 可用"
                        echo "${'$'}m/alpine/edge/main" > /etc/apk/repositories
                        echo "${'$'}m/alpine/edge/community" >> /etc/apk/repositories
                        break
                    else
                        echo "  未找到 wget，跳过镜像探测"
                        break
                    fi
                done
                """.trimIndent()
            }

            PackageManager.DNF -> {
                """
                echo "  DNF 已配置镜像源"
                """.trimIndent()
            }

            PackageManager.ZYPPER -> {
                """
                echo "  Zypper 使用默认源"
                """.trimIndent()
            }
        }
    }

    /**
     * Create desktop environment setup scripts
     * These scripts will automatically install the desktop environment on first boot.
     * Includes mirror auto-detection with fallback (USTC -> TUNA -> Aliyun),
     * retry logic, and keepalive output to prevent timeout.
     */
    private fun createDesktopSetupScripts(
        distro: Distro,
        rootfsDir: File,
        desktop: DesktopEnvironment
    ) {
        val packageManager = distro.packageManager
        val isCliMode = desktop == DesktopEnvironment.CLI
        val packages = desktop.getPackages(packageManager)
        val isDebian = distro.id.contains("debian", ignoreCase = true)

        // Detect codename for APT-based distros
        val etcDir = File(rootfsDir, "etc")
        val osRelease = File(etcDir, "os-release")
        val codename = if (osRelease.exists()) {
            val content = osRelease.readText()
            val match = Regex("VERSION_CODENAME=(\\w+)").find(content)
            match?.groupValues?.get(1) ?: if (isDebian) "trixie" else "noble"
        } else {
            if (isDebian) "trixie" else "noble"
        }

        // Generate mirror-switching logic based on package manager
        val mirrorTestAndSwitch = generateMirrorSwitchScript(packageManager, isDebian, codename)
        val updateCmd = packageManager.getUpdateCommand()
        val installCmd = packageManager.getInstallCommand(packages)

        // Create /pocketlinux-setup.sh - runs once to install desktop
        val setupScript = File(rootfsDir, "pocketlinux-setup.sh")
        setupScript.writeText("""
            #!/bin/sh
            
            SETUP_MARKER="/root/.pocketlinux_setup_complete"
            
            if [ -f "${'$'}SETUP_MARKER" ]; then
                echo "Setup already completed."
                exit 0
            fi
            
            # Keepalive: print dots every 30s to prevent timeout detection
            keepalive() {
                while true; do
                    sleep 30
                    echo "[keepalive] 安装进行中..."
                done
            }
            keepalive &
            KEEPALIVE_PID=${'$'}!
            trap "kill ${'$'}KEEPALIVE_PID 2>/dev/null; exit" EXIT INT TERM
            
            echo "========================================"
            echo "PocketLinux 桌面环境安装"
            echo "Desktop: ${desktop.displayName}"
            echo "========================================"
            echo ""
            
            if [ "${isCliMode}" = "true" ]; then
                echo "[1/1] 命令行模式，无需安装额外桌面包"
            else
                # --- Mirror auto-detection and fallback ---
                echo "[0/3] 检测镜像源可用性..."
                $mirrorTestAndSwitch
                
                # --- Step 1: Update package lists with retry ---
                echo ""
                echo "[1/3] 更新软件源..."
                RETRY=0
                MAX_RETRY=3
                while [ ${'$'}RETRY -lt ${'$'}MAX_RETRY ]; do
                    if $updateCmd; then
                        echo "软件源更新成功"
                        break
                    fi
                    RETRY=${'$'}((RETRY + 1))
                    if [ ${'$'}RETRY -lt ${'$'}MAX_RETRY ]; then
                        echo "更新失败，第 ${'$'}RETRY/${'$'}MAX_RETRY 次重试..."
                        sleep 3
                    else
                        echo "软件源更新失败，尝试继续安装..."
                    fi
                done
                
                # --- Step 2: Install desktop packages with retry ---
                echo ""
                echo "[2/3] 安装桌面环境..."
                echo "包列表: $packages"
                echo "这可能需要 10-30 分钟，请耐心等待..."
                RETRY=0
                while [ ${'$'}RETRY -lt ${'$'}MAX_RETRY ]; do
                    if $installCmd; then
                        echo "桌面环境包安装成功"
                        break
                    fi
                    RETRY=${'$'}((RETRY + 1))
                    if [ ${'$'}RETRY -lt ${'$'}MAX_RETRY ]; then
                        echo "安装失败，第 ${'$'}RETRY/${'$'}MAX_RETRY 次重试..."
                        sleep 5
                    else
                        echo "桌面环境安装失败，请检查网络连接"
                        kill ${'$'}KEEPALIVE_PID 2>/dev/null
                        exit 1
                    fi
                done
                
                echo ""
                echo "[3/3] 配置桌面环境..."
            fi
            
            # Create .xinitrc for desktop startup
            if [ "${isCliMode}" = "false" ]; then
                cat > /root/.xinitrc << 'XINITRC'
#!/bin/sh
export XDG_SESSION_TYPE=x11
export XDG_CURRENT_DESKTOP=${desktop.name}
export DISPLAY=:0

# Display resolution auto-configuration
# Uses values passed from PocketLinux Android app
if [ -n "${'$'}POCKETLINUX_DISPLAY_WIDTH" ] && [ -n "${'$'}POCKETLINUX_DISPLAY_HEIGHT" ]; then
    RESOLUTION="${'$'}{POCKETLINUX_DISPLAY_WIDTH}x${'$'}{POCKETLINUX_DISPLAY_HEIGHT}"
    DPI="${'$'}{POCKETLINUX_DISPLAY_DPI:-120}"
    if command -v xrandr >/dev/null 2>&1; then
        xrandr --output default --mode ${'$'}RESOLUTION --dpi ${'$'}DPI 2>/dev/null || true
    fi
fi

# DPI and scaling settings for toolkits
export GDK_SCALE=1
export GDK_DPI_SCALE=1.0
export QT_AUTO_SCREEN_SCALE_FACTOR=0
export QT_SCALE_FACTOR=1.0

# GPU acceleration (VirGL) environment
if [ -S "/tmp/.virgl_test" ]; then
    export GALLIUM_DRIVER=virpipe
    export MESA_GL_VERSION_OVERRIDE=4.0
    export MESA_SHADER_CACHE_DISABLE=true
fi

# Start dbus if available
if command -v dbus-launch >/dev/null 2>&1; then
    eval "$(dbus-launch --sh-syntax)"
fi

# Start input method if available
if command -v fcitx5 >/dev/null 2>&1; then
    export GTK_IM_MODULE=fcitx
    export QT_IM_MODULE=fcitx
    export XMODIFIERS=@im=fcitx
    export SDL_IM_MODULE=fcitx
    export INPUT_METHOD=fcitx
    fcitx5 -d &
elif command -v fcitx >/dev/null 2>&1; then
    export GTK_IM_MODULE=fcitx
    export QT_IM_MODULE=fcitx
    export XMODIFIERS=@im=fcitx
    fcitx -d &
fi

# Start desktop
exec ${desktop.startCommand}
XINITRC
                chmod +x /root/.xinitrc
            fi
            
            # Mark setup as complete
            touch "${'$'}SETUP_MARKER"
            
            echo ""
            echo "========================================"
            echo "桌面环境安装完成！"
            echo "========================================"
        """.trimIndent())
        setupScript.setExecutable(true)

        // Create /start-desktop.sh - starts the desktop environment
        val startScript = File(rootfsDir, "start-desktop.sh")
        startScript.writeText("""
            #!/bin/sh
            
            export DISPLAY=:0
            export XDG_RUNTIME_DIR=/tmp/runtime-root
            export PULSE_SERVER=tcp:127.0.0.1:4713
            
            # GPU acceleration detection
            if [ -S "/tmp/.virgl_test" ]; then
                export GALLIUM_DRIVER=virpipe
                export MESA_GL_VERSION_OVERRIDE=4.0
                export MESA_SHADER_CACHE_DISABLE=true
            fi
            
            mkdir -p "${'$'}XDG_RUNTIME_DIR"
            chmod 700 "${'$'}XDG_RUNTIME_DIR"
            
            # Check if setup is complete
            if [ ! -f "/root/.pocketlinux_setup_complete" ]; then
                if [ -x "/pocketlinux-setup.sh" ]; then
                    /pocketlinux-setup.sh
                else
                    echo "找不到 /pocketlinux-setup.sh"
                    exit 1
                fi
            fi
            
            if [ "${isCliMode}" = "true" ]; then
                exec /bin/sh
            fi
            
            # Start desktop using xinitrc
            [ -f /root/.xinitrc ] && exec /root/.xinitrc
            echo "找不到 .xinitrc 文件"
            exit 1
        """.trimIndent())
        startScript.setExecutable(true)

        // Create /pocketlinux-info.sh - shows system info
        val infoScript = File(rootfsDir, "pocketlinux-info.sh")
        infoScript.writeText("""
            #!/bin/sh
            echo "PocketLinux 系统信息"
            echo "==================="
            echo "发行版: ${distro.name} ${distro.version}"
            echo "桌面环境: ${desktop.displayName}"
            echo "包管理器: ${packageManager.name.lowercase()}"
            echo ""
            if [ -f "/root/.pocketlinux_setup_complete" ]; then
                echo "桌面环境: 已安装"
            else
                echo "桌面环境: 未安装 (运行 /pocketlinux-setup.sh 安装)"
            fi
        """.trimIndent())
        infoScript.setExecutable(true)
    }

    /**
     * Configure desktop environment
     */
    private fun configureDesktop(
        distro: Distro,
        rootfsDir: File,
        desktop: DesktopEnvironment
    ) {
        val userHome = File(rootfsDir, "root")

        // Note: .xinitrc is created by createDesktopSetupScripts()

        // Configure XFCE if selected
        if (desktop == DesktopEnvironment.XFCE) {
            val xfceConfigDir = File(userHome, ".config/xfce4/xfconf/xfce-perchannel-xml")
            xfceConfigDir.mkdirs()

            // Disable screen lock
            val xfce4PowerManager = File(xfceConfigDir, "xfce4-power-manager.xml")
            xfce4PowerManager.writeText("""
                <?xml version="1.0" encoding="UTF-8"?>
                <channel name="xfce4-power-manager" version="1.0">
                  <property name="xfce4-power-manager" type="empty">
                    <property name="dpms-enabled" type="bool" value="false"/>
                    <property name="blank-on-ac" type="int" value="0"/>
                    <property name="lock-screen-suspend-hibernate" type="bool" value="false"/>
                  </property>
                </channel>
            """.trimIndent())
        }
    }

    /**
     * Configure Chinese language support
     */
    private fun configureChineseSupport(distro: Distro, rootfsDir: File) {
        val userHome = File(rootfsDir, "root")

        // Create fcitx5 config
        val fcitx5ConfigDir = File(userHome, ".config/fcitx5")
        fcitx5ConfigDir.mkdirs()

        val fcitx5Profile = File(fcitx5ConfigDir, "profile")
        fcitx5Profile.writeText("""
            [Groups/0]
            Name=Default
            Default Layout=us
            DefaultIM=pinyin
            
            [Groups/0/Items/0]
            Name=keyboard-us
            Layout=
            
            [Groups/0/Items/1]
            Name=pinyin
            Layout=
            
            [GroupOrder]
            0=Default
        """.trimIndent())

        // Set environment for input method
        val imEnv = File(userHome, ".pam_environment")
        imEnv.writeText("""
            GTK_IM_MODULE=fcitx
            QT_IM_MODULE=fcitx
            XMODIFIERS=@im=fcitx
            SDL_IM_MODULE=fcitx
            INPUT_METHOD=fcitx
        """.trimIndent())
    }

    /**
     * Save installation info
     */
    private fun saveInstallInfo(distro: Distro, desktop: DesktopEnvironment, installDir: File) {
        val infoFile = File(installDir, "install_info.json")

        val info = InstallInfo(
            distro_id = distro.id,
            distro_name = distro.name,
            distro_version = distro.version,
            desktop = desktop.name,
            installed_at = System.currentTimeMillis(),
            pocketlinux_version = BuildConfig.VERSION_CODE
        )

        infoFile.writeText(json.encodeToString(info))
    }

    // ==================== 预构建镜像安装 ====================

    /**
     * 使用预构建镜像安装：下载已含桌面的 rootfs，解压后直接标记完成。
     */
    private suspend fun installPrebuilt(
        distro: Distro,
        desktop: DesktopEnvironment,
        prebuilt: PrebuiltImage,
        configureChineseSupport: Boolean,
        mirrorSource: MirrorSource?,
        systemId: String?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val normalizedSystemId = systemId?.takeIf { it.isNotBlank() }
            val installDir = if (normalizedSystemId != null) {
                Config.getSystemDir(context, distro.id, normalizedSystemId)
            } else {
                Config.getDistroDir(context, distro.id)
            }
            val rootfsDir = if (normalizedSystemId != null) {
                Config.getSystemRootfs(context, distro.id, normalizedSystemId)
            } else {
                Config.getLegacyDistroRootfs(context, distro.id)
            }
            val downloadDir = Config.getDownloadsDir(context)
            val setupMarkerFile = File(rootfsDir, "root/.pocketlinux_setup_complete")

            // 已存在可用 rootfs 时复用
            if (isRootfsReady(rootfsDir) && setupMarkerFile.exists()) {
                Log.i(TAG, "Prebuilt rootfs already ready for ${distro.id}")
                _installState.value = InstallState.Completed
                return@withContext Result.success(Unit)
            }

            // Step 1: 下载预构建镜像
            _installState.value = InstallState.Downloading(0f)

            val mirror = mirrorSource ?: distroRepository.getMirrorSource().first()
            val downloadUrls = MirrorSources.getDownloadUrls(mirror, prebuilt.downloadUrl)
            val archiveFile = File(downloadDir, "${distro.id}-${desktop.name.lowercase()}-prebuilt.tar.zst")

            var downloadResult: Result<File>? = null
            var lastError: String? = null

            for ((index, downloadUrl) in downloadUrls.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index > 0) {
                    Log.i(TAG, "Trying fallback mirror $index: $downloadUrl")
                    _installState.value = InstallState.Downloading(0f, "切换备用线路 ${index}...")
                    archiveFile.delete()
                    delay(500)
                }

                val downloadJob = launch {
                    downloadManager.downloadState.collect { state ->
                        when (state) {
                            is DownloadState.Downloading -> {
                                _installState.value = InstallState.Downloading(state.progress)
                            }
                            is DownloadState.Error -> {
                                Log.e(TAG, "Download error: ${state.message}")
                            }
                            else -> {}
                        }
                    }
                }

                downloadResult = downloadManager.download(
                    url = downloadUrl,
                    destFile = archiveFile,
                    expectedSize = prebuilt.downloadSize,
                    expectedSha256 = prebuilt.sha256.ifEmpty { null }
                )

                downloadJob.cancelAndJoin()

                if (downloadResult.isSuccess) break
                lastError = downloadResult.exceptionOrNull()?.message ?: "Download failed"
                Log.w(TAG, "Download failed from $downloadUrl: $lastError")
                if (downloadResult.exceptionOrNull() is CancellationException) break
            }

            if (downloadResult?.isFailure == true) {
                val error = lastError ?: "Download failed"
                _installState.value = InstallState.Error(error)
                return@withContext Result.failure(
                    downloadResult.exceptionOrNull() ?: Exception(error)
                )
            }

            // Step 2: 解压
            _installState.value = InstallState.Extracting(0f)
            installDir.mkdirs()
            rootfsDir.mkdirs()

            extractTarZst(archiveFile, rootfsDir) { progress ->
                _installState.value = InstallState.Extracting(progress)
            }

            // Step 3: 轻量配置（DNS、镜像源）
            _installState.value = InstallState.Configuring("配置基础系统...")
            configureRootfs(distro, rootfsDir)

            // 预构建镜像已含桌面，但仍需生成 start-desktop.sh / .xinitrc
            if (desktop != DesktopEnvironment.CLI) {
                _installState.value = InstallState.Configuring("配置桌面启动脚本...")
                configureDesktop(distro, rootfsDir, desktop)
                createDesktopSetupScripts(distro, rootfsDir, desktop)
            }

            if (configureChineseSupport) {
                _installState.value = InstallState.Configuring("配置中文支持...")
                configureChineseSupport(distro, rootfsDir)
            }

            // Step 4: 直接标记安装完成（跳过 pocketlinux-setup.sh）
            setupMarkerFile.parentFile?.mkdirs()
            setupMarkerFile.writeText("prebuilt-${desktop.name.lowercase()}\n")
            Log.i(TAG, "Prebuilt install complete, marker written: ${setupMarkerFile.absolutePath}")

            // Step 5: 清理 + 保存
            archiveFile.delete()
            saveInstallInfo(distro, desktop, installDir)

            _installState.value = InstallState.Completed
            Result.success(Unit)

        } catch (e: CancellationException) {
            Log.i(TAG, "Prebuilt installation cancelled: ${distro.id}")
            _installState.value = InstallState.Cancelled
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "Prebuilt installation failed: ${distro.id}", e)
            _installState.value = InstallState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }

    /**
     * Uninstall a distribution
     */
    suspend fun uninstall(distroId: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val distroDir = Config.getDistroDir(context, distroId)
            if (distroDir.exists()) {
                distroDir.deleteRecursively()
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Cancel installation
     */
    fun cancel() {
        downloadManager.cancel()
        _installState.value = InstallState.Cancelled
    }

    private fun isRootfsReady(rootfsDir: File): Boolean {
        if (!rootfsDir.exists() || !rootfsDir.isDirectory) return false
        val usrDir = File(rootfsDir, "usr")
        val binDir = File(rootfsDir, "bin")
        return usrDir.isDirectory && binDir.isDirectory
    }

    private fun getInstalledDesktopName(installDir: File): String? {
        val infoFile = File(installDir, "install_info.json")
        if (!infoFile.exists()) return null
        return runCatching {
            json.decodeFromString<InstallInfo>(infoFile.readText()).desktop
        }.getOrNull()
    }
}

/**
 * Installation state
 */
sealed class InstallState {
    data object Idle : InstallState()
    data class Downloading(val progress: Float, val hint: String? = null) : InstallState()
    data class Extracting(val progress: Float) : InstallState()
    data class Configuring(val message: String) : InstallState()
    data object Completed : InstallState()
    data class Error(val message: String) : InstallState()
    data object Cancelled : InstallState()
}
