package me.meiser79.intercomsatellite

import java.io.File
import java.util.TreeSet
import org.junit.Assert.assertEquals
import org.junit.Test

/** English (default) and German resources must define the same names and placeholders. */
class StringResourcesTest {
    @Test
    fun germanAndEnglishDefineTheSameStrings() {
        assertEquals(
            names(read("src/main/res/values/strings.xml")),
            names(read("src/main/res/values-de/strings.xml")),
        )
    }

    @Test
    fun placeholdersMatchBetweenLanguages() {
        val german = read("src/main/res/values-de/strings.xml")
        for (en in ENTRY.findAll(read("src/main/res/values/strings.xml"))) {
            val name = en.groupValues[2]
            val de =
                Regex(
                        "<(string|string-array|plurals) name=\"" + Regex.escape(name) + "\">(.*?)</\\1>",
                        RegexOption.DOT_MATCHES_ALL,
                    )
                    .find(german) ?: continue
            assertEquals(name, placeholders(en.groupValues[3]), placeholders(de.groupValues[2]))
        }
    }

    private companion object {
        val ENTRY =
            Regex("<(string|string-array|plurals) name=\"([^\"]+)\">(.*?)</\\1>", RegexOption.DOT_MATCHES_ALL)
        val PLACEHOLDER = Regex("%(\\d+\\$)?[sd]")

        fun read(path: String): String = File(path).readText(Charsets.UTF_8)

        fun names(xml: String): Set<String> = ENTRY.findAll(xml).mapTo(TreeSet()) { it.groupValues[2] }

        fun placeholders(text: String): Set<String> = PLACEHOLDER.findAll(text).mapTo(TreeSet()) { it.value }
    }
}
