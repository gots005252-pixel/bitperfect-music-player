# Tuneingam 引き継ぎメモ（版196・表示 1.4、2027-01-02）

詳しい設計は Claude Docs の引継書（版177時点）を参照。ここは版178〜181 の差分と次の一手だけ。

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

- 版181：曲間の無音対策。終わり20秒前に次の曲を SetNextAVTransportURI で先送り（castQueueNext。元ファイルのまま送れる曲だけ。WAV・音色あり・生放送・ポッドキャスト・一曲リピート・https は対象外）。アンプの TrackURI が次の URL に変わったら送り直さず表示だけ切替（castAdopt → castWatch）。非対応のアンプは castNoNext に覚える。castStart は新しい曲を送る前に先送り分を取り消す。曲の終わりの STOPPED は先送り中なら3秒待つ。見張りは castStart から castWatch に分離。
  - 歌詞：LyricsFetch.find は通信失敗がなければ「見つからない」も10分覚える（先読みと画面で2回探していた）。MusicProfile のログは [profile]。

- 版182：起動時の広告（AdMob、AdGate.kt）を削除。play-services-ads を外し、TextScan の ModuleInstall 用に play-services-base を明示。CI の ADMOB_* 変数も削除。
  - カラオケに「ガイドボーカル」（ToneSettings.karaokeGuide、Karaoke.depth = GUIDE_DEPTH 0.6 → 歌声 約 −8 dB）。ウォークマンの効果強／効果弱に相当。prefs "toneKaraokeGuide"。

- カラオケは強・弱（½）の2段階で現状維持。ステム分離は断念（ユーザー判断）。
- 版183（ログの 12:41・12:45 に数秒おきの曲送りが連続していた件から）：
  - スキップは5秒ごとの見回りで判定していたため、5秒未満で送った曲が記録から抜けていた → next・previous・一覧から選ぶ瞬間に記録（PlayerEngine.noteLeave、DiagLog に「next after Ns」）。5秒未満は PlayHistory "qskips"（素早いスキップ、軽く減点）。
  - 曲を素早く送ると、止めた前の AudioTrack の routing 通知（routed to unknown）が後から届いていた → PcmPlayer で今の track のものだけ伝える。
  - 知名度：MusicWeb.kt（Deezer の rank → 0〜1、filesDir/popularity.json に30日）。Recommend のグループ分けの列と点数（0.10、グループの知名度に近いほど高い）に追加。
  - 持っていない曲のおすすめ（SmartLists "discover"）：よく聴くアーティスト12組 → Deezer の人気曲（持っていない曲）と似たアーティストの人気曲。uri は https://api.deezer.com/track/<id>、再生直前に試聴 URL を取り直す（時間で切れる。無ければ iTunes JP）。保存は "x" 配列に曲情報。

- 版184：おすすめが所持曲の分類（地域・声・長さ）に引っ張られていた（聴いたアーティストは1組6曲までなので、200曲の大半が分類だけで決まっていた）。
  似ているアーティスト（MusicWeb.lookupRelated、filesDir/related_artists.json）とよく聴くアルバムを点数に追加し、分類だけの点を下げた。
  PlaylistLog に「linked to your history: N/200」を出す。

- 版185：盲点の曲が出ない問題。調・テンポ解析は各グループ上位10曲だけ・メモリのみだった → MusicProfile を filesDir/music_profiles.json に保存、
  毎回「つながり上位」「未聴アーティスト上位」「未解析40曲」を解析、refreshStale で Recommend.warm（再生していない時だけ30秒）。
  ビートの強さ（Profile.beat、一拍ずらした自己相関÷0ずらし）を追加。配点：つながり約25%、時代・声・テンポ・ビート・調・勢い・知名度。
  各グループの3分の1を「未聴アーティスト」枠（つながりの点を除いた中身の点、年か解析結果がある曲だけ、1アーティスト2曲まで）。ログに「new to you: N/200」。

