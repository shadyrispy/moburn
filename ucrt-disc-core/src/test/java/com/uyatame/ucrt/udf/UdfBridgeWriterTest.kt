package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import com.uyatame.ucrt.iso.BytesIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.IsoReader
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ISO9660 + UDF 1.02 桥接的测试。
 * 验证自己的 UdfReader / IsoReader 都能读到相同的文件内容，
 * 并确认 P0-4b 的布局（VRS 19-21、VDS 22..、AVDP 256、分区 257..）。
 */
class UdfBridgeWriterTest {
    private fun readAll(dev: SparseDiscDevice, f: IsoFile): ByteArray {
        val buf = ByteArrayOutputStream()
        DataReader(dev).copy(f, buf)
        return buf.toByteArray()
    }

    /** 大目录树超出 38..255 时，ISO 元数据应移到 UDF 分区内的数据之后 */
    @Test
    fun largeUdfRootDirectorySpansBlocks() {
        val out = File("build/tmp/bridge-large-udf-root.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val capacity = 16384L
        val root = IsoDir("", 0)
        val content = "x".toByteArray()
        for (i in 0 until 700) {
            val name = "file%04d-".format(i) + "a".repeat(34)
            root.add(IsoFile(name, 0, content.size.toLong(), BytesIsoSource(content)))
        }
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = capacity).use { dev ->
            UdfBridgeWriter.write(dev, "MOBURNLARGEROOT", UdfTimestamp(2026, 11, 29, 12, 0, 0), root)
            val uTree = UdfReader.read(dev, capacity - 1, capacity)
            assertEquals(700, uTree.children.size)
            val iTree = IsoReader.read(dev, 0)
            assertEquals(700, iTree.children.size)
            val f = uTree.children.first { it.name.startsWith("file0000-") } as IsoFile
            assertArrayEquals(content, readAll(dev, f))
        }
    }

    @Test
    fun largeTreeRelocatesIsoMetadataAfterUdfData() {
        val out = File("build/tmp/bridge-large-tree.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val capacity = 16384L
        val root = IsoDir("", 0)
        val content = "x".toByteArray()
        for (i in 0 until 4000) {
            val name = "file%04d-".format(i) + "a".repeat(34)
            root.add(IsoFile(name, 0, content.size.toLong(), BytesIsoSource(content)))
        }
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = capacity).use { dev ->
            UdfBridgeWriter.write(dev, "MOBURNBIGTREE", UdfTimestamp(2026, 11, 28, 12, 0, 0), root)

            val pvd = dev.read(UdfBridgeWriter.ISO_PVD_LBA, 1)
            fun u32(off: Int): Long =
                (pvd[off].toLong() and 0xFF) or ((pvd[off + 1].toLong() and 0xFF) shl 8) or
                    ((pvd[off + 2].toLong() and 0xFF) shl 16) or ((pvd[off + 3].toLong() and 0xFF) shl 24)
            val isoPathLba = u32(140)
            assertTrue("ISO 路径表应移到分区内: $isoPathLba", isoPathLba > UdfBridgeWriter.AVDP_LBA)

            val iTree = IsoReader.read(dev, 0)
            assertEquals(4000, iTree.children.size)
            val iFile = iTree.children.first { it.name.startsWith("file0000-") } as IsoFile
            assertArrayEquals(content, readAll(dev, iFile))

            val uTree = UdfReader.read(dev, capacity - 1, capacity)
            assertEquals(4000, uTree.children.size)
            val uFile = uTree.children.first { it.name.startsWith("file0000-") } as IsoFile
            assertArrayEquals(content, readAll(dev, uFile))
        }
    }

