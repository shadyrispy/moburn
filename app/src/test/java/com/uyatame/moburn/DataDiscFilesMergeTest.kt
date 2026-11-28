package com.uyatame.moburn

import com.uyatame.ucrt.iso.FileIsoSource
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** 同じファイルを二重にキューへ入れないこと */
class DataDiscFilesMergeTest {
    private fun source(name: String): FileIsoSource =
        FileIsoSource(File.createTempFile("moburn-$name-", ".bin").apply { deleteOnExit() })

    @Test
    fun sameSourceIsAddedOnce() {
        val a = source("a")
        val b = source("b")
        val target = IsoDir("")
        target.add(IsoFile("a.txt", 0, 1, a))

        val added = IsoDir("")
        added.add(IsoFile("a.txt", 0, 1, a))
        added.add(IsoFile("b.txt", 0, 2, b))

        val stats = DataDiscFiles.mergeUnique(target, added)

        assertEquals(1, stats.files)
        assertEquals(2, stats.bytes)
        assertEquals(2, target.children.size)
        assertNull(target.find("a (2).txt"))
    }

    @Test
    fun sameSourceInsideFolderIsAddedOnce() {
        val a = source("fa")
        val b = source("fb")
        val target = IsoDir("")
        val docs = IsoDir("docs")
        docs.add(IsoFile("a.txt", 0, 1, a))
        target.add(docs)

        val added = IsoDir("")
        val addedDocs = IsoDir("docs")
        addedDocs.add(IsoFile("a.txt", 0, 1, a))
        addedDocs.add(IsoFile("b.txt", 0, 2, b))
        added.add(addedDocs)

        val stats = DataDiscFiles.mergeUnique(target, added)

        assertEquals(1, stats.files)
        assertEquals(1, target.children.size)
        val merged = target.find("docs") as IsoDir
        assertEquals(2, merged.children.size)
        assertNull(merged.find("a (2).txt"))
    }
}
