package com.github.yeicor.dockerdroid

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

enum class YamlKind {
    KEY,
    STRING,
    NUMBER,
    BOOLEAN,
    COMMENT,
    PUNCT,
    ANCHOR,
}

data class YamlSpan(val start: Int, val end: Int, val kind: YamlKind)

private val yamlBooleanValues = setOf(
    "true", "false", "yes", "no", "on", "off", "null", "~",
)
private val yamlNumberRegex = Regex("^[-+]?(0x[0-9A-Fa-f]+|\\d+(\\.\\d+)?([eE][-+]?\\d+)?)$")

/** Tokenizes the supported YAML subset into non-overlapping source ranges. */
fun yamlSpans(text: String): List<YamlSpan> {
    val spans = ArrayList<YamlSpan>()
    var lineStart = 0
    while (lineStart < text.length) {
        var lineEnd = text.indexOf('\n', lineStart)
        val hasNewline = lineEnd >= 0
        if (!hasNewline) lineEnd = text.length
        var contentEnd = lineEnd
        if (contentEnd > lineStart && text[contentEnd - 1] == '\r') contentEnd--
        scanYamlLine(text, lineStart, contentEnd, spans)
        if (!hasNewline) break
        lineStart = lineEnd + 1
    }
    return spans
}

private fun scanYamlLine(text: String, lineStart: Int, contentEnd: Int, spans: MutableList<YamlSpan>) {
    if (lineStart >= contentEnd) return

    var quote: Char? = null
    var escaped = false
    var commentStart = -1
    var i = lineStart
    while (i < contentEnd) {
        val ch = text[i]
        if (quote != null) {
            if (quote == '"' && escaped) {
                escaped = false
            } else if (quote == '"' && ch == '\\') {
                escaped = true
            } else if (ch == quote) {
                quote = null
            }
        } else if (ch == '"' || ch == '\'') {
            quote = ch
        } else if (ch == '#' && (i == lineStart || text[i - 1].isWhitespace())) {
            commentStart = i
            break
        }
        i++
    }
    val bodyEnd = if (commentStart >= 0) commentStart else contentEnd

    fun addComment() {
        if (commentStart < 0) return
        var end = contentEnd
        while (end > commentStart && text[end - 1].isWhitespace()) end--
        if (end > commentStart) spans.add(YamlSpan(commentStart, end, YamlKind.COMMENT))
    }

    var pos = lineStart
    while (pos < bodyEnd && text[pos].isWhitespace()) pos++
    if (pos >= bodyEnd) {
        addComment()
        return
    }

    val trimmedHead = text.substring(pos, bodyEnd).trimEnd()
    if (trimmedHead == "---" || trimmedHead == "...") {
        spans.add(YamlSpan(pos, pos + trimmedHead.length, YamlKind.PUNCT))
        addComment()
        return
    }

    if (text[pos] == '-' && (pos + 1 >= bodyEnd || text[pos + 1].isWhitespace())) {
        spans.add(YamlSpan(pos, pos + 1, YamlKind.PUNCT))
        pos++
        while (pos < bodyEnd && text[pos].isWhitespace()) pos++
    }

    if (pos < bodyEnd) {
        val colon = findYamlKeyColon(text, pos, bodyEnd)
        if (colon >= 0) {
            spans.add(YamlSpan(pos, colon, YamlKind.KEY))
            spans.add(YamlSpan(colon, colon + 1, YamlKind.PUNCT))
            pos = colon + 1
            while (pos < bodyEnd && text[pos].isWhitespace()) pos++
        }
    }

    if (pos < bodyEnd) {
        scanYamlValue(text, pos, bodyEnd, spans)
    }
    addComment()
}

private fun findYamlKeyColon(text: String, start: Int, end: Int): Int {
    if (start >= end) return -1
    val first = text[start]
    if (first == '"' || first == '\'') {
        var i = start + 1
        var escaped = false
        while (i < end) {
            val ch = text[i]
            if (first == '"' && escaped) {
                escaped = false
            } else if (first == '"' && ch == '\\') {
                escaped = true
            } else if (ch == first) {
                break
            }
            i++
        }
        if (i >= end) return -1
        i++
        while (i < end && text[i].isWhitespace()) i++
        if (i < end && text[i] == ':' && (i + 1 == end || text[i + 1].isWhitespace())) {
            return i
        }
        return -1
    }
    for (i in start until end) {
        if (text[i] == ':' && (i + 1 == end || text[i + 1].isWhitespace())) {
            if (i == start) return -1
            return i
        }
    }
    return -1
}

private fun scanYamlValue(text: String, start: Int, end: Int, spans: MutableList<YamlSpan>) {
    var valueEnd = end
    while (valueEnd > start && text[valueEnd - 1].isWhitespace()) valueEnd--
    if (valueEnd <= start) return
    val first = text[start]
    if (first == '&' || first == '*' || first == '!') {
        var i = start + 1
        while (i < valueEnd && !text[i].isWhitespace()) i++
        spans.add(YamlSpan(start, i, YamlKind.ANCHOR))
        return
    }
    if (first == '|' || first == '>') {
        var i = start + 1
        while (i < valueEnd && !text[i].isWhitespace()) i++
        spans.add(YamlSpan(start, i, YamlKind.PUNCT))
        return
    }
    if (first == '"' || first == '\'') {
        var i = start + 1
        var escaped = false
        while (i < valueEnd) {
            val ch = text[i]
            if (first == '"' && escaped) {
                escaped = false
            } else if (first == '"' && ch == '\\') {
                escaped = true
            } else if (ch == first) {
                i++
                break
            }
            i++
        }
        spans.add(YamlSpan(start, i, YamlKind.STRING))
        return
    }
    val value = text.substring(start, valueEnd)
    val kind = when {
        value.lowercase() in yamlBooleanValues -> YamlKind.BOOLEAN
        yamlNumberRegex.matches(value) -> YamlKind.NUMBER
        else -> YamlKind.STRING
    }
    spans.add(YamlSpan(start, valueEnd, kind))
}

fun highlightYaml(text: String): AnnotatedString {
    val spans = yamlSpans(text)
    return buildAnnotatedString {
        append(text)
        for (span in spans) {
            if (span.end <= span.start) continue
            val style = when (span.kind) {
                YamlKind.KEY -> SpanStyle(color = AccentBlue, fontWeight = FontWeight.Medium)
                YamlKind.STRING -> SpanStyle(color = OkGreen)
                YamlKind.NUMBER -> SpanStyle(color = WarnAmber)
                YamlKind.BOOLEAN -> SpanStyle(color = WarnAmber, fontWeight = FontWeight.SemiBold)
                YamlKind.COMMENT -> SpanStyle(color = DimText, fontStyle = FontStyle.Italic)
                YamlKind.PUNCT -> SpanStyle(color = DimText)
                YamlKind.ANCHOR -> SpanStyle(color = Color(0xFFD2A8FF))
            }
            addStyle(style, span.start, span.end)
        }
    }
}

class YamlVisualTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText =
        TransformedText(highlightYaml(text.text), OffsetMapping.Identity)
}
