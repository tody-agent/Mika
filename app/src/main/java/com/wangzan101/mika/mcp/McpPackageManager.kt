package com.wangzan101.mika.mcp

import com.wangzan101.mika.core.cap.mcp.McpPackageSpec
import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.workspace.AtomicFiles
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.core.workspace.SandboxPaths
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * stdio 包的安装与缓存:安装到工作区受控缓存,返回安装后可执行文件所在目录的 argv 前缀,
 * 不执行 MCP 服务本身。调用方把前缀与预设声明的 argv 拼成最终命令。
 *
 * 安全:未确认或未缓存时不下载;安装只在 [confirmed] 时进行;成功后原子写入成功标记,中断/失败不留标记、
 * 可重试;秘密只经 Task 5 的环境变量进进程,绝不进入这里生成的 argv。
 */
interface McpPackageProvisioner {
    /**
     * 确保 [spec] 已装进共享包缓存的 [workspace] 视图,返回 argv 前缀(单元素:可执行文件目录,如
     * `/opt/mika/mcp-cache/npm-<名>-<版本>/node_modules/.bin`)。未缓存且 [confirmed] 为 false 时抛
     * `mcp_package_consent`;下载/安装失败抛可重试的 `mcp_package_install_failed`。
     */
    suspend fun prepare(workspace: String, spec: McpPackageSpec, confirmed: Boolean): List<String>
}

