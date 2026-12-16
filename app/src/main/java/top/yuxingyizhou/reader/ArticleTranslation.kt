package top.yuxingyizhou.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val protectedText = Regex(
    """https?://[^\s<>]+|www\.[^\s<>]+|[\w.+-]+@[\w.-]+\.\w+|`+[^`]+`+|\\\([\s\S]*?\\\)|\\\[[\s\S]*?\\\]|\$\$[\s\S]*?\$\$|\$[^$\n]+\$""",
    RegexOption.IGNORE_CASE
)

private data class Fragment(val original: String, val id: Int? = null)

// Key -1 is the article title. Other keys are indices in the unmodified native block list.
internal suspend fun TranslationManager.translate(title: String, blocks: List<ArticleBlock>): Map<Int,String> =
    withContext(Dispatchers.Default) {
        val lines = linkedMapOf<Int,List<Fragment>>()
        val inputs = mutableListOf<String>()
        fun line(index: Int, spans: List<ArticleSpan>) {
            val pieces = mutableListOf<Fragment>()
            fun text(value: String) {
                var start = 0
                while (start < value.length) {
                    var end = minOf(start+2400,value.length)
                    if (end < value.length) {
                        val stop = value.substring(start,end).indexOfLast { it in ".!?。！？\n " }
                        if (stop >= 1200) end = start+stop+1
                        if (value[end-1].isHighSurrogate()) end--
                    }
                    val chunk = value.substring(start,end)
                    if (chunk.any(Char::isLetter)) {
                        pieces += Fragment(chunk,inputs.size)
                        inputs += chunk.trim()
                    } else pieces += Fragment(chunk)
                    start=end
                }
            }
            val buffer=StringBuilder()
            fun flush() {
                val value=buffer.toString()
                buffer.clear()
                var offset=0
                for(match in protectedText.findAll(value)) {
                    text(value.substring(offset,match.range.first))
                    pieces += Fragment(match.value)
                    offset=match.range.last+1
                }
                text(value.substring(offset))
            }
            for(span in spans) {
                if(span.literal) { flush(); pieces += Fragment(span.text) } else buffer.append(span.text)
            }
            flush()
            if(pieces.any { it.id!=null }) lines[index]=pieces
        }
        line(-1,listOf(ArticleSpan(title)))
        blocks.forEachIndexed { i,block ->
            if(block is ArticleBlock.Paragraph && !block.code) line(i,block.spans)
        }
        if(inputs.isEmpty()) throw TranslationFailure("文章没有可翻译的文字")
        val output=mutableMapOf<Int,String>()
        var group=linkedMapOf<Int,String>()
        var size=0
        for((id,value) in inputs.withIndex()) {
            if(group.size>=32 || size+value.length>4000) {
                output.putAll(batch(group))
                group=linkedMapOf()
                size=0
            }
            group[id]=value
            size+=value.length
        }
        if(group.isNotEmpty()) output.putAll(batch(group))
        lines.mapValues { (_,parts) ->
            parts.joinToString("") { piece ->
                if(piece.id==null) piece.original else
                    piece.original.takeWhile(Char::isWhitespace)+output.getValue(piece.id).trim()+
                        piece.original.takeLastWhile(Char::isWhitespace)
            }
        }
    }
