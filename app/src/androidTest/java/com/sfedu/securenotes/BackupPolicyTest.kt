package com.sfedu.securenotes

import android.content.pm.ApplicationInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParser.END_DOCUMENT
import org.xmlpull.v1.XmlPullParser.END_TAG
import org.xmlpull.v1.XmlPullParser.START_TAG

@RunWith(AndroidJUnit4::class)
class BackupPolicyTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun installedApplicationOptsOutOfBackup() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    @Test
    fun legacyRulesExcludeEveryBackupDomain() {
        context.resources.getXml(R.xml.backup_rules).use { xml ->
            assertRoot(xml, "full-backup-content")
            assertAllDomainsExcluded(xml)
            xml.require(END_TAG, null, "full-backup-content")
        }
    }

    @Test
    fun extractionRulesExcludeEveryDomainFromCloudAndDeviceTransfer() {
        context.resources.getXml(R.xml.data_extraction_rules).use { xml ->
            assertRoot(xml, "data-extraction-rules")
            for (section in listOf("cloud-backup", "device-transfer")) {
                xml.nextTag()
                xml.require(START_TAG, null, section)
                assertAllDomainsExcluded(xml)
                xml.require(END_TAG, null, section)
            }
            xml.nextTag()
            xml.require(END_TAG, null, "data-extraction-rules")
        }
    }

    private fun assertRoot(xml: XmlPullParser, name: String) {
        var event: Int
        do {
            event = xml.next()
        } while (event != START_TAG && event != END_DOCUMENT)
        xml.require(START_TAG, null, name)
    }

    private fun assertAllDomainsExcluded(xml: XmlPullParser) {
        val excludedDomains = mutableSetOf<String>()
        while (xml.nextTag() == START_TAG) {
            xml.require(START_TAG, null, "exclude")
            assertEquals(".", xml.getAttributeValue(null, "path"))
            val domain = requireNotNull(xml.getAttributeValue(null, "domain"))
            assertTrue("Duplicate exclusion for $domain", excludedDomains.add(domain))
            xml.nextTag()
            xml.require(END_TAG, null, "exclude")
        }
        assertEquals(
            setOf(
                "root", "file", "database", "sharedpref", "external",
                "device_root", "device_file", "device_database", "device_sharedpref"
            ),
            excludedDomains
        )
    }
}
