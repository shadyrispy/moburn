package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ISO9660 Level 3 的 multi-extent 文件 */
class IsoMultiExtentTest {
    @Test
    fun multiExtentFileIsReadable() {
        val out = File("build/tmp/iso-multiextent.iso")
        out.parentFile?.mkdirs()
        if (out.exists()) out.delete()
        val content = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        val root = IsoDir("")
        root.add(IsoFile("large.bin", 0, content.size.toLong(), BytesIsoSource(content)))
        SparseDiscDevice(out, blockSize = 2048, capacitySectors = 8192).use { dev ->
            val layout = IsoWriter.plan(
                root,
                IsoWriteOptions(
                    sessionStart = 0,
                    maxFileExtentBytes = 1024 * 1024 + 123,
                ),
                8192,
            )
            IsoWriter.write(layout, dev)
            val got = IsoReader.read(dev, 0)
            assertTrue(got.children.isNotEmpty())
            val file = got.children.first { it is IsoFile && it.name == "large.bin" } as IsoFile
            assertEquals(content.size.toLong(), file.size)
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(file, buf)
            assertArrayEquals(content, buf.toByteArray())
        }
    }
}