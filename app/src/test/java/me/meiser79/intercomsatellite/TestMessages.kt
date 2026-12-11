package me.meiser79.intercomsatellite

import java.io.File

/**
 * English UI texts for engine tests, read from the real default resource file (no Android Context
 * needed).
 */
internal class TestMessages : Messages(null) {
    override fun get(id: Int, vararg args: Any?): String {
        val text = TEXTS[id] ?: throw IllegalStateException("No English text for string id $id")
        return if (args.isEmpty()) text else String.format(text, *args)
    }

    override fun plural(id: Int, count: Int, vararg args: Any?): String {
        val forms = PLURALS[id] ?: throw IllegalStateException("No English plural for id $id")
        return String.format(if (count == 1) forms[0] else forms[1], *args)
    }

    private companion object {
        val TEXTS: Map<Int, String> = load()
        val PLURALS: Map<Int, Array<String>> = loadPlurals()

        fun xml(): String = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)

        /** English "one" and "other" forms by id. */
        fun loadPlurals(): Map<Int, Array<String>> {
            val xml = xml()
            val byId = HashMap<Int, Array<String>>()
            for (field in R.plurals::class.java.fields) {
                val m =
                    Regex(
                            "<plurals name=\"" + field.name +
                                "\">\\s*<item quantity=\"one\">(.*?)</item>\\s*" +
                                "<item quantity=\"other\">(.*?)</item>",
                            RegexOption.DOT_MATCHES_ALL,
                        )
                        .find(xml) ?: continue
                byId[field.getInt(null)] = arrayOf(m.groupValues[1], m.groupValues[2])
            }
            return byId
        }

        fun load(): Map<Int, String> {
            val byName = HashMap<String, String>()
            for (m in Regex("<string name=\"([^\"]+)\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).findAll(xml()))
                byName[m.groupValues[1]] = m.groupValues[2].replace("\\n", "\n").replace("&amp;", "&")
            val byId = HashMap<Int, String>()
            for (field in R.string::class.java.fields) {
                val text = byName[field.name] ?: continue
                byId[field.getInt(null)] = text
            }
            return byId
        }
    }
}
