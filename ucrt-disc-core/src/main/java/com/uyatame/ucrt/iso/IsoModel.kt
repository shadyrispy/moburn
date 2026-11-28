package com.uyatame.ucrt.iso

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** 放入 ISO 的文件内容。写入时按顺序读取（不把全部内容放进内存） */
interface IsoSource {
    fun open(): InputStream

    /** 用于避免同一文件被重复添加的标识符。未知时为 null */
    val identity: String? get() = null
}

class FileIsoSource(private val file: File) : IsoSource {
    override fun open(): InputStream = FileInputStream(file)
    override val identity: String get() = file.absolutePath
}

class BytesIsoSource(private val bytes: ByteArray) : IsoSource {
    override fun open(): InputStream = ByteArrayInputStream(bytes)
}

/**
 * ISO9660 的目录/文件。名称持有原始的（UTF-8）名字，
 * 写入时生成 ISO 用的 8.3 名、Joliet 名、Rock Ridge 名。
 *
 * 从既有会话读出的文件 [extent] 已确定且 [source] 为 null。
 * 新添加的文件持有 [source]，在布局时分配 extent。
 */
sealed class IsoNode(
    open val name: String,
    /** Unix epoch 秒 */
    open val modified: Long,
) {
    /** 绝对 LBA。既有文件在读取时设置 */
    var extent: Long = 0

    /** 是否需要在新的会话中写入数据 */
    var isNew: Boolean = true
}

/** 文件实际数据所在的范围。也能表示 UDF 分片的 extent */
data class FileExtent(
    /** 绝对 LBA。zeroFill 时不使用 */
    val lba: Long,
    /** 该范围的字节数 */
    val length: Long,
    /** 未记录的范围（以 0 填充） */
    val zeroFill: Boolean = false,
    /** 从 lba 开头跳过的字节数（如 HFS+ 的 512 字节边界） */
    val offset: Int = 0,
)

class IsoFile(
    override val name: String,
    override val modified: Long,
    val size: Long,
    /** 既有会话的文件为 null */
    val source: IsoSource?,
) : IsoNode(name, modified) {
    init {
        require(size >= 0) { "negative file size: $size" }
    }

    /** 是否为既有会话的文件 */
    val isExisting: Boolean get() = source == null

    /**
     * UDF 等无法用单个连续 extent 表示的文件的实际数据位置。
     * 为 null 时照旧从 [extent] 连续读取。
     */
    var extents: List<FileExtent>? = null

    /** UDF 的嵌入式数据（小文件） */
    var embedded: ByteArray? = null

    /** HFS+ symlink 的目标路径。普通文件为 null */
    var linkTarget: String? = null

    /** 不支持读取的原因（如 HFS+ 的压缩文件）。为 null 时表示正常 */
    var readError: String? = null
}

class IsoDir(
    override val name: String,
    override val modified: Long = System.currentTimeMillis() / 1000,
) : IsoNode(name, modified) {
    val children: MutableList<IsoNode> = mutableListOf()

    fun find(name: String): IsoNode? = children.firstOrNull { it.name == name }

    fun add(node: IsoNode): IsoDir {
        children.removeAll { it.name == node.name }
        children.add(node)
        return this
    }

    fun addAll(nodes: Iterable<IsoNode>): IsoDir {
        nodes.forEach { add(it) }
        return this
    }

    fun sortedChildren(): List<IsoNode> = children.sortedBy { it.name }
}

/** 以广度优先遍历整棵树（与路径表编号相同的顺序） */
fun IsoDir.walkDirs(): List<IsoDir> {
    val out = ArrayList<IsoDir>()
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<IsoDir, Boolean>())
    val queue = ArrayDeque<IsoDir>()
    queue.add(this)
    while (queue.isNotEmpty()) {
        val d = queue.removeFirst()
        if (!seen.add(d)) continue
        out.add(d)
        d.children.filterIsInstance<IsoDir>()
            .sortedBy { it.name }
            .forEach { queue.add(it) }
    }
    return out
}

fun IsoDir.walkFiles(): List<IsoFile> = walkDirs().flatMap { d ->
    d.children.filterIsInstance<IsoFile>()
}

/** 测试用：从根按名称逐级查找 */
fun IsoDir.resolve(path: String): IsoNode? {
    if (path.isEmpty() || path == "/") return this
    var cur: IsoNode = this
    for (part in path.split('/').filter { it.isNotEmpty() }) {
        cur = (cur as? IsoDir)?.find(part) ?: return null
    }
    return cur
}