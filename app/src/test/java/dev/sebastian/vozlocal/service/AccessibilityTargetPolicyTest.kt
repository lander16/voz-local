package dev.sebastian.vozlocal.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityTargetPolicyTest {
    private val allowed = AccessibilityTarget(
        packageName = "com.example.notes",
        windowId = 7,
        editable = true,
        enabled = true,
        password = false,
        accessibilityDataSensitive = false,
        stableId = "view:com.example.notes:id/editor",
    )

    @Test
    fun deniedPackagesAreRejectedBeforeNodeInspection() {
        assertFalse(AccessibilityTargetPolicy.canObservePackage("com.bank.app", setOf("com.bank.app")))
        assertFalse(AccessibilityTargetPolicy.canTarget(allowed.copy(packageName = "com.bank.app"), setOf("com.bank.app")))
    }

    @Test
    fun passwordAndSensitiveInputsAreNeverTargets() {
        assertFalse(AccessibilityTargetPolicy.canTarget(allowed.copy(password = true), emptySet()))
        assertFalse(AccessibilityTargetPolicy.canTarget(allowed.copy(accessibilityDataSensitive = true), emptySet()))
    }

    @Test
    fun targetMustBeEditableAndEnabled() {
        assertFalse(AccessibilityTargetPolicy.canTarget(allowed.copy(editable = false), emptySet()))
        assertFalse(AccessibilityTargetPolicy.canTarget(allowed.copy(enabled = false), emptySet()))
        assertTrue(AccessibilityTargetPolicy.canTarget(allowed, emptySet()))
    }

    @Test
    fun insertionRequiresTheOriginalPackageAndWindow() {
        assertTrue(AccessibilityTargetPolicy.matchesRecordingTarget(allowed, allowed.copy(editable = false)))
        assertFalse(AccessibilityTargetPolicy.matchesRecordingTarget(allowed, allowed.copy(windowId = 8)))
        assertFalse(AccessibilityTargetPolicy.matchesRecordingTarget(allowed, allowed.copy(packageName = "com.example.other")))
        assertFalse(AccessibilityTargetPolicy.matchesRecordingTarget(allowed, allowed.copy(stableId = "view:com.example.notes:id/other")))
        assertFalse(AccessibilityTargetPolicy.matchesRecordingTarget(allowed, allowed.copy(stableId = null)))
    }

    @Test
    fun insertionFailsClosedWithoutFrameworkIdentity() {
        assertFalse(AccessibilityTargetPolicy.hasStableIdentity(allowed.copy(stableId = null)))
        assertTrue(AccessibilityTargetPolicy.hasStableIdentity(allowed))
    }

    @Test
    fun placeholderDetectionUsesFrameworkHintStateAndEmptyControls() {
        assertTrue(AccessibilityTargetPolicy.isPlaceholderText(""))
        assertTrue(AccessibilityTargetPolicy.isPlaceholderText("   "))
        assertTrue(AccessibilityTargetPolicy.isPlaceholderText("Custom Hint", isShowingHintText = true))
    }

    @Test
    fun placeholderDetectionPreservesAmbiguousNonemptyText() {
        // Known placeholders are preserved when the cursor is positioned as user-entered text
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("message", selectionStart = 7, selectionEnd = 7))
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("buscar", selectionStart = 6, selectionEnd = 6))
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("Ask Google", selectionStart = 10, selectionEnd = 10))
        assertFalse(
            AccessibilityTargetPolicy.isPlaceholderText(
                "Enter your query here",
                hintText = "Enter your query here",
                selectionStart = 21,
                selectionEnd = 21,
            )
        )
        assertFalse(
            AccessibilityTargetPolicy.isPlaceholderText(
                "Search web",
                contentDescription = "Search web",
                selectionStart = 10,
                selectionEnd = 10,
            )
        )
        // Arbitrary user text is always preserved, even if unfocused or cursor at start
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("Hello world this is my dictation", selectionStart = 0, selectionEnd = 0))
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("Hello world this is my dictation", selectionStart = -1, selectionEnd = -1))
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("My bank note", selectionStart = 0, selectionEnd = 0))
        assertFalse(AccessibilityTargetPolicy.isPlaceholderText("My bank note", selectionStart = -1, selectionEnd = -1))
    }

    @Test
    fun messagingPromptInWhatsAppAndOtherAppsIsTreatedAsPlaceholder() {
        // WhatsApp on Android exposes text="Message" with null hint/contentDesc and selection at 0
        assertTrue(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Message",
                hintText = null,
                contentDescription = null,
                selectionStart = 0,
                selectionEnd = 0,
                packageName = "com.whatsapp",
                stableId = "view:com.whatsapp:id/entry",
            )
        )
        assertTrue(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Mensaje",
                hintText = null,
                contentDescription = null,
                selectionStart = 0,
                selectionEnd = 0,
                packageName = "com.whatsapp",
                stableId = "view:com.whatsapp:id/entry",
            )
        )
        // Unknown controls must NOT fall back to treating common words as placeholders
        for (word in listOf("Message", "Mensaje", "Search", "Buscar", "Type a message")) {
            assertFalse(
                "Expected '$word' without metadata in unknown field to be preserved as user text",
                AccessibilityTargetPolicy.isPlaceholderText(
                    text = word,
                    hintText = null,
                    contentDescription = null,
                    selectionStart = 0,
                    selectionEnd = 0,
                    packageName = "com.example.notes",
                    stableId = "view:com.example.notes:id/body",
                )
            )
        }
        // Matching framework metadata still classifies placeholders in other apps
        assertTrue(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Type a message",
                hintText = "Type a message",
                selectionStart = 0,
                selectionEnd = 0,
                packageName = "com.example.chat",
                stableId = "view:com.example.chat:id/composer",
            )
        )
        assertTrue(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Message",
                hintText = "Message",
                selectionStart = -1,
                selectionEnd = -1,
            )
        )
        assertTrue(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Message",
                contentDescription = "Message",
                selectionStart = -1,
                selectionEnd = -1,
            )
        )

        val result = AccessibilityTargetPolicy.computeInsertionText(
            rawText = "Message",
            textToInsert = "this is my dictation",
            selectionStart = 0,
            selectionEnd = 0,
            isPlaceholder = true,
        )
        org.junit.Assert.assertEquals("this is my dictation", result)
    }

    @Test
    fun matchingPromptWithCursorIsPreservedAsUserText() {
        assertFalse(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Message",
                contentDescription = "Message",
                selectionStart = 7,
                selectionEnd = 7,
            )
        )
        assertFalse(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Message",
                selectionStart = 7,
                selectionEnd = 7,
            )
        )

        val result = AccessibilityTargetPolicy.computeInsertionText(
            rawText = "Message",
            textToInsert = " received",
            selectionStart = 7,
            selectionEnd = 7,
            isPlaceholder = false,
        )
        org.junit.Assert.assertEquals("Message received", result)
    }

    @Test
    fun placeholderDetectionPrefersFrameworkStateOverMatchingMetadata() {
        assertTrue(
            AccessibilityTargetPolicy.isPlaceholderText(
                text = "Enter your query here",
                hintText = "Enter your query here",
                isShowingHintText = true
            )
        )
    }

    @Test
    fun computeInsertionReplacesPlaceholderCleanlyWithoutPrefixing() {
        // Bug reproduction: Field has "Ask Google", dictation is "what is the weather"
        val result = AccessibilityTargetPolicy.computeInsertionText(
            rawText = "Ask Google",
            textToInsert = "what is the weather",
            selectionStart = -1,
            selectionEnd = -1,
            isPlaceholder = true
        )
        org.junit.Assert.assertEquals("what is the weather", result)
    }

    @Test
    fun computeInsertionAppendsToExistingUserText() {
        val result = AccessibilityTargetPolicy.computeInsertionText(
            rawText = "Hello",
            textToInsert = "world",
            selectionStart = -1,
            selectionEnd = -1,
            isPlaceholder = false
        )
        org.junit.Assert.assertEquals("Hello world", result)
    }

    @Test
    fun computeInsertionRespectsSelectionInAmbiguousText() {
        val result = AccessibilityTargetPolicy.computeInsertionText(
            rawText = "buscar ahora",
            textToInsert = "después",
            selectionStart = 0,
            selectionEnd = 6,
            isPlaceholder = false
        )
        org.junit.Assert.assertEquals("después ahora", result)
    }

    @Test
    fun computeInsertionLowercasesCommonMidSentenceWordsForActiveLanguage() {
        org.junit.Assert.assertEquals(
            "Nos vemos porque llegué tarde",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "Nos vemos ",
                textToInsert = "Porque llegué tarde",
                selectionStart = 10,
                selectionEnd = 10,
                language = "es"
            )
        )
        org.junit.Assert.assertEquals(
            "I went because it rained",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "I went",
                textToInsert = "Because it rained",
                selectionStart = -1,
                selectionEnd = -1,
                language = "en"
            )
        )
        org.junit.Assert.assertEquals(
            "Nos vemos because it rained",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "Nos vemos ",
                textToInsert = "Because it rained",
                selectionStart = 10,
                selectionEnd = 10,
                language = "es,en"
            )
        )
    }

    @Test
    fun computeInsertionPreservesCapitalsAtSentenceStartAndForProperNounsAndAcronyms() {
        org.junit.Assert.assertEquals(
            "Hola. También quiero ir",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "Hola. ",
                textToInsert = "También quiero ir",
                selectionStart = 6,
                selectionEnd = 6,
                language = "es"
            )
        )
        org.junit.Assert.assertEquals(
            "Voy a Madrid mañana",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "Voy a ",
                textToInsert = "Madrid mañana",
                selectionStart = 6,
                selectionEnd = 6,
                language = "es"
            )
        )
        org.junit.Assert.assertEquals(
            "Use the API key",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "Use the ",
                textToInsert = "API key",
                selectionStart = 8,
                selectionEnd = 8,
                language = "en"
            )
        )
        org.junit.Assert.assertEquals(
            "My new iPhone works",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "My new ",
                textToInsert = "iPhone works",
                selectionStart = 7,
                selectionEnd = 7,
                language = "en"
            )
        )
        org.junit.Assert.assertEquals(
            "Ich mag Haus",
            AccessibilityTargetPolicy.computeInsertionText(
                rawText = "Ich mag ",
                textToInsert = "Haus",
                selectionStart = 8,
                selectionEnd = 8,
                language = "de"
            )
        )
    }
}
