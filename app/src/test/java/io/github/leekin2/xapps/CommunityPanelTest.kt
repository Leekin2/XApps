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
        assertEquals("buymeacoffee.com/leekin", displayUrl(CommunityLinks.COFFEE_URL))
        assertEquals("github.com/sponsors/Leekin2", displayUrl(CommunityLinks.SPONSORS_URL))
    }

    /** Every way to support the app has its own panel; the USDT row is the only one that copies. */
    @Test
    fun donationPanelHoldsEverySupportRowAndTheCommunityPanelNone() {
        assertEquals("https://buymeacoffee.com/leekin", CommunityLinks.COFFEE_URL)
        assertEquals("https://github.com/sponsors/Leekin2", CommunityLinks.SPONSORS_URL)
        val source = readSource("CommunityPanel.kt")
        for (page in listOf("buymeacoffee\\.com", "github\\.com/sponsors")) {
            assertEquals("$page must be written down once", 1, Regex("(?i)$page").findAll(source).count())
        }
        val donations = panelBody(source, "DonationPanel")
        val community = panelBody(source, "CommunityPanel")
        assertFalse("the page title already says it", donations.contains("SmallTitle"))
        assertTrue(community.contains("SmallTitle(stringResource(R.string.group_links)"))
        assertEquals(listOf("link_coffee_card", "link_sponsors", "link_coffee"), rows(donations).map(::rowTitle))
        assertEquals(listOf("link_telegram", "link_github"), rows(community).map(::rowTitle))

        val (card, sponsors, usdt) = rows(donations)
        for ((row, url) in listOf(card to "COFFEE_URL", sponsors to "SPONSORS_URL")) {
            assertTrue("$url must open", row.contains("onClick = { onOpenUrl(CommunityLinks.$url) }"))
            assertTrue("$url must be shown", row.contains("UrlText(CommunityLinks.$url)"))
            assertFalse("$url must not look like a copy action", row.contains("isCopyAction"))
            assertFalse("the address belongs to the USDT row", row.contains("DONATE_USDT_ERC20"))
        }
        assertTrue(usdt.contains("onClick = onCopyAddress"))
        assertTrue(usdt.contains("isCopyAction = true"))
        assertTrue(usdt.contains("text = displayAddress(CommunityLinks.DONATE_USDT_ERC20)"))
        assertTrue(usdt.contains("R.string.link_coffee_warning"))
    }

    /** The home screen carries one quiet row; what it opens must not leak back onto it. */
    @Test
    fun homeScreenHasOneDonationRowRightAboveTheCommunityPanel() {
        val main = readSource("MainActivity.kt")
        val row = Regex(
            """item\(key = "donations"\) \{(.*?)\n {16}\}\s+item\(key = "links"\) \{\s+CommunityPanel\(""",
            RegexOption.DOT_MATCHES_ALL,
        ).findAll(main).map { it.groupValues[1] }.single()
        assertEquals(1, Regex("""\bArrowPreference\(""").findAll(row).count())
        assertEquals(1, Regex("""\bitem\(key = "donations"\)""").findAll(main).count())
        assertTrue(row.contains("title = stringResource(R.string.donations_title)"))
        assertTrue(row.contains("summary = stringResource(R.string.donations_summary)"))
        assertTrue(row.contains("Tile(Icons.Rounded.Favorite, Color(0xFFBF3989))"))
        assertTrue(row.contains("startActivity(Intent(this@MainActivity, DonationsActivity::class.java))"))
        assertFalse("the same words must not show twice", row.contains("SmallTitle"))
        for (onlyOnThePage in listOf("DonationPanel(", "COFFEE_URL", "SPONSORS_URL", "DONATE_USDT_ERC20")) {
            assertFalse("$onlyOnThePage belongs to the donations page", main.contains(onlyOnThePage))
        }
    }

    @Test
    fun donationPageHasItsTitleABackArrowAndTheRows() {
        val page = readSource("DonationsActivity.kt")
        assertTrue(page.contains("title = stringResource(R.string.donations_title)"))
        assertTrue(
            Regex(
                """IconButton\(onClick = \{ finish\(\) \}\) \{\s+Icon\(Icons\.AutoMirrored\.Rounded\.ArrowBack, stringResource\(R\.string\.navigate_back\)\)""",
            ).containsMatchIn(page),
        )
        assertEquals(1, Regex("""\bDonationPanel\(""").findAll(page).count())
        assertTrue(page.contains("onOpenUrl = { openUrl(it) }"))
        assertTrue(page.contains("onCopyAddress = ::copyDonateAddress"))
        assertTrue(page.contains("""newPlainText("USDT (ERC20)", CommunityLinks.DONATE_USDT_ERC20)"""))
        assertFalse("back must stay the system's own", page.contains("BackHandler"))

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(resolveAppFile("src", "main", "AndroidManifest.xml").toFile())
        val activities = doc.getElementsByTagName("activity")
        val attributes = (0 until activities.length).map { activities.item(it).attributes }
            .single { it.getNamedItem("android:name").nodeValue == ".DonationsActivity" }
        assertEquals("false", attributes.getNamedItem("android:exported").nodeValue)
        assertEquals("singleTop", attributes.getNamedItem("android:launchMode").nodeValue)
    }

    /** XGboard shows the same texts; changing one app alone would make the two panels disagree. */
    @Test
    fun supportTextsMatchTheOnesSharedWithXgboard() {
        val keys = listOf(
            "donations_title", "donations_summary", "link_coffee_card", "link_coffee_card_summary",
            "link_sponsors", "link_sponsors_summary", "link_coffee",
        )
        val expected = mapOf(
            "values" to listOf(
                "Donations", "Entirely up to you", "Buy me a coffee by card", "Entirely up to you. Opens my Buy Me a Coffee page.",
                "Sponsor me on GitHub", "For GitHub users. Opens my GitHub Sponsors page.", "Buy me a coffee with USDT",
            ),
            "values-tr" to listOf(
                "Bağış hesapları", "Tamamen isteğe bağlı", "Kartla kahve ısmarla", "Tamamen isteğe bağlı. Buy Me a Coffee sayfam açılır.",
                "GitHub'dan destek ol", "GitHub hesabı olanlar için. GitHub Sponsors sayfam açılır.", "USDT ile kahve ısmarla",
            ),
            "values-es" to listOf(
                "Donaciones", "Totalmente opcional", "Invítame a un café con tarjeta", "Totalmente opcional. Abre mi página de Buy Me a Coffee.",
                "Patrocíname en GitHub", "Para usuarios de GitHub. Abre mi página de GitHub Sponsors.", "Invítame a un café con USDT",
            ),
            "values-ru" to listOf(
                "Пожертвования", "Только по желанию", "Угостить меня кофе с карты", "Только по желанию. Откроется моя страница Buy Me a Coffee.",
                "Поддержать меня на GitHub", "Для пользователей GitHub. Откроется моя страница GitHub Sponsors.", "Угостить меня кофе через USDT",
            ),
            "values-zh" to listOf(
                "捐赠", "完全自愿", "刷卡请我喝杯咖啡", "完全自愿。将打开我的 Buy Me a Coffee 页面。",
                "在 GitHub 上赞助我", "适合 GitHub 用户。将打开我的 GitHub Sponsors 页面。", "用 USDT 请我喝杯咖啡",
            ),
        )
        for ((locale, texts) in expected) {
            val map = parseStringResources(resolveAppFile("src", "main", "res", locale, "strings.xml"))
            assertEquals(locale, texts, keys.map { map[it]?.replace("\\'", "'") })
        }
    }

    @Test
    fun communityStringsArePresentCleanTranslatedAndDropLegacyDonateKeys() {
        val locales = listOf("values", "values-es", "values-ru", "values-tr", "values-zh")
        val requiredKeys = listOf(
            "donations_title",
            "donations_summary",
            "navigate_back",
            "group_links",
            "link_telegram",
            "link_telegram_summary",
            "link_github",
            "link_github_summary",
            "link_coffee_card",
            "link_coffee_card_summary",
            "link_sponsors",
            "link_sponsors_summary",
            "link_coffee",
            "link_coffee_summary",
            "link_coffee_warning",
            "link_coffee_copied",
        )
        val summaryKeys = listOf(
            "donations_summary",
            "link_telegram_summary",
            "link_github_summary",
            "link_coffee_card_summary",
            "link_sponsors_summary",
            "link_coffee_summary",
        )
        val translatedKeys = listOf(
            "donations_title",
            "donations_summary",
            "navigate_back",
            "link_coffee_card",
            "link_coffee_card_summary",
            "link_sponsors",
            "link_sponsors_summary",
            "link_coffee",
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
                assertFalse("$locale $summaryKey must not repeat the support page link", summary.contains("buymeacoffee", ignoreCase = true))
            }
            if (locale != "values") {
                for (key in translatedKeys) {
                    assertNotEquals("$locale $key must be translated", en[key], map[key])
                }
            }
            val legacyKeys = map.keys.filter { it.startsWith("link_donate") }
            assertTrue("$locale must not keep legacy keys: $legacyKeys", legacyKeys.isEmpty())
        }
    }

    private fun readSource(name: String): String = String(
        Files.readAllBytes(resolveAppFile("src", "main", "kotlin", "io", "github", "leekin2", "xapps", name)),
        StandardCharsets.UTF_8,
    )

    private fun panelBody(source: String, name: String): String =
        source.substringAfter("internal fun $name(").substringBefore("\n}\n")

    private fun rows(panel: String): List<String> = panel.split("LinkRow(").drop(1)

    private fun rowTitle(row: String): String =
        Regex("title = stringResource\\(R\\.string\\.(\\w+)\\)").find(row)!!.groupValues[1]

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
