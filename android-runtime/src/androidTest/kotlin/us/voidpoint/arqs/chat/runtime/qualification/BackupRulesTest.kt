package us.voidpoint.arqs.chat.runtime.qualification

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/**
 * The exclusion rules as packaged and parsed on the device. Whether the platform's backup or device
 * transfer honours them needs a backup transport change or a second device, and is not checked.
 */
@RunWith(AndroidJUnit4::class)
class BackupRulesTest {
    private val context = IntFixture.context
    private val domains = setOf(
        "root", "file", "database", "sharedpref", "device_root", "device_file", "device_database",
        "device_sharedpref", "external",
    )

    /** Section element to the domains it excludes entirely. Any include fails the test. */
    private fun excluded(resource: String): Map<String, Set<String>> {
        val id = context.resources.getIdentifier(resource, "xml", context.packageName)
        val result = LinkedHashMap<String, MutableSet<String>>()
        var section = ""
        context.resources.getXml(id).use { parser ->
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                when (parser.name) {
                    "exclude" -> {
                        assertEquals(".", parser.getAttributeValue(null, "path"))
                        result.getOrPut(section) { HashSet() } += parser.getAttributeValue(null, "domain")
                    }
                    "include" -> throw AssertionError("$resource includes something")
                    else -> section = parser.name
                }
            }
        }
        return result
    }

    @Test fun everyDomainIsExcluded() {
        assertEquals(mapOf("full-backup-content" to domains), excluded("arqs_chat_full_backup_content"))
        assertEquals(
            mapOf("cloud-backup" to domains, "device-transfer" to domains),
            excluded("arqs_chat_data_extraction_rules"),
        )
    }
}
