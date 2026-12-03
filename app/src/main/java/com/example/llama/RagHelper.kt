package com.example.llama

import android.database.sqlite.SQLiteDatabase
import android.util.Log

object RagHelper {
    private const val TAG = "RagHelper"
    private const val MAX_HITS = 5

    data class Hit(
        val chunkId: Long,
        val docId: String,
        val docTitle: String,
        val body: String,
        val rank: Double,
    )

    private val RU_STOPWORDS = setOf(
        "и", "в", "во", "не", "что", "он", "на", "я", "с", "со", "как", "а", "то",
        "все", "она", "так", "его", "но", "да", "ты", "к", "у", "же", "вы", "за",
        "бы", "по", "только", "ее", "мне", "было", "вот", "от", "меня", "еще",
        "нет", "о", "из", "ему", "теперь", "когда", "даже", "ну", "вдруг", "ли",
        "если", "уже", "или", "ни", "быть", "был", "него", "до", "вас", "нибудь",
        "опять", "уж", "вам", "ведь", "там", "потом", "себя", "ничего", "ей",
        "может", "они", "тут", "где", "есть", "надо", "ней", "для", "мы", "тебя",
        "их", "чем", "была", "сам", "чтоб", "без", "будто", "чего", "раз", "тоже",
        "себе", "под", "будет", "ж", "тогда", "кто", "этот", "того", "потому",
        "этого", "какой", "совсем", "ним", "здесь", "этом", "один", "почти",
        "мой", "тем", "чтобы", "нее", "сейчас", "были", "куда", "зачем", "всех",
        "никогда", "можно", "при", "наконец", "два", "об", "другой", "хоть",
        "после", "над", "больше", "тот", "через", "эти", "нас", "про", "всего",
        "них", "какая", "много", "разве", "три", "эту", "моя", "впрочем", "хорошо",
        "свою", "этой", "перед", "иногда", "лучше", "чуть", "том", "нельзя",
        "такой", "им", "более", "всегда", "конечно", "всю", "между", "делать",
        "делал", "делает"
    )

    private fun ftsQuery(raw: String): String {
        val terms = raw.lowercase()
            .split(Regex("""[^\p{L}\p{N}]+"""))
            .filter { it.length >= 2 }
            .filter { it !in RU_STOPWORDS }
            .distinct()
            .take(20)
        return if (terms.isEmpty()) "" else terms.joinToString(" OR ") { "\"$it\"" }
    }

    fun search(db: SQLiteDatabase, userMsg: String): List<Hit> {
        val q = ftsQuery(userMsg)
        Log.d(TAG, "RAW: ${userMsg.take(200)}")
        Log.d(TAG, "FTS: $q")
        if (q.isBlank()) {
            Log.d(TAG, "FTS: empty query, skipping")
            return emptyList()
        }

        val sql = """
        SELECT c.id, c.doc_id, c.doc_title, c.body
        FROM chunks_fts
        JOIN chunks c ON c.id = chunks_fts.rowid
        WHERE chunks_fts MATCH ?
        LIMIT ?
    """.trimIndent()
        Log.d(TAG, "SQL args: [$q, $MAX_HITS]")

        val out = mutableListOf<Hit>()
        try {
            db.rawQuery(sql, arrayOf(q, MAX_HITS.toString())).use { cur ->
                while (cur.moveToNext()) {
                    out += Hit(
                        chunkId  = cur.getLong(0),
                        docId    = cur.getString(1),
                        docTitle = cur.getString(2),
                        body     = cur.getString(3),
                        rank     = 0.0,
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "FTS query FAILED for: $q", e)
        }

        if (out.isEmpty()) {
            Log.d(TAG, "HITS: none")
        } else {
            out.forEachIndexed { i, h ->
                Log.d(TAG, "HIT[$i] doc='${h.docTitle}' chunk#${h.chunkId} len=${h.body.length}")
                Log.d(TAG, "HIT[$i] body: ${h.body.take(300).replace('\n', ' ')}…")
            }
        }
        return out
    }

    /** Builds the augmented user prompt: reference material + original question. */
    fun buildAugmentedPrompt(userMsg: String, hits: List<Hit>): String {
        if (hits.isEmpty()) return userMsg
        val context = hits.joinToString("\n\n---\n\n") { h ->
            "[${h.docTitle}]\n${h.body}"
        }
        return """
            Ниже приведены справочные материалы. Используй их, если они относятся к вопросу пользователя. Не упоминай, что материалы были предоставлены.

            ### Справочные материалы
            $context

            ### Вопрос пользователя
            $userMsg
        """.trimIndent()
    }

    /** Removes complete and orphan <think> tags. */
    fun stripThinkTags(text: String): String {
        val noBlocks = text.replace(Regex("""<think>[\s\S]*?</think>"""), "")
        return noBlocks.replace(Regex("""</?think>"""), "").trim()
    }

    /** Builds the "📎 Источники: ..." banner from unique doc titles. */
    fun citationBanner(hits: List<Hit>): String? {
        val titles = hits.map { it.docTitle }.distinct()
        if (titles.isEmpty()) return null
        val suffix = if (BuildConfig.DEBUG) " (${hits.size} чанк.)" else ""
        return "📎 Источники: ${titles.joinToString(" · ")}$suffix"
    }
}