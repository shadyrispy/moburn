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

/** 读取 macOS 的 hdiutil 生成的 UDF 1.50 桥接 ISO。 */
class UdfBridgeImageTest {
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

    private fun readAll(reader: SectorReader, f: IsoFile): ByteArray {
        val out = ByteArrayOutputStream(f.size.toInt())
        DataReader(reader).copy(f, out)
        return out.toByteArray()
    }

    @Test
    fun readsBridgeDirectories() {
        val f = File("src/test/resources/udf/desktop_bridge_udf150.iso")
        assertTrue("${f.path} 不存在", f.exists())
        ImageReader(f).use { reader ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("1.50", UdfReader.detect(reader, sectors))
            val tree = UdfReader.read(reader, sectors - 1, sectors)
            val names = tree.children.map { it.name }.toSet()
            assertTrue("内容: $names", names.containsAll(setOf("test.txt", "dir")))

            val file = tree.children.first { it.name == "test.txt" } as IsoFile
            assertEquals("hello UDF 1.02 bridge\n", String(readAll(reader, file)))

            val dir = tree.children.first { it.name == "dir" } as IsoDir
            val second = dir.children.first { it.name == "second.txt" } as IsoFile
            assertEquals("second file\n", String(readAll(reader, second)))
        }
    }
}