    @Test
    fun rootFileIsReadableByBothReadersWithSharedExtent() {
        val out = File("build/tmp/bridge-udf102.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val content = "bridge shared extent\n".toByteArray()
        val root = IsoDir("", 0)
        root.add(IsoFile("test.txt", 0, content.size.toLong(), BytesIsoSource(content)))

        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
            UdfBridgeWriter.write(dev, "MOBURNBRIDGE", UdfTimestamp(2026, 11, 28, 12, 0, 0), root)

            assertEquals("1.02", UdfReader.detect(dev, 4096))

            // UDF 一侧
            val uTree = UdfReader.read(dev, 4095, 4096)
            val uFile = uTree.children.single() as IsoFile
            assertEquals("test.txt", uFile.name)
            assertEquals(content.size.toLong(), uFile.size)
            assertArrayEquals(content, readAll(dev, uFile))
            val udfExtent = uFile.extents?.single()?.lba ?: error("没有 UDF extent")
            assertTrue("文件数据应位于分区内: $udfExtent", udfExtent >= UdfBridgeWriter.PARTITION_START)

            // ISO 一侧
            val iTree = IsoReader.read(dev, 0)
            val iFile = iTree.children.single() as IsoFile
            assertEquals("test.txt", iFile.name)
            assertEquals(content.size.toLong(), iFile.size)
            assertArrayEquals(content, readAll(dev, iFile))

            // 共享 extent: ISO 的目录记录指向与 UDF 相同的绝对 LBA
            assertEquals(udfExtent, iFile.extent)
        }
    }

    @Test
    fun directoryTreeIsReadableByBothReaders() {
        val out = File("build/tmp/bridge-udf102-tree.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val rootContent = "root file\n".toByteArray()
        val secondContent = "second file\n".toByteArray()
        val root = IsoDir("", 0)
        val dir = IsoDir("dir", 0)
        val empty = IsoDir("empty", 0)
        dir.add(IsoFile("second.txt", 0, secondContent.size.toLong(), BytesIsoSource(secondContent)))
        root.add(dir)
        root.add(empty)
        root.add(IsoFile("root.txt", 0, rootContent.size.toLong(), BytesIsoSource(rootContent)))
        root.add(IsoFile("empty.bin", 0, 0, BytesIsoSource(ByteArray(0))))

        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 8192).use { dev ->
            UdfBridgeWriter.write(dev, "MOBURN", UdfTimestamp(2026, 11, 28, 12, 30, 0), root)

            assertEquals("1.02", UdfReader.detect(dev, 8192))

            val uTree = UdfReader.read(dev, 8191, 8192)
            assertEquals(setOf("dir", "empty", "root.txt", "empty.bin"), uTree.children.map { it.name }.toSet())
            val uDir = uTree.children.first { it.name == "dir" } as IsoDir
            assertEquals(setOf("second.txt"), uDir.children.map { it.name }.toSet())
            assertArrayEquals(rootContent, readAll(dev, uTree.children.first { it.name == "root.txt" } as IsoFile))
            assertArrayEquals(secondContent, readAll(dev, uDir.children.first { it.name == "second.txt" } as IsoFile))
            assertTrue((uTree.children.first { it.name == "empty" } as IsoDir).children.isEmpty())
            assertEquals(0L, (uTree.children.first { it.name == "empty.bin" } as IsoFile).size)

            val iTree = IsoReader.read(dev, 0)
            assertEquals(setOf("dir", "empty", "root.txt", "empty.bin"), iTree.children.map { it.name }.toSet())
            val iDir = iTree.children.first { it.name == "dir" } as IsoDir
            assertEquals(setOf("second.txt"), iDir.children.map { it.name }.toSet())
            assertArrayEquals(rootContent, readAll(dev, iTree.children.first { it.name == "root.txt" } as IsoFile))
            assertArrayEquals(secondContent, readAll(dev, iDir.children.first { it.name == "second.txt" } as IsoFile))
            assertTrue((iTree.children.first { it.name == "empty" } as IsoDir).children.isEmpty())

            // 共享 extent（嵌套的文件也是相同 LBA）
            val uRoot = (uTree.children.first { it.name == "root.txt" } as IsoFile).extents!!.single().lba
            val iRoot = (iTree.children.first { it.name == "root.txt" } as IsoFile).extent
            assertEquals(uRoot, iRoot)
            val uSecond = (uDir.children.first { it.name == "second.txt" } as IsoFile).extents!!.single().lba
            val iSecond = (iDir.children.first { it.name == "second.txt" } as IsoFile).extent
            assertEquals(uSecond, iSecond)
        }
    }

