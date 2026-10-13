# BP検証プレーヤー（Pixel 9a × USB DAC ビットパーフェクト検証）

第1〜第4段階の成果物。**このコードはまだ実機・ビルドとも未検証**（作成環境に Android SDK がなく、ビルドできていません）。最初のビルドで出たエラーはそのまま貼ってもらえれば修正します。

---

## 1. Android 標準 API で実現できること（公式資料で確認した範囲）

| 項目 | API / 条件 | 確認元 |
|---|---|---|
| ビットパーフェクト要求 | `AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT` を `AudioManager.setPreferredMixerAttributes(AudioAttributes, AudioDeviceInfo, AudioMixerAttributes)` で設定。API 34（Android 14）〜 | developer.android.com「Improve audio playback」、AOSP `AudioMixerAttributes.java` |
| 対応形式の取得 | `AudioManager.getSupportedMixerAttributes(AudioDeviceInfo)` | 同上 |
| 設定の読み戻し・解除 | `getPreferredMixerAttributes(...)` / `clearPreferredMixerAttributes(...)` | 同上 |
| 変更通知 | `addOnPreferredMixerAttributesChangedListener(Executor, listener)` | 同上 |
| 対象 | **USB デバイスのみ**、`AudioAttributes.USAGE_MEDIA` のみ（公式サンプルのコメント「Currently, only media usage over USB devices will be allowed」） | 同上 |
| BIT_PERFECT の意味 | ミックス・音量調整・エフェクトを行わず、データをそのまま HAL→USB へ送る | 同上 |
| PCM 出力 | `AudioTrack.Builder` + `AudioFormat`（16bit / 24bit packed / 32bit / float、任意サンプルレート） | AudioTrack / AudioFormat |
| DAC 接続・切断検出 | `AudioManager.registerAudioDeviceCallback`、`AudioDeviceInfo.TYPE_USB_DEVICE / TYPE_USB_HEADSET` | AudioManager |
| アクセス許可 | オーディオフレームワーク経由なら **UsbManager の許可は不要**（独自ドライバー方式の時だけ必要） | — |

**OS 側（AOSP 実装要件）**：プリファードミキサー属性自体は Android 14 で必須だが、**BIT_PERFECT は任意機能**。AIDL 版 Audio HAL で、USB 用 mix port に `AUDIO_OUTPUT_FLAG_BIT_PERFECT` を付けたメーカーだけが対応する。対応時、HAL は音量スケーリング・SRC・エフェクト・DSP ミックスをしてはならず、音量はハードウェア側で扱う。（source.android.com「Preferred mixer attributes on USB devices」）

## 2. Pixel 9a で確認が必要な事項

- **Pixel 9a が BIT_PERFECT を報告するかは公式資料で確認できていません**。非公式情報（Symfonium フォーラムで開発者が「Google に確認し、Pixel 9 だけが実装」と発言）はあるが、9a は別機種なので断定不可。
- 判定方法：このアプリの「USB DAC」欄に表示される `getSupportedMixerAttributes` の一覧に `[BIT_PERFECT]` があるか。**1件もなければ、その端末＋DAC では標準 API でのビットパーフェクトは不可**。
- 確認する項目：Android バージョン（画面上部）、一覧に出るサンプルレート・ビット深度の組み合わせ、要求の受理（true/false）、読み戻し、実際の出力先。
- DAC 依存：DAC が UAC2 で報告するレート/形式によって一覧が変わる。DAC を替えたら再確認。
- 未確認の挙動：BIT_PERFECT 中に他アプリの音・通知音・着信音がどう扱われるか（公式資料に明記なし）。実機で通知を鳴らして観察する。

## 3. ビットパーフェクト再生の技術的な制約

- アプリが確認できるのは「API が設定を受理し、読み戻しが一致し、出力先が USB DAC」まで（=**状態B**）。HAL・USBドライバー・DAC 内部で何が起きたかはアプリから見えない。
- **状態C（実測確認）にはアプリ外の測定が必要**。例：S/PDIF 出力付き DAC（または USB→S/PDIF コンバーター）→ PC の S/PDIF 入力でビットパーフェクト録音 → 元 WAV の PCM と比較（無音頭出しを合わせて、サンプル単位で一致するか）。テスト信号はディザ入り低レベル信号や HDCD/DTS-WAV のような「1ビットでも変わると検出できる」素材が有効。
- 音量：BIT_PERFECT 中は Android がデジタル音量を掛けない（=音量キーが効かない／DAC 側音量になる可能性）。通常ミキサー経由では端末音量がデジタル演算で PCM を変える。
- **サンプルレート不一致**：アプリは変換しない。厳密モード（既定ON）では、一致する BIT_PERFECT 属性がなければ再生しない。OFF にすると通常ミキサー経由で再生し、OS がリサンプルする可能性を画面に表示する。
- MP3 は非可逆。比較対象はデコード後 PCM（デコーダー実装差で値が変わり得る点も第6段階で明記）。
- 独自 USB ドライバー（UAPP 方式）は、**標準 API で BIT_PERFECT が出ない端末での代替案**。UsbManager でアイソクロナス転送を自前実装するため工数が大きく、他アプリの音が出なくなる等の副作用がある。今回は採用しない（第1段階の判断：まず標準 API で Pixel 9a の対応を実測）。

