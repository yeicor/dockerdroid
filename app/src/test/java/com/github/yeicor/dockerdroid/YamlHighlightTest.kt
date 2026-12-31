package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class YamlHighlightTest {
    @Test
    fun highlightsKeysValuesCommentsAndLists() {
        val yaml = """
            services:
              web:
                image: nginx:1.27
                ports:
                  - "8080:80" # public
                restart: unless-stopped
                replicas: 3
                enabled: true
        """.trimIndent()
        val spans = yamlSpans(yaml)

        fun kindsFor(fragment: String): List<YamlKind> {
            val start = yaml.indexOf(fragment)
            check(start >= 0) { "missing fragment $fragment" }
            val end = start + fragment.length
            return spans.filter { it.start >= start && it.end <= end }.map { it.kind }
        }

        assertEquals(listOf(YamlKind.KEY), kindsFor("services"))
        assertEquals(listOf(YamlKind.KEY), kindsFor("image"))
        assertEquals(listOf(YamlKind.STRING), kindsFor("nginx:1.27"))
        assertEquals(listOf(YamlKind.PUNCT), kindsFor("-"))
        assertEquals(listOf(YamlKind.STRING), kindsFor("\"8080:80\""))
        assertEquals(listOf(YamlKind.COMMENT), kindsFor("# public"))
        assertEquals(listOf(YamlKind.STRING), kindsFor("unless-stopped"))
        assertEquals(listOf(YamlKind.NUMBER), kindsFor("3"))
        assertEquals(listOf(YamlKind.BOOLEAN), kindsFor("true"))
    }

    @Test
    fun ignoresHashInsideQuotedValue() {
        val yaml = "environment:\n  TOKEN: \"a#b\"\n"
        val spans = yamlSpans(yaml)
        assertTrue(spans.none { it.kind == YamlKind.COMMENT })
        val value = yaml.indexOf("\"a#b\"")
        assertTrue(spans.any { it.kind == YamlKind.STRING && it.start == value })
    }

    @Test
    fun handlesAnchorsAndBlockScalars() {
        val yaml = "x-common: &common\n  command: |\n    echo hi\n"
        val spans = yamlSpans(yaml)
        assertTrue(spans.any { it.kind == YamlKind.ANCHOR && yaml.substring(it.start, it.end) == "&common" })
        assertTrue(spans.any { it.kind == YamlKind.PUNCT && yaml.substring(it.start, it.end) == "|" })
    }
}
