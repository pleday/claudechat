package dev.claudechat

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TextToolsTest {
    private val files = listOf("src/main/kotlin/dev/claudechat/ChatPanel.kt", "src/main/kotlin/dev/claudechat/Sessions.kt", "README.md", "build.gradle.kts")

    @Test fun fuzzyRejectsNonSubsequence() = assertNull(Fuzzy.score("zzz", "README.md"))

    @Test fun fuzzyPrefersFilenameMatch() {
        assertEquals("src/main/kotlin/dev/claudechat/ChatPanel.kt", Fuzzy.search("chatpanel", files).first())
    }

    @Test fun fuzzyMatchesInitials() = assertTrue("src/main/kotlin/dev/claudechat/Sessions.kt" in Fuzzy.search("sess", files))

    @Test fun fuzzyEmptyQueryReturnsAllLimited() = assertEquals(2, Fuzzy.search("", files, 2).size)

    @Test fun mentionsFindsPathsOnce() =
        assertEquals(listOf("src/A.kt", "README.md"), Mentions.find("regarde @src/A.kt et @README.md puis @src/A.kt"))

    @Test fun slashQueryOnlyAtStart() {
        assertEquals("", SlashToken.activeQuery("/", 1))
        assertEquals("ex", SlashToken.activeQuery("/ex", 3))
        assertNull(SlashToken.activeQuery("voir /ex", 8))
        assertNull(SlashToken.activeQuery("/explain code", 13))
    }
    @Test fun slashQueryAcceptsDashAndColon() = assertEquals("deep-re", SlashToken.activeQuery("/deep-re", 8))
    @Test fun parsesCliCommands() {
        val j = com.google.gson.JsonParser.parseString("""{"response":{"response":{"commands":[{"name":"compact","description":"Résume\n  le contexte"},{"description":"sans nom"}]}}}""").asJsonObject
        assertEquals(listOf(CliCommand("compact", "Résume le contexte")), CliTurn.parseCommands(j))
        assertTrue(CliTurn.parseCommands(com.google.gson.JsonObject()).isEmpty())
    }
    @Test fun slashCatalogGroupsAndTranslates() {
        val cli = listOf(CliCommand("compact", "Free up context"), CliCommand("review", "doublon"), CliCommand("acme:deploy", "Deploy it"),
            CliCommand("mon-skill", "Do things"), CliCommand("__remote-workflow", "interne"))
        val all = SlashCatalog.build(cli)
        assertEquals("Résumer la conversation pour libérer du contexte", all.first { it.name == "compact" }.description)
        assertEquals(SlashCatalog.PLUGIN, all.first { it.name == "review" }.category)
        assertEquals(SlashCatalog.PLUGINS, all.first { it.name == "acme:deploy" }.category)
        assertEquals("Do things", all.first { it.name == "mon-skill" }.description)
        assertTrue(all.none { it.name.startsWith("__") })
        val g = SlashCatalog.group("", all)
        assertEquals(listOf(SlashCatalog.PLUGIN, SlashCatalog.SESSION, SlashCatalog.SKILLS, SlashCatalog.PLUGINS), g.map { it.first })
        assertEquals(listOf("compact"), SlashCatalog.group("co", all).single { it.first == SlashCatalog.SESSION }.second.map { it.name })
    }
    @Test fun slashFilterByPrefix() =
        assertEquals(listOf("explain"), SlashToken.filter("EX", listOf("fix", "explain", "doc")))
    @Test fun mentionsIgnoresEmails() = assertTrue(Mentions.find("écris à jean@exemple.com").isEmpty())

    @Test fun activeTokenBeforeCaret() {
        assertEquals(5 to "src/A", Mentions.activeToken("voir @src/A", 11))
        assertNull(Mentions.activeToken("voir @src/A bien", 16))
    }

    @Test fun highlightLeavesTagsIntact() {
        val out = Highlight.apply("<p class=\"x\">un X et x</p>", "x")
        assertTrue(out.startsWith("<p class=\"x\">"))
        assertEquals(2, Regex("<span").findAll(out).count())
    }

    @Test fun highlightMarksCurrentOccurrence() {
        val out = Highlight.apply("<p>a A a</p>", "a", current = 1)
        assertEquals(1, Regex("#ff9632").findAll(out).count())
        assertEquals(2, Regex("#ffe08a").findAll(out).count())
    }

    @Test fun highlightCountIgnoresTags() = assertEquals(2, Highlight.countInHtml("<p class=\"aa\">a</p><b>A</b>", "a"))

    @Test fun highlightCanMatchCase() = assertEquals(1, Highlight.countInHtml("<p>a A</p>", "a", matchCase = true))

    @Test fun highlightCountIsCaseInsensitive() = assertEquals(3, Highlight.count(listOf("Abc", "abc ABC"), "abc"))

    @Test fun toolSummaryPerTool() {
        fun o(s: String) = JsonParser.parseString(s).asJsonObject
        assertEquals("ls -la", toolSummary("Bash", o("""{"command":"ls -la"}""")))
        assertEquals("/a/b.kt", toolSummary("Edit", o("""{"file_path":"/a/b.kt","old_string":"x"}""")))
        assertEquals("TODO in src", toolSummary("Grep", o("""{"pattern":"TODO","path":"src"}""")))
        assertEquals("""{"k":1}""", toolSummary("Inconnu", o("""{"k":1}""")))
    }
}

