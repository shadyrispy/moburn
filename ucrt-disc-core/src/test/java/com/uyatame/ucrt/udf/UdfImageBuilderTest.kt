package com.uyatame.ucrt.udf

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import com.uyatame.ucrt.iso.BytesIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import com.uyatame.ucrt.iso.IsoNode
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证 UDF 1.02 的最小镜像能被自己的读取器读出。 */
class UdfImageBuilderTest {
    @Test
    fun feObjectSizeUsesLogicalBlocks() {
        val out = File("build/tmp/min-udf102-objectsize.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val content = "hello UDF builder\n".toByteArray()
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
            UdfImageBuilder.write(dev, "MOBURN", UdfTimestamp(2026, 11, 29, 10, 45, 0), listOf(UdfImageFile("test.txt", content)))
            // 找到普通文件的 FE（tag 261、file type 5），验证 objectSize 是逻辑块数。
            var checked = false
            for (lba in 0 until dev.capacitySectors) {
                val d = dev.read(lba, 1)
                val tag = (d[0].toInt() and 0xFF) or ((d[1].toInt() and 0xFF) shl 8)
                if (tag == 261 && (d[16 + 11].toInt() and 0xFF) == 5) {
                    val objectSize = java.nio.ByteBuffer.wrap(d, 64, 8)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN).long
                    assertEquals(((content.size + 2047) / 2048).toLong(), objectSize)
                    checked = true
                    break
                }
            }
            assertTrue(checked)
        }
    }

    @Test
    fun largeRootDirectorySpansBlocks() {
        val out = File("build/tmp/min-udf102-large.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val capacity = 4096L
        val root = IsoDir("")
        for (i in 0 until 700) {
            val name = "file%04d-".format(i) + "a".repeat(34)
            root.add(IsoFile(name, 0, 1, BytesIsoSource(byteArrayOf(1))))
        }
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = capacity).use { dev ->
            UdfImageBuilder.writeTree(dev, "MOBURNLARGE", UdfTimestamp(2026, 11, 28, 10, 45, 0), root)
            val tree = UdfReader.read(dev, capacity - 1, capacity)
            assertEquals(700, tree.children.size)
        }
    }

    @Test
    fun volumeWithFileIsReadable() {
        val out = File("build/tmp/min-udf102.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 10, 45, 0)
        val content = "hello UDF builder\n".toByteArray()
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
            UdfImageBuilder.write(dev, "MOBURN", ts, listOf(UdfImageFile("test.txt", content)))
            assertEquals("1.02", UdfReader.detect(dev, 4096))
            val tree = UdfReader.read(dev, 4095, 4096)
            assertEquals(1, tree.children.size)
            val f = tree.children.single() as IsoFile
            assertEquals("test.txt", f.name)
            assertEquals(content.size.toLong(), f.size)
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(f, buf)
            assertArrayEquals(content, buf.toByteArray())
            assertTrue(out.length() > 0)
        }
    }

    @Test
    fun unicodeNameAndEmptyFileAreReadable() {
        val out = File("build/tmp/min-udf102-unicode.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 10, 45, 0)
        val content = byteArrayOf(1, 2, 3)
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
            UdfImageBuilder.write(
                dev,
                "MOBURN",
                ts,
                listOf(
                    UdfImageFile("中文名.txt", content),
                    UdfImageFile("empty.bin", ByteArray(0)),
                ),
            )
            val tree = UdfReader.read(dev, 4095, 4096)
            assertEquals(setOf("中文名.txt", "empty.bin"), tree.children.map { it.name }.toSet())
            val unicode = tree.children.first { it.name == "中文名.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(unicode, buf)
            assertArrayEquals(content, buf.toByteArray())
            assertEquals(0L, (tree.children.first { it.name == "empty.bin" } as IsoFile).size)
        }
    }

    @Test
    fun udf201UsesExtendedFileEntry() {
        val out = File("build/tmp/min-udf201.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 11, 0, 0)
        val content = "UDF 2.01\n".toByteArray()
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
            UdfImageBuilder.write(
                dev, "MOBURN201", ts,
                listOf(UdfImageFile("hello.txt", content)),
                UdfRevision.UDF_2_01,
            )
            assertEquals("2.01", UdfReader.detect(dev, 4096))
            val tree = UdfReader.read(dev, 4095, 4096)
            val f = tree.children.first { it.name == "hello.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(f, buf)
            assertArrayEquals(content, buf.toByteArray())
        }
    }

    @Test
    fun udf250And260UseExtendedFileEntry() {
        val content = "high revision\n".toByteArray()
        for ((rev, name) in listOf(UdfRevision.UDF_2_50 to "2.50", UdfRevision.UDF_2_60 to "2.60")) {
            val out = File("build/tmp/min-udf-${name.replace(".", "")}.iso")
            out.parentFile?.mkdirs()
            if (out.exists()) out.delete()
            val ts = UdfTimestamp(2026, 11, 28, 11, 0, 0)
            SparseDiscDevice(out, blockSize = 2048, capacitySectors = 4096).use { dev ->
                UdfImageBuilder.write(
                    dev, "MOBURN$name", ts,
                    listOf(UdfImageFile("hello.txt", content)),
                    rev,
                )
                assertEquals(name, UdfReader.detect(dev, 4096))
                val tree = UdfReader.read(dev, 4095, 4096)
                val f = tree.children.first { it.name == "hello.txt" } as IsoFile
                val buf = ByteArrayOutputStream()
                DataReader(dev).copy(f, buf)
                assertArrayEquals(content, buf.toByteArray())
            }
        }
    }

    @Test
    fun udf250SupportsNestedDirectories() {
        val out = File("build/tmp/min-udf250-tree.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 11, 0, 0)
        val root = IsoDir("", 0)
        val dir = IsoDir("dir", 0)
        dir.add(IsoFile("a.txt", 0, 2, BytesIsoSource("a\n".toByteArray())))
        root.add(dir)
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 8192).use { dev ->
            UdfImageBuilder.writeTree(dev, "MOBURN250", ts, root, UdfRevision.UDF_2_50)
            val tree = UdfReader.read(dev, 8191, 8192)
            val d = tree.children.first { it.name == "dir" } as IsoDir
            assertEquals(setOf("a.txt"), d.children.map { it.name }.toSet())
        }
    }

    @Test
    fun multiExtentFileIsReadable() {
        val out = File("build/tmp/min-udf-multiextent.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 12, 0, 0)
        val content = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val root = IsoDir("", 0)
        root.add(IsoFile("large.bin", 0, content.size.toLong(), BytesIsoSource(content)))
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 8192).use { dev ->
            UdfImageBuilder.writeTree(
                dev, "MOBURN", ts, root,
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
    fun nestedDirectoriesAndEmptyDirectoryAreReadable() {
        val out = File("build/tmp/min-udf102-tree.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val ts = UdfTimestamp(2026, 11, 28, 10, 45, 0)
        val root = IsoDir("", 0)
        val dir = IsoDir("dir", 0)
        val empty = IsoDir("empty", 0)
        dir.add(IsoFile("second.txt", 0, 12, BytesIsoSource("second file\n".toByteArray())))
        root.add(dir)
        root.add(empty)
        root.add(IsoFile("root.txt", 0, 5, BytesIsoSource("root\n".toByteArray())))

        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 8192).use { dev ->
            UdfImageBuilder.writeTree(dev, "MOBURN", ts, root)
            val tree = UdfReader.read(dev, 8191, 8192)
            assertEquals(setOf("dir", "empty", "root.txt"), tree.children.map { it.name }.toSet())
            val dirNode = tree.children.first { it.name == "dir" } as IsoDir
            assertEquals(setOf("second.txt"), dirNode.children.map { it.name }.toSet())
            val second = dirNode.children.first { it.name == "second.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(second, buf)
            assertArrayEquals("second file\n".toByteArray(), buf.toByteArray())
            assertTrue((tree.children.first { it.name == "empty" } as IsoDir).children.isEmpty())
        }
    }
}