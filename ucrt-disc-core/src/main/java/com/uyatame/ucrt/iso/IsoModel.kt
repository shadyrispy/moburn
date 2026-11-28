package com.uyatame.ucrt.iso

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

/** ISO に入れるファイルの内容。書き込み時に順次読む(全内容をメモリに持たない) */
interface IsoSource {
    fun open(): InputStream

    /** 同じファイルを二重に追加しないための識別子。分からなければ null */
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
 * ISO9660 のディレクトリ/ファイル。名前は元の(UTF-8 の)名前を持ち、
 * 書き込み時に ISO 用の 8.3 名・Joliet 名・Rock Ridge 名を作る。
 *
 * 既存セッションから読んだファイルは [extent] が既に決まっていて [source] が null。
 * 新しく追加するファイルは [source] を持ち、レイアウト時に extent を割り当てる。
 */
sealed class IsoNode(
    open val name: String,
    /** Unix epoch 秒 */
    open val modified: Long,
) {
    /** 絶対 LBA。既存ファイルは読み込み時に設定される */
    var extent: Long = 0

    /** 新しいセッションでデータを書く必要があるか */
    var isNew: Boolean = true
}

/** ファイルの実データが置かれている範囲。UDF の断片化した extent も表せる */
data class FileExtent(
    /** 絶対 LBA。zeroFill のときは使わない */
    val lba: Long,
    /** この範囲のバイト数 */
    val length: Long,
    /** 記録されていない範囲(0 で埋める) */
    val zeroFill: Boolean = false,
    /** lba の先頭から読み飛ばすバイト数(HFS+ の 512 バイト境界など) */
    val offset: Int = 0,
)

class IsoFile(
    override val name: String,
    override val modified: Long,
    val size: Long,
    /** 既存セッションのファイルは null */
    val source: IsoSource?,
) : IsoNode(name, modified) {
    init {
        require(size >= 0) { "negative file size: $size" }
    }

    /** 既存セッションのファイルか */
    val isExisting: Boolean get() = source == null

    /**
     * UDF など、1 つの連続 extent で表せないファイルの実データ位置。
     * null なら従来どおり [extent] から連続して読む。
     */
    var extents: List<FileExtent>? = null

    /** UDF の埋め込みデータ(小さなファイル) */
    var embedded: ByteArray? = null

    /** 読み取り非対応の理由(HFS+ の圧縮ファイルなど)。null なら通常 */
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

/** ツリー全体を幅優先で走査する(パステーブルの番号付けと同じ順) */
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

/** テスト用: ルートから名前で辿る */
fun IsoDir.resolve(path: String): IsoNode? {
    if (path.isEmpty() || path == "/") return this
    var cur: IsoNode = this
    for (part in path.split('/').filter { it.isNotEmpty() }) {
        cur = (cur as? IsoDir)?.find(part) ?: return null
    }
    return cur
}