package io.legado.app.feature.reader.core.source

import io.legado.app.domain.model.TextProjection
import io.legado.app.feature.reader.core.semantic.ReaderSemanticContract

sealed interface ReaderChapterSourceBlock {
    val chapterPosition: Int

    data class Text(
        val value: String,
        override val chapterPosition: Int,
        val isTitle: Boolean = false,
        val fontSizeScale: Float = 1f,
        val isSubtitle: Boolean = false,
    ) : ReaderChapterSourceBlock

    data class Image(
        val source: String,
        override val chapterPosition: Int,
    ) : ReaderChapterSourceBlock

    data class Paragraph(
        val items: List<ReaderChapterInlineSource>,
        override val chapterPosition: Int,
        val presentation: ReaderLocalPresentation.Paragraph? = null,
    ) : ReaderChapterSourceBlock

    data class Html(
        val value: String,
        override val chapterPosition: Int,
        val semanticLength: Int = value.length,
    ) : ReaderChapterSourceBlock

    data class PageBreak(override val chapterPosition: Int) : ReaderChapterSourceBlock
}

sealed interface ReaderChapterInlineSource {
    val chapterPosition: Int

    data class Text(
        val value: String,
        override val chapterPosition: Int,
        val style: ReaderInlineSourceStyle = ReaderInlineSourceStyle(),
    ) : ReaderChapterInlineSource
    data class Image(
        val source: String,
        override val chapterPosition: Int,
        /** Explicit HTML image action; source-URL options remain at the legacy boundary. */
        val action: String? = null,
        val presentation: ReaderLocalImagePresentation? = null,
    ) : ReaderChapterInlineSource
    data class BlankLine(override val chapterPosition: Int) : ReaderChapterInlineSource

}

data class ReaderLocalImagePresentation(
    val link: String? = null,
    val width: String? = null,
    val height: String? = null,
    val fontSizeScale: Float = 1f,
)

data class ReaderInlineSourceStyle(
    val colorArgb: Int? = null,
    val backgroundArgb: Int? = null,
    val fontWeight: Int? = null,
    val italic: Boolean? = null,
    val underline: Boolean = false,
    val strikeThrough: Boolean = false,
    val link: String? = null,
    val fontSizeScale: Float = 1f,
    val fontFamily: String? = null,
    val superscript: Boolean = false,
    val subscript: Boolean = false,
    /** Semantic HTML mark; its background color is resolved at draw time. */
    val marked: Boolean = false,
    val ruby: String? = null,
)

data class ReaderChapterSource(
    val chapterIndex: Int,
    val title: String,
    val blocks: List<ReaderChapterSourceBlock>,
    val characterCount: Int,
    /** Body text in UTF-16 code units; titles and visual capsules are outside this space. */
    val semanticContent: String = "",
    /** Input paragraph ordinals and positions for content processing/tests. */
    val paragraphs: List<ReaderSourceParagraph> = emptyList(),
    val anchorPositions: Map<String, Int> = emptyMap(),
) {
    /** Rebuild presentation-only titles without changing body anchors or reloading content. */
    fun withTitleVisibility(
        visible: Boolean,
        segmentation: ReaderTitleSegmentation = ReaderTitleSegmentation(),
    ): ReaderChapterSource {
        val body = blocks.filterNot { it is ReaderChapterSourceBlock.Text && it.isTitle }
        val titles = if (visible) segmentation.blocks(title) else emptyList()
        return copy(blocks = titles + body)
    }

    /** Highlight rules use the displayed segments, including inserted paragraph separators. */
    val semanticTitle: String
        get() = blocks.filterIsInstance<ReaderChapterSourceBlock.Text>()
            .filter { it.isTitle }.joinToString("") { "${it.value}\n" }
}

data class ReaderSourceParagraph(val ordinal: Int, val start: Int, val endExclusive: Int)

fun interface ReaderHtmlSemanticTextResolver {
    fun resolve(html: String): String
}

/** Converts processed BookContent paragraphs into renderer-owned semantic blocks. */
object ReaderChapterSourceParser {
    private val imagePattern = Regex("<img[^>]*src=\"([^\"]*(?:\"[^>]+\\})?)\"[^>]*>")