## 4. 最小構成のアーキテクチャ

```
MainActivity (Compose UI: PlayerScreen)
  └─ PlayerViewModel  … 状態(UiState)・再生手順・検証判定
       ├─ WavReader        … RIFF解析（PCM/float/拡張WAV）→ WavInfo
       ├─ UsbAudioMonitor  … AudioDeviceCallback で USB 出力の接続/切断
       ├─ AudioManager     … get/set/get/clear PreferredMixerAttributes
       └─ PcmPlayer        … 専用スレッドで data チャンクを無加工のまま AudioTrack.write(ByteBuffer)
```

再生手順：USB 出力を取得 → 対応ミキサー属性一覧から「BIT_PERFECT かつ 形式・レート・ch が音源と完全一致」を探す → `setPreferredMixerAttributes` → 読み戻し → その `format` で AudioTrack を作成し `setPreferredDevice(USB)` → 再生 → ルーティング確認で A/B を判定 → 停止時に `clearPreferredMixerAttributes`。

## 5. 実装手順（全体）

1. 公式資料調査・実現可能性（本書）
2. プロジェクト構成（下記）
3. WAV 最小再生（本コード）
4. Pixel 9a ビルド・実機確認手順（下記）
5. USB 接続/切断処理の強化（再接続後の自動再判定、ノイジー時停止、フォアグラウンドサービス化）
6. FLAC（MediaCodec のロスレスデコード）→ MP3
7. 出力形式表示の拡充・検証ログ出力（C 判定用に「送ったPCMのハッシュ」を書き出し、外部録音と照合）

## 6. ビルド手順

前提：Android Studio（Ladybug 2024.2 以降推奨）、JDK 17（Studio 同梱で可）、Android SDK Platform 35。

1. このフォルダを Android Studio で「Open」。Gradle 同期を待つ（初回は依存取得で数分）。
2. Pixel 9a：設定 → デバイス情報 → ビルド番号を7回タップ → 開発者向けオプション → USB デバッグ ON。
3. PC と USB 接続して Run（▶）。**DAC は同じ USB-C ポートを使うので、インストール後に PC ケーブルを外して DAC を挿す**（ワイヤレスデバッグを使えば DAC を挿したままログを取れる：開発者向けオプション → ワイヤレスデバッグ → Studio の「Pair Devices Using Wi‑Fi」）。
4. コマンドラインの場合：`./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk` を `adb install`。

### 実機確認手順（第4段階）

1. 起動 → 画面上部の Android バージョン（API 番号）を記録。
2. DAC 未接続で WAV を選んで再生 → 「USB DAC が接続されていないため再生しません」が出ることを確認。
3. DAC 接続 → 「USB DAC」欄に製品名と、`getSupportedMixerAttributes` 一覧が出ることを確認。**一覧のスクショを共有してください**（これが Pixel 9a 対応可否の一次データ）。
4. 一覧にある組み合わせ（例：PCM 24bit / 96000 Hz / ステレオ [BIT_PERFECT]）と同じ形式の WAV を再生 → 「設定要求の結果」「API の読み戻し」「実際の出力先」「検証状態」を確認。
5. 一覧にない形式（例：44.1kHz が無ければ 44.1kHz の WAV）で、厳密モード ON なら再生拒否・理由表示を確認。
6. 再生中に DAC を抜く → クラッシュせず停止メッセージが出ること。挿し直して再生できること。
7. 再生中に音量キーを押した時の挙動、通知音を鳴らした時の挙動を記録（未確認事項の実測）。
8. DAC にサンプルレート表示があれば、表示値が音源と一致するか記録（参考情報。ビットの一致の証明にはならない）。
9. 必要なら `adb shell dumpsys media.audio_flinger` / `dumpsys media.audio_policy` の出力も保存（出力スレッドのフラグに BIT_PERFECT が出るかを見る。表示項目は OS 版で変わるため参考扱い）。

## ファイル一覧

- `settings.gradle.kts` / `build.gradle.kts` / `gradle.properties` / `gradlew*` / `gradle/wrapper/*`
- `app/build.gradle.kts`（minSdk 34、compileSdk 35、Compose BOM 2024.12.01、AGP 8.7.3、Kotlin 2.1.0）
- `app/src/main/AndroidManifest.xml`、`res/values/strings.xml`
- `app/src/main/java/jp/tokan/bitperfect/`：`MainActivity.kt`、`PlayerViewModel.kt`、`PcmPlayer.kt`、`WavReader.kt`、`UsbAudioMonitor.kt`

## 既知の制限（第3段階）

- WAV のみ（モノラル/ステレオ、8/16/24/32bit 整数、32bit float）。RF64・多チャンネルは未対応。
- シーク無し。バックグラウンド再生無し（画面を離れても再生は続くが、OS に止められる可能性あり。第5段階でフォアグラウンドサービス化）。
- オーディオフォーカス未対応（他アプリとの競合時の挙動は未定義）。