class ModelAndQuotaTest {
    @Test fun aliasResolvesToVersionedId() = assertEquals("claude-sonnet-5-5", ModelCatalog.resolve("Sonnet"))

    @Test fun labelsShowVersionNumbers() {
        assertEquals("Opus 5.5", ModelCatalog.label("claude-opus-5-5"))
        assertEquals("Haiku 4.1", ModelCatalog.label("claude-haiku-4-1-20250514"))
        assertEquals("Sonnet 6", ModelCatalog.label("claude-sonnet-6"))
        assertEquals("modele-perso", ModelCatalog.label("modele-perso"))
        assertEquals("Fable 5.2  (claude-fable-5-2)", ModelCatalog.display("claude-fable-5-2"))
    }

    @Test fun parsesRateLimitEventFromCli() {
        val j = com.google.gson.JsonParser.parseString("""{"type":"rate_limit_event","rate_limit_info":{"status":"allowed","unifiedWindows":{"five_hour":{"utilization":0.05,"resetsAt":1794489000,"status":"allowed"},"seven_day":{"utilization":0.3,"resetsAt":1794632400}}}}""").asJsonObject
        val r = parseRateLimits(j)!!
        assertEquals(0.05, r.fiveHour!!.utilization, 1e-9)
        assertEquals(1794632400L, r.sevenDay!!.resetsAt)
        assertNull(parseRateLimits(com.google.gson.JsonParser.parseString("""{"rate_limit_info":{}}""").asJsonObject))
    }

    @Test fun quotaPercentAndExpiry() {
        val w = QuotaWindow(0.537, 1000)
        assertEquals(53, Quota.percent(w, 500))
        assertEquals(0, Quota.percent(w, 2000), "fenêtre expirée = 0 %")
        assertNull(Quota.percent(null, 0))
        assertEquals(100, Quota.percent(QuotaWindow(1.4, 0), 5))
    }

    @Test fun remainingFormats() {
        assertEquals("2 h 10", Quota.remaining(7800, 0))
        assertEquals("3 j 4 h", Quota.remaining(3 * 86400 + 4 * 3600 + 5, 0))
        assertEquals("45 min", Quota.remaining(2700, 0))
    }
}

class BatteryTest {
    @Test fun levelsFollowThresholds() {
        assertEquals(BatteryLevel.GREEN, batteryLevel(100))
        assertEquals(BatteryLevel.GREEN, batteryLevel(50))
        assertEquals(BatteryLevel.ORANGE, batteryLevel(49))
        assertEquals(BatteryLevel.ORANGE, batteryLevel(20))
        assertEquals(BatteryLevel.RED, batteryLevel(19))
        assertEquals(BatteryLevel.RED, batteryLevel(0))
        assertEquals(BatteryLevel.UNKNOWN, batteryLevel(null))
    }

    @Test fun remainingIsComplementOfUsed() {
        assertEquals(63, Quota.remainingPercent(QuotaWindow(0.37, 1000), 10))
        assertEquals(100, Quota.remainingPercent(QuotaWindow(0.9, 5), 10), "fenêtre expirée = pleine")
        assertNull(Quota.remainingPercent(null, 0))
    }
}

class QuotaGuardTest {
    private val now = 1_000L
    private fun limits(status: String?, type: String? = null, resets: Long? = null, five: QuotaWindow? = null, week: QuotaWindow? = null) =
        RateLimits(five, week, status, type, resets)

    @Test fun rejectedUsesResetPlusMargin() =
        assertEquals(5_000L + 120, QuotaGuard.blockedUntil(limits("rejected", "five_hour", 5_000), "x", now))

    @Test fun rejectedFallsBackToWindowOfType() =
        assertEquals(7_000L + 120, QuotaGuard.blockedUntil(limits("rejected", "seven_day", null, week = QuotaWindow(1.0, 7_000)), null, now))

    @Test fun messageOnlyWithFullWindowTakesLatestFullReset() {
        val l = limits("allowed", five = QuotaWindow(1.0, 4_000), week = QuotaWindow(1.0, 9_000))
        assertEquals(9_000L + 120, QuotaGuard.blockedUntil(l, "5-hour limit reached", now))
    }

    @Test fun quotaMessageWithoutDataRetriesLater() =
        assertEquals(now + 1800, QuotaGuard.blockedUntil(null, "Usage limit reached", now))