    fun parse(
        chapterIndex: Int,
        title: String,
        paragraphs: List<String>,
        includeTitle: Boolean,
        adaptSpecialStyle: Boolean,
        htmlSemanticTextResolver: ReaderHtmlSemanticTextResolver? = null,
        localPresentation: ReaderLocalPresentation? = null,
    ): ReaderChapterSource {
        val appearance = localPresentation?.bind(if (paragraphs.isEmpty()) "" else paragraphs.joinToString("\n", postfix = "\n"))
        val projection = appearance?.let { TextProjection(it.content.length) }
        val edits = mutableListOf<TextProjection.Edit>()
        var inputPosition = 0
        val result = mutableListOf<ReaderChapterSourceBlock>()
        val semanticContent = StringBuilder()
        val sourceParagraphs = mutableListOf<ReaderSourceParagraph>()
        var position = 0
        var ordinal = -1
        if (includeTitle && title.isNotBlank()) {
            result += ReaderTitleSegmentation().blocks(title)
        }
        paragraphs.forEach { rawParagraph ->
            val trimmed = rawParagraph.trim()
            val paragraphIndex = if (trimmed.isNotEmpty()) ++ordinal else -1
            val start = position
            fun recordParagraph() {
                if (paragraphIndex >= 0) sourceParagraphs += ReaderSourceParagraph(paragraphIndex, start, position)
            }
            if (adaptSpecialStyle && trimmed == "[newpage]") {
                if (projection != null) edits += TextProjection.Edit(inputPosition, inputPosition + rawParagraph.length + 1, 0)
                inputPosition += rawParagraph.length + 1
                result += ReaderChapterSourceBlock.PageBreak(position)
                recordParagraph()
                return@forEach
            }
            if (adaptSpecialStyle && trimmed.startsWith("<usehtml>") && trimmed.endsWith("</usehtml>")) {
                val html = trimmed.removePrefix("<usehtml>").removeSuffix("</usehtml>")
                val semanticText = requireNotNull(htmlSemanticTextResolver) { "Explicit HTML requires the platform resolver" }.resolve(html)
                val semanticLength = semanticText.length
                if (projection != null) edits += TextProjection.Edit(inputPosition,
                    inputPosition + rawParagraph.length, semanticLength)
                inputPosition += rawParagraph.length + 1
                result += ReaderChapterSourceBlock.Html(html, position, semanticLength)
                semanticContent.append(semanticText).append(ReaderSemanticContract.PARAGRAPH_BREAK)
                position += semanticLength + 1
                recordParagraph()
                return@forEach
            }
            val inlineItems = mutableListOf<ReaderChapterInlineSource>()
            val paragraphPosition = position
            var cursor = 0
            imagePattern.findAll(rawParagraph).forEach { match ->
                if (cursor < match.range.first) {
                    val text = rawParagraph.substring(cursor, match.range.first)
                    if (text.isNotEmpty()) {
                        inlineItems += ReaderChapterInlineSource.Text(text, position)
                        semanticContent.append(text)
                        position += text.length
                    }
                }
                if (projection != null) edits += TextProjection.Edit(inputPosition + match.range.first,
                    inputPosition + match.range.last + 1, 1)
                inlineItems += ReaderChapterInlineSource.Image(match.groupValues[1], position)
                semanticContent.append(ReaderSemanticContract.IMAGE_CHAR)
                position += 1
                cursor = match.range.last + 1
            }
            if (cursor < rawParagraph.length) {
                val text = rawParagraph.substring(cursor)
                if (text.isNotEmpty()) {
                    inlineItems += ReaderChapterInlineSource.Text(text, position)
                    semanticContent.append(text)
                    position += text.length
                }
            }
            if (inlineItems.isNotEmpty()) {
                result += ReaderChapterSourceBlock.Paragraph(inlineItems, paragraphPosition)
            }
            semanticContent.append(ReaderSemanticContract.PARAGRAPH_BREAK)
            position += 1 // Paragraph separator uses the same chapter-position unit as legacy layout.
            recordParagraph()
            inputPosition += rawParagraph.length + 1
        }
        val source = ReaderChapterSource(chapterIndex, title, result, position, semanticContent.toString(), sourceParagraphs)
        if (projection == null) return source
        projection.replace(edits)
        return checkNotNull(appearance).remapOrNull(projection, source.semanticContent)?.applyTo(source) ?: source
    }

    /** Existing assignment eligibility: images and explicit legacy HTML are not quote anchors.
     * Local books now use ordinary paragraphs, so all their visible dialogue follows this path.
     */
    fun castAnchorText(paragraphs: List<String>, adaptSpecialStyle: Boolean): List<String> =
        paragraphs.map { raw ->
            val trimmed = raw.trim()
            when {
                adaptSpecialStyle && trimmed == "[newpage]" -> ""
                adaptSpecialStyle && trimmed.startsWith("<usehtml>") && trimmed.endsWith("</usehtml>") -> ""
                else -> imagePattern.replace(raw, "\uFFFC")
            }
        }
}