## 未確認（実機待ち）
- 版183：日本から Deezer の検索・試聴が使えるか（使えなければ知名度は全部「中くらい」になり、未所持の一覧は「つながりませんでした」になる。その場合は iTunes を主にする）。
- 版183：前回の続きの再生で試聴の曲が先頭だと、URL が切れていて次の曲へ進む（既知の小さな問題）。
- 版181：VSX-S510 が SetNext に対応するか（ログに「next song sent ahead」→「moved on to the next song without a gap」が出れば成功。「does not accept」なら非対応）。
- 版178〜180 はどれも実機で試していない。特に DLNA（VSX-S510、192.168.0.13:8080）の途切れが減ったか。
- 12/12 16:40 の main スレッドの NPE（state=LOADING、出力なし）は原因不明。版179から [crash] に実際のクラス名・行番号が出るので、再発したらそこから直す。

## 次の候補
- 版181 の実機結果しだい：TrackURI を返さない機器なら、位置が0近くに戻ったことで切替を判定する。
- 以前からの残り：AV アンプの探索確認、i18n は ja だけ、debug.keystore と埋め込みキーの扱い、歌詞の時刻合わせ用キー。

- 版186 持っていない曲（MusicWeb.discover）の見直し：Deezer が洋楽名をカタカナで返すため所有曲・知名度の照合が外れていた。
  - 知名度の照合（searchRank）は項目指定検索の結果を名前が合わなくても受け入れ、Deezer の曲 ID・アーティスト ID・曲名を popularity.json に保存（[rank, at, id, aid, nt]。旧形式は取り直し）。所有判定は Deezer ID／アーティスト ID＋曲名／ライブラリの曲名。Accept-Language: en を付与。
  - 発売年：/artist/{id}/albums で年を取り、ふだん聴く曲の年（±4年）に近いほど高い点。よく聴くアーティストの3年以内のアルバム2枚を「新しい曲」枠に（直近5年の曲を聴く割合で加点）。
  - 知名度はアーティスト内の相対値＋好み（知名度の分かる曲30曲以上のときだけ）。一つのアーティストから広がる曲は12曲まで。ログに年代・照合数を出す。
  - 次の一手：実機ログで「owned songs matched」の数と年代の分布を確認。
- 版187：版186の Accept-Language: en で邦楽がローマ字になり、日本語名のアーティストが artistId で一致せず脱落（サカナクション等→洋楽の女性歌手に偏り）、所有曲の照合も外れた。
  - get(url, lang)。artistId・searchRank は ja→en の順。一覧（top・アルバム曲）は ja でも取り直し（jaNames）、所有判定は日英両方の曲名で。邦楽の表示は日本語（shownTrack）。
  - よく聴くアーティストから広がる曲の上限は重みに応じて 4〜12 曲。ログに "not found on Deezer"。lookup は 6 秒、全体の締め切り 60 秒。
- 版188：ALAC（m4a）が再生できない件（ザ・ハイロウズなど）。Pixel 9a / Android 17 に audio/alac のデコーダーが無く createDecoderByType が NAME_NOT_FOUND。
  - AlacDecoder.java（新規、Android API 不使用）で常にアプリ内復号。MediaExtractor は従来どおり。CodecSource の openAlac／pump の先頭で分岐。csd-0 = ALACSpecificConfig。
  - PC で Apple 公式エンコーダー・ffmpeg 製の 16/24/32bit、1/2/6ch を元音源とビット一致で確認。実機は未確認（ログの decoder が "Built-in ALAC decoder" になれば成功）。
  - MusicProfile：解析失敗（空）の保存分は起動ごとに1回やり直す。
- 版189 デコーダーの音質（PC で測定。誤差は float の基準デコーダーとの差）：
  - MP3：OS（pvmp3）は 16bit 出力で −101 dB、0 dBFS 超えは切り落とし → minimp3（CC0）を JNI で内蔵（cpp/mp3.c、Decoders.kt の Mp3Decoder）。−131 dB 以下、超えた波形も残る（音量そろえ・リミッターが先に効く）。頭 529+delay・終わり padding−529 を切るので OS の経路と同じ位置。
  - AAC：DRC（既定で目標 −16 dB・圧縮あり、情報入りファイルだけ効く）を切る。Android 17 は c2.android.inproc.aac.decoder に float を要求（同系の公開ソースで −159 dB）、開けなければ標準へ。FDK 内蔵のピークリミッターは OS 側で外せない。
  - ラジオは標準デコーダー＋DRC オフのみ。Opus・Vorbis は OS が 16bit しか出さないので未対応。FLAC・WAV・ALAC は元から欠落なし（32bit FLAC だけ 24bit まで）。
  - DLNA：圧縮音源の WAV 送りは従来どおり 16bit（ディザ付き）、音色ありは 24bit。
  - 実機で未確認：ログの start 行が MP3・AAC とも「PCM float」になるか（AAC が 16bit のままなら新デコーダーが float を受け付けていない）。
