package com.patmanak.contako.diagnostics

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class DiagnosticExportSourceContractTest {
    @Test
    fun exportUsesCreateDocumentAndAddsNoExportedComponent() {
        val source = projectFile(
            "src/main/java/com/patmanak/contako/ui/DiagnosticSettings.kt",
        ).readText()
        val manifest = projectFile("src/main/AndroidManifest.xml").readText()

        assertTrue(source.contains("ActivityResultContracts.CreateDocument(\"text/plain\")"))
        assertFalse(source.contains("ACTION_SEND"))
        assertFalse(source.contains("FileProvider"))
        assertFalse(manifest.contains("com.patmanak.contako.diagnostics"))
        val provider = elements("src/main/AndroidManifest.xml", "provider").single {
            it.getAttribute("android:grantUriPermissions") == "true"
        }
        assertEquals(".data.transfer.ContactShareProvider", provider.getAttribute("android:name"))
        assertEquals("false", provider.getAttribute("android:exported"))
        assertEquals("\${applicationId}.contact-share", provider.getAttribute("android:authorities"))
        val resource = provider.getElementsByTagName("meta-data").item(0) as Element
        assertEquals("android.support.FILE_PROVIDER_PATHS", resource.getAttribute("android:name"))
        assertEquals("@xml/contact_share_paths", resource.getAttribute("android:resource"))
        val paths = elements("src/main/res/xml/contact_share_paths.xml", "*").filterNot { it.tagName == "paths" }
        assertEquals(listOf("cache-path"), paths.map(Element::getTagName))
        assertEquals("contact-share/", paths.single().getAttribute("path"))
    }

    @Test
    fun generationHasNoLifecycleOrBackgroundTrigger() {
        val production = projectFile("src/main/java").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        val callers = production.filter { it.readText().contains("LocalDiagnosticReportGenerator.generate(") }

        assertTrue(callers.map { it.name } == listOf("DiagnosticSettings.kt"))
        val caller = callers.single().readText()
        assertTrue(caller.contains("Button("))
        assertTrue(caller.contains("onClick ="))
    }

    private fun projectFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("app", relativePath), File("..", relativePath))
        return candidates.firstOrNull(File::exists) ?: error("Missing project file: $relativePath")
    }

    private fun elements(file: String, tag: String): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(projectFile(file)).getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
