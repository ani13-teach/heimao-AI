package me.rerere.workspace

import java.io.File
import java.io.OutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal fun exportWorkspaceZip(root: File, paths: List<String>, output: OutputStream, checkActive: () -> Unit) {
    fun validName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
        name.none { it == '\\' || it == ':' || it == '\u0000' }

    val base = root.toPath().toAbsolutePath().normalize()
    require(Files.isDirectory(base, NOFOLLOW_LINKS)) { "工作区目录不存在" }
    require(paths.isNotEmpty()) { "请选择要导出的文件或文件夹" }
    val selections = paths.distinct().map { path ->
        checkActive()
        val parts = path.split('/')
        require(parts.all(::validName)) { "无效的导出路径：$path" }
        var source = base
        parts.forEachIndexed { index, part ->
            source = source.resolve(part)
            val valid = if (index < parts.lastIndex) Files.isDirectory(source, NOFOLLOW_LINKS)
                else Files.isDirectory(source, NOFOLLOW_LINKS) || Files.isRegularFile(source, NOFOLLOW_LINKS)
            require(valid) { "无法导出：$path" }
        }
        source
    }
    val parent = selections.first().parent
    require(selections.all { it.parent == parent }) { "请选择同一目录中的文件或文件夹" }

    ZipOutputStream(output.buffered()).use { zip ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        for (source in selections) {
            Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                private fun entryName(path: Path): String = parent.relativize(path).joinToString("/") { part ->
                    part.toString().also { require(validName(it)) { "无法打包文件名：$it" } }
                }

                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkActive()
                    if (dir.fileName.toString().startsWith(".l2s.")) return FileVisitResult.SKIP_SUBTREE
                    zip.putNextEntry(ZipEntry(entryName(dir) + "/").apply { time = attrs.lastModifiedTime().toMillis() })
                    zip.closeEntry()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    checkActive()
                    if (file.fileName.toString().startsWith(".l2s.")) return FileVisitResult.CONTINUE
                    require(attrs.isRegularFile) { "无法打包链接或特殊文件：${entryName(file)}" }
                    Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                        zip.putNextEntry(ZipEntry(entryName(file)).apply { time = attrs.lastModifiedTime().toMillis() })
                        while (true) {
                            checkActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            zip.write(buffer, 0, count)
                        }
                        zip.closeEntry()
                    }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        checkActive()
    }
}
