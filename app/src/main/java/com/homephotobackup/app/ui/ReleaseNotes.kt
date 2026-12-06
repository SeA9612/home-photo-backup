package com.homephotobackup.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * GitHub 릴리스 노트(마크다운)를 읽기 좋게 보여 준다. 릴리스 노트에 쓰는 형식만 다룬다:
 * 제목(#), 목록(- , 1. , 들여쓰기), 인용(>), 표(| |), 코드 블록(```), 굵게(**), 코드(`), 링크([글](주소) → 글).
 */
internal sealed interface NoteBlock {
    data class Heading(val text: String) : NoteBlock
    data class Bullet(val depth: Int, val marker: String?, val text: String) : NoteBlock
    data class Quote(val text: String) : NoteBlock
    data class Paragraph(val text: String, val bold: Boolean = false) : NoteBlock
    data class Code(val text: String) : NoteBlock
}

private val bulletLine = Regex("""^(\s*)(?:[-*+]|(\d+[.)]))\s+(.*)$""")
private val headingLine = Regex("""^#{1,6}\s+(.*)$""")
private val ruleLine = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
private val tableSeparator = Regex("""^\|?[\s:|-]+\|?$""")
private val linkPattern = Regex("""\[([^\]]+)]\([^)]*\)""")

internal fun parseReleaseNotes(markdown: String): List<NoteBlock> {
    val blocks = mutableListOf<NoteBlock>()
    var fence: StringBuilder? = null
    var afterBlank = true // 빈 줄 다음 줄은 앞 블록에 이어 붙이지 않는다.
    var inTable = false // 바로 앞 줄이 표의 행이었는지
    for (raw0 in markdown.replace("\r\n", "\n").split('\n')) {
        val raw = raw0.replace("\t", "    ").trimEnd()
        if (raw.trimStart().startsWith("```")) {
            if (fence == null) fence = StringBuilder()
            else { blocks += NoteBlock.Code(fence.toString().trimEnd('\n')); fence = null }
            afterBlank = true
            continue
        }
        if (fence != null) { fence.append(raw).append('\n'); continue }
        if (raw.isBlank()) { afterBlank = true; inTable = false; continue }
        val line = raw.trim()
        val prev = blocks.lastOrNull()
        val continues = !afterBlank
        afterBlank = false
        val heading = headingLine.find(line)
        val bullet = bulletLine.find(raw)
        when {
            // 릴리스 제목("사진 백업 0.1.5")은 화면 위에 이미 버전이 보이므로 뺀다.
            heading != null -> if (!heading.groupValues[1].startsWith("사진 백업")) blocks += NoteBlock.Heading(heading.groupValues[1])
            ruleLine.matches(line) -> afterBlank = true
            line.startsWith("|") -> {
                // 표는 행마다 칸을 ' · '로 이어 한 줄로 보이고, 첫 행(머리글)은 굵게 한다. 구분선(|---|)은 뺀다.
                if (!tableSeparator.matches(line)) {
                    val cells = line.trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }
                    blocks += NoteBlock.Paragraph(cells.joinToString(" · "), bold = !inTable)
                }
            }
            bullet != null -> blocks += NoteBlock.Bullet(
                (bullet.groupValues[1].length / 2).coerceAtMost(3), bullet.groupValues[2].ifEmpty { null }, bullet.groupValues[3],
            )
            line.startsWith(">") -> {
                val text = line.removePrefix(">").trim()
                if (text.isEmpty()) Unit
                else if (continues && prev is NoteBlock.Quote) blocks[blocks.lastIndex] = NoteBlock.Quote(prev.text + " " + text)
                else blocks += NoteBlock.Quote(text)
            }
            // 줄바꿈만 하고 이어 쓴 줄은 앞 문단·목록에 붙인다.
            continues && prev is NoteBlock.Paragraph && !inTable -> blocks[blocks.lastIndex] = prev.copy(text = prev.text + " " + line)
            continues && prev is NoteBlock.Bullet && raw.startsWith(" ") -> blocks[blocks.lastIndex] = prev.copy(text = prev.text + " " + line)
            else -> blocks += NoteBlock.Paragraph(line)
        }
        inTable = line.startsWith("|")
    }
    fence?.let { blocks += NoteBlock.Code(it.toString().trimEnd('\n')) }
    return blocks
}

