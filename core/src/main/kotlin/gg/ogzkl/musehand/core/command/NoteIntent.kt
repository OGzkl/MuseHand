package gg.ogzkl.musehand.core.command

import kotlinx.serialization.json.*

enum class NoteIntent {
    READ, COMPARE, VERIFY, CREATE, UPDATE;
    val readOnly get() = this in setOf(READ,COMPARE,VERIFY)
    companion object {
        fun parse(text:String):NoteIntent? {
            if (!Regex("笔记|便签|备忘录|ノート|メモ|\\bnotes?\\b",RegexOption.IGNORE_CASE).containsMatchIn(text)) return null
            val positive=text.replace(Regex("(不要|无需|不必|别|不)(重复)?(修改|新建|覆盖|创建|写入|更新)"),"")
            return when {
                Regex("更新|修改|追加|覆盖|update|append",RegexOption.IGNORE_CASE).containsMatchIn(positive) -> UPDATE
                Regex("新建|创建|记到|写入|记录到|保存到|create|write",RegexOption.IGNORE_CASE).containsMatchIn(positive) -> CREATE
                Regex("核对|对比|比较|compare",RegexOption.IGNORE_CASE).containsMatchIn(text) -> COMPARE
                Regex("确认|检查|验证|verify",RegexOption.IGNORE_CASE).containsMatchIn(text) -> VERIFY
                Regex("读取|打开|看看|查看|read|open",RegexOption.IGNORE_CASE).containsMatchIn(text) -> READ
                else -> CREATE
            }
        }
    }
}

/** Consume only returned text evidence. Never store OCR strings in metrics. */
internal object NoteEvidence {
    private val rank=Regex("""^\s*(\d{1,3})[.、)）:：\s]*(\D.{2,})""")
    fun check(body:JsonObject,expected:Int,known:Set<String>,intent:NoteIntent,d:InputDiagnostics?) {
        if (!intent.readOnly || expected !in 1..160 || body["tree_complete"]==JsonPrimitive(false)) return
        val lines=linkedSetOf<String>()
        fun collect(x:JsonElement?,depth:Int) {
            if (depth>5 || lines.size>=500) return
            when (x) {
                is JsonArray -> x.take(500).forEach { collect(it,depth+1) }
                is JsonObject -> x.forEach { (k,v) ->
                    if (k=="text" && v is JsonPrimitive) lines.addAll(v.content.take(12000).lines().take(160))
                    else if (v !is JsonPrimitive) collect(v,depth+1)
                }
                else -> Unit
            }
        }
        collect(body["texts"],0);collect(body["visual_evidence"],0)
        val numbered=lines.mapNotNull { rank.find(it)?.groupValues?.get(1)?.toIntOrNull() }.toSet()
        d?.mark("note_visible_ranks",numbered.count { it in 1..expected })
        if (!(1..expected).all(numbered::contains)) return
        d?.mark("note_ranks_complete",true)
        val normalized=lines.mapNotNull { rank.find(it)?.groupValues?.get(2) }
            .map { it.filterNot(Char::isWhitespace) }
        val matches=known.filter { it.length>=6 }.take(expected).count { title ->
            normalized.any { it.startsWith(title.filterNot(Char::isWhitespace)) }
        }
        d?.mark("note_matched_titles",matches)
        if (matches>=expected) d?.mark("note_titles_present",true)
    }
}
