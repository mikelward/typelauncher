package app.typelauncher

import java.text.Normalizer

/**
 * This string with each accented letter replaced by its plain one ("Pokémon" ->
 * "Pokemon"), so search finds a name however it's typed. Every letter keeps its
 * index, so a match in the plain name marks the same letters of the real one. A
 * string with nothing to replace comes back as itself, unallocated. A letter of
 * its own rather than an accented one (ø, ß, ł) stays.
 */
internal fun String.withoutAccents(): String {
    val first = indices.firstOrNull { plainLetter(this[it]) != this[it] } ?: return this
    val plain = toCharArray()
    for (index in first until plain.size) plain[index] = plainLetter(plain[index])
    return String(plain)
}

private fun plainLetter(letter: Char): Char = when (letter) {
    in LATIN_GREEK_CYRILLIC -> plainLetters[letter - LATIN_GREEK_CYRILLIC.first]
    in EXTENDED_LATIN_GREEK -> plainExtendedLetters[letter - EXTENDED_LATIN_GREEK.first]
    else -> letter
}

private val LATIN_GREEK_CYRILLIC = '\u00C0'..'\u052F'
private val EXTENDED_LATIN_GREEK = '\u1E00'..'\u1FFF'

// Worked out once, on the first accented letter searched, so a keystroke costs one lookup a letter.
private val plainLetters by lazy { plainLettersOf(LATIN_GREEK_CYRILLIC) }
private val plainExtendedLetters by lazy { plainLettersOf(EXTENDED_LATIN_GREEK) }

private fun plainLettersOf(letters: CharRange): CharArray =
    CharArray(letters.count()) { offset ->
        val letter = letters.first + offset
        val parts = Normalizer.normalize(letter.toString(), Normalizer.Form.NFD)
        // A letter followed by nothing but combining marks.
        if (parts.length > 1 && parts[0].isLetter() && parts.drop(1).all { it in '\u0300'..'\u036F' }) parts[0] else letter
    }
