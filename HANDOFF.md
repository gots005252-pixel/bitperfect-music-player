# Tuneingam 引き継ぎメモ（版180 = build-222、2026-12-12）

詳しい設計は Claude Docs の引継書（版177時点）を参照。ここは版178〜180 の差分と次の一手だけ。

## 進め方（変わらず）
- pull → versionCode +1 → main へ push → CI が APK を作りリリース `build-N` に添付 → APK をチャットに添付して渡す。
- ローカルに Android SDK なし。CI が唯一のビルド確認。releases は REST（`gh api repos/.../releases?per_page=1`）で取る（GraphQL は不可）。

## 現状
- 版178 ShuffleOrder.kt（新規）：曲を始めた時刻を記録（filesDir/shuffle_order.json）。まだ流していない曲を先に、流した曲を後ろへ。一覧ごとに巡の始まりを記録。同じ曲の別ファイルは songKey で1曲扱い。同じアーティストを3曲以内に並べない（spread）。
  - PlayerEngine：playList(shuffle)・toggleShuffle・全曲リピートの次の巡（reshuffleForRepeat）で使用。前回の続きの再生でランダムの状態も戻す（PlayHistory "sh"）。
  - SmartLists：全曲ランダムは曲を流すたびに作り直す（stamp = ShuffleOrder.version）。全一覧で同じ曲の重複を除く（dedupe）。
  - Recommend：2日以内に流し始めた曲・同じ曲の別ファイルを除外、主なアーティスト（feat.・& の前）で上限、最後に spread。
- 版179 DLNA：castStart の最初に 300ms 待ち、取り消されたら送らない（ensureActive）。接続できないときは3回まで送り直す。取りに来たのに NO_MEDIA_PRESENT・STOPPED なら5秒で1回送り直す（castResent）。LocalServer の送り出しスレッドを THREAD_PRIORITY_AUDIO にし、送信バッファを 512KB に。Recommend の解析スレッドは BACKGROUND 優先度。engine の scope に CoroutineExceptionHandler（落ちずに DiagLog へ）。proguard で SourceFile・行番号・クラス名を残す。
- 版180：外れて止めた機器が30秒以内に戻ったら自動で続きを流す（stoppedLost）。再生中は refreshStale でおすすめを作らない。

## 未確認（実機待ち）
- 版178〜180 はどれも実機で試していない。特に DLNA（VSX-S510、192.168.0.13:8080）の途切れが減ったか。
- 12/12 16:40 の main スレッドの NPE（state=LOADING、出力なし）は原因不明。版179から [crash] に実際のクラス名・行番号が出るので、再発したらそこから直す。

## 次の候補
- アンプで曲が変わるときの1〜2秒の間：Renderers に SetNextAVTransportURI を足して先に知らせる（VSX-S510 が対応しているか、まず cast ログで確認）。
- 同じ曲の歌詞を2回探している（Lyrics の取得を、曲ごとに実行中のものと共有する）。
- MusicProfile の解析ログのタグが [lyrics] になっている（[profile] に）。
- 以前からの残り：AV アンプの探索確認、i18n は ja だけ、debug.keystore と埋め込みキーの扱い、歌詞の時刻合わせ用キー。
