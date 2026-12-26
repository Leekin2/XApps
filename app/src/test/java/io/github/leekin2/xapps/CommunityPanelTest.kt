package io.github.leekin2.xapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory

class CommunityPanelTest {

    @Test
    fun donateAddressMatchesFormatAndExpectedSha256() {
        val address = CommunityLinks.DONATE_USDT_ERC20
        assertTrue(Regex("^0x[0-9a-fA-F]{40}$").matches(address))
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(address.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(
            "7317354589efffd88450561b739c52dcd671472ccfb75ec1daa0b89fbe81f0fd",
            digest,
        )
    }

    @Test
    fun displayAddressSplitsIntoTwo21CharLinesPreservingExactAddress() {
        val formatted = displayAddress(CommunityLinks.DONATE_USDT_ERC20)
        val lines = formatted.split("\n")
        assertEquals(2, lines.size)
        assertEquals(21, lines[0].length)
        assertEquals(21, lines[1].length)
        assertEquals(CommunityLinks.DONATE_USDT_ERC20, formatted.replace("\n", ""))
    }

    @Test
    fun displayUrlStripsHttpsPrefix() {
        assertEquals("t.me/Xgooogle", displayUrl(CommunityLinks.TELEGRAM_URL))
        assertEquals("github.com/Leekin2/XApps", displayUrl(CommunityLinks.GITHUB_URL))
    }

    @Test
    fun communityStringsArePresentCleanTranslatedAndDropLegacyDonateKeys() {
        val locales = listOf("values", "values-es", "values-ru", "values-tr", "values-zh")
        val requiredKeys = listOf(
            "link_telegram",
            "link_telegram_summary",
            "link_github",
            "link_github_summary",
            "link_coffee",
            "link_coffee_summary",
            "link_coffee_warning",
            "link_coffee_copied",
        )
        val summaryKeys = listOf(
            "link_telegram_summary",
            "link_github_summary",
            "link_coffee_summary",
        )
        val parsed = locales.associateWith { locale ->
            val file = resolveAppFile("src", "main", "res", locale, "strings.xml")
            assertTrue("Missing strings.xml for $locale", Files.isRegularFile(file))
            parseStringResources(file)
        }
        val en = parsed.getValue("values")
        for (locale in locales) {
            val map = parsed.getValue(locale)
            for (key in requiredKeys) {
                val value = map[key]
                assertNotNull("$locale missing $key", value)
                val trimmed = value!!.trim()
                assertTrue("$locale $key must not be blank", trimmed.isNotEmpty())
                assertFalse("$locale $key must not contain % placeholder", trimmed.contains('%'))
            }
            for (summaryKey in summaryKeys) {
                val summary = map.getValue(summaryKey)
                assertFalse("$locale $summaryKey must not mention t.me", summary.contains("t.me", ignoreCase = true))
                assertFalse("$locale $summaryKey must not mention github.com", summary.contains("github.com", ignoreCase = true))
            }
            if (locale != "values") {
                assertNotEquals("$locale link_coffee must be translated", en["link_coffee"], map["link_coffee"])
                assertNotEquals("$locale link_coffee_summary must be translated", en["link_coffee_summary"], map["link_coffee_summary"])
            }
            val legacyKeys = map.keys.filter { it.startsWith("link_donate") }
            assertTrue("$locale must not keep legacy keys: $legacyKeys", legacyKeys.isEmpty())
        }
    }

    private fun parseStringResources(path: Path): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path.toFile())
        val nodes = doc.getElementsByTagName("string")
        val result = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val item = nodes.item(i)
            val name = item.attributes?.getNamedItem("name")?.nodeValue ?: continue
            result[name] = item.textContent ?: ""
        }
        return result
    }

    private fun resolveAppFile(vararg segments: String): Path {
        var direct = Path.of("")
        var fromRoot = Path.of("app")
        for (seg in segments) {
            direct = direct.resolve(seg)
            fromRoot = fromRoot.resolve(seg)
        }
        return if (Files.isRegularFile(direct)) direct else fromRoot
    }
}
