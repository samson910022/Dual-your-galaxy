// MIT License - Original code by Galaxy-Dual-app-Plus contributors. No GPL content.
//
// PR #97 backup-rules structure regression (device-free, JVM only). Pins the
// fail-closed intent across all three declaration sites so a partial fix (e.g.
// excluding only root, or fixing one rule file but not the other) fails the
// build. Reads repo source files directly; no Android framework, no device.
package com.galaxydual.plus

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

class BackupRulesStructureTest {
    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        private const val DATA_RULES_REL = "res/xml/data_extraction_rules.xml"
        private const val BACKUP_RULES_REL = "res/xml/backup_rules.xml"

        /** The nine INDEPENDENT domains the framework traverses; root alone does not cover the rest. */
        val ALL_DOMAINS = setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref",
        )
    }

    /**
     * Locate a source file robust to CWD: Gradle unit tests usually run from the
     * module dir ("app/"), but root-CWD runs are also supported. Mirrors the
     * pattern in PolicyEditorOrphanTest / ApplicationIdentityTest.
     */
    private fun sourceFile(relativeToMain: String): File {
        val candidates = listOf(
            File("src/main", relativeToMain),
            File("app/src/main", relativeToMain),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("missing source file: $relativeToMain (tried ${candidates.map { it.path }})")
    }

    private fun parse(f: File, namespaceAware: Boolean = false): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = namespaceAware
        return factory.newDocumentBuilder().parse(f)
    }

    /** Element children only — comments/whitespace are not rule entries. */
    private fun childElements(node: Node): List<Element> {
        val out = mutableListOf<Element>()
        val children = node.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) out.add(n as Element)
        }
        return out
    }

    private fun androidAttr(app: Element, name: String): String? =
        if (app.hasAttributeNS(ANDROID_NS, name)) app.getAttributeNS(ANDROID_NS, name) else null

    /** Assert a rule section/root holds exactly nine <exclude> entries for ALL_DOMAINS, all path=".". */
    private fun assertNineExcludes(label: String, container: Element) {
        val children = childElements(container)
        assertEquals("$label must contain exactly 9 child elements, found ${children.size}", 9, children.size)
        val domains = mutableListOf<String>()
        for (el in children) {
            assertEquals("$label child must be <exclude>, found <${el.tagName}>", "exclude", el.tagName)
            assertEquals("$label <exclude> path must be \".\"", ".", el.getAttribute("path"))
            domains.add(el.getAttribute("domain"))
        }
        assertEquals("$label must list 9 domains (no duplicate/missing)", 9, domains.size)
        assertEquals("$label domain set must equal all nine domains", ALL_DOMAINS, domains.toSet())
    }

    @Test
    fun manifest_backupAttributes_stayFailClosed_andReferencedRuleFilesExist() {
        // Namespace-aware: android:* attributes must be read from the android namespace URI.
        val doc = parse(sourceFile("AndroidManifest.xml"), namespaceAware = true)
        val apps = doc.getElementsByTagNameNS("*", "application")
        assertEquals("manifest must declare exactly one <application>", 1, apps.length)
        val app = apps.item(0) as Element

        assertEquals("android:allowBackup must stay false", "false", androidAttr(app, "allowBackup"))
        assertEquals(
            "android:dataExtractionRules must point at the data-extraction rules",
            "@xml/data_extraction_rules",
            androidAttr(app, "dataExtractionRules"),
        )
        assertEquals(
            "android:fullBackupContent must point at the legacy backup rules",
            "@xml/backup_rules",
            androidAttr(app, "fullBackupContent"),
        )

        assertTrue(
            "referenced $DATA_RULES_REL must exist",
            sourceFile(DATA_RULES_REL).isFile,
        )
        assertTrue(
            "referenced $BACKUP_RULES_REL must exist",
            sourceFile(BACKUP_RULES_REL).isFile,
        )
    }

    @Test
    fun dataExtractionRules_exactlyTwoSections_nineExcludesEach_zeroIncludes() {
        val doc = parse(sourceFile(DATA_RULES_REL))
        val root = doc.documentElement
        assertEquals("root tag must be data-extraction-rules", "data-extraction-rules", root.tagName)

        // Pin the two-section scope: no third section (e.g. cross-platform-transfer) is added here.
        val sections = childElements(root)
        assertEquals(
            "data-extraction-rules must have exactly two child sections (cloud-backup, device-transfer)",
            2,
            sections.size,
        )
        assertEquals(
            "the two sections must be cloud-backup and device-transfer",
            setOf("cloud-backup", "device-transfer"),
            sections.map { it.tagName }.toSet(),
        )

        val byName = sections.associateBy { it.tagName }
        assertNineExcludes("cloud-backup", byName.getValue("cloud-backup"))
        assertNineExcludes("device-transfer", byName.getValue("device-transfer"))

        assertEquals(
            "data-extraction-rules must contain zero <include> elements",
            0,
            doc.getElementsByTagName("include").length,
        )
    }

    @Test
    fun backupRules_rootHasExactlyNineExcludes_zeroIncludes() {
        val doc = parse(sourceFile(BACKUP_RULES_REL))
        val root = doc.documentElement
        assertEquals("root tag must be full-backup-content", "full-backup-content", root.tagName)

        assertNineExcludes("full-backup-content", root)

        assertEquals(
            "backup_rules.xml must contain zero <include> elements",
            0,
            doc.getElementsByTagName("include").length,
        )
    }

    @Test
    fun allThreeRuleCounts_areNine_preventsPartialFix() {
        val dataDoc = parse(sourceFile(DATA_RULES_REL))
        val dataSections = childElements(dataDoc.documentElement)
        val cloudCount = childElements(dataSections.first { it.tagName == "cloud-backup" })
            .count { it.tagName == "exclude" }
        val deviceCount = childElements(dataSections.first { it.tagName == "device-transfer" })
            .count { it.tagName == "exclude" }
        val backupCount = childElements(parse(sourceFile(BACKUP_RULES_REL)).documentElement)
            .count { it.tagName == "exclude" }

        assertEquals("cloud-backup exclude count must be 9", 9, cloudCount)
        assertEquals("device-transfer exclude count must be 9", 9, deviceCount)
        assertEquals("full-backup-content exclude count must be 9", 9, backupCount)
        assertEquals("all three rule counts must be equal (no partial fix)", cloudCount, deviceCount)
        assertEquals("all three rule counts must be equal (no partial fix)", deviceCount, backupCount)
    }

    @Test
    fun stringsXml_defaultAndHant_areByteIdentical() {
        val defaultBytes = sourceFile("res/values/strings.xml").readBytes()
        val hantBytes = sourceFile("res/values-b+zh+Hant/strings.xml").readBytes()
        assertArrayEquals(
            "values/strings.xml and values-b+zh+Hant/strings.xml must be byte-identical " +
                "(${defaultBytes.size} vs ${hantBytes.size} bytes)",
            defaultBytes,
            hantBytes,
        )
        assertTrue("strings.xml must not be empty", defaultBytes.isNotEmpty())
    }
}
