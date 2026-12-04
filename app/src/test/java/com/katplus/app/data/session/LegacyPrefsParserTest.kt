package com.katplus.app.data.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyPrefsParserTest {

    @Test
    fun parseSessionPrefsXml_extracts_token_userId_exchange_and_createdAt() {
        val xml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <string name="vk_access_token">vk1.a.legacy_tok&amp;1</string>
                <string name="vk_user_id">123456</string>
                <string name="vk_exchange_token">ex_legacy_1</string>
                <long name="vk_token_created_at" value="1760000000000" />
            </map>
        """.trimIndent()

        val parsed = LegacyPrefsParser.parseSessionPrefsXml(xml)
        assertNotNull(parsed)
        assertEquals("vk1.a.legacy_tok&1", parsed!!.accessToken)
        assertEquals("123456", parsed.userId)
        assertEquals("ex_legacy_1", parsed.exchangeToken)
        assertEquals(1760000000000L, parsed.createdMs)
    }

    @Test
    fun parseSessionPrefsXml_normalizes_zero_userId_and_ignores_missing_token() {
        val noTokenXml = "<map><string name=\"vk_user_id\">42</string></map>"
        assertNull(LegacyPrefsParser.parseSessionPrefsXml(noTokenXml))

        val zeroUserXml = "<map><string name=\"vk_access_token\">tok</string><string name=\"vk_user_id\">0</string></map>"
        val parsed = LegacyPrefsParser.parseSessionPrefsXml(zeroUserXml)
        assertNotNull(parsed)
        assertNull(parsed!!.userId)
    }

    @Test
    fun parseDeviceIdXml_extracts_device_id() {
        val xml = "<map><string name=\"device_id\">android123|deadbeef</string></map>"
        assertEquals("android123|deadbeef", LegacyPrefsParser.parseDeviceIdXml(xml))
        assertNull(LegacyPrefsParser.parseDeviceIdXml("<map></map>"))
    }

    @Test
    fun parseOfficialVkPrefsXml_unescapes_and_extracts_authorized_account() {
        val xml = """
            <map>
              <string name="session_management_unencrypted__authorized">[{&quot;token&quot;:{&quot;value&quot;:&quot;vk1.a.off&quot;,&quot;createdMs&quot;:99999},&quot;userData&quot;:{&quot;userId&quot;:777}}]</string>
            </map>
        """.trimIndent()

        val snap = LegacyPrefsParser.parseOfficialVkPrefsXml(xml)
        assertNotNull(snap)
        assertEquals("vk1.a.off", snap!!.accessToken)
        assertEquals(777L, snap.userId)
        assertEquals(99999L, snap.createdMs)
    }
}
