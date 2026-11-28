package com.uyatame.ucrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** 中文（简体）资源：数据盘文案是否齐全、%1$s 等占位符是否一致 */
class ChineseResourcesTest {
    private fun load(path: String): Map<String, String> {
        val f = File(path)
        assertTrue("${f.path} 不存在", f.exists())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val list = doc.getElementsByTagName("string")
        return (0 until list.length).associate { i ->
            val e = list.item(i) as Element
            e.getAttribute("name") to (e.textContent ?: "")
        }
    }

    private val en = load("src/main/res/values/strings.xml")
    private val zh = load("src/main/res/values-zh-rCN/strings.xml")

    @Test
    fun everyStringHasChinese() {
        val missingZh = en.keys.filter { it !in zh }
        assertEquals("缺少中文的文案", emptyList<String>(), missingZh)
    }

    @Test
    fun chineseKeysExistInEnglishAndPlaceholdersMatch() {
        val extra = zh.keys.filter { it !in en }
        assertEquals("中文里有、英文里没有的文案", emptyList<String>(), extra)
        val args = { s: String -> Regex("""%(\d+)\$[sd]""").findAll(s).map { it.groupValues[1] }.toSortedSet() }
        val bad = zh.filter { (k, v) -> args(v) != args(en.getValue(k)) }.keys
        assertEquals("占位符编号不一致的文案", emptySet<String>(), bad)
    }
}