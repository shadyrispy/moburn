package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.SectorReader
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * SUSP の CE(継続エリア)を正しく読めるか。
 * CE のブロック番号・位置・長さは 8 バイトの both-endian(先に小端、次に大端)で、
 * 4 バイトと誤解すると他のツールが付けた Rock Ridge 名を読めない。
 */
class IsoReaderCeTest {
    private val block = 2048
    private val sectors = 64

    private class ArrayReader(private val data: ByteArray, override val blockSize: Int = 2048) : SectorReader {
        override fun read(lba: Long, count: Int): ByteArray {
            val out = ByteArray(count * blockSize)
            val off = (lba * blockSize).toInt()
            if (off < data.size) {
                data.copyInto(out, 0, off, minOf(data.size, off + out.size))
            }
            return out
        }
    }

    private fun le32(d: ByteArray, off: Int, v: Long) {
        d[off] = v.toByte()
        d[off + 1] = (v shr 8).toByte()
        d[off + 2] = (v shr 16).toByte()
        d[off + 3] = (v shr 24).toByte()
    }

    private fun be32(d: ByteArray, off: Int, v: Long) {
        d[off] = (v shr 24).toByte()
        d[off + 1] = (v shr 16).toByte()
        d[off + 2] = (v shr 8).toByte()
        d[off + 3] = v.toByte()
    }

    private fun both32(d: ByteArray, off: Int, v: Long) {
        le32(d, off, v)
        be32(d, off + 4, v)
    }

    private fun both16(d: ByteArray, off: Int, v: Int) {
        d[off] = v.toByte()
        d[off + 1] = (v shr 8).toByte()
        d[off + 2] = (v shr 8).toByte()
        d[off + 3] = v.toByte()
    }

    /** ディレクトリレコード。sua は System Use Area(偶数長にそろえる) */
    private fun record(name: ByteArray, extent: Long, size: Long, dir: Boolean, sua: ByteArray = ByteArray(0)): ByteArray {
        val base = 33 + name.size + (if (name.size % 2 == 0) 1 else 0)
        val pad = sua.size % 2
        val out = ByteArray(base + sua.size + pad)
        out[0] = out.size.toByte()
        both32(out, 2, extent)
        both32(out, 10, size)
        for (i in 18..24) out[i] = 0 // 日時は未設定(0)でよい
        out[25] = (if (dir) 0x02 else 0x00).toByte()
        both16(out, 28, 1)
        out[32] = name.size.toByte()
        name.copyInto(out, 33)
        sua.copyInto(out, base)
        return out
    }

    /** SUSP エントリ(sig + 長さ + バージョン + 本体) */
    private fun susp(sig: String, body: ByteArray): ByteArray {
        val out = ByteArray(4 + body.size)
        out[0] = sig[0].code.toByte()
        out[1] = sig[1].code.toByte()
        out[2] = out.size.toByte()
        out[3] = 1
        body.copyInto(out, 4)
        return out
    }

    @Test
    fun readsNameFromContinuationArea() {
        val data = ByteArray(sectors * block)

        // PVD(セクター 16)
        val pvd = ByteArray(block)
        pvd[0] = 1
        "CD001".toByteArray(StandardCharsets.US_ASCII).copyInto(pvd, 1)
        pvd[6] = 1
        both32(pvd, 80, sectors.toLong())
        both16(pvd, 120, 1)
        both16(pvd, 124, 1)
        both16(pvd, 128, block)
        record(byteArrayOf(0), 20, block.toLong(), dir = true).copyInto(pvd, 156)
        pvd[881] = 1
        pvd.copyInto(data, 16 * block)

        // ルートディレクトリ(セクター 20)。"." に SP を置き、ファイルは CE で名前を延長する
        val cont = susp("NM", byteArrayOf(0) + "external-name.txt".toByteArray(StandardCharsets.UTF_8))
        val ce = susp("CE", ByteArray(24).also {
            both32(it, 0, 30) // 継続エリアのブロック
            both32(it, 8, 0) // ブロック内の位置
            both32(it, 16, cont.size.toLong())
        })
        val root = ByteArray(block)
        var off = 0
        val dot = record(byteArrayOf(0), 20, block.toLong(), dir = true, susp("SP", byteArrayOf(0xBE.toByte(), 0xEF.toByte(), 0)))
        dot.copyInto(root, off)
        off += dot.size
        val file = record("F".toByteArray(StandardCharsets.US_ASCII), 40, 0, dir = false, ce)
        file.copyInto(root, off)
        root.copyInto(data, 20 * block)
        cont.copyInto(data, 30 * block)

        val tree = IsoReader.read(ArrayReader(data), 0)
        assertEquals(1, tree.children.size)
        assertEquals("external-name.txt", tree.children[0].name)
    }
}