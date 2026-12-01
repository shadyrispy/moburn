package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.SparseDiscDevice
import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IsoRoundTripTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun bytes(s: String): ByteArray = s.toByteArray(StandardCharsets.UTF_8)

    private fun readFile(device: SparseDiscDevice, f: IsoFile): ByteArray {
        if (f.size == 0L) return ByteArray(0)
        val blocks = ((f.size + 2047) / 2048).toInt()
        return device.read(f.extent, blocks).copyOf(f.size.toInt())
    }

    private fun tree(): IsoDir {
        val root = IsoDir("")
        root.add(
            IsoDir("docs").addAll(
                listOf(
                    IsoFile("读法.txt", 1_700_000_000, 6, BytesIsoSource(bytes("hello\n"))),
                    IsoFile("a-very-long-file-name-for-rock-ridge.txt", 1_700_000_001, 5, BytesIsoSource(bytes("rock\n"))),
                ),
            ),
        )
        root.add(IsoDir("空文件夹"))
        root.add(IsoFile("empty.bin", 1_700_000_002, 0, BytesIsoSource(ByteArray(0))))
        root.add(IsoFile("same.txt", 1_700_000_003, 3, BytesIsoSource(bytes("one"))))
        root.add(IsoFile("same.txt.bak", 1_700_000_004, 3, BytesIsoSource(bytes("two"))))
        root.add(IsoFile("中文文件名.txt", 1_700_000_005, 9, BytesIsoSource(bytes("中文名"))))
        return root
    }

    @Test
    fun singleSessionRoundTrip() {
        val file = tmp.newFile("cd.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val root = tree()
            val layout = IsoWriter.plan(root, IsoWriteOptions(0), dev.capacitySectors)
            IsoWriter.write(layout, dev)
            IsoWriter.verify(layout, dev)

            val got = IsoReader.read(dev, 0)
            val docs = got.resolve("docs") as IsoDir
            assertNotNull(docs)
            assertTrue(got.resolve("空文件夹") is IsoDir)
            assertArrayEquals(bytes("hello\n"), readFile(dev, docs.resolve("读法.txt") as IsoFile))
            assertArrayEquals(
                bytes("rock\n"),
                readFile(dev, docs.resolve("a-very-long-file-name-for-rock-ridge.txt") as IsoFile),
            )
            assertArrayEquals(bytes("中文名"), readFile(dev, got.resolve("中文文件名.txt") as IsoFile))
            assertEquals(0L, (got.resolve("empty.bin") as IsoFile).size)
        }
    }

    @Test
    fun rockRidgeWithoutJolietKeepsUnicodeNames() {
        val file = tmp.newFile("rr.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val root = IsoDir("").addAll(
                listOf(
                    IsoDir("中文文件夹").add(
                        IsoFile(
                            "很长的中文文件名-for-rock-ridge.txt",
                            1_700_000_000,
                            6,
                            BytesIsoSource(bytes("hello\n")),
                        ),
                    ),
                    IsoFile("根目录.txt", 1_700_000_001, 3, BytesIsoSource(bytes("abc"))),
                ),
            )
            val layout = IsoWriter.plan(root, IsoWriteOptions(0, joliet = false), dev.capacitySectors)
            IsoWriter.write(layout, dev)

            val got = IsoReader.read(dev, 0)
            val dir = got.resolve("中文文件夹") as IsoDir
            assertArrayEquals(
                bytes("hello\n"),
                readFile(dev, dir.resolve("很长的中文文件名-for-rock-ridge.txt") as IsoFile),
            )
            assertArrayEquals(bytes("abc"), readFile(dev, got.resolve("根目录.txt") as IsoFile))
        }
    }

    @Test
    fun longJolietNamesMatchGenisoimageLongLimit() {
        val file = tmp.newFile("joliet-long.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val name = "a".repeat(95) + ".txt"
            val root = IsoDir("").add(IsoFile(name, 1_700_000_000, 1, BytesIsoSource(bytes("x"))))
            val layout = IsoWriter.plan(
                root,
                IsoWriteOptions(0, rockRidge = false, joliet = true),
                dev.capacitySectors,
            )
            IsoWriter.write(layout, dev)
            val got = IsoReader.read(dev, 0)
            assertEquals(name, got.children.single().name)
        }
    }

    @Test
    fun largeDirectoryPadsRecordsAtSectorBoundaries() {
        val file = File("build/tmp/iso-large-dir.iso")
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val root = IsoDir("")
            for (i in 0 until 120) {
                val name = "file-%04d-".format(i) + "long-name-".repeat(5) + ".txt"
                root.add(IsoFile(name, 1_700_000_000L + i, 1, BytesIsoSource(bytes("x"))))
            }
            val layout = IsoWriter.plan(root, IsoWriteOptions(0), dev.capacitySectors)
            IsoWriter.write(layout, dev)
            IsoWriter.verify(layout, dev)
            val got = IsoReader.read(dev, 0)
            assertEquals(120, got.children.size)
            for (i in 0 until 120) {
                val name = "file-%04d-".format(i) + "long-name-".repeat(5) + ".txt"
                val f = got.children.firstOrNull { it.name == name } as? IsoFile
                    ?: error("missing $name")
                assertArrayEquals(bytes("x"), readFile(dev, f))
            }
        }
    }

    @Test
    fun volumeDescriptorOffsetsAreStandard() {
        val file = tmp.newFile("pvd.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val layout = IsoWriter.plan(
                IsoDir("").add(IsoFile("a.txt", 1, 1, BytesIsoSource(bytes("a")))),
                IsoWriteOptions(0),
                dev.capacitySectors,
            )
            IsoWriter.write(layout, dev)
            val pvd = dev.read(16, 1)
            assertEquals("CD001", String(pvd, 1, 5, StandardCharsets.US_ASCII))
            assertEquals(1, pvd[0].toInt())
            val volLe = (pvd[80].toInt() and 0xFF) or ((pvd[81].toInt() and 0xFF) shl 8) or
                ((pvd[82].toInt() and 0xFF) shl 16) or ((pvd[83].toInt() and 0xFF) shl 24)
            val volBe = ((pvd[84].toInt() and 0xFF) shl 24) or ((pvd[85].toInt() and 0xFF) shl 16) or
                ((pvd[86].toInt() and 0xFF) shl 8) or (pvd[87].toInt() and 0xFF)
            assertEquals(layout.totalSectors.toInt(), volLe)
            assertEquals(layout.totalSectors.toInt(), volBe)
            assertEquals(1, pvd[881].toInt())
            assertEquals(2048, ((pvd[128].toInt() and 0xFF) or ((pvd[129].toInt() and 0xFF) shl 8)))
            val svd = dev.read(17, 1)
            assertEquals(2, svd[0].toInt())
            assertEquals("%/E", String(svd, 88, 3, StandardCharsets.US_ASCII))
        }
    }

    @Test
    fun jolietOnlyRoundTrip() {
        val file = tmp.newFile("joliet.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val root = IsoDir("").add(
                IsoDir("中文文件夹").add(
                    IsoFile("长名字.txt", 1_700_000_000, 3, BytesIsoSource(bytes("abc"))),
                ),
            )
            val layout = IsoWriter.plan(
                root,
                IsoWriteOptions(0, rockRidge = false, joliet = true),
                dev.capacitySectors,
            )
            IsoWriter.write(layout, dev)

            val got = IsoReader.read(dev, 0)
            val dir = got.resolve("中文文件夹") as IsoDir
            assertArrayEquals(bytes("abc"), readFile(dev, dir.resolve("长名字.txt") as IsoFile))
        }
    }

    @Test
    fun veryLongNameIsTruncatedWithoutBreakingTheImage() {
        val file = tmp.newFile("longname.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val longName = "A".repeat(200) + ".txt"
            val root = IsoDir("").add(IsoFile(longName, 1, 1, BytesIsoSource(bytes("x"))))
            val layout = IsoWriter.plan(root, IsoWriteOptions(0), dev.capacitySectors)
            IsoWriter.write(layout, dev)
            val got = IsoReader.read(dev, 0)
            val f = got.children.filterIsInstance<IsoFile>().first()
            assertTrue(f.name.startsWith("A"))
            assertArrayEquals(bytes("x"), readFile(dev, f))
        }
    }

    @Test
    fun fileOver4GbIsPlannedWithMultiExtent() {
        val file = tmp.newFile("big.iso")
        SparseDiscDevice(file, capacitySectors = 3_000_000).use { dev ->
            val root = IsoDir("").add(
                IsoFile("big.bin", 1, 0x1_0000_0000L, BytesIsoSource(ByteArray(0))),
            )
            val layout = IsoWriter.plan(root, IsoWriteOptions(0), dev.capacitySectors)
            // 4 GiB 文件按约 4 GiB 上限切成两条记录，总布局应超过单文件大小。
            assertTrue(layout.totalSectors > 0x1_0000_0000L / 2048)
        }
    }

    @Test(expected = java.io.IOException::class)
    fun capacityTooSmallIsRejected() {
        val file = tmp.newFile("small.iso")
        SparseDiscDevice(file, capacitySectors = 20).use { dev ->
            val root = IsoDir("").add(IsoFile("a.txt", 1, 4096, BytesIsoSource(ByteArray(4096))))
            IsoWriter.plan(root, IsoWriteOptions(0), dev.capacitySectors)
        }
    }

    @Test
    fun modifiedTimeIsKept() {
        val file = tmp.newFile("mtime.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            val root = IsoDir("").add(IsoFile("a.txt", 1_700_000_123, 1, BytesIsoSource(bytes("x"))))
            val layout = IsoWriter.plan(root, IsoWriteOptions(0), dev.capacitySectors)
            IsoWriter.write(layout, dev)
            val got = IsoReader.read(dev, 0)
            assertEquals(1_700_000_123L, (got.resolve("a.txt") as IsoFile).modified)
        }
    }

    @Test
    fun relativeLayoutForDvdReservationDoesNotRejectExistingFiles() {
        val old = IsoFile("old.txt", 1, 8, source = null).apply {
            extent = 100
            isNew = false
        }
        val root = IsoDir("").add(old)
        val layout = IsoWriter.plan(root, IsoWriteOptions(0), 100_000)
        assertTrue(layout.totalSectors < 100)
    }

    @Test
    fun multisessionKeepsOldExtentAndAddsNewFiles() {
        val file = tmp.newFile("multi.iso")
        SparseDiscDevice(file, capacitySectors = 200_000).use { dev ->
            val first = IsoDir("").add(
                IsoFile("old.txt", 1_700_000_000, 8, BytesIsoSource(bytes("old-data"))),
            )
            val layout1 = IsoWriter.plan(first, IsoWriteOptions(0), dev.capacitySectors)
            IsoWriter.write(layout1, dev)

            val oldTree = IsoReader.read(dev, 0)
            val oldFile = oldTree.resolve("old.txt") as IsoFile
            val oldExtent = oldFile.extent

            val added = IsoDir("").addAll(
                listOf(
                    IsoFile("new.txt", 1_700_000_010, 8, BytesIsoSource(bytes("new-data"))),
                    IsoDir("sub").add(IsoFile("nested.txt", 1_700_000_011, 5, BytesIsoSource(bytes("deep\n")))),
                ),
            )
            val merged = SessionMerger.merge(oldTree, added)
            val sessionStart = layout1.totalSectors + 1500 // 模拟会话的 lead-in/out/pregap
            val layout2 = IsoWriter.plan(merged, IsoWriteOptions(sessionStart), dev.capacitySectors)
            IsoWriter.write(layout2, dev)
            IsoWriter.verify(layout2, dev)

            val pvd = dev.read(sessionStart + 16, 1)
            val vol = (pvd[80].toInt() and 0xFF) or ((pvd[81].toInt() and 0xFF) shl 8) or
                ((pvd[82].toInt() and 0xFF) shl 16) or ((pvd[83].toInt() and 0xFF) shl 24)
            assertEquals(layout2.totalSectors.toInt(), vol)
            assertTrue(oldExtent < sessionStart)

            val got = IsoReader.read(dev, sessionStart)
            val gotOld = got.resolve("old.txt") as IsoFile
            assertEquals(oldExtent, gotOld.extent)
            assertArrayEquals(bytes("old-data"), readFile(dev, gotOld))
            assertArrayEquals(bytes("new-data"), readFile(dev, got.resolve("new.txt") as IsoFile))
            assertArrayEquals(bytes("deep\n"), readFile(dev, (got.resolve("sub") as IsoDir).resolve("nested.txt") as IsoFile))
        }
    }

    @Test
    fun overwriteShadowsOldFile() {
        val file = tmp.newFile("overwrite.iso")
        SparseDiscDevice(file, capacitySectors = 150_000).use { dev ->
            val first = IsoDir("").add(IsoFile("same.txt", 1, 3, BytesIsoSource(bytes("old"))))
            val layout1 = IsoWriter.plan(first, IsoWriteOptions(0), dev.capacitySectors)
            IsoWriter.write(layout1, dev)

            val oldTree = IsoReader.read(dev, 0)
            val added = IsoDir("").add(IsoFile("same.txt", 2, 3, BytesIsoSource(bytes("new"))))
            val merged = SessionMerger.merge(oldTree, added)
            val sessionStart = layout1.totalSectors + 1500
            val layout2 = IsoWriter.plan(merged, IsoWriteOptions(sessionStart), dev.capacitySectors)
            IsoWriter.write(layout2, dev)

            val got = IsoReader.read(dev, sessionStart)
            assertArrayEquals(bytes("new"), readFile(dev, got.resolve("same.txt") as IsoFile))
        }
    }
}