package com.uyatame.ucrt.udf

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

/** UDF の読み取り。テスト画像は palantir/isofilereader (Apache-2.0) から。 */
class UdfReaderTest {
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

    private fun image(name: String): File {
        val f = File("src/test/resources/udf/$name")
        assertTrue("${f.path} がありません", f.exists())
        return f
    }

    private fun readAll(reader: SectorReader, f: IsoFile): ByteArray {
        val out = ByteArrayOutputStream(f.size.toInt())
        DataReader(reader).copy(f, out)
        return out.toByteArray()
    }

    @Test
    fun readsUdf102SingleFile() {
        image("iso_test_udf_only_v102.iso").let { f ->
            ImageReader(f).use { reader ->
                val sectors = (f.length() + 2047) / 2048
                assertEquals("1.02", UdfReader.detect(reader, sectors))
                val tree = UdfReader.read(reader, sectors - 1, sectors)
                assertEquals(1, tree.children.size)
                val file = tree.children.single() as IsoFile
                assertEquals(5566L, file.size)
                val bytes = readAll(reader, file)
                assertEquals(5566, bytes.size)
                assertTrue(bytes.isNotEmpty())
            }
        }
    }

    @Test
    fun readsUdf260Directories() {
        image("small_only_udf_260.iso").let { f ->
            ImageReader(f).use { reader ->
                val sectors = (f.length() + 2047) / 2048
                assertEquals("2.60", UdfReader.detect(reader, sectors))
                val tree = UdfReader.read(reader, sectors - 1, sectors)
                val names = tree.children.map { it.name }.toSet()
                assertEquals(setOf("test", "test2"), names)
                val test = tree.children.first { it.name == "test" } as IsoDir
                val file = test.children.first { it.name == "file.txt" } as IsoFile
                assertEquals("QWERTYqwerty", String(readAll(reader, file)).trim())
                val aligned = (tree.children.first { it.name == "test2" } as IsoDir)
                    .children.first { it.name == "aligned.dat" } as IsoFile
                assertEquals(4096L, aligned.size)
            }
        }
    }
}