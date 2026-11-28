package com.uyatame.ucrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** 中国語(簡体字)のリソース: データディスク関係の文言がそろっているか、%1$s などが一致するか */
class ChineseResourcesTest {
    private fun load(path: String): Map<String, String> {
        val f = File(path)
        assertTrue("${f.path} がありません", f.exists())
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val list = doc.getElementsByTagName("string")
        return (0 until list.length).associate { i ->
            val e = list.item(i) as Element
            e.getAttribute("name") to (e.textContent ?: "")
        }
    }

    private val en = load("src/main/res/values/strings.xml")
    private val ja = load("src/main/res/values-ja/strings.xml")
    private val zh = load("src/main/res/values-zh-rCN/strings.xml")

    @Test
    fun everyDataDiscStringHasJapaneseAndChinese() {
        val missingJa = en.keys.filter { it.startsWith("data_disc") && it !in ja }
        assertEquals("日本語が無いデータディスクの文言", emptyList<String>(), missingJa)
        val missingZh = en.keys.filter { it.startsWith("data_disc") && it !in zh }
        assertEquals("中国語が無いデータディスクの文言", emptyList<String>(), missingZh)
    }

    @Test
    fun japaneseKeysExistInEnglishAndPlacesholdersMatch() {
        val extra = ja.keys.filter { it !in en }
        assertEquals("英語に無い日本語の文言", emptyList<String>(), extra)
        val args = { s: String -> Regex("""%(\d+)\$[sd]""").findAll(s).map { it.groupValues[1] }.toSortedSet() }
        val bad = ja.filter { (k, v) -> args(v) != args(en.getValue(k)) }.keys
        assertEquals("埋め込む値の番号が違う文言", emptySet<String>(), bad)
    }

    @Test
    fun chineseKeysExistInEnglishAndPlacesholdersMatch() {
        val extra = zh.keys.filter { it !in en }
        assertEquals("英語に無い中国語の文言", emptyList<String>(), extra)
        val args = { s: String -> Regex("""%(\d+)\$[sd]""").findAll(s).map { it.groupValues[1] }.toSortedSet() }
        val bad = zh.filter { (k, v) -> args(v) != args(en.getValue(k)) }.keys
        assertEquals("埋め込む値の番号が違う文言", emptySet<String>(), bad)
    }
}