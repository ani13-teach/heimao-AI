package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name

class WorkspaceFileSystem(
    private val config: WorkspaceConfig = WorkspaceConfig(),
) {
    fun list(root: File, path: String = ""): List<WorkspaceFileEntry> {
        val dir = resolvePath(root, path)
        require(dir.exists()) { "Path does not exist: $path" }
        require(dir.isDirectory) { "Path is not a directory: $path" }
        return dir.listFiles()
            .orEmpty()
            .filter { !it.name.startsWith(".l2s.") }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .take(config.maxListEntries)
            .map { it.toEntry(root) }
    }

    fun listPage(
        root: File,
        path: String,
        offset: Int,
        limit: Int,
        query: String = "",
        sort: WorkspaceFileSort = WorkspaceFileSort.NAME,
    ): WorkspaceDirectoryPage {
        require(offset >= 0 && limit in 1..500) { "offset must be non-negative and limit must be 1..500" }
        val directory = resolvePath(root, path)
        require(directory.isDirectory) { "Path is not a directory: $path" }
        val order = when (sort) {
            WorkspaceFileSort.NAME -> compareBy<File> { it.name.lowercase() }.thenBy { it.name }
            WorkspaceFileSort.MODIFIED -> compareByDescending<File> { it.lastModified() }.thenBy { it.name }
            WorkspaceFileSort.SIZE -> compareByDescending<File> { it.length() }.thenBy { it.name }
        }
        val children = if (query.isEmpty()) {
            requireNotNull(directory.listFiles()) { "Cannot list directory: $path" }.asSequence()
        } else {
            directory.walkTopDown()
                .onEnter { !it.name.startsWith(".l2s.") && !Files.isSymbolicLink(it.toPath()) }
                .onFail { _, error -> throw error }
                .filter { it != directory && !Files.isSymbolicLink(it.toPath()) }
        }
        val entries = children
            .onEach { if (Thread.currentThread().isInterrupted) throw InterruptedException() }
            .filter { !it.name.startsWith(".l2s.") && it.name.contains(query, ignoreCase = true) }
            .sortedWith(compareBy<File> { !it.isDirectory }.then(order).thenBy { it.relativeTo(directory).invariantSeparatorsPath })
            .toList()
        return WorkspaceDirectoryPage(entries.drop(offset).take(limit).map { it.toEntry(root) }, entries.size)
    }

    fun readDocument(root: File, path: String): WorkspaceTextDocument {
        val file = resolvePath(root, path)
        require(file.isFile) { "文件不存在或已被移动：$path" }
        require(file.length() <= config.maxReadBytes) { "文件较大，请分页阅读" }
        val bytes = file.readBytes()
        return WorkspaceTextDocument(bytes.toString(StandardCharsets.UTF_8), digest(bytes))
    }

    fun saveDocument(root: File, path: String, text: String, expectedRevision: String): WorkspaceTextDocument {
        val file = resolvePath(root, path)
        if (!file.isFile || file.length() > config.maxWriteBytes || digest(file.readBytes()) != expectedRevision) {
            throw WorkspaceFileConflictException()
        }
        writeText(root, path, text)
        return WorkspaceTextDocument(text, digest(text.toByteArray(StandardCharsets.UTF_8)))
    }

    fun createDirectory(root: File, path: String): WorkspaceFileEntry {
        require(path.isNotBlank() && path != ".") { "请输入文件夹名称" }
        val directory = resolvePath(root, path)
        require(!directory.exists()) { "同名文件或文件夹已存在" }
        require(directory.mkdirs()) { "创建文件夹失败" }
        return directory.toEntry(root)
    }

    private fun digest(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    fun readTextPage(root: File, path: String, offset: Long, limit: Int): WorkspaceTextPage {
        require(offset >= 0 && limit in 1..12000) { "offset must be non-negative and limit must be 1..12000" }
        val file = resolvePath(root, path)
        require(file.isFile) { "Path is not a file: $path" }
        return file.reader(StandardCharsets.UTF_8).buffered().use { reader ->
            var skipped = 0L
            while (skipped < offset) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val count = reader.skip(offset - skipped)
                if (count == 0L) break
                skipped += count
            }
            val text = StringBuilder()
            while (text.length < limit) {
                val value = reader.read()
                if (value < 0) break
                text.append(value.toChar())
            }
            // Keep a UTF-16 surrogate pair together at a page boundary.
            if (text.lastOrNull()?.isHighSurrogate() == true) {
                val value = reader.read()
                if (value >= 0) text.append(value.toChar())
            }
            WorkspaceTextPage(text.toString(), offset, skipped + text.length, reader.read() >= 0)
        }
    }

    fun readText(root: File, path: String, charset: Charset = StandardCharsets.UTF_8): String {
        val file = resolvePath(root, path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        require(file.length() <= config.maxReadBytes) {
            "File is too large to read: ${file.length()} bytes"
        }
        return file.readText(charset)
    }

    fun writeText(
        root: File,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry {
        val bytes = text.toByteArray(charset)
        require(bytes.size <= config.maxWriteBytes) {
            "Content is too large to write: ${bytes.size} bytes"
        }
        val file = resolvePath(root, path)
        require(!file.exists() || overwrite) { "File already exists: $path" }
        require(!file.exists() || file.isFile) { "Path is not a file: $path" }
        file.parentFile?.mkdirs()
        val temporary = File.createTempFile(".workspace-write-", ".tmp", file.parentFile)
        try {
            temporary.outputStream().use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temporary.delete()
        }
        return file.toEntry(root)
    }

    fun importBytes(root: File, path: String, inputStream: InputStream): WorkspaceFileEntry {
        val file = resolvePath(root, path)
        file.parentFile?.mkdirs()
        val target = if (!file.exists()) file else resolveConflict(file)
        inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
        return target.toEntry(root)
    }

    fun importDirectory(
        root: File,
        destinationPath: String,
        source: WorkspaceImportDocument,
        onProgress: (String) -> Unit = {},
        checkActive: () -> Unit = {},
    ): WorkspaceFileEntry {
        fun requireName(name: String) {
            require(name.isNotBlank() && name != "." && name != ".." &&
                name.none { it == '/' || it == '\\' || it == '\u0000' }) {
                "Invalid import name: $name"
            }
        }
        checkActive()
        require(source.isDirectory) { "Import source is not a directory" }
        val name = source.name.also(::requireName)
        val parent = resolvePath(root, destinationPath)
        require(parent.isDirectory) { "Import destination is not a directory: $destinationPath" }
        val staging = Files.createTempDirectory(parent.toPath(), ".workspace-import-").toFile()
        try {
            fun copyDirectory(document: WorkspaceImportDocument, destination: File, depth: Int) {
                checkActive()
                require(depth <= 128) { "Import directory nesting exceeds 128 levels" }
                for (child in document.children()) {
                    checkActive()
                    val childName = child.name.also(::requireName)
                    val target = File(destination, childName)
                    require(!Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        "Duplicate import name: $childName"
                    }
                    if (child.isDirectory) {
                        check(target.mkdir()) { "Cannot create import directory: $childName" }
                        copyDirectory(child, target, depth + 1)
                    } else {
                        child.openInputStream().use { input ->
                            target.outputStream().use { output ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    checkActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    output.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    onProgress(target.relativeTo(staging).invariantSeparatorsPath)
                }
            }
            copyDirectory(source, staging, 0)
            checkActive()
            var target = File(parent, name)
            var suffix = 1
            while (Files.exists(target.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                target = File(parent, "$name (${suffix++})")
            }
            Files.move(staging.toPath(), target.toPath())
            return target.toEntry(root)
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun resolveConflict(file: File): File {
        val stem = file.nameWithoutExtension
        val ext = file.extension.let { if (it.isNotEmpty()) ".$it" else "" }
        var n = 1
        var candidate: File
        do { candidate = File(file.parentFile, "$stem ($n)$ext"); n++ } while (candidate.exists())
        return candidate
    }

    fun delete(root: File, path: String, recursive: Boolean = false): Boolean {
        require(path.isNotBlank() && path != ".") { "Refusing to delete workspace root" }
        val file = resolvePath(root, path)
        if (!file.exists()) return false
        return if (file.isDirectory) {
            require(recursive) { "Directory delete requires recursive = true" }
            file.deleteRecursively()
        } else {
            file.delete()
        }
    }

    fun move(root: File, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry {
        require(source.isNotBlank() && source != ".") { "Refusing to move workspace root" }
        val sourceFile = resolvePath(root, source)
        val targetFile = resolvePath(root, target)
        require(sourceFile.exists()) { "Source does not exist: $source" }
        require(sourceFile != targetFile) { "目标与原位置相同" }
        require(!targetFile.toPath().startsWith(sourceFile.toPath())) { "无法将文件夹移入自身" }
        require(targetFile != root.canonicalFile) { "无法覆盖工作区根目录" }
        if (targetFile.exists()) {
            require(overwrite) { "Target already exists: $target" }
            if (targetFile.isDirectory) {
                targetFile.deleteRecursively()
            } else {
                targetFile.delete()
            }
        }
        targetFile.parentFile?.mkdirs()
        require(sourceFile.renameTo(targetFile)) {
            "Failed to move $source to $target"
        }
        return targetFile.toEntry(root)
    }

    fun glob(root: File, pattern: String, path: String = ""): List<WorkspaceFileEntry> {
        require(pattern.isNotBlank()) { "Glob pattern is required" }
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        val matcher = FileSystems.getDefault().getPathMatcher("glob:$pattern")
        return walk(start) { paths ->
            paths
                .filter { Files.isRegularFile(it) || Files.isDirectory(it) }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .filter { matcher.matches(root.toPath().relativize(it).normalizeForMatch()) }
                .take(config.maxListEntries)
                .map { it.toFile().toEntry(root) }
                .toList()
        }
    }

    fun grep(
        root: File,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> {
        require(query.isNotBlank()) { "Search query is required" }
        val start = resolvePath(root, path)
        require(start.exists()) { "Path does not exist: $path" }
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val matcher = if (regex) Regex(query, options) else Regex(Regex.escape(query), options)
        val includeMatcher = includeGlob
            ?.takeIf { it.isNotBlank() }
            ?.let { FileSystems.getDefault().getPathMatcher("glob:$it") }

        val results = mutableListOf<WorkspaceSearchMatch>()
        walk(start) { paths ->
            paths
                .filter { Files.isRegularFile(it) }
                .filter { !it.toFile().name.startsWith(".l2s.") }
                .forEach { path ->
                    if (results.size >= config.maxSearchResults) return@forEach
                    if (includeMatcher != null &&
                        !includeMatcher.matches(root.toPath().relativize(path).normalizeForMatch())
                    ) {
                        return@forEach
                    }
                    val file = path.toFile()
                    if (file.length() > config.maxReadBytes) return@forEach
                    file.useLines(StandardCharsets.UTF_8) { lines ->
                        lines.forEachIndexed { index, line ->
                            if (results.size >= config.maxSearchResults) return@useLines
                            if (matcher.containsMatchIn(line)) {
                                results += WorkspaceSearchMatch(
                                    path = file.relativePath(root),
                                    line = index + 1,
                                    text = line,
                                )
                            }
                        }
                    }
                }
        }
        return results
    }

    private fun <T> walk(start: File, block: (Sequence<Path>) -> T): T =
        Files.walk(start.toPath()).use { stream ->
            block(stream.iterator().asSequence())
        }

    private fun resolvePath(root: File, path: String): File {
        require(root.isDirectory) { "Workspace root does not exist: ${root.path}" }
        val normalized = path
            .replace('\\', '/')
            .trim()
            .trimStart('/')
            .ifBlank { "." }
        require(!normalized.contains('\u0000')) { "Path contains invalid character" }

        val rootFile = root.canonicalFile
        val target = if (normalized == ".") rootFile else File(rootFile, normalized).canonicalFile
        val rootPath = rootFile.path
        val targetPath = target.path
        require(targetPath == rootPath || targetPath.startsWith(rootPath + File.separator)) {
            "Path escapes workspace root: $path"
        }
        return target
    }

    fun resolve(root: File, path: String): File = resolvePath(root, path)

    private fun File.toEntry(root: File): WorkspaceFileEntry = WorkspaceFileEntry(
        path = relativePath(root),
        name = name,
        isDirectory = isDirectory,
        sizeBytes = if (isFile) length() else 0L,
        updatedAt = lastModified(),
    )

    private fun File.relativePath(root: File): String {
        val rootCanonical = root.canonicalFile
        val parentCanonical = (parentFile ?: rootCanonical).canonicalFile
        return File(parentCanonical, name).relativeTo(rootCanonical).path.replace(File.separatorChar, '/')
    }

    private fun Path.normalizeForMatch(): Path =
        FileSystems.getDefault().getPath(relativeToString())

    private fun Path.relativeToString(): String =
        joinToString("/") { it.name }
}
