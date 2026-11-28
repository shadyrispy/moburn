package com.uyatame.ucrt.iso

import com.uyatame.ucrt.burn.SparseDiscDevice
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * DVD-RW restricted overwrite の「その場で育てる」追記。
 * 旧ファイルの実データを書き直さず、新しいセッションの巻描述符だけを先頭へ移す。
 */
class IsoGrowTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun bytes(s: String): ByteArray = s.toByteArray(StandardCharsets.UTF_8)

    private fun read(dev: SparseDiscDevice, f: IsoFile): ByteArray {
        if (f.size == 0L) return ByteArray(0)
        val blocks = ((f.size + 2047) / 2048).toInt()
        return dev.read(f.extent, blocks).copyOf(f.size.toInt())
    }

    private fun file(dir: IsoDir, name: String): IsoFile =
        dir.children.first { it.name == name } as IsoFile

    @Test
    fun growsDiscInPlaceAndKeepsOldFiles() {
        val file = tmp.newFile("rw.iso")
        SparseDiscDevice(file, capacitySectors = 100_000).use { dev ->
            // 1 回目: 32 KiB パケットで old.txt を書く
            val first = IsoDir("").add(
                IsoFile("old.txt", 1_700_000_000, 11, BytesIsoSource(bytes("old-content"))),
            )
            val layout1 = IsoWriter.plan(first, IsoWriteOptions(0, packetSectors = 16), dev.capacitySectors)
            IsoWriter.write(layout1, dev)
            val oldBefore = file(IsoReader.read(dev, 0), "old.txt").extent
            val end = IsoReader.volumeSectors(dev, 0)
            assertTrue("ボリュームサイズが読めません", end > 0)
            assertEquals("ボリュームサイズが 32 KiB 境界ではありません", 0, end % 16)

            // 2 回目: 既存を読んで new.txt を足し、ボリュームの後ろに書く
            val existing = IsoReader.read(dev, 0)
            val added = IsoDir("").add(
                IsoFile("new.txt", 1_700_000_001, 8, BytesIsoSource(bytes("new-data"))),
            )
            val merged = SessionMerger.merge(existing, added)
            val start = ((end + 15) / 16) * 16
            val layout2 = IsoWriter.plan(
                merged,
                IsoWriteOptions(start, packetSectors = 16),
                dev.capacitySectors,
            )
            IsoWriter.write(layout2, dev)
            IsoWriter.copyVolumeDescriptors(dev, start)

            // 先頭の PVD から、旧ファイルと新ファイルの両方が見える
            val after = IsoReader.read(dev, 0)
            assertEquals(setOf("old.txt", "new.txt"), after.children.map { it.name }.toSet())
            assertEquals("old-content", String(read(dev, file(after, "old.txt"))))
            assertEquals("new-data", String(read(dev, file(after, "new.txt"))))
            assertEquals("旧ファイルの位置が変わっています", oldBefore, file(after, "old.txt").extent)
        }
    }
}