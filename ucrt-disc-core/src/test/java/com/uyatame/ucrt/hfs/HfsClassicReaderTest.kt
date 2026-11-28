package com.uyatame.ucrt.hfs

import com.uyatame.ucrt.burn.DataReader
import com.uyatame.ucrt.burn.SparseDiscDevice
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HfsClassicReaderTest {
    private fun image(): File {
        val f = File("src/test/resources/hfs/hfs_classic.img")
        assertTrue("${f.path} 不存在", f.exists())
        return f
    }

    private fun put32(d: ByteArray, off: Int, v: Long) {
        d[off] = ((v shr 24) and 0xFF).toByte()
        d[off + 1] = ((v shr 16) and 0xFF).toByte()
        d[off + 2] = ((v shr 8) and 0xFF).toByte()
        d[off + 3] = (v and 0xFF).toByte()
    }

    private fun put16(d: ByteArray, off: Int, v: Int) {
        d[off] = ((v shr 8) and 0xFF).toByte()
        d[off + 1] = (v and 0xFF).toByte()
    }

    @Test
    fun readsApplePartitionMapVolume() {
        val src = image().readBytes()
        val startBlock = 8
        val out = File("build/tmp/hfs-classic-apm.img")
        out.parentFile?.mkdirs()
        val apm = ByteArray(4096)
        put16(apm, 0, 0x504D)
        put32(apm, 4, 1)
        put16(apm, 512, 0x504D)
        put32(apm, 512 + 8, startBlock.toLong())
        put32(apm, 512 + 12, (src.size / 512).toLong())
        "Apple_HFS".toByteArray(Charsets.US_ASCII).copyInto(apm, 512 + 48)
        out.writeBytes(apm + src)

        SparseDiscDevice(out, blockSize = 2048, capacitySectors = (out.length() + 2047) / 2048).use { dev ->
            val sectors = (out.length() + 2047) / 2048
            assertEquals("HFS", HfsClassicReader.detect(dev, sectors))
            val root = HfsClassicReader.read(dev, sectors)
            assertEquals(setOf("dir", "test.txt"), root.children.map { it.name }.toSet())
            val test = root.children.first { it.name == "test.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(test, buf)
            assertArrayEquals("hello HFS classic\n".toByteArray(), buf.toByteArray())
        }
    }

    @Test
    fun readsExtentsOverflow() {
        val f = File("src/test/resources/hfs/hfs_classic_fragmented.img")
        assertTrue(f.exists())
        SparseDiscDevice(f, blockSize = 2048, capacitySectors = (f.length() + 2047) / 2048).use { dev ->
            val sectors = (f.length() + 2047) / 2048
            val root = HfsClassicReader.read(dev, sectors)
            val frag = root.children.first { it.name == "frag" } as IsoDir
            val big = frag.children.first { it.name == "big.bin" } as IsoFile
            assertEquals(5_242_880L, big.size)
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(big, buf)
            val bytes = buf.toByteArray()
            assertEquals(5_242_880, bytes.size)
            assertTrue(bytes.all { it == 'B'.code.toByte() })
        }
    }

    @Test
    fun readsResourceForkAsSidecar() {
        val f = File("src/test/resources/hfs/hfs_classic_rsrc.img")
        assertTrue(f.exists())
        SparseDiscDevice(f, blockSize = 2048, capacitySectors = (f.length() + 2047) / 2048).use { dev ->
            val sectors = (f.length() + 2047) / 2048
            val root = HfsClassicReader.read(dev, sectors)
            assertEquals(setOf("macres.txt", "._macres.txt"), root.children.map { it.name }.toSet())
            val data = root.children.first { it.name == "macres.txt" } as IsoFile
            val dbuf = ByteArrayOutputStream()
            DataReader(dev).copy(data, dbuf)
            assertArrayEquals("DATA\n".toByteArray(), dbuf.toByteArray())
            val rsrc = root.children.first { it.name == "._macres.txt" } as IsoFile
            val rbuf = ByteArrayOutputStream()
            DataReader(dev).copy(rsrc, rbuf)
            assertArrayEquals("RESOURCE\n".toByteArray(), rbuf.toByteArray())
        }
    }

    @Test
    fun readsClassicVolume() {
        val f = image()
        SparseDiscDevice(f, blockSize = 2048, capacitySectors = (f.length() + 2047) / 2048).use { dev ->
            val sectors = (f.length() + 2047) / 2048
            assertEquals("HFS", HfsClassicReader.detect(dev, sectors))
            val root = HfsClassicReader.read(dev, sectors)
            assertEquals(setOf("dir", "test.txt"), root.children.map { it.name }.toSet())

            val test = root.children.first { it.name == "test.txt" } as IsoFile
            val buf = ByteArrayOutputStream()
            DataReader(dev).copy(test, buf)
            assertArrayEquals("hello HFS classic\n".toByteArray(), buf.toByteArray())

            val dir = root.children.first { it.name == "dir" } as IsoDir
            assertEquals(setOf("second.txt"), dir.children.map { it.name }.toSet())
            val second = dir.children.first { it.name == "second.txt" } as IsoFile
            val buf2 = ByteArrayOutputStream()
            DataReader(dev).copy(second, buf2)
            assertArrayEquals("second file\n".toByteArray(), buf2.toByteArray())
        }
    }
}