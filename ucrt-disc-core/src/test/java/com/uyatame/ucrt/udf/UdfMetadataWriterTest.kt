package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import com.uyatame.ucrt.iso.BytesIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 UDF 2.50/2.60 的 Metadata Partition 镜像能被自己的读取器读出。
 * macOS 的 fsck_udf 无法校验 Metadata Partition，因此以 UdfReader 为基准进行校验。
 */
class UdfMetadataWriterTest {
    private fun newDevice(out: File, capacity: Long = 4096): SparseDiscDevice =
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = capacity)

    @Test
    fun udf250VolumeWithFileIsReadable() {
        val out = File("build/tmp/meta-udf250.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)
        val content = "hello UDF metadata partition\n".toByteArray()
        newDevice(out).use { dev ->
            UdfMetadataWriter.write(
                dev, "MOBURN250", ts,
                listOf(UdfMetadataFileEntry("hello.txt", content)),
                UdfRevision.UDF_2_50,
            )
            assertEquals("2.50", UdfReader.detect(dev, 4096))
            val tree = UdfReader.read(dev, 4095, 4096)
            assertEquals(1, tree.children.size)
            val f = tree.children.single() as IsoFile
            assertEquals("hello.txt", f.name)
            assertEquals(content.size.toLong(), f.size)
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(f, buf)
            assertArrayEquals(content, buf.toByteArray())
        }
    }

    @Test
    fun udf260VolumeWithFileIsReadable() {
        val out = File("build/tmp/meta-udf260.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)
        val content = "hello UDF 2.60\n".toByteArray()
        newDevice(out).use { dev ->
            UdfMetadataWriter.write(
                dev, "MOBURN260", ts,
                listOf(UdfMetadataFileEntry("hello.txt", content)),
                UdfRevision.UDF_2_60,
            )
            assertEquals("2.60", UdfReader.detect(dev, 4096))
            val tree = UdfReader.read(dev, 4095, 4096)
            val f = tree.children.first { it.name == "hello.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(f, buf)
            assertArrayEquals(content, buf.toByteArray())
        }
    }

    @Test
    fun multiExtentFileInMetadataPartitionIsReadable() {
        val out = File("build/tmp/meta-udf250-multiextent.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)
        val content = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val root = IsoDir("", 0)
        root.add(IsoFile("large.bin", 0, content.size.toLong(), BytesIsoSource(content)))
        newDevice(out, capacity = 8192).use { dev ->
            UdfMetadataWriter.writeTree(
                dev, "MOBURN250", ts, root,
                UdfRevision.UDF_2_50,
                maxExtentBytes = 1024 * 1024 + 123,
            )
            val tree = UdfReader.read(dev, 8191, 8192)
            val file = tree.children.single { it.name == "large.bin" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(file, buf)
            assertArrayEquals(content, buf.toByteArray())
        }
    }

    @Test
    fun nestedDirectoriesAndEmptyNodesAreReadable() {
        val out = File("build/tmp/meta-udf250-tree.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)
        val root = IsoDir("", 0)
        val dir = IsoDir("dir", 0)
        val empty = IsoDir("empty", 0)
        dir.add(IsoFile("second.txt", 0, 12, BytesIsoSource("second file\n".toByteArray())))
        root.add(dir)
        root.add(empty)
        root.add(IsoFile("root.txt", 0, 5, BytesIsoSource("root\n".toByteArray())))
        root.add(IsoFile("empty.bin", 0, 0, BytesIsoSource(ByteArray(0))))

        newDevice(out, 8192).use { dev ->
            UdfMetadataWriter.writeTree(dev, "MOBURN", ts, root, UdfRevision.UDF_2_50)
            assertEquals("2.50", UdfReader.detect(dev, 8192))
            val tree = UdfReader.read(dev, 8191, 8192)
            assertEquals(setOf("dir", "empty", "root.txt", "empty.bin"), tree.children.map { it.name }.toSet())
            val dirNode = tree.children.first { it.name == "dir" } as IsoDir
            assertEquals(setOf("second.txt"), dirNode.children.map { it.name }.toSet())
            val second = dirNode.children.first { it.name == "second.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(second, buf)
            assertArrayEquals("second file\n".toByteArray(), buf.toByteArray())
            val rootTxt = tree.children.first { it.name == "root.txt" } as IsoFile
            val buf2 = ByteArrayOutputStream()
            DataReader(dev).copy(rootTxt, buf2)
            assertArrayEquals("root\n".toByteArray(), buf2.toByteArray())
            assertTrue((tree.children.first { it.name == "empty" } as IsoDir).children.isEmpty())
            assertEquals(0L, (tree.children.first { it.name == "empty.bin" } as IsoFile).size)
        }
    }

    @Test
    fun largeRootDirectorySpansMetadataBlocks() {
        val out = File("build/tmp/meta-udf250-large.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val capacity = 8192L
        val entries = (0 until 900).map {
            UdfMetadataFileEntry("file%04d-".format(it) + "a".repeat(34), byteArrayOf(1))
        }
        newDevice(out, capacity).use { dev ->
            UdfMetadataWriter.write(
                dev, "MOBURNLARGEMETA", UdfTimestamp(2026, 11, 28, 12, 0, 0),
                entries, UdfRevision.UDF_2_50,
            )
            val tree = UdfReader.read(dev, capacity - 1, capacity)
            assertEquals(900, tree.children.size)
            val f = tree.children.first { it.name.startsWith("file0000-") } as IsoFile
            assertEquals(1L, f.size)
        }
    }

    /** 验证 Metadata Partition 的结构本身（映射、Metadata File、Mirror File） */
    @Test
    fun metadataStructuresAreWrittenAsPlanned() {
        val out = File("build/tmp/meta-udf250-layout.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)
        val content = "layout probe\n".toByteArray()
        newDevice(out, 4096).use { dev ->
            UdfMetadataWriter.write(
                dev, "LAYOUT", ts,
                listOf(UdfMetadataFileEntry("probe.txt", content)),
                UdfRevision.UDF_2_50,
            )
            val sector = { lba: Long -> dev.read(lba, 1) }
            val u16 = { d: ByteArray, off: Int ->
                (d[off].toInt() and 0xFF) or ((d[off + 1].toInt() and 0xFF) shl 8)
            }
            val u32 = { d: ByteArray, off: Int ->
                (d[off].toLong() and 0xFF) or ((d[off + 1].toLong() and 0xFF) shl 8) or
                    ((d[off + 2].toLong() and 0xFF) shl 16) or ((d[off + 3].toLong() and 0xFF) shl 24)
            }

            // VRS 为 NSR03
            assertEquals("NSR03", String(sector(17), 1, 5, Charsets.US_ASCII))

            val lvd = sector(22)
            assertEquals(6, u16(lvd, 0)) // LVD tag
            assertEquals(70, u32(lvd, 264).toInt()) // 映射区域的长度
            assertEquals(2, u32(lvd, 268).toInt()) // 映射的数量
            // Logical Volume Contents Use 的 FSD long_ad 指向 partition 1
            assertEquals(2048, u32(lvd, 248).toInt())
            assertEquals(0, u32(lvd, 252).toInt())
            assertEquals(1, u16(lvd, 256))

            // Type 1 映射
            assertEquals(1, lvd[440].toInt())
            assertEquals(6, lvd[441].toInt())
            assertEquals(0, u16(lvd, 444)) // partition number

            // Type 2 Metadata Partition 映射
            val m = 446
            assertEquals(2, lvd[m].toInt())
            assertEquals(64, lvd[m + 1].toInt())
            // 标识符为 EntityID (regid) 格式: flags 1 字节 + identifier 23 字节 + suffix 8 字节
            assertEquals(0, lvd[m + 4].toInt())
            val ident = String(lvd, m + 5, 23, Charsets.US_ASCII).trimEnd('\u0000')
            assertEquals("*UDF Metadata Partition", ident)
            assertEquals(0x50, lvd[m + 28].toInt()) // UDF revision minor
            assertEquals(0x02, lvd[m + 29].toInt()) // UDF revision major
            val metaFileBlock = u32(lvd, m + 40).toInt()
            val mirrorBlock = u32(lvd, m + 44).toInt()
            val bitmapBlock = u32(lvd, m + 48).toInt() // Metadata Bitmap File
            assertTrue(bitmapBlock > mirrorBlock)
            assertEquals(32, u32(lvd, m + 52).toInt()) // allocation unit size
            assertEquals(0, u16(lvd, m + 56)) // alignment unit size

            // 元数据块 0 是 FSD、1 是根 EFE。根 ICB 位于 partition 1。
            val partitionStart = u32(sector(21), 188).toInt() // PD 的 start location
            val metaContentLba = { partRel: Long -> partitionStart + partRel }
            // Metadata File 的 EFE（file type 250）
            val metaEfe = sector(metaContentLba(metaFileBlock.toLong()))
            assertEquals(266, u16(metaEfe, 0))
            assertEquals(250, metaEfe[27].toInt() and 0xFF)
            val adLen = u32(metaEfe, 212).toInt()
            assertEquals(16, adLen)
            // allocation 的 long_ad 指向 partition 0
            assertEquals(0, u16(metaEfe, 216 + 8))
            val extentLen = u32(metaEfe, 216).toInt()
            val extentBlock = u32(metaEfe, 216 + 4).toInt()
            assertTrue(extentLen > 0 && extentBlock > mirrorBlock)
            // Mirror File 的 EFE（file type 251）指向另一段等长 extent
            val mirrorEfe = sector(metaContentLba(mirrorBlock.toLong()))
            assertEquals(266, u16(mirrorEfe, 0))
            assertEquals(251, mirrorEfe[27].toInt() and 0xFF)
            assertEquals(extentLen, u32(mirrorEfe, 216).toInt())
            val mirrorExtentBlock = u32(mirrorEfe, 216 + 4).toInt()
            assertTrue(mirrorExtentBlock > extentBlock)

            // 两段元数据 extent 的开头都是同一份 FSD（tag 256）
            val fsd = sector(metaContentLba(extentBlock.toLong()))
            assertEquals(256, u16(fsd, 0))
            assertEquals(1, u16(fsd, 408)) // 根 ICB 位于 partition 1
            val mirrorFsd = sector(metaContentLba(mirrorExtentBlock.toLong()))
            assertArrayEquals(fsd, mirrorFsd)

            // Metadata Bitmap File 的 EFE（file type 252）与位图数据
            val bitmapEfe = sector(metaContentLba(bitmapBlock.toLong()))
            assertEquals(266, u16(bitmapEfe, 0))
            assertEquals(252, bitmapEfe[27].toInt() and 0xFF)
            val bitmapDataBlock = u32(bitmapEfe, 216 + 4).toInt()
            val bitmapBytes = u32(bitmapEfe, 216).toInt()
            assertTrue(bitmapBytes > 0)
            val bitmapData = sector(metaContentLba(bitmapDataBlock.toLong()))
            assertTrue(bitmapData[0].toInt() and 1 != 0) // 元数据 block 0 已用
        }
    }
}
