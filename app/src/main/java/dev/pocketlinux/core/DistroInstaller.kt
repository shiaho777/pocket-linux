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

class DistroInstaller(private val context: Context) {

    private val downloadManager = DownloadManager(context)
    private val distroRepository = DistroRepository(context)
    private val json = Json { prettyPrint = true }

    private val _installState = MutableStateFlow<InstallState>(InstallState.Idle)
    val installState: StateFlow<InstallState> = _installState.asStateFlow()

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

            if (distro.downloadUrl.endsWith(".sqfs", ignoreCase = true)) {
                return@withContext installSquashfs(
                    distro = distro,
                    desktop = desktop,
                    configureChineseSupport = configureChineseSupport,
                    mirrorSource = mirrorSource,
                    systemId = systemId
                )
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

            if (isRootfsReady(rootfsDir)) {
                Log.i(TAG, "Reusing existing rootfs for ${distro.id}: ${rootfsDir.absolutePath}")
                val installedDesktop = getInstalledDesktopName(installDir)

                _installState.value = InstallState.Configuring("配置系统...")
                installDir.mkdirs()

                val writer = RootfsConfigurator()
                configureRootfs(distro, rootfsDir, writer)

                if (desktop != DesktopEnvironment.CLI) {
                    configureDesktop(distro, rootfsDir, desktop, writer)
                    createDesktopSetupScripts(distro, rootfsDir, desktop, writer)
                }

                if (configureChineseSupport) {
                    configureChineseSupport(distro, rootfsDir, writer)
                }
                writer.flush()

                if (desktop != DesktopEnvironment.CLI && installedDesktop != desktop.name) {
                    setupMarkerFile.delete()
                }
                saveInstallInfo(distro, desktop, installDir)
                _installState.value = InstallState.Completed
                return@withContext Result.success(Unit)
            }

            _installState.value = InstallState.Downloading(0f)

            val mirror = mirrorSource ?: distroRepository.getMirrorSource().first()
            val downloadUrls = MirrorSources.getDownloadUrls(mirror, distro.downloadUrl)
            val archiveExt = if (distro.downloadUrl.endsWith(".tar.xz")) ".tar.xz" else ".tar.zst"
            val archiveFile = File(downloadDir, "${distro.id}$archiveExt")

            var downloadResult: Result<File>? = null
            var lastError: String? = null

            for ((index, downloadUrl) in downloadUrls.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index > 0) {
                    Log.i(TAG, "Trying fallback mirror ${index}: $downloadUrl")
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
                    expectedSize = distro.downloadSize,
                    expectedSha256 = distro.sha256.ifEmpty { null }
                )

                downloadJob.cancelAndJoin()

                if (downloadResult.isSuccess) {
                    break
                }

                lastError = downloadResult.exceptionOrNull()?.message ?: "Download failed"
                Log.w(TAG, "Download failed from $downloadUrl: $lastError")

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

            _installState.value = InstallState.Extracting(0f)
            installDir.mkdirs()
            rootfsDir.mkdirs()

            if (archiveFile.name.endsWith(".tar.xz")) {
                extractTarXz(archiveFile, rootfsDir) { progress ->
                    _installState.value = InstallState.Extracting(progress)
                }
            } else {
                extractTarZst(archiveFile, rootfsDir) { progress ->
                    _installState.value = InstallState.Extracting(progress)
                }
            }

            _installState.value = InstallState.Configuring("配置系统...")

            val writer = RootfsConfigurator()
            configureRootfs(distro, rootfsDir, writer)

            if (desktop != DesktopEnvironment.CLI) {
                configureDesktop(distro, rootfsDir, desktop, writer)
            }
            createDesktopSetupScripts(distro, rootfsDir, desktop, writer)

            if (configureChineseSupport) {
                configureChineseSupport(distro, rootfsDir, writer)
            }
            writer.flush()

            archiveFile.delete()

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

        val createdDirs = HashSet<String>(2048)

        while (entry != null) {
            currentCoroutineContext().ensureActive()
            var entryName = entry.name

            if (firstEntry) {
                firstEntry = false

                val slashIndex = entryName.indexOf('/')
                if (slashIndex > 0) {
                    topLevelDir = entryName.substring(0, slashIndex + 1)
                }
            }

            if (topLevelDir != null && entryName.startsWith(topLevelDir)) {
                entryName = entryName.substring(topLevelDir.length)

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
                val dirPath = outputFile.path
                if (dirPath !in createdDirs) {
                    outputFile.mkdirs()
                    createdDirs.add(dirPath)
                }
            } else {

                val parentPath = outputFile.parentFile?.path
                if (parentPath != null && parentPath !in createdDirs) {
                    outputFile.parentFile?.mkdirs()
                    createdDirs.add(parentPath)
                }

                if (entry.isSymbolicLink) {

                    try {

                        outputFile.delete()
                        Os.symlink(entry.linkName, outputFile.absolutePath)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to create symlink ${outputFile.name} -> ${entry.linkName}: ${e.message}")

                        val linkFile = File(outputFile.path + ".symlink")
                        linkFile.writeText(entry.linkName)
                    }
                } else {

                    java.io.BufferedOutputStream(outputFile.outputStream(), 65536).use { out ->
                        val buffer = ByteArray(262144)
                        var bytesRead: Int
                        while (tarIn.read(buffer).also { bytesRead = it } != -1) {
                            currentCoroutineContext().ensureActive()
                            out.write(buffer, 0, bytesRead)
                            extractedSize += bytesRead
                        }
                    }

                    val mode = entry.mode
                    if (mode and 0b001_000_000 != 0) {
                        outputFile.setExecutable(true, false)
                    }
                }
            }

            progressCallback(minOf(extractedSize.toFloat() / progressDenominator, 0.99f))
            entry = tarIn.nextEntry as? TarArchiveEntry
        }

        progressCallback(1f)
    }

    private fun findNativeBinary(name: String): String? {
        val candidates = mutableListOf(
            "/system/bin/$name",
            "/system/xbin/$name"
        )

        val bootstrapBin = File(Config.getBootstrapDir(context), "usr/bin/$name")
        if (bootstrapBin.exists()) candidates.add(0, bootstrapBin.absolutePath)

        return candidates.firstOrNull { File(it).let { f -> f.exists() && f.canExecute() } }
    }

    private suspend fun tryNativeExtract(
        archiveFile: File,
        destDir: File,
        progressCallback: (Float) -> Unit
    ): Boolean {
        val tar = findNativeBinary("tar") ?: return false

        val decompressFlag: String? = when {
            archiveFile.name.endsWith(".tar.zst") -> {
                val zstd = findNativeBinary("zstd") ?: return false
                "$zstd -d -T0"
            }
            archiveFile.name.endsWith(".tar.xz") -> {
                val xz = findNativeBinary("xz") ?: return false
                "$xz -d -T0"
            }
            else -> null
        }

        val cmd = mutableListOf(tar)
        if (decompressFlag != null) {
            cmd.add("-I")
            cmd.add(decompressFlag)
        }
        cmd.addAll(listOf("--strip-components=1", "-xf", archiveFile.absolutePath, "-C", destDir.absolutePath))

        Log.i(TAG, "Native tar: ${cmd.joinToString(" ")}")

        return try {
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()

            val archiveSize = archiveFile.length()

            val estimatedTotal = archiveSize * 5
            val pollJob = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    val currentSize = destDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    val progress = if (estimatedTotal > 0)
                        minOf(currentSize.toFloat() / estimatedTotal, 0.95f) else 0f
                    progressCallback(progress)
                    delay(500)
                }
            }

            val exitCode = withContext(Dispatchers.IO) {
                process.waitFor()
            }
            pollJob.cancel()

