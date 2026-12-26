package com.hsp1020.elevate

import java.io.StringReader
import java.io.StringWriter
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.IdentityHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xml.sax.SAXException

/** Format adapter only: the common cue translator handles all text, retries and previews. */
internal class TtmlSubtitleDocument private constructor(
    private val document: Document,
    private val paragraphs: List<Paragraph>
) {
    private data class Segment(val node: Node, val original: String, val start: Int, val end: Int) {
        val text get() = original.substring(start, end)
    }

    private class Paragraph(val segments: List<Segment>, val marker: String) {
        val text = segments.joinToString(marker) { it.text }

        private fun parts(value: String): List<String>? =
            value.split(marker).takeIf { parts ->
                parts.size == segments.size && parts.none(String::isBlank) &&
                    parts.indices.none { i ->
                        segments[i].node.nodeType == Node.CDATA_SECTION_NODE && "]]>" in parts[i]
                    }
            }

        fun valid(value: String): Boolean = parts(value) != null

        fun apply(value: String?) {
            val translated = value?.let(::parts)
            val replacements = IdentityHashMap<Node, MutableList<Pair<Segment, String>>>()
            for ((i, segment) in segments.withIndex()) {
                replacements.getOrPut(segment.node) { mutableListOf() }
                    .add(segment to (translated?.get(i)?.trim() ?: segment.text))
            }
            for ((node, rows) in replacements) {
                val original = rows.first().first.original
                val result = StringBuilder(original)
                for ((segment, text) in rows.sortedByDescending { it.first.start })
                    result.replace(segment.start, segment.end, text)
                node.nodeValue = result.toString()
            }
        }
    }

    // One cue per paragraph. Required markers preserve inline style boundaries
    // without sending the XML tags, attributes, metadata or images to the model.
    val translationLines: List<String> = paragraphs.map(Paragraph::text)
    fun valid(index: Int, value: String): Boolean = paragraphs.getOrNull(index)?.valid(value) == true

    fun render(values: Map<Int, String>): String {
        paragraphs.forEachIndexed { index, paragraph -> paragraph.apply(values[index]) }
        val factory = TransformerFactory.newInstance()
        runCatching { factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        val transformer = factory.newTransformer().apply {
            setOutputProperty(OutputKeys.METHOD, "xml")
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.INDENT, "no")
        }
        return StringWriter().also {
            transformer.transform(DOMSource(document), StreamResult(it))
        }.toString()
    }

    companion object {
        private val declaredEncoding = Regex("""(?i)^\s*<\?xml\b[^?]*?\bencoding\s*=\s*["']([^"']+)["']""")
        private val doctype = Regex("""(?i)<!\s*(?:DOCTYPE|ENTITY)\b""")
        private val textRuns = Regex("[^\\r\\n]+")
        private val ttmlNamespaces = setOf("http://www.w3.org/ns/ttml", "http://www.w3.org/2006/10/ttaf1", "")

        // XML obeys its own encoding, not the external SRT encoding preference.
        fun decode(bytes: ByteArray): String {
            val prefix = bytes.copyOf(minOf(bytes.size, 512))
            val charset = when {
                prefix.size >= 2 && prefix[0] == 0xff.toByte() && prefix[1] == 0xfe.toByte() -> Charsets.UTF_16LE
                prefix.size >= 2 && prefix[0] == 0xfe.toByte() && prefix[1] == 0xff.toByte() -> Charsets.UTF_16BE
                prefix.size >= 4 && prefix[1] == 0.toByte() && prefix[3] == 0.toByte() -> Charsets.UTF_16LE
                prefix.size >= 4 && prefix[0] == 0.toByte() && prefix[2] == 0.toByte() -> Charsets.UTF_16BE
                prefix.size >= 3 && prefix[0] == 0xef.toByte() && prefix[1] == 0xbb.toByte() && prefix[2] == 0xbf.toByte() -> Charsets.UTF_8
                else -> declaredEncoding.find(prefix.toString(Charsets.ISO_8859_1))
                    ?.groupValues?.get(1)?.let(Charset::forName) ?: Charsets.UTF_8
            }
            return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        }

        fun parse(source: String): TtmlSubtitleDocument {
            // Never parse a DTD or let an XML document resolve any external data.
            require(!doctype.containsMatchIn(source)) { "Unsafe TTML declaration" }
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                isCoalescing = false
                runCatching { isXIncludeAware = false }
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            val builder = factory.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> throw SAXException("External XML entity rejected") }
            }
            val doc = builder.parse(InputSource(StringReader(source)))
            val root = doc.documentElement
            val namespace = root.namespaceURI.orEmpty()
            require(doc.doctype == null && root.localName == "tt" && namespace in ttmlNamespaces) {
                "Unsupported TTML document"
            }
            fun Element.isTtml(name: String) = localName == name && namespaceURI.orEmpty() == namespace
            fun walk(node: Node): Sequence<Node> = sequence {
                var child = node.firstChild
                while (child != null) {
                    yield(child)
                    child = child.nextSibling
                }
            }
            fun collectText(node: Node, result: MutableList<Segment>) {
                for (child in walk(node)) {
                    when (child.nodeType) {
                        Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                            val original = child.nodeValue.orEmpty()
                            for (run in textRuns.findAll(original)) {
                                val raw = run.value
                                if (raw.none { it.isLetterOrDigit() }) continue
                                val start = run.range.first + raw.indexOfFirst { !it.isWhitespace() }
                                val end = run.range.first + raw.indexOfLast { !it.isWhitespace() } + 1
                                result += Segment(child, original, start, end)
                            }
                        }
                        Node.ELEMENT_NODE -> if ((child as Element).isTtml("span")) collectText(child, result)
                    }
                }
            }
            val segments = mutableListOf<List<Segment>>()
            fun collectParagraphs(container: Node) {
                for (child in walk(container)) {
                    val element = child as? Element ?: continue
                    when {
                        element.isTtml("p") -> mutableListOf<Segment>().also {
                            collectText(element, it)
                            if (it.isNotEmpty()) segments += it
                        }
                        element.isTtml("div") || element.isTtml("body") -> collectParagraphs(element)
                    }
                }
            }
            walk(root).filterIsInstance<Element>().filter { it.isTtml("body") }.forEach(::collectParagraphs)
            check(segments.isNotEmpty()) { "No translatable TTML text" }
            // The existing shared cue masker treats [Tn] as protected tokens.
            // Choose a literal delimiter absent from every decoded text node.
            var id = Int.MAX_VALUE
            var marker: String
            do { marker = "[T${id--}]" } while (segments.any { row -> row.any { marker in it.original } })
            return TtmlSubtitleDocument(doc, segments.map { Paragraph(it, marker) })
        }
    }
}
