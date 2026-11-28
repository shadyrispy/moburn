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
    fun readsApmHfsPlus() {
        val f = File("src/test/resources/hfs/hfs_apm.dmg")
        assertTrue(f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS+", HfsReader.detect(reader, sectors))
            val tree = HfsReader.read(reader, sectors)
            val file = tree.children.firstOrNull { it.name == "apm.txt" } as? IsoFile
                ?: error("apm.txt がありません: ${tree.children.map { it.name }}")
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
                ?: error("gpt.txt がありません: ${tree.children.map { it.name }}")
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
                ?: error("hello.txt がありません: ${tree.children.map { it.name }}")
            assertEquals(10L, hello.size)
            val out = ByteArrayOutputStream()
            DataReader(reader).copy(hello, out)
            assertEquals("hello hfs\n", out.toString(Charsets.UTF_8.name()))

            val docs = tree.children.firstOrNull { it.name == "docs" } as? IsoDir
                ?: error("docs がありません")
            val nested = docs.children.first { it.name == "nested.txt" } as IsoFile
            val nestedOut = ByteArrayOutputStream()
            DataReader(reader).copy(nested, nestedOut)
            assertEquals("nested\n", nestedOut.toString(Charsets.UTF_8.name()))
        }
    }
}