- 版190（12/26〜29 のログから）：
  - 車でタグが出ない件：MediaSession に setQueue と activeQueueItemId が無く、AOSP の MediaPlayerList.getCurrentMediaId() が空 → device.cc の TrackChangedNotificationResponse が曲変更（CHANGED）を車へ送っていなかった。PlaybackService.sendQueue で 50 曲区切りのキューを渡す。車（CA9K3）で未確認。ログの「song info for car / Bluetooth」に渡した曲名が出る。
    - まだ出ないとき：他の音楽アプリで車に曲名が出るか、開発者向けオプションの AVRCP バージョンを確認する。
  - 調の判定：周波数の点を数だけ足していたので E・A♭m・Gm・Am・D に偏っていた（雑音でも A♭m）→ 半音ごとの平均と周りとの差に。music_profiles.json の 9 番目が KEY_VERSION。古い結果はテンポ等だけ使い、少しずつ解析し直す。
  - DLNA：曲を替えた直後にアンプが前の曲の位置を返し「next after 113s」と誤記録 → 10 秒間はありえない位置を無視（castWatch）。
  - 機器が戻った直後にまた切れる（16:54）→ 1.5 秒待ってから再開（backJob）。外れて止めたときに音声フォーカスを返す。
  - 訳：生成 AI が 8 秒返さないとき MyMemory の訳を先に出す（DeepL の鍵が無いときだけ）。
  - おすすめ：もともと端末内の再生記録だけで選ぶ。入れたばかりの端末は Recommend.starter（曲の多いアーティスト、再生 30 回で消える）。dataExtractionRules で端末間の移行からも除外。
  - 全曲ランダム・最近のリリース・季節と天気・ニュースの一覧と位置情報の許可を削除。
  - 利用者側：OpenAI は残高なし（429）、Groq は鍵が無効（401）。鍵の入れ直しが必要。
- 版191（機能追加 5 つ。どれも実機未確認）：
  - **targetSdk を 37 → 36 に戻した**。37 だと Android 17 の Background audio hardening で、裏から始めた再生（車の接続で自動再生）が例外なしに無音になる。LocalNet.granted は targetSdk 37 未満なら常に許可扱い。Google Play に出すときは対象 OS の条件を確認し、37 に上げるなら自動再生の始め方（CompanionDeviceManager など）を考え直す。
  - 自動再生：AutoResume.kt。BtConnectReceiver（ACL_CONNECTED・A2DP CONNECTION_STATE_CHANGED、BLUETOOTH_CONNECT が要る）→ PlaybackService.resumeOn → PlayerEngine.resumeOn（出力になるまで最大 20 秒、名前で照合）。ログ「auto-resume: …」。
  - Android Auto：PlaybackService は MediaBrowserServiceCompat（androidx.media、検索のため）。一覧は CarBrowser.kt、相手は自分と最初から入っているアプリだけ。公開サービスなので操作の命令は KEY 付きだけ受ける。接続中（carAuto）は出力先を指定しない（指定すると車へ流れない）。Play ストア以外から入れたアプリなので、Android Auto の開発者向け設定で「提供元不明のアプリ」をオンにする。
  - 書き出し・読み込み：Backup.kt（曲名などで照合、足し合わせ、API キーなし）。
  - 好き・今後出さない：Taste.kt（prefs "taste"、曲の鍵）。
  - スリープタイマー：PlayerEngine.setSleep（sleepAt を過ぎた曲の終わりで止め、次の曲を頭出し）。ラジオ・ポッドキャストは時間で止める。
