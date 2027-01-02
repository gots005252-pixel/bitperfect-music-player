package jp.tokan.bitperfect.program

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import jp.tokan.bitperfect.Library
import jp.tokan.bitperfect.PlayHistory.toJson
import jp.tokan.bitperfect.PlayState
import jp.tokan.bitperfect.PlayerEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** 実機相当の確認：録音済みの語りに音楽を重ね、端末の曲と交互に再生できるか。program-check.yml から動かす。 */
@RunWith(AndroidJUnit4::class)
class ProgramTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val app = ins.targetContext.applicationContext as Application

    private fun wait(sec: Int, what: String, ok: () -> Boolean) { repeat(sec * 5) { var b = false; ins.runOnMainSync { b = ok() }; if (b) return; Thread.sleep(200) }; fail("$what が${sec}秒で終わらない") }

    @Test fun mixesAndPlays() {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("language", "ja").commit()
        app.getSharedPreferences("translate", Context.MODE_PRIVATE).edit().putString("gemini", "invalid").commit()
        val lib = Library.queryMediaStore(app)
        Log.i("PGTEST", "songs ${lib.size} ${lib.map { it.displayTitle }}")
        val song = lib.first { it.durationMs > 60_000 }
        val list = listOf(
            Segment("オープニング", "1月2日、ニュース2項目を、音楽と一緒にお届けします。\nスズ：進行のスズです。", emptyList(), "", talk = true),
            Segment("♪ ${song.displayTitle} — ${song.displayArtist}", "サク：お湯が沸くまでの間に、${song.displayArtist}で、${song.displayTitle}。", emptyList(), "", track = song.toJson().toString()),
            Segment("図書館の返却、24時間受け付け", "市の図書館は、来月から返却を24時間受け付けます。", listOf("https://example.com/"), "素材500字", comment = "スズ：夜でも返せるのは、ありがたいですね。\nサク：駅の横にも返却箱を置くそうですよ。", lead = "サク：お送りしたのは、${song.displayArtist}で、${song.displayTitle}でした。"),
            Segment("駅の売店で野菜の無人販売", "駅の売店が、野菜の無人販売を始めました。", emptyList(), ""))
        val home = File(app.filesDir, "program/raw").apply { mkdirs() }.parentFile!!
        fun voice(i: Int, sec: Int) { val pcm = ByteArray(sec * 48000); for (k in 0 until sec * 24000) { val v = (6000 * kotlin.math.sin(k * .05) * (if (k / 6000 % 4 == 3) 0.0 else 1.0)).toInt(); pcm[k * 2] = v.toByte(); pcm[k * 2 + 1] = (v shr 8).toByte() }
            File(home, "raw/s$i.wav").writeBytes(Wav.of(pcm, 24000)) }
        voice(0, 8); voice(2, 60); voice(3, 20)
        File(home, "program.json").writeText(JSONObject().put("segments", JSONArray(list.map { it.json() })).put("blocks", JSONArray()).toString())
        val vm = ProgramModel.get(app)
        assertEquals(4, vm.segments.size)
        val t = System.currentTimeMillis()
        ins.runOnMainSync { vm.revoice(true) }
        wait(120, "合成") { !vm.busy }
        assertEquals(null, vm.error)
        Log.i("PGTEST", "mix ${System.currentTimeMillis() - t}ms ${vm.blocks.map { "${it.from}+${it.size} ${it.ms}ms ${it.starts} ${it.file.length()}" }}\n" + Diary.read(app))
        assertEquals(listOf(0 to 2, 2 to 2), vm.blocks.map { it.from to it.size })
        assertFalse(Diary.read(app).contains("音楽を読めません"))

        val e = PlayerEngine.get(app)
        fun playing(title: String) { wait(30, "「$title」の再生") { if (e.state.value.askSpeaker) e.allowSpeaker(); e.state.value.playState == PlayState.PLAYING && e.state.value.positionMs > 300 && e.state.value.current!!.displayTitle.contains(title) } }
        ins.runOnMainSync { vm.play(lib) }
        assertEquals(3, e.state.value.queue.size)
        playing("オープニング")
        wait(60, "語りから曲への移り変わり") { e.state.value.index == 1 } // 自動で曲へ進む
        playing(song.displayTitle)
        ins.runOnMainSync { e.next() }; playing("図書館")
        ins.runOnMainSync { vm.play(lib, 3) }; wait(30, "途中の項目からの再生") { e.state.value.playState == PlayState.PLAYING && e.state.value.index == 2 && e.state.value.positionMs in 67_000..75_000 }
        ins.runOnMainSync { e.pause() }
        Thread.sleep(1000)
        val last = jp.tokan.bitperfect.PlayHistory.loadLast(app)!! // アプリを閉じても続きから
        assertEquals(3, last.first.size); assertEquals(2, last.second)
    }

    /** 端末の音声合成だけでも番組になるか（検証機に日本語の声が無ければ、記録だけ）。 */
    @Test fun deviceVoice() {
        val f = File(app.filesDir, "v.wav")
        Log.i("PGTEST", "voice " + runCatching { Voice(app).use { it.save("ニュースをお伝えします。", f) }; Wav.read(f.readBytes()).run { "$frames $level" } })
    }
}
