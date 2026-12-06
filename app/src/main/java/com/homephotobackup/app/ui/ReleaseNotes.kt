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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * GitHub 릴리스 노트(마크다운)를 읽기 좋게 보여 준다. 릴리스 노트에 쓰는 형식만 다룬다:
 * 제목(#), 목록(- , 들여쓰기), 인용(>), 굵게(**), 코드(`), 링크([글](주소) → 글).
 */
internal sealed interface NoteBlock {
    data class Heading(val text: String) : NoteBlock
    data class Bullet(val depth: Int, val text: String) : NoteBlock
    data class Quote(val text: String) : NoteBlock
    data class Paragraph(val text: String) : NoteBlock
}

private val bulletLine = Regex("""^(\s*)[-*]\s+(.*)$""")
private val headingLine = Regex("""^#{1,6}\s+(.*)$""")
private val linkPattern = Regex("""\[([^\]]+)]\([^)]*\)""")

internal fun parseReleaseNotes(markdown: String): List<NoteBlock> {
    val blocks = mutableListOf<NoteBlock>()
    var inFence = false
    for (raw in markdown.replace("\r\n", "\n").split('\n')) {
        val line = raw.trimEnd()
        if (line.trimStart().startsWith("```")) { inFence = !inFence; continue }
        if (inFence) { if (line.isNotBlank()) blocks += NoteBlock.Paragraph(line.trim()); continue }
        if (line.isBlank()) continue
        val heading = headingLine.find(line)
        val bullet = bulletLine.find(line)
        when {
            // 릴리스 제목("사진 백업 0.1.5")은 화면 위에 이미 버전이 보이므로 뺀다.
            heading != null && heading.groupValues[1].startsWith("사진 백업") -> Unit
            heading != null -> blocks += NoteBlock.Heading(heading.groupValues[1])
            bullet != null -> blocks += NoteBlock.Bullet((bullet.groupValues[1].length / 2).coerceAtMost(3), bullet.groupValues[2])
            line.startsWith(">") -> blocks += NoteBlock.Quote(line.removePrefix(">").trim())
            else -> {
                // 줄바꿈만 하고 이어 쓴 문단은 앞 문단에 붙인다.
                val prev = blocks.lastOrNull()
                if (prev is NoteBlock.Paragraph && !raw.startsWith(" ")) blocks[blocks.lastIndex] = NoteBlock.Paragraph(prev.text + " " + line.trim())
                else if (prev is NoteBlock.Bullet && raw.startsWith(" ")) blocks[blocks.lastIndex] = prev.copy(text = prev.text + " " + line.trim())
                else blocks += NoteBlock.Paragraph(line.trim())
            }
        }
    }
    return blocks
}

/** **굵게**는 굵은 글씨로, `코드`와 [링크](주소)는 글자만 남긴다. */
internal fun inlineMarkdown(text: String): AnnotatedString {
    val plain = linkPattern.replace(text) { it.groupValues[1] }.replace("`", "")
    return buildAnnotatedString {
        val parts = plain.split("**")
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

/** 릴리스 노트. 너무 길면 앞부분만 보이고 나머지는 GitHub에서 보라고 안내한다. */
@Composable
internal fun ReleaseNotesView(markdown: String, maxBlocks: Int = 30) {
    val blocks = remember(markdown) { parseReleaseNotes(markdown) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val body = MaterialTheme.typography.bodyMedium
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.take(maxBlocks).forEachIndexed { i, block ->
            when (block) {
                is NoteBlock.Heading -> Text(
                    inlineMarkdown(block.text),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = if (i == 0) 0.dp else 8.dp),
                )
                is NoteBlock.Bullet -> Row(Modifier.padding(start = (block.depth * 14).dp)) {
                    Text(if (block.depth == 0) "•" else "◦", style = body, color = Palette.Teal, modifier = Modifier.width(14.dp))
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
                is NoteBlock.Paragraph -> Text(inlineMarkdown(block.text), style = body, color = muted)
            }
        }
        if (blocks.size > maxBlocks) Text("… 나머지 내용은 GitHub 릴리스 페이지에서 볼 수 있습니다.", style = body, color = muted)
    }
}