- 版192（12/26〜30 のログから）：
  - 車でアルバム・アーティストが出たり出なかったりする件：AOSP の AVRCP は metadata が変わるたび（画像の有無・長さも比較対象、同じ曲でも重複除去なし）に TRACK_CHANGED を車へ送る。版191 までは1曲で最大3回（情報だけ → 画像 → 長さの補正）。PlaybackService.sendSong で、PlayerEngine.artDone（画像の読み終わり、最大1秒待つ）を待って1回にまとめた。車で未確認（推定原因）。
    - ログに「song info sent again」が出れば送り直しあり。出ないのに車で欠けるなら、画像を渡さない・AVRCP のバージョン変更（開発者向けオプション）を試す。
  - Bluetooth の切断：A2DP と通話（HFP）が両方外れ、再生していない時（12/28 14:10・15:48）にも同じ形。アプリは HFP を使わず、音切れ（underrun）の記録も無い → 音の経路・音質は変更なし。利用者によると車とのペアリングが失敗していた → アプリでは直せないので対応なしで完了。
- 版193（全体の点検。音の処理・音質は変更なし。実機未確認）：
  - 直した不具合：通話中に音声フォーカスを断られても鳴らしていた（requestFocus が false なら一時停止のまま。裏からの再開は断られても従来どおり鳴らす＝audio mode で区別）／ランダム中にキューから消した曲が解除で戻る／最後の曲で「次へ」を押すとスキップと記録／同じ曲が2回あるキューで、アンプの先送り後に前へ戻る／「スピーカーで再生しますか」が、機器がつながっても残る（閉じて、30 秒以内ならその機器で再生）／リピートの設定が保存されない。
  - 無駄：再生位置の保存（5 秒ごと）で最大 600 曲のキューを毎回書いていた → 位置は prefs "history_now"、キューは変わったときだけ／Wi-Fi が無いときの起動時のアンプ探索をやめた／画面に出していない処理状態の文字を 250 ms ごとに作っていた／同じ経路の説明を曲ごとに記録していた。
  - 整理：使われていない画面部品（SoundSheet・DetailsSheet など）・歌詞の試験機能（autoAlign）・アイコン・import・訳文・DEEPL_KEY の埋め込みを削除。start 行にデコーダー名を追加。README を現状に合わせた。
- 版194（機能追加 5 つ。どれも実機未確認）：
  - 曲間の無音をなくす：終わりの 15 秒前に次の曲を開き（PlayerEngine.prepareNext）、PcmPlayer.setNext で渡す。feed は今の曲を書き終えたら同じ AudioTrack に続けて書く。聞こえ始めた所（crossed）で adoptIfCrossed が表示・記録だけ移す。出力形式（レート・ch・ビット）が同じ端末内の曲だけ。1曲リピート・一巡の折り返し・タイマーの終わり・形式違い・ネットの曲は従来どおり。ログ「next song without a gap」。LAME の情報が無い MP3 は、ファイル自体の詰め物の分だけ短い無音が残る。
  - キューの並べ替え：QueueSheet のつまみ、または ⋮ の「上へ・下へ移動」（moveInQueue）。アンプへ先送り済みなら取り消して知らせ直す（castWatch）。
  - ポッドキャストの速度：UiState.podSpeed（prefs "podSpeed"、AudioTrack の PlaybackParams）。等倍以外では DAC 直結にしない。アンプへ送っている間は使えない。
  - ウィジェット：PlayerWidget.kt。ボタンは PlaybackService.widgetAction（getForegroundService）。鍵は prefs "service_key" に保存。停止中・終了後に押すと前回の続きから。
  - 複数選択：Components.kt の Selection（長押しで開始）と SelectionBar。
  - 直した不具合：曲の最後の一瞬で一時停止すると、次の曲へ進んでしまうことがあった。
