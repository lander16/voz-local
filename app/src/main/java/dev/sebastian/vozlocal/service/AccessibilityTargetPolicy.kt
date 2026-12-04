package dev.sebastian.vozlocal.service

import java.util.Locale

/** Immutable target facts, kept separate from framework node objects. */
data class AccessibilityTarget(
    val packageName: String,
    val windowId: Int,
    val editable: Boolean,
    val enabled: Boolean,
    val password: Boolean,
    val accessibilityDataSensitive: Boolean,
    /** Framework-supplied identity used to prevent a result moving to another field. */
    val stableId: String? = null,
)

/** Security boundary for the global dictation overlay. */
object AccessibilityTargetPolicy {
    fun canObservePackage(packageName: String?, deniedPackages: Set<String>): Boolean =
        !packageName.isNullOrBlank() && packageName !in deniedPackages

    fun canTarget(node: AccessibilityTarget?, deniedPackages: Set<String>): Boolean =
        node != null &&
            canObservePackage(node.packageName, deniedPackages) &&
            node.editable &&
            node.enabled &&
            !node.password &&
            !node.accessibilityDataSensitive

    fun hasStableIdentity(target: AccessibilityTarget?): Boolean =
        !target?.stableId.isNullOrBlank()

    fun matchesRecordingTarget(recordingTarget: AccessibilityTarget?, currentTarget: AccessibilityTarget?): Boolean =
        recordingTarget != null && currentTarget != null &&
            recordingTarget.packageName == currentTarget.packageName &&
            recordingTarget.windowId == currentTarget.windowId &&
            hasStableIdentity(recordingTarget) &&
            recordingTarget.stableId == currentTarget.stableId

    /**
     * Metadata-free placeholder prompts are scoped strictly to observed (packageName, stableId)
     * controls that render hint text directly into AccessibilityNodeInfo.text without setting
     * hintText, contentDescription, or isShowingHintText.
     */
    val TRUSTED_FALLBACK_PLACEHOLDER_FIELDS: Map<Pair<String, String>, Set<String>> = mapOf(
        ("com.whatsapp" to "view:com.whatsapp:id/entry") to setOf("message", "mensaje"),
    )

    fun isPlaceholderText(
        text: String,
        hintText: String? = null,
        contentDescription: String? = null,
        isShowingHintText: Boolean = false,
        selectionStart: Int = -1,
        selectionEnd: Int = -1,
        packageName: String? = null,
        stableId: String? = null,
    ): Boolean {
        if (text.isBlank()) return true
        if (isShowingHintText) return true

        // When a user has actively typed text or positioned the cursor beyond index 0,
        // or has an active range selection, treat it as real user content.
        val hasCursorBeyondStart = selectionStart > 0 || selectionEnd > 0
        if (hasCursorBeyondStart) return false

        val trimmed = text.trim()
        val normalized = trimmed.lowercase(Locale.ROOT)
        if (!hintText.isNullOrBlank() && normalized == hintText.trim().lowercase(Locale.ROOT)) {
            return true
        }
        if (!contentDescription.isNullOrBlank() && normalized == contentDescription.trim().lowercase(Locale.ROOT)) {
            return true
        }

        if (packageName.isNullOrBlank() || stableId.isNullOrBlank()) {
            return false
        }
        val allowedPrompts = TRUSTED_FALLBACK_PLACEHOLDER_FIELDS[packageName to stableId] ?: return false
        return normalized in allowedPrompts
    }