    @Test fun delayIsConfigurable() =
        assertEquals(5_000L + 600, QuotaGuard.blockedUntil(limits("rejected", "five_hour", 5_000), "x", now, delaySec = 600))

    @Test fun unrelatedErrorIsNotAQuota() {
        assertNull(QuotaGuard.blockedUntil(limits("allowed"), "Erreur réseau", now))
        assertNull(QuotaGuard.blockedUntil(null, null, now))
    }

    @Test fun pastResetFallsBackInsteadOfSpinning() =
        assertEquals(now + 1800, QuotaGuard.blockedUntil(limits("rejected", "five_hour", 500), "x", now))

    @Test fun parsesRejectedStatusEvenWithoutWindows() {
        val j = com.google.gson.JsonParser.parseString("""{"rate_limit_info":{"status":"rejected","rateLimitType":"five_hour","resetsAt":123}}""").asJsonObject
        val r = parseRateLimits(j)!!
        assertEquals("rejected", r.status); assertEquals("five_hour", r.limitType); assertEquals(123L, r.resetsAt)
    }
}

class ChunkTextTest {
    @Test fun shortTextIsOneChunk() = assertEquals(listOf("abc"), chunkText("abc", 10))

    @Test fun splitsOnNewlinesAndKeepsEverything() {
        val text = (1..50).joinToString("\n") { "ligne $it" }
        val parts = chunkText(text, 100)
        assertTrue(parts.size > 1 && parts.all { it.length <= 100 })
        assertEquals(text.filter { !it.isWhitespace() }, parts.joinToString("").filter { !it.isWhitespace() })
    }

    @Test fun hardCutsWhenNoSeparator() = assertEquals(listOf("aaaa", "aaaa", "aa"), chunkText("a".repeat(10), 4))
}

class QueueToolsTest {
    @Test fun previewShowsLastMessageAndCountOfOthers() {
        assertEquals("", queuePreview(emptyList()))
        assertEquals("dernier", queuePreview(listOf("dernier")))
        assertEquals("c  (+2 autres)", queuePreview(listOf("a", "b", "c")))
        assertEquals("b  (+1 autre)", queuePreview(listOf("a", "b")))
    }

    @Test fun previewTruncatesAndKeepsFirstLine() {
        assertEquals("ligne un\nligne deux", queuePreview(listOf("\nligne un\nligne deux")))
        assertEquals("1\n2\n3 …", queuePreview(listOf("1\n2\n3\n4")))
        assertTrue(queuePreview(listOf("x".repeat(200)), 20).length <= 20)
    }

    @Test fun moveItemReordersAndClamps() {
        val l = mutableListOf("a", "b", "c")
        assertEquals(0, l.moveItem(2, 0)); assertEquals(listOf("c", "a", "b"), l)
        assertEquals(2, l.moveItem(0, 99)); assertEquals(listOf("a", "b", "c"), l)
        assertEquals(5, l.moveItem(5, 0), "index invalide ignoré")
    }

    @Test fun mentionResolveAcceptsAnyPathFromTheIdeButStaysInProjectFromThePhone() {
        assertEquals("/p/src/A.kt", Mentions.resolve("src/A.kt", "/p", projectOnly = true))
        assertEquals("/p/src/A.kt", Mentions.resolve("/p/src/A.kt", "/p", projectOnly = true))
        assertNull(Mentions.resolve("/home/u/.ssh/id_rsa", "/p", projectOnly = true))
        assertNull(Mentions.resolve("../autre/secret.txt", "/p", projectOnly = true))
        assertNull(Mentions.resolve("src/../../etc/passwd", "/p", projectOnly = true))
        assertEquals("/etc/hosts", Mentions.resolve("/etc/hosts", "/p", projectOnly = false))
        assertNull(Mentions.resolve("/p2/x", "/p", projectOnly = true), "préfixe de chaîne ≠ sous-dossier")
    }

    @Test fun formatDurationIsReadable() {
        assertEquals("moins d'une seconde", formatDuration(300))
        assertEquals("1 s", formatDuration(700))
        assertEquals("42 s", formatDuration(42_000))
        assertEquals("1 min", formatDuration(60_000))
        assertEquals("1 min 23 s", formatDuration(83_000))
        assertEquals("59 min 59 s", formatDuration(3_599_000))
        assertEquals("1 h", formatDuration(3_600_000))
        assertEquals("1 h 05 min", formatDuration(3_900_000))
        assertEquals("2 h", formatDuration(7_200_000))
        assertEquals("moins d'une seconde", formatDuration(-5))
    }

    @Test fun busyWarningOnlyWhenSomethingIsRunning() {
        assertNull(busyWarning(false, 3, "x"))
        assertEquals("Claude est en train de répondre. Fermer.", busyWarning(true, 0, "Fermer."))
        assertTrue("1 message en attente sera perdu" in busyWarning(true, 1, "Fermer.")!!)
        assertTrue("2 messages en attente seront perdus" in busyWarning(true, 2, "Fermer.")!!)
    }
}
