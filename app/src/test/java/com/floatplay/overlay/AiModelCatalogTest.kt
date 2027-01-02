package com.floatplay.overlay

import org.junit.Assert.*
import org.junit.Test

class AiModelCatalogTest {
    @Test fun extractsHostFromFullAndBareBrowserUrls() {
        assertEquals("gemini.google.com", AiModelParsing.extractBrowserHost("gemini.google.com/app"))
        assertEquals("gemini.google.com", AiModelParsing.extractBrowserHost("https://gemini.google.com/app?foo=1"))
        assertEquals("antigravity.google.com", AiModelParsing.extractBrowserHost("antigravity.google.com/remote"))
        assertNull(AiModelParsing.extractBrowserHost("search for gemini"))
        assertNull(AiModelParsing.extractBrowserHost(""))
    }

    @Test fun parsesGeminiHeadersAcrossAppAndWeb() {
        val auto = AiModelParsing.parseGeminiHeader("Gemini Auto")!!
        assertEquals("Auto", auto.model)
        assertNull(auto.thinking)

        val helium = AiModelParsing.parseGeminiHeader("Gemini Helium")!!
        assertEquals("Helium", helium.model)
        assertEquals("Low", helium.thinking)

        val neonLow = AiModelParsing.parseGeminiHeader("Gemini Neon")!!
        assertEquals("Neon", neonLow.model)
        assertEquals("Low", neonLow.thinking)

        val neonHigh = AiModelParsing.parseGeminiHeader("Neon High")!!
        assertEquals("Neon", neonHigh.model)
        assertEquals("High", neonHigh.thinking)

        val web = AiModelParsing.parseGeminiHeader("Open mode picker, currently Neon High")!!
        assertEquals("Neon", web.model)
        assertEquals("High", web.thinking)
    }

    @Test fun parsesAntigravityTriggers() {
        val web = AiModelParsing.parseAntigravityWebTrigger("Select model, current: Gemini Helium Low")!!
        assertEquals("Gemini Helium", web.model)
        assertEquals("Low", web.thinking)

        val webExtra = AiModelParsing.parseAntigravityWebTrigger("Select model, current: Gemini Neon Extra High")!!
        assertEquals("Gemini Neon", webExtra.model)
        assertEquals("Extra High", webExtra.thinking)

        val webInProgress = AiModelParsing.parseAntigravityWebTrigger(
            "Select model, current: Gemini Neon High. Applies to /btw and messages sent after this turn",
        )!!
        assertEquals("Gemini Neon", webInProgress.model)
        assertEquals("High", webInProgress.thinking)

        val none = AiModelParsing.parseAntigravityWebTrigger("No Model Selected")!!
        assertNull(none.model)
        assertNull(none.thinking)

        val appPill = AiModelParsing.parseAntigravityAppPill("✦ Neon Medium 11%")!!
        assertEquals("Neon", appPill.model)
        assertEquals("Medium", appPill.thinking)
        assertTrue(AiModelParsing.modelMatches(appPill.model, "Gemini Neon"))
        assertFalse(AiModelParsing.modelMatches(appPill.model, "Orchestrator (Neon)"))

        val appDesc = AiModelParsing.parseAntigravityAppPill("Model: Gemini Neon, Medium")!!
        assertEquals("Gemini Neon", appDesc.model)
        assertEquals("Medium", appDesc.thinking)
    }

    @Test fun rejectsNonModelRowsInAntigravityWebSheet() {
        val entries = listOf(
            "Model",
            "Gemini Neon High", "Gemini Carbon Medium", "Orchestrator (Neon)", "Claude Opus 5.5 High",
            "Tasker Gemini NEON Script", "Model quota reached", "Dismiss",
            "View Usage",
        )
        val (models, _) = AiModelParsing.scrapeAntigravityWebSheet(entries)
        assertEquals(
            listOf("Gemini Neon", "Gemini Carbon", "Orchestrator (Neon)", "Claude Opus 5.5"),
            models!!.map { it.displayName },
        )
        assertFalse(AiModelParsing.isPlausibleAgyModelName("Tasker Gemini NEON Script"))
        assertFalse(AiModelParsing.isPlausibleAgyModelName("Dismiss"))
    }

    @Test fun scrapesGeminiWebMenuAndThinkingLevels() {
        val entries = listOf(
            "Auto Adapts to your needs",
            "Everyday help Helium",
            "Selected Deeper analysis Neon",
            "Code & complex work Carbon",
            "Thinking level",
            "Low Fast and efficient",
            "Medium Balanced depth",
            "Selected High Extra thorough",
        )
        val (models, thinking) = AiModelParsing.scrapeGeminiMenu(entries)
        assertNotNull(models)
        assertEquals(listOf("Auto", "Helium", "Neon", "Carbon"), models!!.map { it.displayName })
        assertFalse(models.first().supportsThinking)
        assertTrue(models[2].supportsThinking)
        assertEquals(listOf("Low", "Medium", "High"), thinking)

        // Native Compose split-node layout (Auto + Adapts to your needs + Everyday help + Helium ...)
        val nativeEntries = listOf(
            "Auto", "Adapts to your needs",
            "Everyday help", "Helium",
            "Deeper analysis", "Neon",
            "Code & complex work", "Carbon",
            "Thinking level",
            "Low", "Fast and efficient",
            "Medium", "Balanced depth",
            "High", "Extra thorough",
        )
        val (nativeModels, nativeThinking) = AiModelParsing.scrapeGeminiMenu(nativeEntries)
        assertEquals(listOf("Auto", "Helium", "Neon", "Carbon"), nativeModels!!.map { it.displayName })
        assertEquals(listOf("Low", "Medium", "High"), nativeThinking)
    }