- 版195（全体の点検と機能追加。音の処理・音質は変更なし。どれも実機未確認）：
  - 直した不具合（再生）：止めた前の曲の送り出しスレッドが次の曲に触れる（PcmPlayer.live）／読み込み中に止めても鳴り出す（stop で loadJob を取り消す）／一時停止中に今の曲をキューから消す・設定を変えると鳴り出す（cueAt）／開けない曲が 1 曲あると止まる（5 曲続くまで飛ばす）／通知音のあと勝手に再開（pausedByFocus）／アンプ側の曲送り後のスキップの数え違い（beginSong に統一）／LocalServer の 50 件超で再生中の曲まで消える／ラジオの再接続が 1 回で終わる・お気に入り以外の局が再起動後に続かない。
  - 直した不具合（データ）：タグ編集とジャケット一括が重なると別の曲の中身を書く（TagEditor.writing の Mutex）／v2.4 の ID3 で大きさの書き方が違うとジャケット・歌詞が消える（readFrames。読めなければ書き換えない）／前の CD の曲名が次の CD に混ざる／DLNA などの曲がプレイリストから再起動後に消える（playlist_extra.json）／重複・消えた曲のあるプレイリストで別の曲を動かす・消す（entriesOf）。
  - 直した不具合（表示・通信）：「Close」「Music」など画面の言葉と同じ名前の曲・アーティストが訳される（名前は NameText を使う。Text は訳す）／通信失敗を「写真なし・見つからない・主題歌でない」と長期間覚える／似ているアーティストの邦楽名がローマ字（related_artists2.json）／訳の 1 行の失敗で全部捨てる／歌詞の「もう一度」が効かない／キューの「プレイリストに追加」が無反応／背景色と時計の文字の色。
  - 無駄：再生中に一覧の全行が 1 秒 4 回描き直されていた → MainActivity の actions・nav・topBar を remember。使われていないコード約 200 行、重複（enc・DiscSearch・結果の文・アンプ用 URL・並べ替え一覧）を統合。
  - 追加：Browse.kt（並び順・ジャンル別・フォルダ別・検索・M3U・曲のメニュー trackMenu・並べ替え一覧 ReorderableTracks）。自動の一覧「好きな曲」「最近再生した曲」（SmartLists.live は開くたびに作る）。端末から削除（Android 11〜、OS の確認画面）。キューの保存と「元に戻す」。ミニプレーヤーの左右スワイプ。ポッドキャストの −15／+30 秒。通知のハート（PlaybackState のカスタム操作）。ほかのアプリから音楽ファイルを開く（VIEW、content: だけ）。設定の並べ直し、AI の鍵は別画面（Route.AiR）、起動時の自動再生のオン・オフ、明るい／暗い。
  - ライブラリ全体の操作（ファイルを開く・再スキャンなど）は音楽の最初の画面の ⋮ だけに出す。設定からは外した。
  - 入れなかったもの：クロスフェード・単純な低音／高音調整（方針に合わない）、「最近追加」の一覧（曲の並び順「追加した日」で足りる）。
- 版196：パーソナルラジオ（1tokan/personalradio v0.11.0）を「ニュース＆ミュージック」として統合（program/ フォルダ）。入口はラジオの先頭とプレイリストの「自動」（日本語表示のときだけ）。元のリポジトリの HANDOFF.md に、AI・音声の上限や台本作りの経緯がある。
  - 構成：オープニング → 曲紹介・曲 → ニュース2本（＋掛け合い・雑談）→ 曲 … → 天気・締め → 最後の曲 → 予備のニュース12本（4本ごとに曲）。並べ方は Show.kt、作成と再生は ProgramModel.kt（アプリ全体で1つ）、画面は ProgramScreen.kt。
  - 曲から曲までの語りを1回で読ませ（1250字まで）、Mix.kt で BGM・短い音楽と合わせて 48kHz・16bit の FLAC 1本にする。普通の曲と同じキューに podcast = true で並べるので、DAC・車・DLNA・通知がそのまま使える。曲そのものには何もしない。録音（raw/）を残してあるので、BGM の変更は AI を使わずに反映できる。
  - 曲紹介 Studio.links：歌手名と曲名で終わること、渡していない情報・気分の話がないことをコードで検査し、落ちたら3回まで書き直し、だめなら定型文。深刻なニュースの後は定型文だけ。
  - 選曲 ProgramModel.pick：おすすめ・好きな曲・全曲から。2日以内に流した曲は後回し、同じアーティストは続けない。
  - 音声の無料枠（モデルごとに1日10回）：既定の番組で約6回＋予備3回。
  - 鍵は「AI と翻訳」の gemini と共用。位置情報は「おおよそ」だけ（天気用、断っても作れる）。jsoup を追加。
  - 確認：枝 program-check へ push すると、エミュレーターでの合成・再生・画面（結果は枝 program-shots）。コミット文に [talk] を入れると曲紹介のリハーサルも動く。
  - 済：合成（語り約80秒を7秒、エミュレーター）、語り→曲の自動の移り変わり、途中の項目からの再生、アプリを閉じた後の続き、縮小版の画面。
  - 未：本物の鍵で通した番組の出来と声、Pixel での作成時間、DLNA・車での語り、巡回の電池の消費。