/** **굵게**는 굵은 글씨로, `코드`는 그대로(안의 ** 는 굵게로 보지 않음), [링크](주소)는 글자만 남긴다. */
internal fun inlineMarkdown(text: String): AnnotatedString = buildAnnotatedString {
    val segments = text.split('`')
    segments.forEachIndexed { s, segment ->
        val isCode = s % 2 == 1 && s < segments.lastIndex
        if (isCode) { withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(segment) }; return@forEachIndexed }
        if (s % 2 == 1) append('`')
        val parts = linkPattern.replace(segment) { it.groupValues[1] }.split("**")
        parts.forEachIndexed { i, part ->
            // 짝이 맞지 않는 마지막 ** 뒤는 그냥 글자로 둔다.
            if (i % 2 == 1 && i < parts.lastIndex) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(part) }
            else {
                if (i % 2 == 1) append("**")
                append(part)
            }
        }
    }
}

private fun NoteBlock.length(): Int = when (this) {
    is NoteBlock.Heading -> text.length
    is NoteBlock.Bullet -> text.length
    is NoteBlock.Quote -> text.length
    is NoteBlock.Paragraph -> text.length
    is NoteBlock.Code -> text.length
}

/** 릴리스 노트. 너무 길면 앞부분만 보이고 나머지는 GitHub에서 보라고 안내한다. */
@Composable
internal fun ReleaseNotesView(markdown: String, maxBlocks: Int = 40, maxChars: Int = 2000) {
    val all = remember(markdown) { parseReleaseNotes(markdown) }
    if (all.isEmpty()) return
    // 블록 수와 글자 수 둘 다 넘지 않는 만큼만 보인다.
    val blocks = remember(all) {
        var total = 0
        all.take(maxBlocks).takeWhile { total += it.length(); total <= maxChars }.ifEmpty { all.take(1) }
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val body = MaterialTheme.typography.bodyMedium
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.forEachIndexed { i, block ->
            when (block) {
                is NoteBlock.Heading -> Text(
                    inlineMarkdown(block.text),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = if (i == 0) 0.dp else 8.dp),
                )
                is NoteBlock.Bullet -> Row(Modifier.padding(start = (block.depth * 14).dp)) {
                    Text(
                        block.marker ?: if (block.depth == 0) "•" else "◦", style = body, color = Palette.Teal,
                        modifier = Modifier.width(if (block.marker != null) 22.dp else 14.dp),
                    )
                    Text(inlineMarkdown(block.text), style = body, color = muted)
                }
                is NoteBlock.Quote -> Row(
                    Modifier
                        .height(IntrinsicSize.Min)
                        .background(Palette.TealSoft, RoundedCornerShape(8.dp))
                        .padding(vertical = 6.dp),
                ) {
                    Box(
                        Modifier
                            .padding(start = 6.dp)
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(Palette.Teal, RoundedCornerShape(2.dp))
                    )
                    Text(inlineMarkdown(block.text), style = body, color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(start = 8.dp, end = 8.dp))
                }
                is NoteBlock.Paragraph -> Text(
                    inlineMarkdown(block.text), style = body, color = muted,
                    fontWeight = if (block.bold) FontWeight.Bold else null,
                )
                is NoteBlock.Code -> Text(
                    block.text,
                    style = body.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .background(Palette.Page, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
        if (blocks.size < all.size) Text("… 나머지 내용은 GitHub 릴리스 페이지에서 볼 수 있습니다.", style = body, color = muted)
    }
}
