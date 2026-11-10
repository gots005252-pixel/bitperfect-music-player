package jp.tokan.bitperfect

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 歌詞の訳（版 149〜）：表示言語（アプリの言語）と違う言葉の行に、表示言語の訳を付ける。
 *  - 言語の判定：ML Kit の言語識別（端末内、Google Play 開発者サービスが提供）。行ごとに判定し、短くて決まらない行は
 *    曲全体の言語とみなす。表示言語と同じ行は訳さない（日本語の歌の中の英語の 1 行だけ訳す、などもできる）
 *  - 訳：ML Kit の翻訳（端末内。言語ごとの翻訳データ約 30 MB を初回にダウンロード。以後はネット不要）
 *  - 結果はアプリが動いている間だけメモリに持つ（端末には保存しない）
 */
object LyricsTranslate {
    private val memo = object : LinkedHashMap<String, Map<String, String>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?) = size > 20
    }

    /** 表示言語を ML Kit の言語コードに（訳せない言語なら null）。 */
    fun target(): String? {
        val code = when (val l = I18n.lang) { "zh-TW" -> "zh"; "nb" -> "no"; "fil" -> "tl"; else -> l.substringBefore('-') }
        return TranslateLanguage.fromLanguageTag(code)
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
        addOnSuccessListener { c.resume(it) }
        addOnFailureListener { c.resumeWithException(it) }
        addOnCanceledListener { c.cancel() }
    }

    /**
     * 行の文 → 訳（訳の要らない行は入らない）。key は曲ごとの覚え先。
     * 訳の要る行が無い・訳せない言語なら空の表。
     */
    suspend fun translate(key: String, lines: List<String>): Map<String, String> {
        val to = target() ?: return emptyMap()
        synchronized(memo) { memo["$key/$to"]?.let { return it } }
        val texts = lines.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('\u0000') }.distinct()
        if (texts.isEmpty()) return emptyMap()
        val id = LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.5f).build())
        val out = HashMap<String, String>()
        try {
            val whole = id.identifyLanguage(texts.joinToString("\n").take(4000)).await()
            val songLang = whole.takeIf { it != "und" }
            // 行ごとの言語（短い行・決まらない行は曲全体の言語）
            val byLang = HashMap<String, MutableList<String>>()
            for (t in texts) {
                val letters = t.count { it.isLetter() }
                val l = (if (letters >= 8) id.identifyLanguage(t).await().takeIf { it != "und" } else null) ?: songLang ?: continue
                val src = TranslateLanguage.fromLanguageTag(l.substringBefore('-')) ?: continue
                if (src == to) continue
                byLang.getOrPut(src) { ArrayList() } += t
            }
            for ((src, list) in byLang) {
                val tr = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(to).build())
                try {
                    tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                    for (t in list) runCatching { tr.translate(t).await() }.getOrNull()?.takeIf { it.isNotBlank() && it.trim() != t }?.let { out[t] = it.trim() }
                } finally { tr.close() }
            }
            DiagLog.add("lyrics", "translation to $to: song ${songLang ?: "?"}, ${byLang.entries.joinToString { "${it.key} ${it.value.size} lines" }.ifEmpty { "nothing to translate" }}, ${out.size} translated")
        } catch (e: Exception) {
            DiagLog.add("lyrics", "translation failed: ${e.message}")
            return out
        } finally { id.close() }
        synchronized(memo) { memo["$key/$to"] = out }
        return out
    }
}