    @Test fun scrapesAntigravityAppModelAndEffortSheets() {
        val modelEntries = listOf(
            "Select model",
            "Gemini Neon", "Resets Jan 3, 11:17 AM", "11%",
            "Gemini Carbon", "Resets Jan 3, 11:17 AM", "11%",
            "Gemini Helium", "Resets Jan 3, 11:17 AM", "11%",
            "Gemini Hydrogen", "Resets Jan 3, 11:17 AM", "11%",
            "Orchestrator", "Resets Jan 3, 11:17 AM", "11%",
            "Claude Opus 5.5",
            "Claude Sonnet 5.5",
            "Effort", "Medium",
            "Higher effort thinks longer before answering.",
        )
        val (models, _) = AiModelParsing.scrapeAntigravityAppSheet(modelEntries)
        assertEquals(
            listOf("Gemini Neon", "Gemini Carbon", "Gemini Helium", "Gemini Hydrogen", "Orchestrator", "Claude Opus 5.5", "Claude Sonnet 5.5"),
            models!!.map { it.displayName },
        )

        val effortEntries = listOf(
            "Back",
            "Gemini Neon",
            "Low", "Quickest replies, light thinking",
            "Medium", "Balanced for most tasks",
            "High", "Thinks longer on hard problems",
            "Extra", "Thinks even longer on tough problems",
            "Higher effort thinks longer before answering.",
        )
        val (_, levels) = AiModelParsing.scrapeAntigravityAppSheet(effortEntries)
        assertEquals(listOf("Low", "Medium", "High", "Extra"), levels)
        assertTrue(AiModelParsing.thinkingMatches("Extra", "Extra High"))
    }

    @Test fun scrapesAntigravityWebModelAndThinkingEffortSheets() {
        val modelEntries = listOf(
            "Model",
            "Gemini Neon Medium New",
            "Gemini Carbon Medium For your hardest, long-horizon tasks",
            "Gemini Helium High New",
            "Gemini Hydrogen Medium The precursor to Helium for speed and efficiency",
            "Orchestrator (Neon) New",
            "Orchestrator (Carbon) New",
            "Claude Opus 5.5 Medium",
            "Claude Sonnet 5.5 Medium",
            "View Usage",
            "Google AI Pro Higher limits on AI Ultra",
        )
        val (models, _) = AiModelParsing.scrapeAntigravityWebSheet(modelEntries)
        assertEquals(
            listOf(
                "Gemini Neon", "Gemini Carbon", "Gemini Helium", "Gemini Hydrogen",
                "Orchestrator (Neon)", "Orchestrator (Carbon)", "Claude Opus 5.5", "Claude Sonnet 5.5",
            ),
            models!!.map { it.displayName },
        )
        assertFalse(models[4].supportsThinking)
        assertTrue(models[0].supportsThinking)

        val effortEntries = listOf("Back", "Gemini Neon", "Thinking effort", "About thinking effort", "Low", "Medium", "High", "Extra High")
        val (_, levels) = AiModelParsing.scrapeAntigravityWebSheet(effortEntries)
        assertEquals(listOf("Low", "Medium", "High", "Extra High"), levels)

        // Noise / error states must never overwrite valid catalogs.
        val (badAgyApp, _) = AiModelParsing.scrapeAntigravityAppSheet(
            listOf("Select model", "Higher effort thinks longer before answering.", "Couldn't refresh models.", "Retry"),
        )
        assertNull(badAgyApp)
        val (badAgyWeb, _) = AiModelParsing.scrapeAntigravityWebSheet(
            listOf("Model", "Automations", "Plugins", "Remote Control"),
        )
        assertNull(badAgyWeb)
    }

    @Test fun roundTripsCatalogSerialization() {
        val original = AiModelParsing.fallbackCatalog(AiFamily.GEMINI).copy(discoveredAtMs = 123456L)
        val json = AiModelParsing.serializeCatalog(original)
        val restored = AiModelParsing.deserializeCatalog(json)
        assertEquals(original, restored)
    }

    @Test fun ordersEdgeTreeModelsWithNeonCenteredAndHydrogenHeliumNeonCarbonStack() {
        // Antigravity Web (8 models): Neon centered, Hydrogen -> Helium -> Neon -> Carbon
        val agyWeb = AiModelParsing.orderForEdgeTree(AiModelParsing.fallbackCatalog(AiFamily.ANTIGRAVITY_WEB).models)
            .map { it.displayName }
        assertEquals(
            listOf(
                "Orchestrator (Neon)",
                "Orchestrator (Carbon)",
                "Gemini Hydrogen",
                "Gemini Helium",
                "Gemini Neon",
                "Gemini Carbon",
                "Claude Opus 5.5",
                "Claude Sonnet 5.5",
            ),
            agyWeb,
        )

        // Antigravity App (7 models): Neon at exact center index 3
        val agyApp = AiModelParsing.orderForEdgeTree(AiModelParsing.fallbackCatalog(AiFamily.ANTIGRAVITY_APP).models)
            .map { it.displayName }
        assertEquals(
            listOf(
                "Orchestrator",
                "Gemini Hydrogen",
                "Gemini Helium",
                "Gemini Neon",
                "Gemini Carbon",
                "Claude Opus 5.5",
                "Claude Sonnet 5.5",
            ),
            agyApp,
        )
        assertEquals("Gemini Neon", agyApp[agyApp.size / 2])

        // Gemini (4 models): Helium above Neon, Carbon below Neon
        val gemini = AiModelParsing.orderForEdgeTree(AiModelParsing.fallbackCatalog(AiFamily.GEMINI).models)
            .map { it.displayName }
        assertEquals(listOf("Auto", "Helium", "Neon", "Carbon"), gemini)
    }
}