            if (exitCode == 0) {
                progressCallback(1f)
                Log.i(TAG, "Native tar extraction completed successfully")
                true
            } else {
                val stderr = process.inputStream.bufferedReader().readText().take(500)
                Log.w(TAG, "Native tar failed (exit=$exitCode): $stderr")
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "Native tar exception: ${e.message}")
            false
        }
    }

    private suspend fun extractTarXz(
        archiveFile: File,
        destDir: File,
        progressCallback: (Float) -> Unit
    ) {

        if (tryNativeExtract(archiveFile, destDir, progressCallback)) return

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

    private suspend fun extractTarZst(
        archiveFile: File,
        destDir: File,
        progressCallback: (Float) -> Unit
    ) {

        if (tryNativeExtract(archiveFile, destDir, progressCallback)) return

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

    private fun configureRootfs(distro: Distro, rootfsDir: File, writer: RootfsConfigurator) {
        val etcDir = File(rootfsDir, "etc")

        writer.write(File(etcDir, "resolv.conf"), """
            nameserver 223.5.5.5
            nameserver 119.29.29.29
            nameserver 8.8.8.8
            nameserver 1.1.1.1
            options timeout:2 attempts:2 rotate
        """.trimIndent())

        writer.write(File(etcDir, "hosts"), """
            127.0.0.1   localhost
            ::1         localhost
        """.trimIndent())

        configureChineseMirror(distro, rootfsDir, writer)

        val rootHome = File(rootfsDir, "root")

        writer.write(File(rootHome, ".bashrc"), """
            # PocketLinux bashrc
            export PS1='\[\033[01;31m\]\u@pocketlinux\[\033[00m\]:\[\033[01;34m\]\w\[\033[00m\]# '
            export TERM=xterm-256color
            # 基础 PATH
            export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            # Python pip --user 安装目录（需要展开，否则 pip install --user 的包找不到）
            [ -d "${'$'}HOME/.local/bin" ] && export PATH="${'$'}HOME/.local/bin:${'$'}PATH"
            # Node.js npm global 安装目录
            [ -d "${'$'}HOME/.npm-global/bin" ] && export PATH="${'$'}HOME/.npm-global/bin:${'$'}PATH"
            # Cargo (Rust) binary 目录
            [ -d "${'$'}HOME/.cargo/bin" ] && export PATH="${'$'}HOME/.cargo/bin:${'$'}PATH"
            # Go binary 目录
            [ -d "${'$'}HOME/go/bin" ] && export PATH="${'$'}HOME/go/bin:${'$'}PATH"
            [ -d /usr/local/go/bin ] && export PATH="/usr/local/go/bin:${'$'}PATH"
            # 完成词补充（bash-completion）
            [ -f /usr/share/bash-completion/bash_completion ] && . /usr/share/bash-completion/bash_completion
            alias ls='ls --color=auto'
            alias ll='ls -la'
            alias grep='grep --color=auto'
            # 快捷命令
            alias battery='battery'
            alias share-dir='ls /sdcard/PocketLinux/Shared/ 2>/dev/null || echo "No shared files yet"'
            alias usb='ls /media/usb/ 2>/dev/null || echo "No USB storage mounted"'
            # 修复常见 PRoot 内的环境异常：允许 sudo/su 命令（-0 已模拟 root）
            alias sudo='env SUDO_ASKPASS=/bin/true sudo -A 2>/dev/null || '
        """.trimIndent())

        listOf(".config", ".local/share", ".cache").forEach {
            File(rootHome, it).mkdirs()
        }

        try {
            val androidLink = File(rootHome, "Android")
            if (!androidLink.exists()) {
                Os.symlink("/sdcard", androidLink.absolutePath)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not create /root/Android symlink: ${e.message}")
        }

        writer.write(
            File(rootHome, ".config/pulse/client.conf"),
            """
            default-fragments = 2
            default-fragment-size-msec = 25
            autospawn = no
            """.trimIndent()
        )

        writer.write(
            File(rootHome, ".Xresources"),
            """
            ! PocketLinux X11 默认配置
            ! 禁用光标闪烁（减少屏幕刷新频率要求）
            *cursorBlink:              false
            ! XTerm 默认设置（触掸屏友好）
            XTerm.termName:            xterm-256color
            XTerm.vt100.faceName:      monospace:size=11
            XTerm.vt100.selectToClipboard: true
            XTerm.vt100.metaSendsEscape:   true
            XTerm.vt100.bellIsUrgent:      false
            XTerm.vt100.scrollBar:         true
            XTerm.vt100.scrollBarAlign:    right
            ! 别名满足 rxvt-unicode / urxvt 编辑器期望
            URxvt.termName:            rxvt-unicode-256color
            URxvt.cursorBlink:         false
            URxvt.scrollBar:           true
            URxvt.scrollBar_right:     true
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/sysctl.d/99-pocketlinux.conf"),
            """
            # PocketLinux persistent kernel tuning
            # Applied by: sysctl --system
            vm.swappiness                = 10
            vm.overcommit_memory         = 1
            vm.dirty_ratio               = 40
            vm.dirty_background_ratio    = 10
            vm.max_map_count             = 524288
            net.ipv4.ip_forward          = 1
            net.ipv4.ip_unprivileged_port_start = 0
            net.ipv4.tcp_tw_reuse        = 1
            fs.inotify.max_user_watches   = 524288
            fs.inotify.max_queued_events  = 524288
            fs.inotify.max_user_instances = 1024
            vm.page-cluster              = 0
            vm.min_free_kbytes           = 32768
            vm.dirty_expire_centisecs    = 100
            vm.dirty_writeback_centisecs = 100
            net.core.rmem_max            = 16777216
            net.core.wmem_max            = 16777216
            # VFS dentry/inode 缓存压力：50（默认 100），减少 dentry/inode 回收频率
            # PRoot 路径翻译每次 syscall 都查目录，cache 命中率提升可显著加速 apt/webpack
            vm.vfs_cache_pressure            = 50
            # 调度器任务迁移代价阈值：5ms（默认 0.5ms），降低 big.LITTLE 跨簇迁移频率
            # 与 CPU 亲和性钉核互补，减少 L1/L2 缓存因任务迁移导致的失效
            kernel.sched_migration_cost_ns   = 5000000
            # 调度器自动任务分组：桌面会话的进程得到独立 cgroup share，
            # 避免后台 apt/gcc 编译抢占 WM/X11 的 CPU 时间
            kernel.sched_autogroup_enabled   = 1
            # Unix/TCP 默认 socket 缓冲 2MB（默认 ~208KB）：
            # VirGL IPC / PulseAudio Unix socket 每帧可容纳更多数据，减少 send() 次数
            net.core.wmem_default            = 2097152
            net.core.rmem_default            = 2097152
            """.trimIndent()
        )

        writer.write(
            File(rootHome, ".drirc"),
            """
            <driconf>
              <device>
                <application name="all">
                  <option name="vblank_mode" value="0"/>
                  <option name="mesa_glthread" value="true"/>
                  <option name="mesa_no_error" value="true"/>
                </application>
              </device>
            </driconf>
            """.trimIndent()
        )

        writer.write(
            File(rootHome, ".config/mpv/mpv.conf"),
            """
            hwdec=no
            vo=gpu
            gpu-api=opengl
            gpu-context=x11egl
            profile=fast
            scale=bilinear
            dscale=bilinear
            cscale=bilinear
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/fonts/local.conf"),
            """
            <?xml version="1.0"?>
            <!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
            <fontconfig>
              <!-- 全局字体渲染优化 -->
              <match target="font">
                <edit name="hinting" mode="assign"><bool>true</bool></edit>
                <edit name="hintstyle" mode="assign"><const>hintmedium</const></edit>
                <edit name="antialias" mode="assign"><bool>true</bool></edit>
                <edit name="rgba" mode="assign"><const>rgb</const></edit>
              </match>
              <!-- CJK 字体回退：Noto CJK > WenQuanYi > 通用 -->
              <alias><family>sans-serif</family><prefer>
                <family>Noto Sans CJK SC</family>
                <family>WenQuanYi Micro Hei</family>
              </prefer></alias>
              <alias><family>serif</family><prefer>
                <family>Noto Serif CJK SC</family>
                <family>WenQuanYi Bitmap Song</family>
              </prefer></alias>
              <alias><family>monospace</family><prefer>
                <family>Noto Sans Mono CJK SC</family>
                <family>WenQuanYi Micro Hei Mono</family>
              </prefer></alias>
              <!-- Emoji 字体回退：Noto Color Emoji 优先，防止 emoji 渲染为方块 -->
              <alias>
                <family>emoji</family>
                <prefer>
                  <family>Noto Color Emoji</family>
                  <family>Noto Emoji</family>
                </prefer>
              </alias>
              <match>
                <test name="family"><string>sans-serif</string></test>
                <edit name="family" mode="append" binding="weak"><string>Noto Color Emoji</string></edit>
              </match>
              <match>
                <test name="family"><string>serif</string></test>
                <edit name="family" mode="append" binding="weak"><string>Noto Color Emoji</string></edit>
              </match>
              <match>
                <test name="family"><string>monospace</string></test>
                <edit name="family" mode="append" binding="weak"><string>Noto Color Emoji</string></edit>
              </match>
            </fontconfig>
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/X11/xorg.conf.d/99-pocketlinux.conf"),
            """
            Section "ServerFlags"
                Option "BlankTime"    "0"
                Option "StandbyTime"  "0"
                Option "SuspendTime"  "0"
                Option "OffTime"      "0"
                Option "BackingStore" "true"
            EndSection

            Section "InputClass"
                Identifier  "keyboard-pocketlinux"
                MatchIsKeyboard "on"
                Option "AutoRepeat" "250 30"
            EndSection
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/dbus-1/system.d/pocketlinux.conf"),
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE busconfig PUBLIC
              "-//freedesktop//DTD D-BUS Bus Configuration 1.0//EN"
              "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
            <busconfig>
              <!-- PocketLinux: root 在 PRoot 中以模拟 root 身份运行，放开所有 D-Bus 权限 -->
              <policy user="root">
                <allow own="*"/>
                <allow send_type="method_call"/>
                <allow send_type="signal"/>
                <allow send_type="method_return"/>
                <allow send_type="error"/>
                <allow receive_type="method_call"/>
                <allow receive_type="signal"/>
                <allow receive_type="method_return"/>
                <allow receive_type="error"/>
              </policy>
            </busconfig>
            """.trimIndent()
        )

        writer.write(File(rootfsDir, "etc/hostname"), "pocketlinux")

        writer.write(File(etcDir, "hosts"), """
            127.0.0.1   localhost
            127.0.1.1   pocketlinux
            ::1         localhost ip6-localhost ip6-loopback
            ff02::1     ip6-allnodes
            ff02::2     ip6-allrouters
        """.trimIndent())

        writer.write(File(etcDir, "machine-id"), "706f636b65746c696e757800000000000000")

        writer.write(File(etcDir, "environment"), """
            PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            LANG=C.UTF-8
            TERM=xterm-256color
        """.trimIndent())

        writer.write(File(etcDir, "locale.conf"), """
            LANG=C.UTF-8
            LC_ALL=C.UTF-8
        """.trimIndent())

        writer.write(File(etcDir, "securetty"), """
            console
            tty0
            tty1
            tty2
            tty3
            tty4
            tty5
            tty6
            ttyAMA0
            ttymxc0
            pts/0
            pts/1
        """.trimIndent())

        try {
            val mtab = File(etcDir, "mtab")
            if (!mtab.exists()) {
                Os.symlink("/proc/mounts", mtab.absolutePath)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not create /etc/mtab symlink: ${e.message}")
        }

        File(rootfsDir, "media/usb").mkdirs()
        File(rootfsDir, "media/sdcard").mkdirs()

    }

    private fun configureChineseMirror(distro: Distro, rootfsDir: File, writer: RootfsConfigurator) {
        val etcDir = File(rootfsDir, "etc")
        val isDebian = distro.id.contains("debian", ignoreCase = true)

        when (distro.packageManager) {
            PackageManager.APT -> {
                val aptDir = File(etcDir, "apt")

                val osRelease = File(etcDir, "os-release")
                val codename = if (osRelease.exists()) {
                    val content = osRelease.readText()
                    val match = Regex("VERSION_CODENAME=(\\w+)").find(content)
                    match?.groupValues?.get(1) ?: if (isDebian) "trixie" else "noble"
                } else {
                    if (isDebian) "trixie" else "noble"
                }

                val sourcesContent = if (isDebian) {
                    """
                        # PocketLinux 预置镜像源 - 中科大 USTC
                        deb https://mirrors.ustc.edu.cn/debian $codename main contrib non-free non-free-firmware
                        deb https://mirrors.ustc.edu.cn/debian $codename-updates main contrib non-free non-free-firmware
                        deb https://mirrors.ustc.edu.cn/debian-security $codename-security main contrib non-free non-free-firmware
                    """.trimIndent()
                } else {
                    """
                        # PocketLinux 预置镜像源 - 中科大 USTC
                        deb https://mirrors.ustc.edu.cn/ubuntu-ports $codename main restricted universe multiverse
                        deb https://mirrors.ustc.edu.cn/ubuntu-ports $codename-updates main restricted universe multiverse
                        deb https://mirrors.ustc.edu.cn/ubuntu-ports $codename-security main restricted universe multiverse
                    """.trimIndent()
                }
                writer.write(File(aptDir, "sources.list"), sourcesContent)

                writer.write(File(aptDir, "apt.conf.d/99pocketlinux"), """
                    Acquire::http::Timeout "120";
                    Acquire::https::Timeout "120";
                    Acquire::Retries "3";
                    Acquire::https::Verify-Peer "false";
                """.trimIndent())
            }

            PackageManager.PACMAN -> {
                writer.write(File(etcDir, "pacman.d/mirrorlist"), """
                    # PocketLinux 预置镜像源 - 中科大 USTC / 清华 TUNA
                    Server = https://mirrors.ustc.edu.cn/archlinuxarm/${'$'}arch/${'$'}repo
                    Server = https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/${'$'}arch/${'$'}repo
                """.trimIndent())
            }

            PackageManager.APK -> {
                writer.write(File(etcDir, "apk/repositories"), """
                    # PocketLinux 预置镜像源 - 中科大 USTC
                    https://mirrors.ustc.edu.cn/alpine/edge/main
                    https://mirrors.ustc.edu.cn/alpine/edge/community
                """.trimIndent())
            }

            PackageManager.DNF -> {
                writer.write(File(etcDir, "yum.repos.d/pocketlinux-fedora.repo"), """
                    [fedora-ustc]
                    name=Fedora - USTC Mirror
                    baseurl=https://mirrors.ustc.edu.cn/fedora/releases/${'$'}releasever/Everything/${'$'}basearch/os/
                    enabled=1
                    gpgcheck=0
                    sslverify=0
                """.trimIndent())
            }

            PackageManager.ZYPPER -> {  }
        }
    }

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

    private fun createDesktopSetupScripts(
        distro: Distro,
        rootfsDir: File,
        desktop: DesktopEnvironment,
        writer: RootfsConfigurator
    ) {
        val packageManager = distro.packageManager
        val isCliMode = desktop == DesktopEnvironment.CLI
        val packages = desktop.getPackages(packageManager)
        val isDebian = distro.id.contains("debian", ignoreCase = true)

        val etcDir = File(rootfsDir, "etc")
        val osRelease = File(etcDir, "os-release")
        val codename = if (osRelease.exists()) {
            val content = osRelease.readText()
            val match = Regex("VERSION_CODENAME=(\\w+)").find(content)
            match?.groupValues?.get(1) ?: if (isDebian) "trixie" else "noble"
        } else {
            if (isDebian) "trixie" else "noble"
        }

        val mirrorTestAndSwitch = generateMirrorSwitchScript(packageManager, isDebian, codename)
        val updateCmd = packageManager.getUpdateCommand()
        val installCmd = packageManager.getInstallCommand(packages)

        if (!isCliMode) {
            writer.write(
                File(rootfsDir, "root/.xinitrc"),
                """
                #!/bin/sh
                export XDG_SESSION_TYPE=x11
                export XDG_CURRENT_DESKTOP=${desktop.name}
                export DISPLAY=:0
                # /run/user/0 是 XDG_RUNTIME_DIR 的标准路径，大量应用和
                # DBus service 文件硕写到这里（而不是 /tmp/runtime-root）
                # /run 由 ProotRunner 绑定到 Android cacheDir/run ，会话间持久。
                export XDG_RUNTIME_DIR=/run/user/0
                mkdir -p "${'$'}XDG_RUNTIME_DIR"
                chmod 700 "${'$'}XDG_RUNTIME_DIR"
                # 尝试放开低端口绑定与 ICMP DGRAM ping 限制（支持的 Android 内核上生效，否则静默）
                sysctl -w net.ipv4.ip_unprivileged_port_start=0 2>/dev/null || true
                sysctl -w net.ipv4.ping_group_range="0 2147483647" 2>/dev/null || true
                # IP 转发 + 宽端口范围 + TIME_WAIT 复用
                # 允许 PRoot 内容器/VPN/隧道工具进行端口转发，扩大可用临时端口区间，
                # 降低高并发连接时 TIME_WAIT 堆积（服务器/代理场景常见瓶颈）
                echo 1 > /proc/sys/net/ipv4/ip_forward 2>/dev/null || true
                echo "1024 65535" > /proc/sys/net/ipv4/ip_local_port_range 2>/dev/null || true
                echo 1 > /proc/sys/net/ipv4/tcp_tw_reuse 2>/dev/null || true
                # 内存子系统调优：让 PRoot 内的 Linux 进程更像在真实系统上运行
                # swappiness=10：内核优先保留进程页，减少不必要的换出（IDE/浏览器受益最大）
                # overcommit_memory=1：允许 malloc 总是成功，符合 Linux 应用预期（JVM/Node.js/Go 必需）
                # dirty_ratio=40/dirty_background_ratio=10：让更多脏页在后台异步刷写，减少写阻塞停顿
                # max_map_count：JVM、Elasticsearch、VSCode、Chromium 需要大量 mmap 映射
                echo 10     > /proc/sys/vm/swappiness                2>/dev/null || true
                echo 1      > /proc/sys/vm/overcommit_memory         2>/dev/null || true
                echo 40     > /proc/sys/vm/dirty_ratio               2>/dev/null || true
                echo 10     > /proc/sys/vm/dirty_background_ratio    2>/dev/null || true
                echo 524288 > /proc/sys/vm/max_map_count             2>/dev/null || true
                # 网络性能：BBR 拥塞控制算法（Android 4.19+ 内核支持）+ TCP Fast Open
                # BBR 比默认 CUBIC 在高丢包网络下吸吞量更高；适合 PRoot 内运行的 HTTP 服务/下载工具
                # fq 队列成纤管制（BBR 配套用）; tcp_fastopen=3 客户端+服务端同时开启
                sysctl -w net.ipv4.tcp_congestion_control=bbr 2>/dev/null || true
                sysctl -w net.core.default_qdisc=fq          2>/dev/null || true
                sysctl -w net.ipv4.tcp_fastopen=3            2>/dev/null || true
                # inotify 监控上限：VS Code、JetBrains IDE、webpack、Vite 等工具需要大量文件监控
                echo 524288 > /proc/sys/fs/inotify/max_user_watches   2>/dev/null || true
                echo 524288 > /proc/sys/fs/inotify/max_queued_events  2>/dev/null || true
                echo 1024   > /proc/sys/fs/inotify/max_user_instances 2>/dev/null || true
                # 内存预读与保留：page-cluster=0 禁用块设备预读聚类（移动设备随机访问受益），
                # min_free_kbytes=32768 保持 32MB 内核保留防止突发 OOM 峰值
                echo 0     > /proc/sys/vm/page-cluster             2>/dev/null || true
                echo 32768 > /proc/sys/vm/min_free_kbytes          2>/dev/null || true
                # 脏页快速写回：1 秒超时（默认 30 秒），减少脏页长期驻留内存
                echo 100   > /proc/sys/vm/dirty_expire_centisecs   2>/dev/null || true
                echo 100   > /proc/sys/vm/dirty_writeback_centisecs 2>/dev/null || true
                # Socket 缓冲区上限：16 MB，提升 PRoot 内 HTTP 服务器/下载工具的吞吐
                echo 16777216 > /proc/sys/net/core/rmem_max        2>/dev/null || true
                echo 16777216 > /proc/sys/net/core/wmem_max        2>/dev/null || true
                # VFS dentry/inode 缓存压力：50（默认 100），减少 dentry/inode 回收频率
                # PRoot 路径翻译每次 syscall 都查目录，cache 命中率提升可显著加速 apt/webpack
                echo 50 > /proc/sys/vm/vfs_cache_pressure           2>/dev/null || true
                # 调度器任务迁移代价阈值：5ms（默认 0.5ms），降低 big.LITTLE 跨簇迁移频率
                sysctl -w kernel.sched_migration_cost_ns=5000000    2>/dev/null || true
                # 调度器自动任务分组：桌面会话的进程得到独立 cgroup share，
                # 避免后台 apt/gcc 编译抢占 WM/X11 的 CPU 时间
                sysctl -w kernel.sched_autogroup_enabled=1          2>/dev/null || true
                # Unix/TCP 默认 socket 缓冲 2MB（默认 ~208KB）：
                # VirGL IPC / PulseAudio Unix socket 每帧可容纳更多数据，减少 send() 次数
                echo 2097152 > /proc/sys/net/core/wmem_default      2>/dev/null || true
                echo 2097152 > /proc/sys/net/core/rmem_default      2>/dev/null || true

                # 文件描述符上限：IDE、浏览器、Node.js 服务器等常耗尽默认 1024 个 FD
                ulimit -n 65536 2>/dev/null || ulimit -n 32768 2>/dev/null || true

                # ── Swap 内存设置：zram 优先（压缩内存内 swap，比 swapfile 快 2-4×）
                # 1. 如果 /dev/zram0 存在 → 配置 zram LZ4 压缩交换（后台，不阻塞启动）
                # 2. 否则 fallback 到普通 swapfile
                _SWAP_DONE=0
                if [ -e /dev/zram0 ] && command -v mkswap >/dev/null 2>&1; then
                    (
                        _RAM_KB=${'$'}(awk '/^MemTotal:/{print ${'$'}2}' /proc/meminfo 2>/dev/null || echo 2097152)
                        _ZRAM_B=${'$'}((_RAM_KB * 1024 / 2))  # RAM 的 50% 作为 zram
                        # 尝试设置 LZ4 算法（最快），如果不支持回落 lzo
                        if echo lz4 > /sys/block/zram0/comp_algorithm 2>/dev/null; then
                            _ALGO=lz4
                        else
                            echo lzo > /sys/block/zram0/comp_algorithm 2>/dev/null; _ALGO=lzo
                        fi
                        echo "${'$'}_ZRAM_B" > /sys/block/zram0/disksize 2>/dev/null \
                            && mkswap /dev/zram0 >/dev/null 2>&1 \
                            && swapon -p 100 /dev/zram0 2>/dev/null \
                            && echo "[PocketLinux] zram swap: ${'$'}((_ZRAM_B/1048576))MB (${'$'}_ALGO, priority=100)"
                        unset _RAM_KB _ZRAM_B _ALGO
                    ) & _SWAP_DONE=1
                fi
                if [ "${'$'}_SWAP_DONE" -eq 0 ]; then
                    # zram 不可用，fallback 到普通 swapfile
                    if [ -f /swapfile ] && ! grep -q swapfile /proc/swaps 2>/dev/null; then
                        swapon /swapfile 2>/dev/null || true
                    elif [ ! -f /swapfile ] && command -v mkswap >/dev/null 2>&1; then
                        (
                            _avail=${'$'}(awk '/^MemAvailable:/{print int(${'$'}2/1024)}' /proc/meminfo 2>/dev/null || echo 1024)
                            _sw=${'$'}((_avail / 2))
                            [ "${'$'}_sw" -lt 256  ] && _sw=256
                            [ "${'$'}_sw" -gt 2048 ] && _sw=2048
                            dd if=/dev/zero of=/swapfile bs=1M count="${'$'}_sw" 2>/dev/null \
                                && chmod 600 /swapfile \
                                && mkswap /swapfile >/dev/null 2>&1 \
                                && swapon /swapfile 2>/dev/null \
                                && echo "[PocketLinux] swapfile: ${'$'}{_sw}MB" || true
                            unset _avail _sw
                        ) &
                    fi
                fi
                unset _SWAP_DONE

                # ── xdg-open IPC 守护进程 — 与 Android 打开 URL/文件的桥接
                # 监听 /tmp/pocketlinux-xdg-open，收到 URL 后将 xdg-open:<url>
                # 写入 /tmp/pocketlinux-power-event，等待 PowerEventBridge 转发给 Android
                (
                    while true; do
                        if [ -f /tmp/pocketlinux-xdg-open ]; then
                            _url=${'$'}(cat /tmp/pocketlinux-xdg-open 2>/dev/null)
                            rm -f /tmp/pocketlinux-xdg-open
                            [ -n "${'$'}_url" ] && printf '%s' "xdg-open:${'$'}_url" > /tmp/pocketlinux-power-event 2>/dev/null || true
                        fi
                        sleep 0.5
                    done
                ) &

                # CPU 大核心检测（big.LITTLE / DynamIQ）：
                # 找出 cpuinfo_max_freq 最高的 CPU 组，作为 taskset 掩码启动 WM
                # 均匀 SoC（全部核心频率相同）时 _PERF_CORES 为空，exec 退化为原始命令
                _PERF_CORES=""
                _max_freq=0
                for _f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
                    [ -f "${'$'}_f" ] || continue
                    _freq=${'$'}(cat "${'$'}_f" 2>/dev/null) || continue
                    [ "${'$'}_freq" -gt "${'$'}_max_freq" ] && _max_freq="${'$'}_freq"
                done
                if [ "${'$'}_max_freq" -gt 0 ]; then
                    for _f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do
                        [ -f "${'$'}_f" ] || continue
                        _freq=${'$'}(cat "${'$'}_f" 2>/dev/null) || continue
                        if [ "${'$'}_freq" -eq "${'$'}_max_freq" ]; then
                            _cpuid="${'$'}{_f#/sys/devices/system/cpu/cpu}"
                            _cpuid="${'$'}{_cpuid%%/cpufreq*}"
                            _PERF_CORES="${'$'}{_PERF_CORES:+${'$'}_PERF_CORES,}${'$'}_cpuid"
                        fi
                    done
                fi
                unset _max_freq _f _freq _cpuid

                # Display resolution auto-configuration
                if [ -n "${'$'}POCKETLINUX_DISPLAY_WIDTH" ] && [ -n "${'$'}POCKETLINUX_DISPLAY_HEIGHT" ]; then
                    RESOLUTION="${'$'}{POCKETLINUX_DISPLAY_WIDTH}x${'$'}{POCKETLINUX_DISPLAY_HEIGHT}"
                    DPI="${'$'}{POCKETLINUX_DISPLAY_DPI:-120}"
                    if command -v xrandr >/dev/null 2>&1; then
                        xrandr --output default --mode ${'$'}RESOLUTION --dpi ${'$'}DPI 2>/dev/null || true
                    fi
                fi

                # DPI and scaling settings for toolkits
                # Auto-scale based on device DPI:
                #   >= 400 dpi (e.g. Snapdragon phones) -> 2x
                #   >= 280 dpi (e.g. mid-range 1080p)   -> 1.5x
                #   <  280 dpi (tablets, low-dpi)       -> 1x
                _DPI="${'$'}{POCKETLINUX_DISPLAY_DPI:-120}"
                if [ "${'$'}_DPI" -ge 400 ]; then
                    _GDK_SCALE=2
                    _GDK_DPI_SCALE=1.0
                    _QT_SCALE=2.0
                    _ELM_SCALE=2.0
                elif [ "${'$'}_DPI" -ge 280 ]; then
                    _GDK_SCALE=1
                    _GDK_DPI_SCALE=1.5
                    _QT_SCALE=1.5
                    _ELM_SCALE=1.5
                else
                    _GDK_SCALE=1
                    _GDK_DPI_SCALE=1.0
                    _QT_SCALE=1.0
                    _ELM_SCALE=1.0
                fi
                export GDK_SCALE=${'$'}_GDK_SCALE
                export GDK_DPI_SCALE=${'$'}_GDK_DPI_SCALE
                export QT_AUTO_SCREEN_SCALE_FACTOR=0
                export QT_SCALE_FACTOR=${'$'}_QT_SCALE
                export ELM_SCALE=${'$'}_ELM_SCALE
                # GTK4/Qt6/SDL2：强制 X11 后端，避免因无 Wayland 合成器导致应用崩溃
                # GTK4 默认优先尝试 Wayland；PRoot 内无合成器时会连接失败并直接退出
                export GDK_BACKEND=x11
                export QT_QPA_PLATFORM=xcb
                export SDL_VIDEODRIVER=x11
                export CLUTTER_BACKEND=x11
                # Java AWT/Swing：修复部分窗口管理器下的非重定向窗口渲染异常
                export _JAVA_AWT_WM_NONREPARENTING=1
                # JVM 全局调优：G1GC 在 PRoot 内比 ParallelGC 更适合内存压力场景
                # MaxRAMPercentage=75：将 75% 的可用内存给 JVM heap（需要空留内存给非 JVM 进程）
                # headless=false：确保 X11 已启动后 AWT 能正确渲染
                export _JAVA_OPTIONS="-XX:+UseG1GC -XX:MaxRAMPercentage=75 -Djava.awt.headless=false"
                export JAVA_TOOL_OPTIONS="-XX:+UseG1GC"
                # 并行计算库线程数自适应：numpy/BLAS/OpenMP/MKL 默认占用所有核心
                # nproc 返回对 Android PRoot 可见的 CPU 数量
                _NCORES=${'$'}(nproc 2>/dev/null || echo 4)
                export OMP_NUM_THREADS=${'$'}_NCORES
                export OPENBLAS_NUM_THREADS=${'$'}_NCORES
                export MKL_NUM_THREADS=${'$'}_NCORES
                unset _NCORES
                # Electron/VS Code/Chromium：强制 X11 后端，避免因无 Wayland 合成器导致应用启动失败
                export ELECTRON_OZONE_PLATFORM_HINT=x11
                # glibc malloc 现代调优接口（glibc 2.26+）：比 MALLOC_ARENA_MAX 等旧式变量更广泛支持
                # arena_max=4：允许最多 4 个 malloc arena（多线程应用减少锁竞争，同时控制碎片）
                # mmap_threshold=65536：>64KB 的分配走 mmap，free 后立即归还内核（vs. 留在 arena）
                # trim_threshold=131072：arena 释放 128KB+ 时立即 sbrk 收缩堆（避免堆增长不收缩）
                export GLIBC_TUNABLES=glibc.malloc.arena_max=4:glibc.malloc.mmap_threshold=65536:glibc.malloc.trim_threshold=131072
                # PulseAudio 客户端延迟提示：应用未显式请求延迟时使用此值（默认 >200ms）
                export PULSE_LATENCY_MSEC=40

                # 加载 ~/.Xresources
                # 然后 merge DPI，确保 DPI 覆盖 Xresources 里的任何 Xft.dpi 设置
                if command -v xrdb >/dev/null 2>&1; then
                    [ -f ~/.Xresources ] && xrdb -load ~/.Xresources 2>/dev/null || true
                    echo "Xft.dpi: ${'$'}_DPI" | xrdb -merge 2>/dev/null || true
                fi
                # 禁用 X11 屏保护和 DPMS 节能模式
                # 触摸屏设备无鼠标移动，默认 10 分钟无输入后 X11 会自动黑屏，体验非常差
                if command -v xset >/dev/null 2>&1; then
                    xset s off    2>/dev/null || true  # 禁用屏保护程序
                    xset s 0 0    2>/dev/null || true  # 超时设为 0
                    xset -dpms    2>/dev/null || true  # 禁用 DPMS 节能模式
                    xset r rate 250 30 2>/dev/null || true  # 键盘重复：250ms 延迟 30次/秒
                fi

                # GPU acceleration (VirGL) environment
                if [ -S "/tmp/.virgl_test" ]; then
                    export GALLIUM_DRIVER=virpipe
                    # GL/GLSL 4.5/450 覆盖更多现代应用的最低要求
                    export MESA_GL_VERSION_OVERRIDE=4.5
                    export MESA_GLSL_VERSION_OVERRIDE=450
                    # 跳过 GL 错误检查：减少 VirGL socket 往返，CPU 开销降低约 5-10%
                    export MESA_NO_ERROR=1
                    # 单文件磁盘缓存：减少缓存目录文件碎片
                    export MESA_DISK_CACHE_SINGLE_FILE=1
                    # 启用 Mesa shader 缓存：缓存在 rootfs 内持久，第二次及以后启动显著更快
                    mkdir -p /root/.cache/mesa_gl_shader_cache
                    export MESA_SHADER_CACHE_DIR=/root/.cache/mesa_gl_shader_cache
                    # shader cache 大小上限 2GB：防止持久 cache 增长后被自动淘汰导致冷启动退化
                    export MESA_SHADER_CACHE_MAX_SIZE=2G
                    # shader-cache 数据库限用单线程，避免后台 I/O 线程抢占渲染 CPU 时间
                    export MESA_DISK_CACHE_DATABASE_NUM_THREADS=1
                    # 禁用 vsync 等待：消除 VirGL socket 帧同步延迟（对帧率影响最大）
                    export vblank_mode=0
                    # 异步 GL 提交线程：降低主线程 GL 调用 CPU 开销
                    export mesa_glthread=true
                    # 软渲染/通用线程数：自适应 CPU 核心数（llvmpipe/Zink/GALLIUM 共享线程池）
                    _LP_THREADS=${'$'}(nproc 2>/dev/null || echo 4)
                    export LP_NUM_THREADS=${'$'}_LP_THREADS
                    export GALLIUM_NUM_THREADS=${'$'}_LP_THREADS
                    unset _LP_THREADS
                    # LLVM JIT 后端：显式启用，编译后的原生码比 NIR/TGSI 解释执行快 2-4×
                    # 首次冷启动代价由 shader cache（MESA_SHADER_CACHE_DIR）抵消
                    export DRAW_USE_LLVM=1
                    # LLVM 编译器 O3 优化等级：运行时性能提升约 10-30%（计算密集型着色器受益最大）
                    export GALLIUM_LLVM_PERF=O3
                    # 禁用 VirGL 调试日志：消除日志格式化和写入的 CPU 开销（~0.5-1% per frame）
                    export VIRGL_DEBUG=
                fi
                # VA-API via virpipe
                # 允许 mpv/ffmpeg/Totem 等使用 VA-API，节省 CPU 视频解码开销
                if [ -S "/tmp/.virgl_test" ]; then
                    export LIBVA_DRIVER_NAME=virpipe
                    export LIBVA_DRIVERS_PATH=/usr/lib/aarch64-linux-gnu/dri
                fi
                # Vulkan：自动探测 lavapipe ICD（软件 Vulkan，让需要 Vulkan 的应用可运行）
                # 遍历两种命名约定（带架构后缀 / 无后缀），找到第一个有效 ICD 文件后立即停止
                if [ -z "${'$'}VK_ICD_FILENAMES" ]; then
                    for _icd in /usr/share/vulkan/icd.d/lvp_icd.*.json /usr/share/vulkan/icd.d/lvp_icd.json; do
                        [ -f "${'$'}_icd" ] && export VK_ICD_FILENAMES="${'$'}_icd" && break
                    done
                    unset _icd
                fi
                # Zink：当 VirGL 不可用但 Vulkan ICD 存在时，用 Vulkan 后端驱动 OpenGL
                # 比 llvmpipe 纯软渲染快，同时规避 virpipe 连接失败带来的崩溃
                if [ ! -S "/tmp/.virgl_test" ] && [ -n "${'$'}VK_ICD_FILENAMES" ]; then
                    export MESA_LOADER_DRIVER_OVERRIDE=zink
                    export GALLIUM_DRIVER=zink
                    # Zink 路径同样需要线程数自适应（VirGL 块内已设置的情况下此处覆盖无副作用）
                    _LP_THREADS=${'$'}(nproc 2>/dev/null || echo 4)
                    export LP_NUM_THREADS=${'$'}_LP_THREADS
                    export GALLIUM_NUM_THREADS=${'$'}_LP_THREADS
                    unset _LP_THREADS
                    # Vulkan pipeline cache：持久化编译好的 pipeline 对象，跨会话复用（与 shader cache 互补）
                    mkdir -p /root/.cache/vulkan/pipeline_cache
                    export VK_PIPELINE_CACHE_DIR=/root/.cache/vulkan/pipeline_cache
                    # 延迟分配 Vulkan 描述符集：减少频繁状态切换场景的描述符更新开销约 10-20%
                    export ZINK_DESCRIPTORS=lazy
                fi
                # Vulkan WSI 立即呈现模式：跳过 vsync 等待，帧延迟降低约 16ms（VirGL/Zink 均受益）
                export MESA_VK_WSI_PRESENT_MODE=immediate
                # 强制 GL 直接渲染（禁用 X11 GLX 间接渲染回退，避免额外的 X 协议序列化开销）
                export LIBGL_ALWAYS_INDIRECT=0
                # CPU 频率调速器：
                # PRoot 内 /sys 为只读，大多数设备上会静默失败，无副作用
                for _cpufreq_gov in /sys/devices/system/cpu/cpu*/cpufreq/scaling_governor; do
                    echo performance > "${'$'}_cpufreq_gov" 2>/dev/null || true
                done
                unset _cpufreq_gov

                # 用户自定义启动脚本（类似 SysV init.d）：将可执行 .sh 放入
                # /etc/pocketlinux/init.d/ 即可在桌面启动时自动运行
                if [ -d /etc/pocketlinux/init.d ]; then
                    for _initscript in /etc/pocketlinux/init.d/*.sh; do
                        [ -x "${'$'}_initscript" ] && "${'$'}_initscript" start 2>/dev/null &
                    done
                    unset _initscript
                fi

                # Start dbus if available
                if command -v dbus-launch >/dev/null 2>&1; then
                    eval "${'$'}(dbus-launch --sh-syntax)"
                fi

                # xdg-user-dirs: 创建标准目录（~/Desktop 、~/Documents 等）
                # 防止 GTK 文件对话框打开时报【找不到目录】警告
                if command -v xdg-user-dirs-update >/dev/null 2>&1; then
                    xdg-user-dirs-update 2>/dev/null &
                fi

                # SSH 服务器（sshd）与定时任务（cron）按需自动启动
                if command -v sshd >/dev/null 2>&1; then
                    mkdir -p /var/run/sshd /etc/ssh
                    sshd 2>/dev/null &
                fi
                if command -v cron >/dev/null 2>&1; then
                    cron 2>/dev/null &
                elif command -v crond >/dev/null 2>&1; then
                    crond 2>/dev/null &
                fi

                # Polkit 权限升级代理
                # 挂载磁盘等）需要一个可视化的认证对话框
                for _polkit_agent in \
                    /usr/lib/policykit-1-gnome/polkit-gnome-authentication-agent-1 \
                    /usr/lib/polkit-gnome/polkit-gnome-authentication-agent-1 \
                    /usr/lib/x86_64-linux-gnu/polkit-gnome/polkit-gnome-authentication-agent-1 \
                    lxpolkit \
                    /usr/lib/kde4/libexec/polkit-kde-authentication-agent-1; do
                    if command -v "${'$'}_polkit_agent" >/dev/null 2>&1 || [ -x "${'$'}_polkit_agent" ]; then
                        "${'$'}_polkit_agent" &
                        break
                    fi
                done
                unset _polkit_agent

                # 后台预热字体缓存：首次 GUI 应用打开时跳过 0.5-3 秒的字体扫描卡顿
                command -v fc-cache >/dev/null 2>&1 && fc-cache -f 2>/dev/null &
                # 动态库缓存重建：修复 ldconfig 缺失导致的应用启动慢（首次 dlopen 回退到线性搜索）
                command -v ldconfig >/dev/null 2>&1 && ldconfig 2>/dev/null &
                # GTK 图标主题缓存预热：文件管理器、应用菜单首次打开时跳过图标扫描延迟
                command -v gtk-update-icon-cache >/dev/null 2>&1 && \
                    gtk-update-icon-cache -f -t /usr/share/icons/hicolor 2>/dev/null &
                # PocketLinux bridge daemons: clipboard sync + power events + OOM guard
                [ -x /pocketlinux-clipboard-daemon ] && /pocketlinux-clipboard-daemon &
                [ -x /pocketlinux-power-monitor ] && /pocketlinux-power-monitor &
                [ -x /pocketlinux-oom-guard ] && /pocketlinux-oom-guard &
                # 轻量服务守护器：每 15s 检查 sshd/dbus，进程意外退出后自动重启
                # 替代 systemd 的 Restart=always service unit
                [ -x /pocketlinux-supervisor ] && /pocketlinux-supervisor &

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

                # I/O 最高优先级（best-effort class 0）：无需 CAP_SYS_NICE，
                # 桌面进程（WM/X11）触摸事件和渲染期间获得优先 I/O 调度
                ionice -c 2 -n 0 -p ${'$'}${'$'} 2>/dev/null || true

                # Start desktop
                # Wrap in tmux for session recovery: if Android OOM-kills PRoot
                # and it restarts, 'tmux new-session -A' re-attaches the existing
                # session instead of starting a fresh one, preserving all open
                # terminal windows and state.
                # 如果检测到性能大核，用 taskset 把 WM 主进程钉到大核；
                # _PERF_CORES 为空时 exec 前无额外参数（POSIX word splitting 自动忽略空串）
                if command -v tmux >/dev/null 2>&1; then
                    exec ${'$'}{_PERF_CORES:+taskset -c "${'$'}_PERF_CORES"} tmux new-session -A -s pocketlinux-de ${desktop.startCommand}
                else
                    exec ${'$'}{_PERF_CORES:+taskset -c "${'$'}_PERF_CORES"} ${desktop.startCommand}
                fi
            """.trimIndent(),
                executable = true
            )
        }

        writer.write(
            File(rootfsDir, "pocketlinux-setup.sh"),
            """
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
                echo "[0/2] 检测镜像源可用性..."
                $mirrorTestAndSwitch
                
                # --- Step 1: Update package lists with retry ---
                echo ""
                echo "[1/2] 更新软件源..."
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
                echo "[2/2] 安装桌面环境..."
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
            fi
            # SSH 服务器初始配置（若已安装）
            if command -v sshd >/dev/null 2>&1; then
                mkdir -p /etc/ssh /var/run/sshd
                printf 'Port 22\nPermitRootLogin yes\nPasswordAuthentication yes\nUsePAM no\nUsePrivilegeSeparation no\nX11Forwarding yes\nPrintMotd no\nSubsystem sftp internal-sftp\n' > /etc/ssh/sshd_config
                ssh-keygen -A 2>/dev/null || true
                echo "root:pocketlinux" | chpasswd 2>/dev/null || true
                echo ""
                echo "SSH 已配置 - 默认密码: pocketlinux（运行 passwd 可更改）"
                echo "连接方式: adb forward tcp:2222 tcp:22  然后 ssh root@localhost -p 2222"
            fi

            # Mark setup as complete
            touch "${'$'}SETUP_MARKER"
            
            echo ""
            echo "========================================"
            echo "桌面环境安装完成！"
            echo "========================================"
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "start-desktop.sh"),
            """
            #!/bin/sh
            # FD 上限：默认 1024 对浏览器、IDE、Node.js 服务器不够用
            ulimit -n 65536 2>/dev/null || ulimit -n 32768 2>/dev/null || true
            # 内存页缓缩片：长时间运行后碰片堆积导致 mmap 慢，启动时主动整理
            echo 1 > /proc/sys/vm/compact_memory 2>/dev/null || true
            
            export DISPLAY=:0
            # 使用标准 XDG 路径；/run 由 ProotRunner 绑定到 Android cacheDir/run
            export XDG_RUNTIME_DIR=/run/user/0
            export PULSE_SERVER=tcp:127.0.0.1:4713
            
            # GPU 加速检测（与 .xinitrc 完全同步）
            if [ -S "/tmp/.virgl_test" ]; then
                export GALLIUM_DRIVER=virpipe
                export MESA_GL_VERSION_OVERRIDE=4.5
                export MESA_GLSL_VERSION_OVERRIDE=450
                export MESA_NO_ERROR=1
                export MESA_DISK_CACHE_SINGLE_FILE=1
                mkdir -p /root/.cache/mesa_gl_shader_cache
                export MESA_SHADER_CACHE_DIR=/root/.cache/mesa_gl_shader_cache
                export MESA_SHADER_CACHE_MAX_SIZE=2G
                export vblank_mode=0
                export mesa_glthread=true
                _LP_THREADS=${'$'}(nproc 2>/dev/null || echo 4)
                export LP_NUM_THREADS=${'$'}_LP_THREADS
                export GALLIUM_NUM_THREADS=${'$'}_LP_THREADS
                unset _LP_THREADS
                export DRAW_USE_LLVM=1
                export GALLIUM_LLVM_PERF=O3
            fi
            # Vulkan ICD 自动探测（lavapipe）
            if [ -z "${'$'}VK_ICD_FILENAMES" ]; then
                for _icd in /usr/share/vulkan/icd.d/lvp_icd.*.json /usr/share/vulkan/icd.d/lvp_icd.json; do
                    [ -f "${'$'}_icd" ] && export VK_ICD_FILENAMES="${'$'}_icd" && break
                done
                unset _icd
            fi
            # Zink：VirGL 不可用但 Vulkan ICD 存在时启用
            if [ ! -S "/tmp/.virgl_test" ] && [ -n "${'$'}VK_ICD_FILENAMES" ]; then
                export MESA_LOADER_DRIVER_OVERRIDE=zink
                export GALLIUM_DRIVER=zink
                _LP_THREADS=${'$'}(nproc 2>/dev/null || echo 4)
                export LP_NUM_THREADS=${'$'}_LP_THREADS
                export GALLIUM_NUM_THREADS=${'$'}_LP_THREADS
                unset _LP_THREADS
                export ZINK_DESCRIPTORS=lazy
                mkdir -p /root/.cache/vulkan/pipeline_cache
                export VK_PIPELINE_CACHE_DIR=/root/.cache/vulkan/pipeline_cache
            fi
            export MESA_VK_WSI_PRESENT_MODE=immediate
            export LIBGL_ALWAYS_INDIRECT=0
            # glibc malloc 调优（与 .xinitrc 保持一致）
            export MALLOC_ARENA_MAX=2
            export MALLOC_TRIM_THRESHOLD_=131072
            export MALLOC_MMAP_THRESHOLD_=131072
            export GLIBC_TUNABLES=glibc.malloc.arena_max=4:glibc.malloc.mmap_threshold=65536:glibc.malloc.trim_threshold=131072
            # VA-API 驱动：VirGL 可用时用 virpipe 硬件加速，否则用 softpipe 软件解码
            # 修复原先无条件 softpipe 设置（.xinitrc 的 virpipe 逻辑在此补齐）
            if [ -S "/tmp/.virgl_test" ]; then
                export LIBVA_DRIVER_NAME=virpipe
                export LIBVA_DRIVERS_PATH=/usr/lib/aarch64-linux-gnu/dri
            else
                export LIBVA_DRIVER_NAME=softpipe
            fi
            export VDPAU_DRIVER=softpipe
            export FFMPEG_FORCE_NOCOLOR=1
            # PulseAudio 客户端延迟提示：应用未显式请求延迟时使用此值（默认 >200ms）
            export PULSE_LATENCY_MSEC=40

            mkdir -p "${'$'}XDG_RUNTIME_DIR"
            chmod 700 "${'$'}XDG_RUNTIME_DIR"

            # 内存/网络/inotify 调优（与 xinitrc 保持一致）
            echo 10     > /proc/sys/vm/swappiness                2>/dev/null || true
            echo 1      > /proc/sys/vm/overcommit_memory         2>/dev/null || true
            echo 40     > /proc/sys/vm/dirty_ratio               2>/dev/null || true
            echo 10     > /proc/sys/vm/dirty_background_ratio    2>/dev/null || true
            echo 524288 > /proc/sys/vm/max_map_count             2>/dev/null || true
            echo 0      > /proc/sys/vm/page-cluster              2>/dev/null || true
            echo 32768  > /proc/sys/vm/min_free_kbytes           2>/dev/null || true
            echo 100    > /proc/sys/vm/dirty_expire_centisecs    2>/dev/null || true
            echo 100    > /proc/sys/vm/dirty_writeback_centisecs 2>/dev/null || true
            echo 16777216 > /proc/sys/net/core/rmem_max          2>/dev/null || true
            echo 16777216 > /proc/sys/net/core/wmem_max          2>/dev/null || true
            echo 50 > /proc/sys/vm/vfs_cache_pressure             2>/dev/null || true
            sysctl -w kernel.sched_migration_cost_ns=5000000      2>/dev/null || true
            sysctl -w kernel.sched_autogroup_enabled=1            2>/dev/null || true
            echo 2097152 > /proc/sys/net/core/wmem_default        2>/dev/null || true
            echo 2097152 > /proc/sys/net/core/rmem_default        2>/dev/null || true
            sysctl -w net.ipv4.tcp_congestion_control=bbr 2>/dev/null || true
            sysctl -w net.core.default_qdisc=fq          2>/dev/null || true
            sysctl -w net.ipv4.tcp_fastopen=3            2>/dev/null || true
            echo 524288 > /proc/sys/fs/inotify/max_user_watches   2>/dev/null || true
            echo 524288 > /proc/sys/fs/inotify/max_queued_events  2>/dev/null || true
            echo 1024   > /proc/sys/fs/inotify/max_user_instances 2>/dev/null || true

            # D-Bus 系统总线：polkit、NetworkManager、UDisks2、KDE 电源管理依赖系统总线
            # /run/dbus 由 Android cacheDir/run 提供（已通过 --bind 挂载）
            if command -v dbus-daemon >/dev/null 2>&1 && [ ! -S /run/dbus/system_bus_socket ]; then
                mkdir -p /run/dbus
                dbus-daemon --system --fork 2>/dev/null || true
            fi

            # DBus session 届底——如果 DBUS_SESSION_BUS_ADDRESS 尚未设置，
            # 就启动一个私有 session daemon。很多 GTK/Qt 应用强依赖 DBus
            # (剪贴板、系统托盘、定时任务等)。
            if [ -z "${'$'}DBUS_SESSION_BUS_ADDRESS" ] && command -v dbus-daemon >/dev/null 2>&1; then
                eval "${'$'}(dbus-daemon --session --fork --print-address 2>/dev/null | sed 's/^/DBUS_SESSION_BUS_ADDRESS=/' | head -1)" 2>/dev/null || true
                export DBUS_SESSION_BUS_ADDRESS
            fi

            # AT-SPI2 辅助功能总线 ——后台启动，避免 GTK 应用在无
            # AT-SPI 时大量输出警告或延迟初始化。
            if command -v at-spi-bus-launcher >/dev/null 2>&1; then
                at-spi-bus-launcher --launch-immediately &
            fi
            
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
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "pocketlinux-info.sh"),
            """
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
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "pocketlinux-gpu-test.sh"),
            """
            #!/bin/sh
            echo "========================================"
            echo "PocketLinux GPU 加速诊断"
            echo "========================================"
            echo ""
            
            # 1. 环境变量检测
            echo "[1/4] 环境变量"
            echo "  DISPLAY=${'$'}{DISPLAY:-未设置}"
            echo "  GALLIUM_DRIVER=${'$'}{GALLIUM_DRIVER:-未设置}"
            echo "  VIRGL_SOCKET_PATH=${'$'}{VIRGL_SOCKET_PATH:-未设置}"
            echo "  MESA_GL_VERSION_OVERRIDE=${'$'}{MESA_GL_VERSION_OVERRIDE:-未设置}"
            echo ""
            
            # 2. VirGL socket 检测
            echo "[2/4] VirGL Socket"
            if [ -S "/tmp/.virgl_test" ]; then
                echo "  ✓ VirGL socket 存在: /tmp/.virgl_test"
            else
                echo "  ✗ VirGL socket 不存在"
                echo "  → GPU 加速未启用或 virgl_test_server 未运行"
            fi
            echo ""
            
            # 3. glxinfo 检测
            echo "[3/4] OpenGL 信息"
            if command -v glxinfo >/dev/null 2>&1; then
                RENDERER=${'$'}(glxinfo 2>/dev/null | grep "OpenGL renderer" | head -1)
                VENDOR=${'$'}(glxinfo 2>/dev/null | grep "OpenGL vendor" | head -1)
                VERSION=${'$'}(glxinfo 2>/dev/null | grep "OpenGL version" | head -1)
                GLSL=${'$'}(glxinfo 2>/dev/null | grep "OpenGL shading" | head -1)
                
                if [ -n "${'$'}RENDERER" ]; then
                    echo "  ${'$'}VENDOR"
                    echo "  ${'$'}RENDERER"
                    echo "  ${'$'}VERSION"
                    echo "  ${'$'}GLSL"
                    
                    if echo "${'$'}RENDERER" | grep -qi "virgl\|virpipe"; then
                        echo ""
                        echo "  ✓ VirGL GPU 加速已生效!"
                    else
                        echo ""
                        echo "  ✗ 未检测到 VirGL 渲染器"
                        echo "  → 当前使用软件渲染"
                    fi
                else
                    echo "  ✗ glxinfo 无法获取 OpenGL 信息"
                    echo "  → 请确保 DISPLAY 环境变量已设置"
                fi
            else
                echo "  ✗ glxinfo 未安装"
                echo "  → 请安装 mesa-utils 包"
            fi
            echo ""
            
            # 4. glxgears 基准测试
            echo "[4/4] 性能基准 (glxgears 5秒)"
            if command -v glxgears >/dev/null 2>&1; then
                if [ -n "${'$'}DISPLAY" ]; then
                    timeout 6 glxgears -info 2>&1 | tail -5
                else
                    echo "  ✗ DISPLAY 未设置，跳过测试"
                fi
            else
                echo "  ✗ glxgears 未安装"
            fi
            
            echo ""
            echo "========================================"
            echo "诊断完成"
            echo "========================================"
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "pocketlinux-clipboard-daemon"),
            """
            #!/bin/sh
            ANDROID_IN=/tmp/clipboard-android-in
            X11_OUT=/tmp/clipboard-x11-out
            LAST_X11=""
            if command -v xclip >/dev/null 2>&1; then
                CLIP_READ="xclip -selection clipboard -o"
                CLIP_WRITE="xclip -selection clipboard"
            elif command -v xsel >/dev/null 2>&1; then
                CLIP_READ="xsel --clipboard --output"
                CLIP_WRITE="xsel --clipboard --input"
            else
                exit 0
            fi
            while true; do
                if [ -f "${'$'}ANDROID_IN" ]; then
                    CONTENT=${'$'}(cat "${'$'}ANDROID_IN")
                    rm -f "${'$'}ANDROID_IN"
                    if [ -n "${'$'}CONTENT" ]; then
                        case "${'$'}CONTENT" in
                            IMAGE_PNG:*)
                                # 图片剪贴板：base64 解码后以 image/png 类型写入 X11 剪贴板
                                command -v xclip >/dev/null 2>&1 && command -v base64 >/dev/null 2>&1 && \
                                    printf '%s' "${'$'}{CONTENT#IMAGE_PNG:}" | base64 -d | xclip -selection clipboard -t image/png 2>/dev/null || true
                                ;;
                            *)
                                printf '%s' "${'$'}CONTENT" | eval ${'$'}CLIP_WRITE 2>/dev/null || true
                                ;;
                        esac
                    fi
                fi
                CURRENT=${'$'}(eval ${'$'}CLIP_READ 2>/dev/null || echo "")
                if [ -n "${'$'}CURRENT" ] && [ "${'$'}CURRENT" != "${'$'}LAST_X11" ]; then
                    LAST_X11="${'$'}CURRENT"
                    printf '%s' "${'$'}CURRENT" > "${'$'}{X11_OUT}.tmp" 2>/dev/null && mv "${'$'}{X11_OUT}.tmp" "${'$'}X11_OUT" 2>/dev/null || true
                fi
                sleep 0.5
            done
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "pocketlinux-power-monitor"),
            """
            #!/bin/sh
            EVENT_FILE=/tmp/pocketlinux-power-event
            while true; do
                if [ -f "${'$'}EVENT_FILE" ]; then
                    EVENT=${'$'}(cat "${'$'}EVENT_FILE")
                    rm -f "${'$'}EVENT_FILE"
                    case "${'$'}EVENT" in
                        screen_off) xset dpms force off 2>/dev/null || true ;;
                        screen_on)  xset dpms force on 2>/dev/null || true; xset s reset 2>/dev/null || true ;;
                        battery_low:*) LEVEL="${'$'}{EVENT#battery_low:}"; command -v notify-send >/dev/null && notify-send -u critical -t 10000 "电池电量低" "当前电量：${'$'}{LEVEL}%，请及时充电" 2>/dev/null || true ;;
                        battery_okay) command -v notify-send >/dev/null && notify-send -t 5000 "已接入充电" "" 2>/dev/null || true ;;
                        battery_level:*)
                            # Android 实时电量百分比更新
                            _LVL="${'$'}{EVENT#battery_level:}"
                            _ST=${'$'}(grep '^Status:' /tmp/pocketlinux-battery 2>/dev/null | awk '{print ${'$'}2}' || echo Discharging)
                            printf 'Battery: %s%% (%s)\nStatus:  %s\nLevel:   %s\n' \
                                "${'$'}_LVL" "${'$'}_ST" "${'$'}_ST" "${'$'}_LVL" > /tmp/pocketlinux-battery 2>/dev/null || true
                            unset _LVL _ST ;;
                        thermal_hot)
                            # 热降频：降低非关键后台进程的 CPU 优先级，为 WM/X11 验回更多时间片
                            _PROTECTED="Xvfb Xorg xfce4 openbox kwin mate lxqt pocketlinux oom-guard supervisor clipboard power-monitor dbus fcitx"
                            ps -eo pid,comm 2>/dev/null | while read -r _pid _cmd; do
                                _skip=0
                                for _p in ${'$'}_PROTECTED; do
                                    case "${'$'}_cmd" in *"${'$'}_p"*) _skip=1; break ;; esac
                                done
                                [ "${'$'}_skip" -eq 0 ] && renice 10 -p "${'$'}_pid" 2>/dev/null || true
                            done
                            unset _pid _cmd _skip _p _PROTECTED
                            command -v notify-send >/dev/null && notify-send -u normal -t 8000 "设备过热" "已降低渲染帧率，建议减少高负载任务" 2>/dev/null || true ;;
                        thermal_critical)
                            # 严重过热：所有非关键进程降到最低优先级
                            _PROTECTED="Xvfb Xorg xfce4 openbox kwin mate lxqt pocketlinux oom-guard supervisor clipboard power-monitor dbus fcitx"
                            ps -eo pid,comm 2>/dev/null | while read -r _pid _cmd; do
                                _skip=0
                                for _p in ${'$'}_PROTECTED; do
                                    case "${'$'}_cmd" in *"${'$'}_p"*) _skip=1; break ;; esac
                                done
                                [ "${'$'}_skip" -eq 0 ] && renice 19 -p "${'$'}_pid" 2>/dev/null || true
                            done
                            unset _pid _cmd _skip _p _PROTECTED
                            # SIGSTOP 编译/链接进程：TASK_STOPPED 完全不消耗 CPU，
                            # 比 renice 19 更强地降低 SoC 热量，温度恢复后再 SIGCONT 恢复运行
                            _COMPILE_PROCS="make gmake gcc g++ clang clang++ cc1 cc1plus ld lld cmake ninja cargo rustc javac kotlinc"
                            _THERMAL_FROZEN=/tmp/.thermal-frozen-pids
                            : > "${'$'}_THERMAL_FROZEN"
                            ps -eo pid,comm 2>/dev/null | while read -r _pid _cmd; do
                                _m=0
                                for _cp in ${'$'}_COMPILE_PROCS; do
                                    case "${'$'}_cmd" in
                                        "${'$'}_cp"|"${'$'}{_cp}-"*|"${'$'}{_cp}."*) _m=1; break ;;
                                    esac
                                done
                                [ "${'$'}_m" -eq 1 ] && kill -STOP "${'$'}_pid" 2>/dev/null && echo "${'$'}_pid" >> "${'$'}_THERMAL_FROZEN" || true
                            done
                            unset _pid _cmd _m _cp _COMPILE_PROCS _THERMAL_FROZEN
                            command -v notify-send >/dev/null && notify-send -u critical -t 0 "设备严重过热" "已暂停编译进程，请将设备放凉处或关闭高负载应用" 2>/dev/null || true ;;
                        thermal_normal)
                            # 温度恢复：把之前降 nice 的进程恢复到 0
                            ps -eo pid,ni 2>/dev/null | while read -r _pid _ni; do
                                [ "${'$'}_ni" -gt 0 ] && renice 0 -p "${'$'}_pid" 2>/dev/null || true
                            done
                            unset _pid _ni
                            # 恢复被 thermal_critical 冻结的编译进程
                            if [ -f /tmp/.thermal-frozen-pids ]; then
                                sort -u /tmp/.thermal-frozen-pids 2>/dev/null | while read -r _pid; do
                                    kill -0 "${'$'}_pid" 2>/dev/null && kill -CONT "${'$'}_pid" 2>/dev/null || true
                                done
                                rm -f /tmp/.thermal-frozen-pids
                            fi
                            unset _pid ;;
                        memory_low)
                            # 内存不足时主动清理 pagecache（通常可释放 100–500MB）
                            sync 2>/dev/null || true
                            echo 1 > /proc/sys/vm/drop_caches 2>/dev/null || true
                            command -v notify-send >/dev/null && notify-send -u normal -t 5000 "内存不足" "已清理系统缓存，建议关闭不常用应用" 2>/dev/null || true ;;
                        memory_critical) /pocketlinux-oom-guard --once 2>/dev/null; command -v notify-send >/dev/null && notify-send -u critical -t 0 "内存严重不足" "OOM guard 已回收缓存，请关闭高内存应用" 2>/dev/null || true ;;
                        screen:*)
                            # 屏幕旋转/外接显示器 — xrandr 自适应分辨率和 DPI
                            _D="${'$'}{EVENT#screen:}"
                            _R="${'$'}{_D%%:*}"
                            _S="${'$'}{_D#*:}"
                            _W="${'$'}{_S%%x*}"
                            _H="${'$'}{_S#*x}"
                            if command -v xrandr >/dev/null 2>&1; then
                                # 根据屏幕长边计算 DPI：外接屏用默认 96，手机屏用 POCKETLINUX_DISPLAY_DPI 环境变量
                                _DPI="${'$'}{POCKETLINUX_DISPLAY_DPI:-96}"
                                xrandr --fb "${'$'}{_W}x${'$'}{_H}" 2>/dev/null || true
                                _O=${'$'}(xrandr 2>/dev/null | awk '/ connected/{print ${'$'}1; exit}')
                                [ -n "${'$'}_O" ] && xrandr --output "${'$'}_O" --rotate "${'$'}{_R}" --dpi "${'$'}_DPI" 2>/dev/null || true
                                command -v xrdb >/dev/null 2>&1 && echo "Xft.dpi: ${'$'}_DPI" | xrdb -merge 2>/dev/null || true
                            fi
                            unset _D _R _S _W _H _DPI _O ;;
                        volume_up)   pactl set-sink-volume @DEFAULT_SINK@ +5% 2>/dev/null || true ;;
                        volume_down) pactl set-sink-volume @DEFAULT_SINK@ -5% 2>/dev/null || true ;;
                        volume_mute) pactl set-sink-mute @DEFAULT_SINK@ toggle 2>/dev/null || true ;;
                    esac
                fi
                sleep 1
            done
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "pocketlinux-oom-guard"),
            """
            #!/bin/sh
            MEMINFO=/proc/meminfo
            THRESHOLD_MB=150
            CRITICAL_MB=80
            RECOVER_MB=200
            LOCKFILE=/tmp/.oom-guard-active
            FROZEN_PIDS_FILE=/tmp/.oom-guard-frozen
            FROZEN_PIDS_LOCK=/tmp/.oom-guard-frozen.lock
            PROTECTED="Xvfb Xorg xfce4 openbox kwin mate-session lxqt pocketlinux oom-guard supervisor clipboard power-monitor"

            get_avail_mb() {
                awk '/^MemAvailable:/{print int(${'$'}2/1024)}' "${'$'}MEMINFO" 2>/dev/null || echo 9999
            }

            do_reclaim() {
                sync 2>/dev/null
                echo 3 > /proc/sys/vm/drop_caches 2>/dev/null || \
                    echo 1 > /proc/sys/vm/drop_caches 2>/dev/null || true
            }

            # 解冻所有已冻结进程（SIGCONT）
            do_thaw_all() {
                [ -f "${'$'}FROZEN_PIDS_FILE" ] || return
                # sort -u 去重，避免重复 SIGCONT 同一 PID
                sort -u "${'$'}FROZEN_PIDS_FILE" 2>/dev/null | while read -r _pid; do
                    kill -0 "${'$'}_pid" 2>/dev/null && kill -CONT "${'$'}_pid" 2>/dev/null || true
                done
                rm -f "${'$'}FROZEN_PIDS_FILE" "${'$'}FROZEN_PIDS_LOCK"
            }

            # 冻结（SIGSTOP）RSS 最高的非关键进程（最多 2 个），去重后记录 PID
            do_freeze_top() {
                _already=""
                [ -f "${'$'}FROZEN_PIDS_FILE" ] && _already=${'$'}(cat "${'$'}FROZEN_PIDS_FILE" 2>/dev/null)
                _count=0
                ps -eo pid,rss,comm 2>/dev/null | sort -k2 -rn | tail -n +2 | \
                while read -r _pid _rss _cmd; do
                    [ "${'$'}_count" -ge 2 ] && break
                    case " ${'$'}_already " in *" ${'$'}_pid "*) continue ;; esac
                    _skip=0
                    for _p in ${'$'}PROTECTED; do
                        case "${'$'}_cmd" in *"${'$'}_p"*) _skip=1; break ;; esac
                    done
                    if [ "${'$'}_skip" -eq 0 ] && kill -STOP "${'$'}_pid" 2>/dev/null; then
                        echo "${'$'}_pid" >> "${'$'}FROZEN_PIDS_FILE"
                        _count=${'$'}((_count+1))
                    fi
                done
                unset _pid _rss _cmd _skip _p _count _already
            }

            # 终止（SIGTERM）RSS 最高的非关键进程（最多 1 个）—— 先解冻以确保信号可达
            do_kill_top() {
                do_thaw_all
                ps -eo pid,rss,comm 2>/dev/null | sort -k2 -rn | tail -n +2 | \
                while read -r _pid _rss _cmd; do
                    _skip=0
                    for _p in ${'$'}PROTECTED; do
                        case "${'$'}_cmd" in *"${'$'}_p"*) _skip=1; break ;; esac
                    done
                    [ "${'$'}_skip" -eq 0 ] && kill -15 "${'$'}_pid" 2>/dev/null && break
                done
                unset _pid _rss _cmd _skip _p
            }

            run_check() {
                [ -f "${'$'}LOCKFILE" ] && return
                touch "${'$'}LOCKFILE" 2>/dev/null || return
                _avail=${'$'}(get_avail_mb)
                if [ "${'$'}_avail" -lt "${'$'}CRITICAL_MB" ]; then
                    do_reclaim
                    do_kill_top
                elif [ "${'$'}_avail" -lt "${'$'}THRESHOLD_MB" ]; then
                    do_reclaim
                    do_freeze_top
                elif [ "${'$'}_avail" -ge "${'$'}RECOVER_MB" ] && [ -f "${'$'}FROZEN_PIDS_FILE" ]; then
                    # 内存宽松，解冻之前暂停的进程
                    do_thaw_all
                fi
                rm -f "${'$'}LOCKFILE"
                unset _avail
            }

            case "${'$'}{1:-}" in
                --once)
                    run_check
                    exit 0 ;;
                *)
                    # 守护退出时自动解冻，避免遗留 SIGSTOP 进程
                    trap 'do_thaw_all; exit 0' TERM INT
                    while true; do
                        run_check
                        sleep 10
                    done ;;
            esac
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/oom-guard/run"),
            """
            #!/bin/sh
            [ -x /pocketlinux-oom-guard ] || exit 0
            exec /pocketlinux-oom-guard 2>/dev/null
            """.trimIndent(),
            executable = true
        )
        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/oom-guard/check"),
            """
            #!/bin/sh
            pgrep -f pocketlinux-oom-guard >/dev/null 2>&1
            """.trimIndent(),
            executable = true
        )

        if (!File(rootfsDir, "etc/resolv.conf").let { it.exists() && it.length() > 10 }) {
            writer.write(
                File(rootfsDir, "etc/resolv.conf"),
                """
                nameserver 8.8.8.8
                nameserver 1.1.1.1
                nameserver 2001:4860:4860::8888
                options timeout:2 attempts:3 rotate
                """.trimIndent()
            )
        }

        if (!File(rootfsDir, "etc/hosts").let { it.exists() && it.length() > 10 }) {
            writer.write(
                File(rootfsDir, "etc/hosts"),
                """
                127.0.0.1   localhost
                127.0.1.1   pocketlinux
                ::1         localhost ip6-localhost ip6-loopback
                ff02::1     ip6-allnodes
                ff02::2     ip6-allrouters
                """.trimIndent()
            )
        }

        writer.write(
            File(rootfsDir, "etc/security/limits.conf"),
            """
            # PocketLinux: generous limits for servers and developer tools
            root soft nofile 65535
            root hard nofile 65535
            root soft nproc  65535
            root hard nproc  65535
            *    soft nofile 65535
            *    hard nofile 65535
            *    soft nproc  65535
            *    hard nproc  65535
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/ssh/sshd_config"),
            """
            Port 22
            PermitRootLogin yes
            PasswordAuthentication yes
            UsePAM no
            UsePrivilegeSeparation no
            X11Forwarding yes
            PrintMotd no
            Subsystem sftp internal-sftp
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "pocketlinux-supervisor"),
            """
            #!/bin/sh
            SVDIR=/etc/pocketlinux/services
            INTERVAL=15
            mkdir -p "${'$'}SVDIR"
            while true; do
                for _run in "${'$'}SVDIR"/*/run; do
                    [ -x "${'$'}_run" ] || continue
                    _svcname=${'$'}(basename "${'$'}(dirname "${'$'}_run")")
                    _check="${'$'}(dirname "${'$'}_run")/check"
                    if [ -x "${'$'}_check" ]; then
                        "${'$'}_check" 2>/dev/null && continue
                    else
                        pgrep -x "${'$'}_svcname" >/dev/null 2>&1 && continue
                    fi
                    "${'$'}_run" 2>/dev/null &
                done
                unset _run _svcname _check
                sleep "${'$'}INTERVAL"
            done
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/sshd/run"),
            """
            #!/bin/sh
            command -v sshd >/dev/null 2>&1 || exit 0
            mkdir -p /var/run/sshd /etc/ssh
            exec sshd -D 2>/dev/null
            """.trimIndent(),
            executable = true
        )
        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/sshd/check"),
            """
            #!/bin/sh
            pgrep -x sshd >/dev/null 2>&1
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/dbus/run"),
            """
            #!/bin/sh
            command -v dbus-daemon >/dev/null 2>&1 || exit 0
            [ -S /run/dbus/system_bus_socket ] && exit 0
            mkdir -p /run/dbus
            exec dbus-daemon --system --nofork 2>/dev/null
            """.trimIndent(),
            executable = true
        )
        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/dbus/check"),
            """
            #!/bin/sh
            [ -S /run/dbus/system_bus_socket ]
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/cron/run"),
            """
            #!/bin/sh
            if command -v cron >/dev/null 2>&1; then exec cron -f 2>/dev/null
            elif command -v crond >/dev/null 2>&1; then exec crond -n 2>/dev/null
            fi
            exit 0
            """.trimIndent(),
            executable = true
        )
        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/cron/check"),
            """
            #!/bin/sh
            pgrep -x cron >/dev/null 2>&1 || pgrep -x crond >/dev/null 2>&1
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/clipboard/run"),
            """
            #!/bin/sh
            [ -x /pocketlinux-clipboard-daemon ] || exit 0
            exec /pocketlinux-clipboard-daemon 2>/dev/null
            """.trimIndent(),
            executable = true
        )
        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/clipboard/check"),
            """
            #!/bin/sh
            pgrep -f pocketlinux-clipboard-daemon >/dev/null 2>&1
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/power-monitor/run"),
            """
            #!/bin/sh
            [ -x /pocketlinux-power-monitor ] || exit 0
            exec /pocketlinux-power-monitor 2>/dev/null
            """.trimIndent(),
            executable = true
        )
        writer.write(
            File(rootfsDir, "etc/pocketlinux/services/power-monitor/check"),
            """
            #!/bin/sh
            pgrep -f pocketlinux-power-monitor >/dev/null 2>&1
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "etc/containers/containers.conf"),
            """
            [containers]
            default_capabilities = [
              "CHOWN", "DAC_OVERRIDE", "FOWNER", "FSETID",
              "KILL", "NET_BIND_SERVICE", "SETFCAP", "SETGID",
              "SETPCAP", "SETUID", "SYS_CHROOT"
            ]

            [engine]
            cgroup_manager = "none"
            events_logger = "none"
            runtime = "crun"

            [network]
            network_backend = "netavark"
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/containers/storage.conf"),
            """
            [storage]
            driver = "vfs"
            graphroot = "/var/lib/containers/storage"
            runroot = "/run/containers/storage"
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/subuid"),
            "root:100000:65536"
        )
        writer.write(
            File(rootfsDir, "etc/subgid"),
            "root:100000:65536"
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/systemctl"),
            """
            #!/bin/sh
            SVDIR=/etc/pocketlinux/services
            CMD="${'$'}{1:-help}"
            SVC="${'$'}{2%.service}"
            case "${'$'}CMD" in
                start)
                    if [ -x "${'$'}SVDIR/${'$'}SVC/run" ]; then
                        "${'$'}SVDIR/${'$'}SVC/run" &
                        echo "Started ${'$'}SVC"
                    else
                        command -v "${'$'}SVC" >/dev/null 2>&1 && "${'$'}SVC" & || true
                    fi
                    exit 0 ;;
                stop|kill)
                    pkill -f "${'$'}SVC" 2>/dev/null || true
                    exit 0 ;;
                restart|try-restart|condrestart|reload|force-reload)
                    pkill -f "${'$'}SVC" 2>/dev/null || true
                    sleep 0.3
                    [ -x "${'$'}SVDIR/${'$'}SVC/run" ] && "${'$'}SVDIR/${'$'}SVC/run" & || true
                    exit 0 ;;
                status)
                    if [ -x "${'$'}SVDIR/${'$'}SVC/check" ]; then
                        if "${'$'}SVDIR/${'$'}SVC/check" 2>/dev/null; then
                            echo "● ${'$'}SVC.service - Active: active (running)"; exit 0
                        else
                            echo "● ${'$'}SVC.service - Active: inactive (dead)"; exit 3
                        fi
                    fi
                    pgrep -x "${'$'}SVC" >/dev/null 2>&1 && echo "● ${'$'}SVC active" && exit 0
                    echo "● ${'$'}SVC inactive"; exit 3 ;;
                is-active)
                    if [ -x "${'$'}SVDIR/${'$'}SVC/check" ]; then
                        "${'$'}SVDIR/${'$'}SVC/check" 2>/dev/null && echo active && exit 0 || echo inactive && exit 3
                    fi
                    pgrep -x "${'$'}SVC" >/dev/null 2>&1 && echo active && exit 0
                    echo inactive; exit 3 ;;
                is-enabled)
                    [ -x "${'$'}SVDIR/${'$'}SVC/run" ] && echo enabled && exit 0
                    echo disabled; exit 1 ;;
                enable)
                    # 如果尚未有服务定义，创建一个最小化的 run 脚本
                    [ -d "${'$'}SVDIR/${'$'}SVC" ] && exit 0
                    mkdir -p "${'$'}SVDIR/${'$'}SVC"
                    printf '#!/bin/sh\nexec %s 2>/dev/null\n' "${'$'}SVC" > "${'$'}SVDIR/${'$'}SVC/run"
                    chmod +x "${'$'}SVDIR/${'$'}SVC/run"
                    exit 0 ;;
                disable|mask|unmask|preset|reenable|link|\
                daemon-reload|daemon-reexec|reset-failed)
                    exit 0 ;;
                list-units|list-unit-files|show|cat|\
                get-default|set-default|isolate)
                    echo "# PocketLinux supervisor (systemd not available)"
                    ls "${'$'}SVDIR" 2>/dev/null | while read -r s; do
                        [ -x "${'$'}SVDIR/${'$'}s/check" ] && "${'$'}SVDIR/${'$'}s/check" 2>/dev/null \
                            && echo "${'$'}s.service   loaded active running" \
                            || echo "${'$'}s.service   loaded inactive dead"
                    done
                    exit 0 ;;
                --version|-V)
                    echo "PocketLinux systemctl shim (supervisor)"
                    exit 0 ;;
                *)
                    echo "systemctl: PocketLinux shim; unsupported: ${'$'}CMD" >&2
                    exit 1 ;;
            esac
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/journalctl"),
            """
            #!/bin/sh
            echo "# PocketLinux: systemd journal 不可用，日志在 /var/log/ 下"
            echo "# 尝试读取 /var/log/syslog："
            if [ -f /var/log/syslog ]; then
                tail -50 /var/log/syslog 2>/dev/null
            elif [ -f /var/log/messages ]; then
                tail -50 /var/log/messages 2>/dev/null
            fi
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/service"),
            """
            #!/bin/sh
            # PocketLinux: Debian SysV `service` shim — 转发到 systemctl
            _svc="${'$'}{1:-}"
            _cmd="${'$'}{2:-status}"
            [ -z "${'$'}_svc" ] && { echo "Usage: service <name> <command>"; exit 1; }
            exec /usr/local/bin/systemctl "${'$'}_cmd" "${'$'}_svc"
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/rc-service"),
            """
            #!/bin/sh
            # PocketLinux: Alpine OpenRC `rc-service` shim — 转发到 systemctl
            _svc="${'$'}{1:-}"
            _cmd="${'$'}{2:-status}"
            [ -z "${'$'}_svc" ] && { echo "Usage: rc-service <name> <command>"; exit 1; }
            exec /usr/local/bin/systemctl "${'$'}_cmd" "${'$'}_svc"
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/pocket-tunnel.sh"),
            """
            #!/bin/sh
            echo "========================================"
            echo "  PocketLinux 公网访问向导"
            echo "========================================"
            echo ""
            echo "方式 1 — SSH 反向隧道（零安装，需要一台有公网 IP 的服务器）:"
            echo "  在 PocketLinux 内执行:"
            echo "    ssh -N -R 8080:localhost:80 user@your-server.com"
            echo "  然后访问: http://your-server.com:8080"
            echo "  持久化（断线自动重连）:"
            echo "    autossh -M 0 -N -R 8080:localhost:80 user@your-server.com"
            echo ""
            echo "方式 2 — Cloudflare Tunnel（免费，无需服务器，需要安装 cloudflared）:"
            echo "  安装: curl -fsSL https://pkg.cloudflare.com/cloudflare-main.gpg | gpg --dearmor -o /usr/share/keyrings/cloudflare-main.gpg"
            echo "  快速隧道（无需注册）:"
            echo "    cloudflared tunnel --url http://localhost:80"
            echo "  永久隧道（需要 Cloudflare 账号）:"
            echo "    cloudflared tunnel login && cloudflared tunnel create my-tunnel"
            echo "    cloudflared tunnel run my-tunnel"
            echo ""
            echo "方式 3 — Tailscale VPN（局域网级别互通，适合多设备协作）:"
            echo "  安装: curl -fsSL https://tailscale.com/install.sh | sh"
            echo "  启动: tailscale up"
            echo "  查看 Tailscale IP: tailscale ip -4"
            echo "  其他设备通过 Tailscale IP 直接访问无需公网"
            echo ""
            echo "提示: socat 可用于简单端口映射，例如:"
            echo "  socat TCP-LISTEN:8888,fork TCP:localhost:80 &"
            echo "========================================"
            """.trimIndent(),
            executable = true
        )

        if (packageManager == PackageManager.APT) {
            writer.write(
                File(rootfsDir, "etc/apt/apt.conf.d/99pocketlinux"),
                """
                // PocketLinux APT 优化：小包大安装、并行下载、容错重试
                Acquire::Languages "none";
                Acquire::GzipIndexes "true";
                APT::Install-Recommends "false";
                APT::Install-Suggests "false";
                Acquire::http::Timeout "30";
                Acquire::Retries "3";
                Acquire::http::Pipeline-Depth "10";
                """.trimIndent()
            )
        }

        writer.write(
            File(rootfsDir, "etc/mpv/mpv.conf"),
            """
            # PocketLinux: 软解码最优配置（无 VA-API/VDPAU 硬件加速）
            vo=gpu
            gpu-api=opengl
            hwdec=no
            vd-lavc-threads=0
            vd-lavc-fast=yes
            video-sync=display-resample
            cache=yes
            cache-secs=30
            """.trimIndent()
        )

        writer.write(
            File(rootfsDir, "etc/profile.d/pocketlinux-limits.sh"),
            """
            #!/bin/sh
            # PocketLinux: ensure generous file descriptor and process limits
            ulimit -n 65535 2>/dev/null || ulimit -n 8192 2>/dev/null || true
            ulimit -u 65535 2>/dev/null || true
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/pocket-ssh-info"),
            """
            #!/bin/sh
            echo "========================================"
            echo "  PocketLinux SSH 连接指南"
            echo "========================================"
            echo ""
            echo "方式 1 — USB ADB 端口转发（最稳定）:"
            echo "  主机执行: adb forward tcp:2222 tcp:22"
            echo "  SSH 连接: ssh root@127.0.0.1 -p 2222"
            echo "  SFTP 传输: sftp -P 2222 root@127.0.0.1"
            echo ""
            echo "方式 2 — 同一局域网直连:"
            _IP=${'$'}(ip -4 addr show 2>/dev/null | awk '/inet /{print ${'$'}2}' | grep -v '^127\.' | head -1)
            if [ -n "${'$'}_IP" ]; then
                _IP=${'$'}{_IP%%/*}
                echo "  设备 IP:  ${'$'}_IP"
                echo "  SSH 连接: ssh root@${'$'}_IP"
            else
                echo "  IP: 未检测到，请确认网络连接"
            fi
            echo ""
            echo "默认密码: pocketlinux  （首次登录后请执行 passwd 修改）"
            echo ""
            if pgrep -x sshd >/dev/null 2>&1; then
                echo "状态: sshd 正在运行 \u2713"
            else
                echo "状态: sshd 未运行，请检查安装（运行 sshd 启动）"
            fi
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/notify-send"),
            """
            #!/bin/sh
            NOTIF_FILE=/tmp/pocketlinux-notification
            URGENCY=normal
            SUMMARY=""
            BODY=""
            _urgency_next=0
            _skip_next=0
            for _a in "${'$'}@"; do
                if [ "${'$'}_urgency_next" = "1" ]; then
                    URGENCY="${'$'}_a"; _urgency_next=0; continue
                fi
                if [ "${'$'}_skip_next" = "1" ]; then _skip_next=0; continue; fi
                case "${'$'}_a" in
                    -u|--urgency) _urgency_next=1 ;;
                    -t|--expire-time|-i|--icon|-a|--app-name|-h|--hint|-c|--category|--action|--transient-for) _skip_next=1 ;;
                    -n|--transient|--print-id|-p|--replace|-r|--replace-id|-w|--wait) ;;
                    -*) ;;
                    *)
                        if [ -z "${'$'}SUMMARY" ]; then SUMMARY="${'$'}_a"
                        elif [ -z "${'$'}BODY" ]; then BODY="${'$'}_a"
                        fi ;;
                esac
            done
            [ -n "${'$'}SUMMARY" ] && printf '%s\t%s\t%s\n' "${'$'}URGENCY" "${'$'}SUMMARY" "${'$'}BODY" >> "${'$'}NOTIF_FILE" 2>/dev/null || true
            for _bin in /usr/bin/notify-send /bin/notify-send; do
                [ -x "${'$'}_bin" ] && exec "${'$'}_bin" "${'$'}@"
            done
            exit 0
        """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "pocketlinux-launch-app.sh"),
            """
            #!/bin/sh
            # PocketLinux App Mode — launch a single X11 application.
            # Called by LinuxSessionService when appCommand is set.
            # POCKETLINUX_APP_CMD env var carries the command (set by ProotRunner).
            APP_CMD="${'$'}{POCKETLINUX_APP_CMD:-${'$'}{1:-xterm}}"

            export DISPLAY=:0
            export XDG_RUNTIME_DIR=/run/user/0
            export PULSE_SERVER=tcp:127.0.0.1:4713
            export GDK_BACKEND=x11
            export QT_QPA_PLATFORM=xcb

            mkdir -p "${'$'}XDG_RUNTIME_DIR"
            chmod 700 "${'$'}XDG_RUNTIME_DIR"

            # D-Bus session bus
            if [ -z "${'$'}DBUS_SESSION_BUS_ADDRESS" ] && command -v dbus-daemon >/dev/null 2>&1; then
                eval "${'$'}(dbus-daemon --session --fork --print-address 2>/dev/null \
                    | head -1 | sed 's/^/export DBUS_SESSION_BUS_ADDRESS=/')" 2>/dev/null || true
            fi

            # PocketLinux bridge daemons (clipboard + power events)
            [ -x /pocketlinux-clipboard-daemon ] && /pocketlinux-clipboard-daemon &
            [ -x /pocketlinux-power-monitor ]    && /pocketlinux-power-monitor &

            # Minimal WM for window decoration (openbox preferred; fluxbox fallback)
            WM_PID=""
            if command -v openbox >/dev/null 2>&1; then
                openbox --sm-disable &
                WM_PID=${'$'}!
                sleep 0.5
            elif command -v fluxbox >/dev/null 2>&1; then
                fluxbox &
                WM_PID=${'$'}!
                sleep 0.5
            elif command -v twm >/dev/null 2>&1; then
                twm &
                WM_PID=${'$'}!
                sleep 0.3
            fi

            # Launch the target application; forward exit code
            eval "${'$'}APP_CMD"
            EXIT_CODE=${'$'}?

            # Stop the minimal WM when the app exits
            [ -n "${'$'}WM_PID" ] && kill "${'$'}WM_PID" 2>/dev/null || true

            exit ${'$'}EXIT_CODE
            """.trimIndent(),
            executable = true
        )

        for (shimName in listOf("modprobe", "insmod", "rmmod", "depmod")) {
            writer.write(
                File(rootfsDir, "usr/local/sbin/$shimName"),
                """
                #!/bin/sh
                # PocketLinux: kernel modules are not available in PRoot.
                # This shim allows package postinstall scripts to succeed silently.
                exit 0
                """.trimIndent(),
                executable = true
            )
        }
        writer.write(
            File(rootfsDir, "usr/local/sbin/lsmod"),
            """
            #!/bin/sh
            # PocketLinux: no loadable kernel modules in PRoot.
            echo "Module                  Size  Used by"
            exit 0
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/sbin/modinfo"),
            """
            #!/bin/sh
            echo "modinfo: ${'$'}{1:-unknown}: Module not in /proc/modules (PRoot env)"
            exit 1
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/xdg-open"),
            """
            #!/bin/sh
            # PocketLinux xdg-open — opens URLs/files via Android's Intent system.
            # Works for http://, https://, mailto:, file://, and most URI schemes.
            URL="${'$'}{1:-}"
            if [ -z "${'$'}URL" ]; then
                echo "Usage: xdg-open <url-or-file>" >&2
                exit 1
            fi
            # 对本地文件路径转换为 file:// URI
            case "${'$'}URL" in
                /*) URL="file://${'$'}URL" ;;
            esac
            printf '%s' "${'$'}URL" > /tmp/pocketlinux-xdg-open 2>/dev/null && echo "Opening: ${'$'}URL" || exit 1
            """.trimIndent(),
            executable = true
        )

        for (alias in listOf("sensible-browser", "x-www-browser", "xdg-email")) {
            writer.write(
                File(rootfsDir, "usr/local/bin/$alias"),
                """
                #!/bin/sh
                exec /usr/local/bin/xdg-open "${'$'}@"
                """.trimIndent(),
                executable = true
            )
        }

        writer.write(
            File(rootfsDir, "usr/local/bin/battery"),
            """
            #!/bin/sh
            BATT=/tmp/pocketlinux-battery
            if [ -f "${'$'}BATT" ]; then
                cat "${'$'}BATT"
            else
                echo "Battery info not available. Start a desktop session first."
            fi
            """.trimIndent(),
            executable = true
        )

        writer.write(
            File(rootfsDir, "usr/local/bin/pocketlinux-procps"),
            """
            #!/bin/sh
            # Filtered ps: hides Android system processes.
            # Traverses up the process tree to find the proot ancestor, then
            # lists only processes that are children/descendants of proot.
            _ROOT_PID="${'$'}{POCKETLINUX_PROOT_PID:-}"
            if [ -z "${'$'}_ROOT_PID" ]; then
                _P=${'$'}${'$'}
                while [ "${'$'}_P" -gt 1 ]; do
                    _CMD=${'$'}(cat /proc/${'$'}_P/comm 2>/dev/null || true)
                    case "${'$'}_CMD" in
                        proot|loader) _ROOT_PID=${'$'}_P; break ;;
                    esac
                    _P=${'$'}(awk '/^PPid:/{print ${'$'}2}' /proc/${'$'}_P/status 2>/dev/null || echo 1)
                done
                unset _P _CMD
            fi
            if [ -n "${'$'}_ROOT_PID" ]; then
                _PIDS=${'$'}(pgrep -P "${'$'}_ROOT_PID" 2>/dev/null | tr '\n' ',' | sed 's/,$//')
                if [ -n "${'$'}_PIDS" ]; then
                    ps "${'$'}@" -p "${'$'}_PIDS" 2>/dev/null && exit 0
                fi
            fi
            exec ps "${'$'}@"
            """.trimIndent(),
            executable = true
        )

        writer.write(File(rootfsDir, "usr/local/bin/timedatectl"), """
            #!/bin/sh
            case "${'$'}{1:-status}" in
                status)
                    echo "               Local time: ${'$'}(date)"
                    echo "           Universal time: ${'$'}(date -u)"
                    echo "                 RTC time: n/a (Android device)"
                    echo "                Time zone: ${'$'}{TZ:-UTC} (from Android)"
                    echo "System clock synchronized: n/a"
                    exit 0 ;;
                set-timezone|set-time|set-ntp|timesync-status)
                    exit 0 ;;
                *) exit 0 ;;
            esac
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/sbin/locale-gen"), """
            #!/bin/sh
            # PocketLinux locale-gen shim
            echo "Generating locales..."
            for L in "${'$'}@" en_US.UTF-8 C.UTF-8; do
                echo "  ${'$'}L... done"
            done
            echo "Generation complete."
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/sbin/update-rc.d"), """
            #!/bin/sh
            SVCNAME="${'$'}{1:-}"; shift
            CMD="${'$'}{1:-enable}"
            SVDIR=/etc/pocketlinux/services
            case "${'$'}CMD" in
                enable|defaults|start|add)
                    [ -d "${'$'}SVDIR/${'$'}SVCNAME" ] && exit 0
                    mkdir -p "${'$'}SVDIR/${'$'}SVCNAME"
                    printf '#!/bin/sh\nexec %s 2>/dev/null\n' "${'$'}SVCNAME" > "${'$'}SVDIR/${'$'}SVCNAME/run"
                    chmod +x "${'$'}SVDIR/${'$'}SVCNAME/run"
                    exit 0 ;;
                disable|remove|stop) rm -rf "${'$'}SVDIR/${'$'}SVCNAME" 2>/dev/null; exit 0 ;;
                *) exit 0 ;;
            esac
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/sbin/update-alternatives"), """
            #!/bin/sh
            case "${'$'}{1:-}" in
                --install|--remove|--set|--config|--auto|--slave|--verbose) exit 0 ;;
                --query|--display|--list)
                    echo "No alternatives for '${'$'}{2:-}' (PRoot env)"; exit 0 ;;
                *) exit 0 ;;
            esac
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/sbin/dpkg-reconfigure"), """
            #!/bin/sh
            # PocketLinux dpkg-reconfigure shim
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/sbin/update-initramfs"), """
            #!/bin/sh
            echo "update-initramfs: PRoot environment — skipping (no bootloader)"
            exit 0
        """.trimIndent(), executable = true)

        for (shimName in listOf("update-grub", "grub-mkconfig", "grub-install")) {
            writer.write(File(rootfsDir, "usr/local/sbin/$shimName"), """
                #!/bin/sh
                echo "$shimName: not applicable in PRoot environment (no bootloader)"
                exit 0
            """.trimIndent(), executable = true)
        }

        for (shimName in listOf("iptables", "ip6tables", "iptables-restore", "iptables-save",
                               "ip6tables-restore", "ip6tables-save", "iptables-legacy",
                               "iptables-nft", "ebtables", "arptables")) {
            writer.write(File(rootfsDir, "usr/local/sbin/$shimName"), """
                #!/bin/sh
                # PocketLinux $shimName shim — kernel netfilter not available in PRoot
                case "${'$'}{1:-}" in
                    -L|--list|-S|--list-rules)
                        echo "# Warning: iptables legacy tables"
                        echo "Chain INPUT (policy ACCEPT)"
                        echo "Chain FORWARD (policy ACCEPT)"
                        echo "Chain OUTPUT (policy ACCEPT)"
                        exit 0 ;;
                    *) exit 0 ;;
                esac
            """.trimIndent(), executable = true)
        }

        writer.write(File(rootfsDir, "usr/local/sbin/nft"), """
            #!/bin/sh
            case "${'$'}{1:-}" in
                list) printf 'table ip filter {\n  chain input { policy accept; }\n  chain forward { policy accept; }\n  chain output { policy accept; }\n}\n' ;;
                *) ;;
            esac
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/sbin/ufw"), """
            #!/bin/sh
            # PocketLinux ufw shim — firewall unavailable in PRoot
            case "${'$'}{1:-status}" in
                status) echo "Status: inactive (PRoot: no kernel netfilter)" ;;
                enable|disable|reset) echo "ufw: not available in PRoot environment" ;;
                allow|deny|reject|limit|delete|insert|default|logging) exit 0 ;;
                version) echo "ufw 0.36 (PRoot shim)" ;;
                *) exit 0 ;;
            esac
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/bin/systemd-detect-virt"), """
            #!/bin/sh
            echo "proot"
            exit 0
        """.trimIndent(), executable = true)

        for (shimName in listOf("resolvectl", "systemd-resolve")) {
            writer.write(File(rootfsDir, "usr/local/bin/$shimName"), """
                #!/bin/sh
                echo "Global"
                echo "       Protocols: -LLMNR -mDNS DNSSEC=no"
                echo "resolv.conf mode: foreign (managed by PocketLinux/Android)"
                _DNS=${'$'}(grep '^nameserver' /etc/resolv.conf 2>/dev/null | awk '{print ${'$'}2}' | tr '\n' ' ')
                echo "   DNS Servers: ${'$'}{_DNS:-8.8.8.8 1.1.1.1}"
                exit 0
            """.trimIndent(), executable = true)
        }

        writer.write(File(rootfsDir, "usr/local/bin/systemd-tmpfiles"), """
            #!/bin/sh
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/bin/systemd-analyze"), """
            #!/bin/sh
            echo "PocketLinux boot time: n/a (no systemd, proot environment)"
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/bin/networkctl"), """
            #!/bin/sh
            echo "IDX LINK             TYPE     OPERATIONAL SETUP"
            ip -br addr 2>/dev/null | awk '{printf "  1 %-20s %-8s %-11s configured\n", ${'$'}1, "ether", ${'$'}2}' 2>/dev/null\
                || echo "  1 lo                   loopback routable    unmanaged"
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/bin/hostnamectl"), """
            #!/bin/sh
            case "${'$'}{1:-status}" in
                status)
                    echo " Static hostname: pocketlinux"
                    echo " Operating System: ${'$'}(grep PRETTY_NAME /etc/os-release 2>/dev/null | cut -d'=' -f2 | tr -d '"' || echo Linux)"
                    echo "           Kernel: ${'$'}(uname -r)"
                    echo "     Architecture: ${'$'}(uname -m)"
                    exit 0 ;;
                set-hostname) echo "pocketlinux" > /etc/hostname 2>/dev/null; exit 0 ;;
                *) exit 0 ;;
            esac
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/bin/loginctl"), """
            #!/bin/sh
            case "${'$'}{1:-list-sessions}" in
                list-sessions) echo "SESSION UID USER SEAT TTY"; echo "      1   0 root      s0  pts/0" ;;
                *) exit 0 ;;
            esac
            exit 0
        """.trimIndent(), executable = true)

        writer.write(File(rootfsDir, "usr/local/bin/appimage-run"), """
            #!/bin/sh
            APPIMAGE="${'$'}{1:-}"
            if [ -z "${'$'}APPIMAGE" ]; then
                echo "Usage: appimage-run <file.AppImage> [args...]"; exit 1
            fi
            if [ ! -f "${'$'}APPIMAGE" ]; then
                echo "appimage-run: '${'$'}APPIMAGE': not found"; exit 1
            fi
            chmod +x "${'$'}APPIMAGE" 2>/dev/null
            # 如果 /dev/fuse 可用且 libfuse2 已安装，直接运行
            if [ -e /dev/fuse ] && (ldconfig -p 2>/dev/null | grep -q libfuse.so.2); then
                exec "${'$'}APPIMAGE" "${'$'}{@#${'$'}1}"
            fi
            # 回退：提取运行模式（无需 FUSE）
            echo "[AppImage] /dev/fuse not available, running in extract mode..."
            exec "${'$'}APPIMAGE" --appimage-extract-and-run "${'$'}{@#${'$'}1}"
        """.trimIndent(), executable = true)

        writer.write(
            File(rootfsDir, "etc/containers/registries.conf"),
            """
            # PocketLinux Podman registry mirrors
            [[registry]]
            prefix = "docker.io"
            insecure = false
            blocked = false
            location = "docker.io"

              [[registry.mirror]]
              location = "registry.cn-hangzhou.aliyuncs.com"

              [[registry.mirror]]
              location = "docker.mirrors.ustc.edu.cn"

              [[registry.mirror]]
              location = "mirror.gcr.io"

            [[registry]]
            prefix = "ghcr.io"
            location = "ghcr.io"

            [[registry]]
            prefix = "quay.io"
            location = "quay.io"

            unqualified-search-registries = ["docker.io", "quay.io"]
            """.trimIndent()
        )
    }

    private fun configureDesktop(
        distro: Distro,
        rootfsDir: File,
        desktop: DesktopEnvironment,
        writer: RootfsConfigurator
    ) {
        val userHome = File(rootfsDir, "root")

        writer.write(
            File(userHome, ".config/gtk-3.0/bookmarks"),
            """
            file:///root/Android Android 存储
            file:///sdcard/PocketLinux/Shared 共享文件夹
            file:///root/Desktop 桌面
            file:///root/Documents 文档
            file:///root/Downloads 下载
            file:///media/usb USB 存储
            file:///media/sdcard SD 卡
            """.trimIndent()
        )

        if (desktop == DesktopEnvironment.XFCE) {
            writer.write(
                File(userHome, ".config/xfce4/xfconf/xfce-perchannel-xml/xfce4-power-manager.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <channel name="xfce4-power-manager" version="1.0">
                  <property name="xfce4-power-manager" type="empty">
                    <property name="dpms-enabled" type="bool" value="false"/>
                    <property name="blank-on-ac" type="int" value="0"/>
                    <property name="lock-screen-suspend-hibernate" type="bool" value="false"/>
                  </property>
                </channel>
            """.trimIndent()
            )

            writer.write(
                File(userHome, ".config/xfce4/xfconf/xfce-perchannel-xml/xfwm4.xml"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <channel name="xfwm4" version="1.0">
                  <property name="general" type="empty">
                    <property name="use_compositing" type="bool" value="false"/>
                  </property>
                </channel>
                """.trimIndent()
            )
        }

        if (desktop == DesktopEnvironment.KDE) {

            writer.write(
                File(userHome, ".config/kwinrc"),
                """
                [Compositing]
                Enabled=false
                Backend=XRender
                """.trimIndent()
            )

            writer.write(
                File(userHome, ".local/share/user-places.xbel"),
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE xbel PUBLIC "+//IDN python.org//DTD XML Bookmark Exchange Language 1.0//EN//XML"
                    "http://pyxml.sourceforge.net/topics/dtd/xbel-1.0.dtd">
                <xbel xmlns:bookmark="http://www.freedesktop.org/standards/desktop-bookmarks"
                      xmlns:mime="http://www.freedesktop.org/standards/shared-mime-info"
                      xmlns:kdepriv="http://www.kde.org/kdepriv">
                 <bookmark href="file:///root/Android">
                  <title>Android 存储</title>
                  <info><metadata owner="http://freedesktop.org">
                    <bookmark:icon name="folder-downloads"/>
                  </metadata></info>
                 </bookmark>
                 <bookmark href="file:///root/Desktop">
                  <title>桌面</title>
                  <info><metadata owner="http://freedesktop.org">
                    <bookmark:icon name="user-desktop"/>
                  </metadata></info>
                 </bookmark>
                 <bookmark href="file:///root/Documents">
                  <title>文档</title>
                  <info><metadata owner="http://freedesktop.org">
                    <bookmark:icon name="folder-documents"/>
                  </metadata></info>
                 </bookmark>
                 <bookmark href="file:///root/Downloads">
                  <title>下载</title>
                  <info><metadata owner="http://freedesktop.org">
                    <bookmark:icon name="folder-downloads"/>
                  </metadata></info>
                 </bookmark>
                </xbel>
                """.trimIndent()
            )
        }
    }

    private fun configureChineseSupport(distro: Distro, rootfsDir: File, writer: RootfsConfigurator) {
        val userHome = File(rootfsDir, "root")

        writer.write(
            File(userHome, ".config/fcitx5/profile"),
            """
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
        """.trimIndent()
        )

        writer.write(
            File(userHome, ".pam_environment"),
            """
            GTK_IM_MODULE=fcitx
            QT_IM_MODULE=fcitx
            XMODIFIERS=@im=fcitx
            SDL_IM_MODULE=fcitx
            INPUT_METHOD=fcitx
        """.trimIndent()
        )

        writer.write(
            File(userHome, ".config/fcitx5/config"),
            """
            [Hotkey]
            [Hotkey/TriggerKeys]
            0=Control+space
            1=Zenkaku_Hankaku

            [Hotkey/EnumerateGroupForwardKeys]
            0=Super+space
            """.trimIndent()
        )

        writer.write(
            File(userHome, ".config/fcitx5/conf/classicui.conf"),
            """
            [ClassicUI]
            PerScreenDPI=False
            UseInputMethodLangHint=False
            Font=Noto Sans CJK SC 11
            MenuFont=Noto Sans CJK SC 11
            TrayFont=Noto Sans CJK SC 11
            Theme=default
            """.trimIndent()
        )
    }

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

    private suspend fun installSquashfs(
        distro: Distro,
        desktop: DesktopEnvironment,
        configureChineseSupport: Boolean,
        mirrorSource: MirrorSource?,
        systemId: String?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val squashfsManager = SquashfsManager(context)
        if (!squashfsManager.isSquashfuseAvailable()) {
            Log.w(TAG, "squashfuse not available, falling back to tar install")

            return@withContext Result.failure(
                UnsupportedOperationException(
                    "squashfuse binary not found in bootstrap directory. " +
                    "Cannot mount .sqfs image."
                )
            )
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
        val sqfsFile = File(downloadDir, "${distro.id}.sqfs")

        try {

            _installState.value = InstallState.Downloading(0f)
            val mirror = mirrorSource ?: distroRepository.getMirrorSource().first()
            val downloadUrls = MirrorSources.getDownloadUrls(mirror, distro.downloadUrl)

            var downloadResult: Result<File>? = null
            var lastError: String? = null
            for ((index, url) in downloadUrls.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index > 0) {
                    sqfsFile.delete()
                    delay(500)
                }
                val dlJob = launch {
                    downloadManager.downloadState.collect { state ->
                        if (state is DownloadState.Downloading) {
                            _installState.value = InstallState.Downloading(state.progress)
                        }
                    }
                }
                downloadResult = downloadManager.download(
                    url = url,
                    destFile = sqfsFile,
                    expectedSize = distro.downloadSize,
                    expectedSha256 = distro.sha256.ifEmpty { null }
                )
                dlJob.cancelAndJoin()
                if (downloadResult.isSuccess) break
                lastError = downloadResult.exceptionOrNull()?.message ?: "Download failed"
                if (downloadResult.exceptionOrNull() is CancellationException) break
            }
            if (downloadResult?.isFailure == true) {
                val error = lastError ?: "Download failed"
                _installState.value = InstallState.Error(error)
                return@withContext Result.failure(
                    downloadResult.exceptionOrNull() ?: Exception(error)
                )
            }

            _installState.value = InstallState.Extracting(0f)
            installDir.mkdirs()
            val mountResult = squashfsManager.mount(sqfsFile, rootfsDir)
            if (mountResult.isFailure) {
                _installState.value = InstallState.Error("squashfuse mount failed")
                return@withContext mountResult
            }
            _installState.value = InstallState.Extracting(1f)

            _installState.value = InstallState.Configuring("配置系统...")
            val writer = RootfsConfigurator()
            configureRootfs(distro, rootfsDir, writer)
            if (desktop != DesktopEnvironment.CLI) {
                configureDesktop(distro, rootfsDir, desktop, writer)
                createDesktopSetupScripts(distro, rootfsDir, desktop, writer)
            }
            if (configureChineseSupport) {
                configureChineseSupport(distro, rootfsDir, writer)
            }
            writer.flush()

            saveInstallInfo(distro, desktop, installDir)
            _installState.value = InstallState.Completed
            Result.success(Unit)

        } catch (e: CancellationException) {
            _installState.value = InstallState.Cancelled
            Result.failure(e)
        } catch (e: Exception) {
            _installState.value = InstallState.Error(e.message ?: "Unknown error")
            Result.failure(e)
        }
    }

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

            if (isRootfsReady(rootfsDir) && setupMarkerFile.exists()) {
                Log.i(TAG, "Prebuilt rootfs already ready for ${distro.id}")
                _installState.value = InstallState.Completed
                return@withContext Result.success(Unit)
            }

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

            _installState.value = InstallState.Extracting(0f)
            installDir.mkdirs()
            rootfsDir.mkdirs()

            extractTarZst(archiveFile, rootfsDir) { progress ->
                _installState.value = InstallState.Extracting(progress)
            }

            _installState.value = InstallState.Configuring("配置系统...")

            val writer = RootfsConfigurator()
            configureRootfs(distro, rootfsDir, writer)

            if (desktop != DesktopEnvironment.CLI) {
                configureDesktop(distro, rootfsDir, desktop, writer)
                createDesktopSetupScripts(distro, rootfsDir, desktop, writer)
            }

            if (configureChineseSupport) {
                configureChineseSupport(distro, rootfsDir, writer)
            }
            writer.flush()

            setupMarkerFile.parentFile?.mkdirs()
            setupMarkerFile.writeText("prebuilt-${desktop.name.lowercase()}\n")
            Log.i(TAG, "Prebuilt install complete, marker written: ${setupMarkerFile.absolutePath}")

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

sealed class InstallState {
    data object Idle : InstallState()
    data class Downloading(val progress: Float, val hint: String? = null) : InstallState()
    data class Extracting(val progress: Float) : InstallState()
    data class Configuring(val message: String) : InstallState()
    data object Completed : InstallState()
    data class Error(val message: String) : InstallState()
    data object Cancelled : InstallState()
}