class McpPackageManager(
    private val port: SandboxPort,
    private val networkAllowed: () -> Boolean = { port.networkAllowed() },
    private val hostCacheRoot: File? = null,
    private val verifiedStoreDir: File? = null,
) : McpPackageProvisioner {

    override suspend fun prepare(workspace: String, spec: McpPackageSpec, confirmed: Boolean): List<String> {
        requireSupported(spec)
        val key = cacheKey(spec)
        val cache = "${SandboxPaths.MCP_CACHE}/$key"
        val marker = "$cache/.ok"
        val hostRoot = hostCacheRoot
        val storeDir = verifiedStoreDir
        if (hostRoot == null || storeDir == null) {
            if (probe(workspace, listOf("test", "-f", marker))) return prefix(spec, cache)
            if (!confirmed) throw consentError(spec)
            return installInSandbox(workspace, spec, cache, marker, hostDir = null, digestFile = null, hostRoot = null)
        }
        val hostDir = resolveCacheDir(hostRoot, key)
        val digestFile = File(storeDir, "$key.sha256")
        val markerFile = File(hostDir, ".ok")
        if (Files.isSymbolicLink(hostDir.toPath()) || Files.isSymbolicLink(markerFile.toPath())) {
            wipeHostCache(hostRoot, hostDir, digestFile)
            if (!confirmed) throw consentError(spec)
            return installInSandbox(workspace, spec, cache, marker, hostDir, digestFile, hostRoot)
        }
        if (hostDir.isDirectory && markerFile.isFile) {
            val expected = runCatching { digestFile.takeIf { it.isFile }?.readText()?.trim()?.lowercase() }.getOrNull()
            val actual = runCatching { treeDigest(hostDir) }.getOrNull()
            if (expected != null && actual != null && constantTimeEquals(expected, actual)) {
                return prefix(spec, cache)
            }
            wipeHostCache(hostRoot, hostDir, digestFile)
        }
        if (!confirmed) throw consentError(spec)
        return installInSandbox(workspace, spec, cache, marker, hostDir, digestFile, hostRoot)
    }

    private suspend fun installInSandbox(
        workspace: String,
        spec: McpPackageSpec,
        cache: String,
        marker: String,
        hostDir: File?,
        digestFile: File?,
        hostRoot: File?,
    ): List<String> {
        if (!networkAllowed()) {
            throw SandboxError("mcp_package_network", "The sandbox has no network access, so this package cannot be installed. Turn on network access and try again.", recoverable = true)
        }
        if (hostRoot != null && hostDir != null && digestFile != null) {
            hostRoot.mkdirs()
            hostRoot.setWritable(true, true)
            wipeHostCache(hostRoot, hostDir, digestFile)
            hostRoot.setWritable(true, true)
        }
        try {
            val result = port.run(workspace, installArgv(spec, cache), null, INSTALL_TIMEOUT_MS) { }
            if (result.exitCode != 0) {
                if (hostRoot != null && hostDir != null && digestFile != null) {
                    wipeHostCache(hostRoot, hostDir, digestFile)
                } else {
                    runCatching { port.run(workspace, listOf("rm", "-rf", cache), null, CLEANUP_TIMEOUT_MS) {} }
                }
                throw SandboxError(
                    "mcp_package_install_failed",
                    "Installing ${spec.name} ${spec.version} failed: " + result.output.trim().takeLast(400),
                    recoverable = true,
                )
            }
            port.run(workspace, listOf("mkdir", "-p", cache), null, CLEANUP_TIMEOUT_MS) {}
            port.run(workspace, listOf("touch", marker), null, CLEANUP_TIMEOUT_MS) {}
            if (hostRoot != null && hostDir != null && digestFile != null) {
                val digest = runCatching { treeDigest(hostDir) }.getOrNull()
                if (digest == null || !File(hostDir, ".ok").isFile) {
                    wipeHostCache(hostRoot, hostDir, digestFile)
                    throw SandboxError(
                        "mcp_package_install_failed",
                        "Installing ${spec.name} ${spec.version} failed integrity verification.",
                        recoverable = true,
                    )
                }
                digestFile.parentFile?.mkdirs()
                check(AtomicFiles.write(digestFile, digest, durable = true)) { "cannot persist package digest" }
            }
            return prefix(spec, cache)
        } finally {
            if (hostDir != null) lockTreeReadOnly(hostDir)
            hostRoot?.setWritable(false, false)
        }
    }

    private suspend fun probe(workspace: String, argv: List<String>): Boolean =
        port.run(workspace, argv, null, PROBE_TIMEOUT_MS) {}.exitCode == 0

    private fun prefix(spec: McpPackageSpec, cache: String): List<String> = when (spec.ecosystem) {
        "npm" -> listOf("$cache/node_modules/.bin")
        "pypi" -> listOf("$cache/bin")
        else -> emptyList()
    }

    private fun installArgv(spec: McpPackageSpec, cache: String): List<String> = when (spec.ecosystem) {
        "npm" -> listOf("npm", "install", "${spec.name}@${spec.version}", "--ignore-scripts", "--no-audit", "--no-fund", "--no-save", "--prefix", cache)
        "pypi" -> listOf("python3", "-m", "pip", "install", "${spec.name}==${spec.version}", "--only-binary=:all:", "--prefix", cache)
        else -> emptyList()
    }

    private fun requireSupported(spec: McpPackageSpec) {
        if (spec.ecosystem !in setOf("npm", "pypi")) {
            throw SandboxError("mcp_package_unsupported", "Packages from ${spec.ecosystem} are not supported for stdio servers.", recoverable = false)
        }
        if (!SAFE_VERSION.matches(spec.version) || spec.version.contains("..")) {
            throw SandboxError("mcp_package_unsupported", "Package version ${spec.version} is not valid.", recoverable = false)
        }
    }

    private fun consentError(spec: McpPackageSpec): SandboxError = SandboxError(
        "mcp_package_consent",
        "This stdio server needs to install ${spec.name} ${spec.version} from ${spec.source}. Confirm to download and install it.",
        recoverable = true,
    )

    private fun cacheKey(spec: McpPackageSpec): String {
        val safe = spec.name.map { if (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') it else '_' }.joinToString("")
        return "${spec.ecosystem}-$safe-${spec.version}"
    }

    private fun resolveCacheDir(hostRoot: File, key: String): File {
        val rootCanon = hostRoot.canonicalFile
        val child = File(rootCanon, key)
        if (child.toPath().normalize().parent != rootCanon.toPath().normalize()) {
            throw SandboxError("mcp_package_unsupported", "Invalid package cache path.", recoverable = false)
        }
        return child
    }

    private fun wipeHostCache(hostRoot: File, hostDir: File, digestFile: File) {
        runCatching { digestFile.delete() }
        runCatching { hostRoot.setWritable(true, true) }
        deleteNoFollow(hostDir.toPath())
    }

    private fun deleteNoFollow(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { path.toFile().setWritable(true, true) }
            runCatching { Files.deleteIfExists(path) }
            return
        }
        runCatching { path.toFile().setWritable(true, true) }
        runCatching {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    runCatching { dir.toFile().setWritable(true, true) }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink) runCatching { file.toFile().setWritable(true, true) }
                    runCatching { Files.deleteIfExists(file) }
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    runCatching { Files.deleteIfExists(dir) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    private fun lockTreeReadOnly(hostDir: File) {
        val root = hostDir.toPath()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) return
        val dirs = mutableListOf<File>()
        runCatching {
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    dirs += dir.toFile()
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isSymbolicLink) runCatching { file.toFile().setWritable(false, false) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        for (d in dirs.asReversed()) runCatching { d.setWritable(false, false) }
    }

    private fun treeDigest(hostDir: File): String? {
        val rootPath = hostDir.toPath()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(rootPath)) return null
        val rootCanon = hostDir.canonicalFile.toPath()
        val entries = mutableListOf<Pair<String, Path>>()
        var bad = false
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != rootPath) entries += rootPath.relativize(dir).toString().replace('\\', '/') to dir
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    val target = runCatching { Files.readSymbolicLink(file) }.getOrNull() ?: run { bad = true; return FileVisitResult.TERMINATE }
                    if (target.isAbsolute) { bad = true; return FileVisitResult.TERMINATE }
                    val resolved = runCatching { file.parent.resolve(target).normalize().toFile().canonicalFile.toPath() }.getOrNull()
                        ?: run { bad = true; return FileVisitResult.TERMINATE }
                    if (!resolved.startsWith(rootCanon)) { bad = true; return FileVisitResult.TERMINATE }
                } else if (!attrs.isRegularFile) {
                    bad = true
                    return FileVisitResult.TERMINATE
                }
                entries += rootPath.relativize(file).toString().replace('\\', '/') to file
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                bad = true
                return FileVisitResult.TERMINATE
            }
        })
        if (bad) return null
        entries.sortBy { it.first }
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16 * 1024)
        for ((rel, path) in entries) {
            when {
                Files.isSymbolicLink(path) -> {
                    val link = Files.readSymbolicLink(path).toString()
                    md.update("L:$rel->$link\n".toByteArray(Charsets.UTF_8))
                }
                Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> {
                    md.update("D:$rel\n".toByteArray(Charsets.UTF_8))
                }
                Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> {
                    val size = Files.size(path)
                    md.update("F:$rel:$size\n".toByteArray(Charsets.UTF_8))
                    Files.newInputStream(path).use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                        }
                    }
                    md.update('\n'.code.toByte())
                }
                else -> return null
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    private companion object {
        val SAFE_VERSION = Regex("^[A-Za-z0-9._+-]{1,128}$")
        const val PROBE_TIMEOUT_MS = 15_000L
        const val CLEANUP_TIMEOUT_MS = 30_000L
        const val INSTALL_TIMEOUT_MS = 5 * 60_000L
    }
}
