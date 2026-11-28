package com.uyatame.moburn

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.IsoSource
import com.uyatame.ucrt.iso.walkFiles
import java.io.IOException
import java.io.InputStream

/** 从 SAF 的 content URI 读取文件 */
class ContentIsoSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    val displayName: String,
) : IsoSource {
    override fun open(): InputStream =
        resolver.openInputStream(uri) ?: throw IOException("Cannot open: $displayName")

    override val identity: String get() = uri.toString()
}

/** 把 SAF 的选择结果转换成 ISO 目录树。不要在 UI 线程调用 */
object DataDiscFiles {
    private const val MAX_DEPTH = 64
    private const val MAX_FILE = 0xFFFF_FFFFL // ISO9660 单个 extent 的上限

    /** 把单个文件加入 root。同名文件追加 " (2)" 以示区分 */
    fun addFiles(ctx: Context, uris: List<Uri>, root: IsoDir): Int {
        var added = 0
        for (uri in uris) {
            val doc = DocumentFile.fromSingleUri(ctx, uri) ?: continue
            val name = safeName(doc.name ?: uri.lastPathSegment ?: "file", "file")
            if (name.isEmpty() || name == "." || name == "..") continue
            val size = doc.length()
            if (size > MAX_FILE) throw IOException("File over 4GB is not supported yet: $name")
            val unique = uniqueName(root, name)
            val mtime = doc.lastModified().let { if (it > 0) it / 1000 else System.currentTimeMillis() / 1000 }
            root.add(IsoFile(unique, mtime, size, ContentIsoSource(ctx.contentResolver, uri, unique)))
            added++
        }
        return added
    }

    /** 把整个文件夹加入 root（文件夹名原样作为一层目录） */
    fun addFolder(ctx: Context, treeUri: Uri, root: IsoDir): Int {
        val doc = DocumentFile.fromTreeUri(ctx, treeUri) ?: return 0
        val dir = buildDir(ctx, doc, 0, HashSet()) ?: return 0
        val unique = if (root.children.none { it.name.equals(dir.name, ignoreCase = true) }) dir else {
            IsoDir(uniqueName(root, dir.name), dir.modified).addAll(dir.children)
        }
        root.add(unique)
        return countFiles(unique)
    }

    private fun buildDir(
        ctx: Context,
        doc: DocumentFile,
        depth: Int,
        seen: MutableSet<String>,
    ): IsoDir? {
        if (depth > MAX_DEPTH) throw IOException("Folder is too deep (up to 64 levels): ${doc.name}")
        if (!seen.add(doc.uri.toString())) return null
        val name = safeName(doc.name ?: "folder", "folder")
        val mtime = doc.lastModified().let { if (it > 0) it / 1000 else System.currentTimeMillis() / 1000 }
        val dir = IsoDir(name, mtime)
        for (child in doc.listFiles()) {
            val childName = safeName(child.name ?: continue, "item")
            if (childName.isEmpty() || childName == "." || childName == "..") continue
            if (child.isDirectory) {
                buildDir(ctx, child, depth + 1, seen)?.let { dir.add(it) }
            } else if (child.isFile) {
                val size = child.length()
                if (size > MAX_FILE) throw IOException("File over 4GB is not supported yet: $childName")
                val unique = uniqueName(dir, childName)
                dir.add(
                    IsoFile(
                        unique,
                        child.lastModified().let { if (it > 0) it / 1000 else mtime },
                        size,
                        ContentIsoSource(ctx.contentResolver, child.uri, unique),
                    ),
                )
            }
        }
        return dir
    }

    /** 改名顶层目录以避免与既有目录树冲突后再合并 */
    /**
     * 合并进既有目录树。相同文件（Content URI / File）不会重复添加。
     * 返回成功添加的文件数与字节数。
     */
    fun mergeUnique(target: IsoDir, added: IsoDir): MergeStats {
        val identities = target.walkFiles().mapNotNull { it.source?.identity }.toMutableSet()
        var files = 0
        var bytes = 0L

        fun mergeInto(dst: IsoDir, src: IsoDir) {
            for (node in src.children) {
                when (node) {
                    is IsoFile -> {
                        val id = node.source?.identity
                        if (id != null && !identities.add(id)) continue
                        val name = uniqueName(dst, node.name)
                        val fixed = if (name == node.name) node else IsoFile(name, node.modified, node.size, node.source).apply {
                            extent = node.extent
                            isNew = node.isNew
                        }
                        dst.add(fixed)
                        files++
                        bytes += node.size
                    }
                    is IsoDir -> {
                        val existing = dst.children.filterIsInstance<IsoDir>()
                            .firstOrNull { it.name.equals(node.name, ignoreCase = true) }
                        if (existing != null) {
                            mergeInto(existing, node)
                        } else {
                            val name = uniqueName(dst, node.name)
                            val copy = IsoDir(name, node.modified)
                            mergeInto(copy, node)
                            dst.add(copy)
                        }
                    }
                }
            }
        }

        mergeInto(target, added)
        return MergeStats(files, bytes)
    }

    data class MergeStats(val files: Int, val bytes: Long)

    private fun safeName(raw: String, fallback: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim()
        return cleaned.ifEmpty { fallback }
    }

    private fun uniqueName(parent: IsoDir, name: String): String {
        if (parent.children.none { it.name.equals(name, ignoreCase = true) }) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (parent.children.any { it.name.equals("$base ($n)$ext", ignoreCase = true) }) n++
        return "$base ($n)$ext"
    }

    fun countFiles(dir: IsoDir): Int = dir.children.sumOf { child ->
        when (child) {
            is IsoDir -> countFiles(child)
            is IsoFile -> 1
        }
    }

    fun totalBytes(dir: IsoDir): Long = dir.children.sumOf { child ->
        when (child) {
            is IsoDir -> totalBytes(child)
            is IsoFile -> child.size
        }
    }
}