    private val COMMON_LOWERCASE_WORDS: Map<String, Set<String>> = mapOf(
        "en" to ("a about after again all also am an and another any are as at be because been before being but by " +
            "can could did do does doing don't done each even every few for from get gets getting go goes going gonna got " +
            "had has have having he her here hers him his how however if in into is it it's its just let let's like made " +
            "make many maybe me might more most much must my need no not now of off oh ok okay on once one only or other our " +
            "out over please so some still such than thank thanks that that's the their them then there there's these they " +
            "this those though through to too under until up us very was we well were what when where which while who why " +
            "will with would yeah yes yet you your").split(' ').toSet(),
        "es" to ("a al algo así aunque bien cada como con cuando de del desde donde el ella ellas ellos en entonces era es " +
            "esa ese eso esta este esto está están estoy fue gracias ha hay la las le les lo los me mi mientras muy más nada " +
            "ni no nos o otra otro para pero poco por porque pues que qué se si sin sobre solo son su sus también tan te " +
            "tengo tiene todo todos tu un una uno vale vamos y ya yo").split(' ').toSet(),
        "fr" to ("à au aux avec ce cela ces cette c'est comme dans de des donc du elle elles en est et était il ils je j'ai la le les leur lui mais me merci moi mon ne nous on ou où oui par pas peut plus pour quand que qui sa sans se ses si son sont sur ta te tes toi ton tout tous très tu un une vous vos votre y ça").split(' ').toSet(),
        "it" to ("a al alla anche che chi ci come con da dal del della di e è gli grazie ha hanno i il in io la le li lo lui ma mi mio mia ne nel nella no non noi per perché più poi qui se si sì sono su sua suo ti tu tutto tutti un una uno voi").split(' ').toSet(),
        "pt" to ("a à ao aos as com como da das de do dos e é ela elas ele eles em então essa esse esta este eu foi isso já mas me meu minha muito na nas não no nos o obrigado obrigada os ou para pela pelo por porque pra quando que se sem seu sua também tem tudo um uma você vocês").split(' ').toSet(),
    )

    private fun languageCodes(language: String?): List<String> {
        val raw = language?.trim().orEmpty()
        if (raw.isEmpty() || raw == "auto") return listOf("es", "en")
        return raw.split(',')
            .map { it.trim().substringBefore('-').substringBefore('_').lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * Returns true when text before the cursor leaves the insertion at a sentence start:
     * empty/null, only whitespace/closing quotes/brackets, or preceded by sentence-ending punctuation.
     */
    fun startsSentence(before: String?): Boolean {
        if (before == null) return true
        for (c in before.reversed()) {
            if (c == '\n' || c == '\r') return true
            if (c.isWhitespace() || c in "\"”’')]»") continue
            return c in ".!?…。"
        }
        return true
    }

    /**
     * Lowercases a leading common lowercase word when inserting mid-sentence.
     * Preserves proper nouns (unknown words), "I" / "I'...", all-caps acronyms,
     * camelCase identifiers, and German text.
     */
    fun adjustForCursorContext(text: String, beforeCursor: String?, language: String?): String {
        if (text.isEmpty() || startsSentence(beforeCursor)) return text
        val codes = languageCodes(language)
        if (codes.all { it == "de" || it == "lb" }) return text

        val start = text.indexOfFirst { !it.isWhitespace() }
        if (start < 0 || !text[start].isUpperCase()) return text

        val word = text.substring(start).takeWhile { it.isLetter() || it == '\'' || it == '’' }
        if (word.isEmpty()) return text
        if (word == "I" || word.startsWith("I'") || word.startsWith("I’")) return text

        val letters = word.filter(Char::isLetter)
        if (letters.length >= 2 && letters == letters.uppercase(Locale.ROOT)) return text
        if (letters.drop(1).any(Char::isUpperCase)) return text

        val loweredWord = word.lowercase(Locale.ROOT)
        val isKnownCommon = codes.any { code -> COMMON_LOWERCASE_WORDS[code]?.contains(loweredWord) == true }
        if (!isKnownCommon) return text

        val lowerFirst = text[start].lowercaseChar()
        return text.substring(0, start) + lowerFirst + text.substring(start + 1)
    }

    fun computeInsertionText(
        rawText: String,
        textToInsert: String,
        selectionStart: Int = -1,
        selectionEnd: Int = -1,
        isPlaceholder: Boolean = false,
        language: String? = null,
    ): String {
        val existingText = if (isPlaceholder) "" else rawText
        if (existingText.isEmpty()) return textToInsert

        val insertionStart = minOf(selectionStart, selectionEnd)
        val insertionEnd = maxOf(selectionStart, selectionEnd)
        val validSelection = insertionStart >= 0 && insertionEnd >= insertionStart && insertionEnd <= existingText.length
        val beforeCursor = if (validSelection) existingText.substring(0, insertionStart) else existingText
        val adjustedInsert = if (language != null) {
            adjustForCursorContext(textToInsert, beforeCursor, language)
        } else {
            textToInsert
        }

        return if (validSelection) {
            existingText.replaceRange(insertionStart, insertionEnd, adjustedInsert)
        } else {
            if (existingText.endsWith(" ") || adjustedInsert.startsWith(" ")) {
                existingText + adjustedInsert
            } else {
                "$existingText $adjustedInsert"
            }
        }
    }
}
