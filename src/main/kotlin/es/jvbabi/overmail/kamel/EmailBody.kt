package es.jvbabi.overmail.kamel

import es.jvbabi.overmail.kamel.util.MimeContent
import es.jvbabi.overmail.kamel.util.MimeUtility
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.MimePart
import java.io.InputStream

/**
 * Splits a message into its text body, its html body and its attachments.
 */
internal object EmailBody {

    data class Parts(
        val text: String?,
        val html: String?,
        val attachments: List<Email.Attachment>,
    )

    fun parse(message: Part, includeAttachments: Boolean): Parts =
        Collector(includeAttachments).apply { add(message) }.toParts()

    private class Collector(private val includeAttachments: Boolean) {
        private var text: StringBuilder? = null
        private var html: StringBuilder? = null
        private val attachments = mutableListOf<Email.Attachment>()

        fun toParts() = Parts(text?.toString(), html?.toString(), attachments)

        /**
         * Adds [content] - a [Part] or a [Multipart].
         */
        fun add(content: Any) {
            when (content) {
                is Multipart -> repeat(content.count) { add(content.getBodyPart(it)) }
                is Part -> addPart(content)
            }
        }

        private fun addPart(part: Part) {
            // A missing or unparsable Content-Type means text/plain, so nothing gets lost.
            // @see <a href="https://www.rfc-editor.org/rfc/rfc2045#section-5.2">RFC 2045 - 5.2. Content-Type Defaults</a>
            val contentType = runCatching { ContentType(part.contentType) }.getOrNull()

            when {
                dispositionOf(part) == Part.ATTACHMENT -> addAttachment(part, contentType)
                contentType?.match("multipart/*") == true -> add(contentOf(part))
                contentType == null -> addText(part, contentType, text ?: StringBuilder().also { text = it })
                contentType.match("text/html") -> addText(part, contentType, html ?: StringBuilder().also { html = it })
                // Every other text subtype (text/calendar, text/csv, ...) is readable as it stands and
                // is sometimes the only body a mail has, so it goes to the text body rather than nowhere.
                contentType.match("text/*") -> addText(part, contentType, text ?: StringBuilder().also { text = it })
                else -> addAttachment(part, contentType)
            }
        }

        private fun addText(part: Part, contentType: ContentType?, body: StringBuilder) {
            when (val content = contentOf(part)) {
                is String -> body.append(content)
                // Content types without a DataContentHandler - text/calendar, or anything unparsable -
                // are handed to us as a stream instead of a string.
                is InputStream -> body.append(content.use { it.readBytes() }.toString(MimeContent.charsetOf(contentType, null)))
            }
        }

        private fun addAttachment(part: Part, contentType: ContentType?) {
            if (!includeAttachments) return

            attachments += Email.Attachment(
                fileName = fileNameOf(part, contentType)?.let(MimeUtility::decode)?.ifBlank { null },
                contentType = contentType?.baseType?.lowercase() ?: "application/octet-stream",
                contentId = (part as? MimePart)?.contentID?.trim()?.removeSurrounding("<", ">"),
                isInline = dispositionOf(part) == Part.INLINE,
                data = MimeContent.bytesOf(part),
            )
        }

        /**
         * The lowercase disposition of [part], or `null` if it has none.
         *
         * jakarta.mail rejects the whole header if one of its parameters is malformed - for example
         * an unquoted encoded word like `filename==?UTF-8?Q?Kaufsbest=C3=A4tigung.pdf?=` - so the
         * disposition is then read from the raw header, which is all that is needed of it.
         */
        private fun dispositionOf(part: Part): String? =
            runCatching { part.disposition }.getOrElse { rawHeader(part, "Content-Disposition")?.substringBefore(';') }
                ?.trim()?.lowercase()?.ifEmpty { null }

        /**
         * The (still encoded) file name of [part]: the `filename` parameter of its disposition, or
         * else the `name` parameter of its content type. Falls back to a lenient reading of the raw
         * headers if jakarta.mail cannot parse them.
         */
        private fun fileNameOf(part: Part, contentType: ContentType?): String? =
            runCatching { part.fileName }.getOrNull()
                ?: rawHeader(part, "Content-Disposition")?.let { parameterOf(it, "filename") }
                ?: contentType?.getParameter("name")
                ?: rawHeader(part, "Content-Type")?.let { parameterOf(it, "name") }

        private fun rawHeader(part: Part, name: String): String? =
            runCatching { part.getHeader(name)?.firstOrNull() }.getOrNull()

        /**
         * Reads parameter [name] from [header] without validating it: a quoted value up to its closing
         * quote, an unquoted one up to the next `;`.
         */
        private fun parameterOf(header: String, name: String): String? {
            val match = Regex("""(?:^|;)\s*${Regex.escape(name)}\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;]*))""", RegexOption.IGNORE_CASE)
                .find(header) ?: return null
            val quoted = match.groups[1]?.value?.replace(Regex("""\\(.)"""), "$1")
            return (quoted ?: match.groupValues[2]).trim().ifEmpty { null }
        }

        private fun contentOf(part: Part): Any = if (part is MimePart) MimeContent.of(part) else part.content
    }
}
