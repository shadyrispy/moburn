package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import com.uyatame.ucrt.iso.BytesIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验证 [UdfVatWriter] 生成的 Virtual Partition (VAT) 镜像能被自己的
 * 读取器（[UdfReader]）读出。同时固定布局（Type 2 映射、VAT inode、VAT 条目）。
 */
class UdfVatWriterTest {
    private val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)

    private fun device(name: String, sectors: Long = 4096L): SparseDiscDevice {
        val f = File("build/tmp/$name")
        f.parentFile?.mkdirs()
        if (f.exists()) f.delete()
        return SparseDiscDevice(f, blockSize = 2048, capacitySectors = sectors)
    }

    private fun readAll(dev: SparseDiscDevice, f: IsoFile): ByteArray {
        val out = ByteArrayOutputStream()
        DataReader(dev).copy(f, out)
        return out.toByteArray()
    }

    private fun u16(d: ByteArray, o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(d: ByteArray, o: Int) = u16(d, o).toLong() or (u16(d, o + 2).toLong() shl 16)

    private fun rootWith(vararg files: Pair<String, ByteArray>): IsoDir {
        val root = IsoDir("", 0)
        for ((name, data) in files) {
            root.add(IsoFile(name, 0, data.size.toLong(), BytesIsoSource(data)))
        }
        return root
    }

    @Test
    fun vatImageWithFileIsReadable() {
        device("vat-1.iso").use { dev ->
            val content = "hello VAT!\n".toByteArray()
            val result = UdfVatWriter.write(dev, "MOBURN", ts, rootWith("hello.txt" to content))
            assertEquals("2.01", UdfReader.detect(dev, dev.capacitySectors))
            val tree = UdfReader.read(dev, result.lastRecordedLba, dev.capacitySectors)
            assertEquals(listOf("hello.txt"), tree.children.map { it.name })
            val f = tree.children.single() as IsoFile
            assertEquals(content.size.toLong(), f.size)
            assertTrue(readAll(dev, f).contentEquals(content))
        }
    }

    @Test
    fun largeRootDirectorySpansVatBlocks() {
        device("vat-large.iso", sectors = 4096).use { dev ->
            val root = IsoDir("", 0)
            for (i in 0 until 600) {
                val name = "file%04d-".format(i) + "a".repeat(34)
                root.add(IsoFile(name, 0, 1, BytesIsoSource(byteArrayOf(1))))
            }
            val result = UdfVatWriter.write(dev, "MOBURNVATLARGE", ts, root)
            val tree = UdfReader.read(dev, result.lastRecordedLba, dev.capacitySectors)
            assertEquals(600, tree.children.size)
            val f = tree.children.first { it.name.startsWith("file0000-") } as IsoFile
            assertTrue(readAll(dev, f).contentEquals(byteArrayOf(1)))
        }
    }

    @Test
    fun vatImageWithNestedDirsAndEmptyFileIsReadable() {
        device("vat-tree.iso").use { dev ->
            val root = IsoDir("", 0)
            val docs = IsoDir("docs", 0)
            docs.add(IsoFile("sub.txt", 0, 7, BytesIsoSource("inside\n".toByteArray())))
            root.add(docs)
            root.add(IsoDir("empty", 0))
            root.add(IsoFile("root.txt", 0, 5, BytesIsoSource("root\n".toByteArray())))
            root.add(IsoFile("empty.bin", 0, 0, BytesIsoSource(ByteArray(0))))
            val result = UdfVatWriter.write(dev, "MOBURN", ts, root)
            val tree = UdfReader.read(dev, result.lastRecordedLba, dev.capacitySectors)
            assertEquals(setOf("docs", "empty", "root.txt", "empty.bin"), tree.children.map { it.name }.toSet())
            val sub = (tree.children.first { it.name == "docs" } as IsoDir).children.single() as IsoFile
            assertTrue(readAll(dev, sub).contentEquals("inside\n".toByteArray()))
            assertTrue(readAll(dev, tree.children.first { it.name == "root.txt" } as IsoFile)
                .contentEquals("root\n".toByteArray()))
            assertEquals(0L, (tree.children.first { it.name == "empty.bin" } as IsoFile).size)
            assertTrue((tree.children.first { it.name == "empty" } as IsoDir).children.isEmpty())
        }
    }

    @Test
    fun vatLayoutHasVirtualPartitionMapAndVatInode() {
        device("vat-layout.iso").use { dev ->
            val result = UdfVatWriter.write(
                dev, "MOBURN", ts,
                rootWith("hello.txt" to "hello VAT!\n".toByteArray()),
            )

            // LVD (sector 22) 中有 Type 1 + Type 2 (*UDF Virtual Partition) 两个映射
            val lvd = dev.read(22, 1)
            assertEquals(6, u16(lvd, 0))
            assertEquals(70L, u32(lvd, 264))
            assertEquals(2L, u32(lvd, 268))
            assertEquals(2, lvd[446].toInt())
            assertEquals(64, lvd[447].toInt())
            val ident = String(lvd, 450, 32, Charsets.US_ASCII)
            assertTrue("*UDF Virtual Partition" in ident)
            // Type 2 映射的「VAT 字节数」(头部 152 + 条目 5 × 4)
            assertEquals(172L, u32(lvd, 486))

            // LVD 的 FSD 引用指向虚拟分区 (映射 1) 的虚拟块 0
            assertEquals(0L, u32(lvd, 252))
            assertEquals(1, u16(lvd, 256))

            // 最后记录的块中有 VAT inode (文件类型 248、内嵌)
            val sector = dev.read(result.lastRecordedLba, 1)
            assertEquals(266, u16(sector, 0)) // UDF 2.01 所以是 Extended File Entry
            assertEquals(248, sector[27].toInt() and 0xFF) // 文件类型 = VAT
            val vatSize = u32(sector, 212).toInt()
            assertEquals(152 + result.vatEntries * 4, vatSize)
            val vat = sector.copyOfRange(216, 216 + vatSize)
            assertEquals(152, u16(vat, 0))

            // 单文件的目录树: FSD / 根 FE / 根数据 / 文件 FE / 文件数据
            assertEquals(5, result.vatEntries)
            assertEquals(0L, u32(vat, 152)) // 虚拟 0 (FSD) → 物理 0
            assertEquals(2L, u32(vat, 156)) // 虚拟 1 (根 FE) → 物理 2
            assertEquals(3L, u32(vat, 160)) // 虚拟 2 (根数据) → 物理 3
            assertEquals(4L, u32(vat, 164)) // 虚拟 3 (文件 FE) → 物理 4
            assertEquals(5L, u32(vat, 168)) // 虚拟 4 (文件数据) → 物理 5
        }
    }

    @Test
    fun appendFilesProducesReadableSecondImage() {
        device("vat-append-src.iso").use { src ->
            val first = UdfVatWriter.write(
                src, "MOBURN", ts,
                rootWith(
                    "a.txt" to "first file\n".toByteArray(),
                ),
            )
            val tree1 = UdfReader.read(src, first.lastRecordedLba, src.capacitySectors)
            assertEquals(listOf("a.txt"), tree1.children.map { it.name })

            device("vat-append-dst.iso").use { dst ->
                val second = UdfVatWriter.appendFiles(
                    source = src,
                    sourceTree = tree1,
                    device = dst,
                    volumeId = "MOBURN",
                    timestamp = ts,
                    newFiles = listOf(
                        "b.txt" to "second file\n".toByteArray(),
                        "docs/new.txt" to "new doc\n".toByteArray(),
                    ),
                )
                assertEquals("2.01", UdfReader.detect(dst, dst.capacitySectors))
                assertTrue(second.vatEntries > first.vatEntries)

                val tree2 = UdfReader.read(dst, second.lastRecordedLba, dst.capacitySectors)
                assertEquals(setOf("a.txt", "b.txt", "docs"), tree2.children.map { it.name }.toSet())
                assertTrue(readAll(dst, tree2.children.first { it.name == "a.txt" } as IsoFile)
                    .contentEquals("first file\n".toByteArray()))
                assertTrue(readAll(dst, tree2.children.first { it.name == "b.txt" } as IsoFile)
                    .contentEquals("second file\n".toByteArray()))
                val docs = tree2.children.first { it.name == "docs" } as IsoDir
                assertEquals(setOf("new.txt"), docs.children.map { it.name }.toSet())
                assertTrue(readAll(dst, docs.children.single() as IsoFile)
                    .contentEquals("new doc\n".toByteArray()))
            }
        }
    }
}
