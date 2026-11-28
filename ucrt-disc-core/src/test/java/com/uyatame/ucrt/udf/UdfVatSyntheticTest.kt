package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SectorReader
import com.uyatame.ucrt.iso.IsoFile
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * UDF 2.00/2.01 の VAT (Virtual Allocation Table) を、最小構成の疑似イメージで確認する。
 * 実機の Windows Live File System の代わりに、構造だけを組み立てている。
 */
class UdfVatSyntheticTest {
    private val sectors = 1024
    private val block = 2048
    private val partitionStart = 257

    private class MemoryReader(private val data: ByteArray, override val blockSize: Int = 2048) : SectorReader {
        override fun read(lba: Long, count: Int): ByteArray {
            val out = ByteArray(count * blockSize)
            val off = (lba * blockSize).toInt()
            if (off < data.size) data.copyInto(out, 0, off, minOf(data.size, off + out.size))
            return out
        }
    }

    private fun u16(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(d: ByteArray, o: Int) = u16(d, o).toLong() or (u16(d, o + 2).toLong() shl 16)
    private fun put16(d: ByteArray, o: Int, v: Int) {
        d[o] = v.toByte(); d[o + 1] = (v shr 8).toByte()
    }
    private fun put32(d: ByteArray, o: Int, v: Long) {
        d[o] = v.toByte(); d[o + 1] = (v shr 8).toByte(); d[o + 2] = (v shr 16).toByte(); d[o + 3] = (v shr 24).toByte()
    }
    private fun put64(d: ByteArray, o: Int, v: Long) {
        for (i in 0..7) d[o + i] = (v shr (8 * i)).toByte()
    }
    private fun s(d: ByteArray, o: Int, v: String) {
        val b = v.toByteArray(Charsets.US_ASCII)
        b.copyInto(d, o)
    }
    private fun sector(lba: Int) = lba * block

    private fun longAd(d: ByteArray, o: Int, length: Long, lba: Long, partition: Int) {
        put32(d, o, length)
        put32(d, o + 4, lba)
        put16(d, o + 8, partition)
    }

    private fun fe(lba: Int, fileType: Int, infoLength: Long, allocationType: Int, ad: ByteArray) {
        val d = ByteArray(block)
        put16(d, 0, 261)
        d[27] = fileType.toByte()
        put16(d, 34, allocationType)
        put64(d, 56, infoLength)
        put32(d, 168, 0)
        put32(d, 172, ad.size.toLong())
        ad.copyInto(d, 176)
        d.copyInto(image, sector(lba))
    }

    private lateinit var image: ByteArray

    private fun build(): ByteArray {
        image = ByteArray(sectors * block)
        // Volume Recognition Sequence
        for ((i, id) in listOf("BEA01", "NSR03", "TEA01").withIndex()) {
            val d = ByteArray(block)
            s(d, 1, id)
            d.copyInto(image, sector(16 + i))
        }
        // Anchor Volume Descriptor Pointer (sector 256) -> VDS at 32
        run {
            val d = ByteArray(block)
            put16(d, 0, 2)
            put32(d, 16, 3L * block)
            put32(d, 20, 32)
            d.copyInto(image, sector(256))
        }
        // Partition Descriptor (sector 32)
        run {
            val d = ByteArray(block)
            put16(d, 0, 5)
            put16(d, 22, 0)
            put32(d, 188, partitionStart.toLong())
            put32(d, 192, 700)
            d.copyInto(image, sector(32))
        }
        // Logical Volume Descriptor (sector 33)
        run {
            val d = ByteArray(block)
            put16(d, 0, 6)
            put32(d, 212, block.toLong())
            // logical volume contents use: FSD at virtual block 10, map 1
            longAd(d, 248, block.toLong(), 10, 1)
            put32(d, 264, 70)
            put32(d, 268, 2)
            // Type 1 map: physical partition 0
            var o = 440
            d[o] = 1; d[o + 1] = 6
            put16(d, o + 2, 1)
            put16(d, o + 4, 0)
            o += 6
            // Type 2 map: virtual partition 0
            d[o] = 2; d[o + 1] = 64
            d[o + 4] = 0 // EntityID flags
            s(d, o + 5, "*UDF Virtual Partition")
            put16(d, o + 36, 1)
            put16(d, o + 38, 0)
            d.copyInto(image, sector(33))
        }
        // Terminating Descriptor (sector 34)
        run {
            val d = ByteArray(block)
            put16(d, 0, 8)
            d.copyInto(image, sector(34))
        }
        // File Set Descriptor: physical 357 (VAT[10] = 100)
        run {
            val d = ByteArray(block)
            put16(d, 0, 256)
            longAd(d, 400, block.toLong(), 11, 1)
            d.copyInto(image, sector(partitionStart + 100))
        }
        // Root directory ICB: physical 358 (VAT[11] = 101)
        run {
            val ad = ByteArray(16)
            longAd(ad, 0, block.toLong(), 12, 1)
            fe(partitionStart + 101, 4, block.toLong(), 1, ad)
        }
        // Directory data: physical 359 -> one FID "hello.txt" (ICB virtual 13)
        run {
            val d = ByteArray(block)
            put16(d, 0, 257)
            d[18] = 0
            d[19] = 10
            longAd(d, 20, block.toLong(), 13, 1)
            put16(d, 36, 0)
            d[38] = 8
            s(d, 39, "hello.txt")
            // second FID: inline.txt (embedded data)
            val o = 48
            put16(d, o, 257)
            d[o + 18] = 0
            d[o + 19] = 11
            longAd(d, o + 20, block.toLong(), 15, 1)
            put16(d, o + 36, 0)
            d[o + 38] = 8
            s(d, o + 39, "inline.txt")
            d.copyInto(image, sector(partitionStart + 102))
        }
        // File ICB: physical 360 (VAT[13] = 103)
        run {
            val ad = ByteArray(16)
            longAd(ad, 0, 5, 14, 1)
            fe(partitionStart + 103, 5, 5, 1, ad)
        }
        // File data: physical 361 (VAT[14] = 104)
        "hello".toByteArray(Charsets.US_ASCII).copyInto(image, sector(partitionStart + 104))
        // Embedded file ICB: physical 362 (VAT[15] = 105)
        fe(partitionStart + 105, 5, 6, 3, "inline".toByteArray(Charsets.US_ASCII))
        // VAT inode at the last recorded sector (1000), embedded
        run {
            val vat = ByteArray(152 + 16 * 4)
            put16(vat, 0, 152)
            put32(vat, 136, 1) // numFiles
            put32(vat, 140, 1) // numDirs
            put16(vat, 144, 0x0201)
            for (i in 0 until 16) put32(vat, 152 + i * 4, if (i in 10..15) (i - 10 + 100).toLong() else 0)
            fe(1000, 248, vat.size.toLong(), 3, vat)
        }
        return image
    }

    @Test
    fun readsVat20TreeAndFile() {
        val img = build()
        val reader = MemoryReader(img)
        val tree = UdfReader.read(reader, 1000, sectors.toLong())
        assertEquals(2, tree.children.size)
        val f = tree.children.first { it.name == "hello.txt" } as IsoFile
        assertEquals(5L, f.size)
        val out = ByteArrayOutputStream()
        DataReader(reader).copy(f, out)
        assertEquals("hello", out.toString(Charsets.US_ASCII.name()))
        val inline = tree.children.first { it.name == "inline.txt" } as IsoFile
        val inlineOut = ByteArrayOutputStream()
        DataReader(reader).copy(inline, inlineOut)
        assertEquals("inline", inlineOut.toString(Charsets.US_ASCII.name()))
    }
}