    @Test
    fun layoutFollowsBridgeConvention() {
        val out = File("build/tmp/bridge-udf102-layout.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val content = "layout check\n".toByteArray()
        val root = IsoDir("", 0)
        root.add(IsoFile("test.txt", 0, content.size.toLong(), BytesIsoSource(content)))

        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
            UdfBridgeWriter.write(dev, "MOBURN", UdfTimestamp(2026, 11, 28, 13, 0, 0), root)

            fun sector(lba: Long): ByteArray = dev.read(lba, 1)

            // ISO9660: PVD 16 / Joliet SVD 17 / terminator 18
            val pvd = sector(UdfBridgeWriter.ISO_PVD_LBA)
            assertEquals(1, pvd[0].toInt())
            assertEquals("CD001", String(pvd, 1, 5, Charsets.US_ASCII))
            val svd = sector(UdfBridgeWriter.JOLIET_SVD_LBA)
            assertEquals(2, svd[0].toInt())
            assertEquals("CD001", String(svd, 1, 5, Charsets.US_ASCII))
            assertEquals("%/E", String(svd, 88, 3, Charsets.US_ASCII))
            val term = sector(UdfBridgeWriter.ISO_TERMINATOR_LBA)
            assertEquals(255, term[0].toInt() and 0xFF)
            assertEquals("CD001", String(term, 1, 5, Charsets.US_ASCII))

            // UDF VRS: 19..21
            assertEquals("BEA01", String(sector(UdfBridgeWriter.VRS_LBA), 1, 5, Charsets.US_ASCII))
            assertEquals("NSR02", String(sector(UdfBridgeWriter.VRS_LBA + 1), 1, 5, Charsets.US_ASCII))
            assertEquals("TEA01", String(sector(UdfBridgeWriter.VRS_LBA + 2), 1, 5, Charsets.US_ASCII))

            // UDF VDS: 22..28（PVD / IUVD / PD / LVD / USD / TD / LVID）
            // tag id: PVD=1, IUVD=4, PD=5, LVD=6, USD=7, TD=8, LVID=9
            assertEquals(1L, u16(sector(UdfBridgeWriter.UDF_VDS_LBA)))
            assertEquals(4L, u16(sector(UdfBridgeWriter.UDF_VDS_LBA + 1)))
            val pd = sector(UdfBridgeWriter.UDF_VDS_LBA + 2)
            assertEquals(5L, u16(pd))
            assertEquals(257L, le32(pd, 188)) // partition starting location
            assertEquals(6L, u16(sector(UdfBridgeWriter.UDF_VDS_LBA + 3)))
            assertEquals(7L, u16(sector(UdfBridgeWriter.UDF_VDS_LBA + 4)))
            assertEquals(8L, u16(sector(UdfBridgeWriter.UDF_VDS_LBA + 5)))
            assertEquals(9L, u16(sector(UdfBridgeWriter.UDF_VDS_LBA + 6)))

            // AVDP: 256（main VDS 从 22 起共 234 个扇区 = 479232 字节）
            val avdp = sector(UdfBridgeWriter.AVDP_LBA)
            assertEquals(2L, u16(avdp))
            assertEquals(234L * 2048, le32(avdp, 16))
            assertEquals(22L, le32(avdp, 20))
            // 末尾的 AVDP 也能读到
            assertEquals(2L, u16(sector(4095)))

            // ISO 的根目录位于保留区 38..255 内
            val rootExtent = le32(pvd, 158)
            assertTrue("ISO root dir in reserved area: $rootExtent", rootExtent in 38..255)
            // 路径表也在保留区内
            val pathL = le32(pvd, 140)
            assertTrue("path table in reserved area: $pathL", pathL in 38..255)
        }
    }

    private fun u16(d: ByteArray, off: Int = 0): Long =
        (d[off].toLong() and 0xFF) or ((d[off + 1].toLong() and 0xFF) shl 8)

    private fun le32(d: ByteArray, off: Int): Long =
        (d[off].toLong() and 0xFF) or
            ((d[off + 1].toLong() and 0xFF) shl 8) or
            ((d[off + 2].toLong() and 0xFF) shl 16) or
            ((d[off + 3].toLong() and 0xFF) shl 24)
}
