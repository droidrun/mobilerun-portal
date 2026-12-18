package com.mobilerun.portal.skydive

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ManifestTest {
    @Test
    fun systemVoiceEngineIsVisible() {
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val queries = doc.getElementsByTagName("queries").item(0) as Element
        val actions = queries.getElementsByTagName("action")
        val names = (0 until actions.length).map {
            (actions.item(it) as Element).getAttributeNS("http://schemas.android.com/apk/res/android", "name")
        }
        assertTrue("android.intent.action.TTS_SERVICE" in names)
    }
}
