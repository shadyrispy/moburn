package com.uyatame.ucrt.hfs

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SectorReader
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HfsReaderTest {
    private class ImageReader(private val file: File) : SectorReader, AutoCloseable {
        override val blockSize = 2048
        private val raf = RandomAccessFile(file, "r")
        override fun read(lba: Long, count: Int): ByteArray {
            val out = ByteArray(count * blockSize)
            raf.seek(lba * blockSize)
            var got = 0
            while (got < out.size) {
                val n = raf.read(out, got, out.size - got)
                if (n < 0) break
                got += n
            }
            return out
        }
        override fun close() = raf.close()
    }

    @Test
    fun exposesResourceForkAsSidecar() {
        val f = File("src/test/resources/hfs/hfs_rsrc.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            val tree = HfsReader.read(reader, sectors)
            val sidecar = tree.children.firstOrNull { it.name == "._withrsrc.txt" } as? IsoFile
                ?: error("._withrsrc.txt 不存在: ${tree.children.map { it.name }}")
            assertEquals(286L, sidecar.size)
            assertEquals(null, sidecar.readError)
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(sidecar, out)
            assertEquals(286, out.size())
        }
    }

    @Test
    fun readsFileWithExtentsOverflow() {
        val f = File("src/test/resources/hfs/hfs_fragmented.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS+", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            val file = tree.children.firstOrNull { it.name == "frag.bin" } as? IsoFile
                ?: error("frag.bin 不存在: ${tree.children.map { it.name }}")
            assertEquals(3L * 1024 * 1024, file.size)
            assertEquals(null, file.readError)
            assertTrue((file.extents?.size ?: 0) > 8)
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(file, out)
            assertEquals(file.size, out.size().toLong())
            assertTrue(out.toByteArray().all { it == 0.toByte() })
        }
    }

    @Test
    fun readsHfsxCaseSensitiveVolume() {
        val f = File("src/test/resources/hfs/hfsx.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFSX", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            val file = tree.children.firstOrNull { it.name == "case.txt" } as? IsoFile
                ?: error("case.txt 不存在: ${tree.children.map { it.name }}")
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(file, out)
            assertEquals("hfsx\n", out.toString(Charsets.UTF_8.name()))
        }
    }

    @Test
    fun readsSymlinkAndHardlink() {
        val f = File("src/test/resources/hfs/hfs_extra.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS+", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            assertTrue(tree.children.none { it.name.contains("HFS+ Private Data") })

            val link = tree.children.firstOrNull { it.name == "link.txt" } as? IsoFile
                ?: error("link.txt 不存在: ${tree.children.map { it.name }}")
            assertEquals("hello.txt", link.linkTarget)
            assertEquals(null, link.readError)

            for (name in listOf("hello.txt", "hard.txt")) {
                val file = tree.children.firstOrNull { it.name == name } as? IsoFile
                    ?: error("$name 不存在: ${tree.children.map { it.name }}")
                assertEquals(null, file.readError)
                val out = ByteArrayOutputStream()
                DataReader(reader).copy(file, out)
                assertEquals("hello\n", out.toString(Charsets.UTF_8.name()))
            }
        }
    }

    @Test
    fun readsApmHfsPlus() {
        val f = File("src/test/resources/hfs/hfs_apm.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS+", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            val file = tree.children.firstOrNull { it.name == "apm.txt" } as? IsoFile
                ?: error("apm.txt 不存在: ${tree.children.map { it.name }}")
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(file, out)
            assertEquals("apm hello\n", out.toString(Charsets.UTF_8.name()))
        }
    }

    @Test
    fun readsGptHfsPlus() {
        val f = File("src/test/resources/hfs/hfs_gpt.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS+", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            val file = tree.children.firstOrNull { it.name == "gpt.txt" } as? IsoFile
                ?: error("gpt.txt 不存在: ${tree.children.map { it.name }}")
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(file, out)
            assertEquals("gpt hello\n", out.toString(Charsets.UTF_8.name()))
        }
    }

    @Test
    fun readsHfsPlusTreeAndFiles() {
        val f = File("src/test/resources/hfs/hfs_test.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS+", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            val hello = tree.children.firstOrNull { it.name == "hello.txt" } as? IsoFile
                ?: error("hello.txt 不存在: ${tree.children.map { it.name }}")
            assertEquals(10L, hello.size)
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(hello, out)
            assertEquals("hello hfs\n", out.toString(Charsets.UTF_8.name()))

            val docs = tree.children.firstOrNull { it.name == "docs" } as? IsoDir
                ?: error("docs 不存在")
            val nested = docs.children.first { it.name == "nested.txt" } as IsoFile
            val nestedOut = ByteArrayOutputStream()
            DataReader(reader).copy(nested, nestedOut)
            assertEquals("nested\n", nestedOut.toString(Charsets.UTF_8.name()))
        }
    }
}
