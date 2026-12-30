# Tuneingam

Android 用の音楽プレーヤー（Kotlin + Jetpack Compose、Android 8.0 以上）。端末内の曲、USB DAC・Bluetooth・DLNA（AV アンプ）への再生、
歌詞、おすすめ、ラジオ・ポッドキャスト、CD の取り込み・書き込みに対応する。

- 設計の要点・現状・未確認の事項・次の一手：`HANDOFF.md`
- ビルド：GitHub Actions（`.github/workflows/build.yml`）。`main` への push でリリースに APK が付く。ほかの枝はビルドの確認だけ
- `app/debug.keystore` は個人配布用の固定の署名鍵（公開されている）。ストアに出すときは別の鍵を使う
- `GENIUS_ACCESS_TOKEN`（任意）を設定してビルドすると、その鍵は APK から取り出せる。公開する APK には入れない
