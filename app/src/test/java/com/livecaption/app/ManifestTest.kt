package com.livecaption.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Looks at the finished manifest, to which the libraries have added their own parts. */
class ManifestTest {

    /** The names of everything in it: activities, services, start-up code, permissions… */
    private val names: List<String> = run {
        val manifest = File(System.getProperty("merged.manifest")!!)
        val all = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest).getElementsByTagName("*")
        (0 until all.length).map { (all.item(it) as Element).getAttribute("android:name") }
    }

    /**
     * ONNX Runtime only calculates and needs no part of its own in the app. If this fails after an
     * update of the library, look at what it has added: it may report to Microsoft again.
     */
    @Test
    fun theLibraryForOfflineKhmerStartsNothingByItself() {
        assertTrue("$names", "com.livecaption.app.CaptionService" in names)
        assertEquals(emptyList<String>(), names.filter { "onnxruntime" in it || it.contains("telemetry", ignoreCase = true) })
    }
}
