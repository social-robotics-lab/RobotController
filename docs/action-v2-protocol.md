# RobotController Action v2 プロトコル（P5/P6b）

Poseは旧一姿勢、Stepは1チャンネルの目標値と補間時間、TrackはStep列、Actionは一緒に受け付ける有限Track集合。Actionの基準時刻はEngineの受付確定。先行予定を置換する範囲は同じ種別・IDのチャンネル。SotaのLED IDとServo IDが同数でも別トラック。

```json
{
  "ServoTracks": {
    "HEAD_Y": [{"Msec": 1200, "Value": 3}, {"Msec": 1800, "Value": 0}],
    "HEAD_R": [{"Msec": 1800, "Value": 2}, {"Msec": 1200, "Value": 0}]
  },
  "LedTracks": {"R_EYE_R": [{"Msec": 1500, "Value": 16}]}
}
```

これはデータ形式例。角度の実運用は対象機器の初期値・クリアランスを別途確認する。

- signed 32bit big-endianのbyte長と本文。先頭コマンド最大64バイト。新2コマンド（play_action_v2 / cancel_action_v2）はASCII完全一致、続くJSONがUTF-8。play 65,536、cancel 1,024バイト。1接続1要求/JSON応答1フレーム。旧コマンド名・本文の文字コードは従来のプラットフォーム既定。PCM record 961、状態/エラー本文2バイトは音声プロトコル。
- 非空のAction/Track、Trackは実在する公開チャンネルの数以下。Step `1..60,000ms`、1Track最大256 Step、Action全体最大1,024 Step、最長Trackの予定時間300,000ms以下、JSONコンテナ深さ8。整数tokenのみ。重複・未知・末尾・null/boolean・小数/指数・数値文字列・不正UTF-8を拒否。Engine待機16要求・実イベント4,096。履歴128件/60秒は内部で、照会APIは提供しない。
- play成功は `{"Status":"accepted","ActionId":"<server-uuid>"}`。cancel本文は`{"ActionId":"<standard-uuid>"}`のみ。大/小文字の標準形式を受け付け、応答IDは小文字正規化。現在有効な対象Trackを取消したら`cancelled`、未知/終了済み/履歴切れ/繰り返しは`no_op`。送信済み補間は取り消せない。
- エラーは `{"Status":"error","Code":"INVALID_REQUEST","Message":"..."}` の3フィールド。許可コード`INVALID_REQUEST`（構文/値/フレーム異常）、`RESOURCE_LIMIT`（上限/容量）、`ENGINE_UNAVAILABLE`（受付終了/構成不在）、`INTERNAL_ERROR`。長さ超過は本体確保前に拒否。命令未識別なら診断・切断、識別済みなら書込可能なときだけJSONを一度返す。
- AのACK後に送ったBはA→Bで受付。並行接続ではEngineの確定順が所有権を決める。ACKは受付後であり、初回Stepが先に送信されることがある。**ACK未受信は受付不明。自動再送しない。** RequestId・重複排除なし。通信断/ACK送信失敗で登録や取消を巻き戻さない。
- 遅れたStepは予定窓内で元Msecを保ち、期限に達した場合は失敗にする。期限切れの古いStepを連射しない。正常完了はTrackの論理終端と最終実送信＋Msecの遅い方以降で、実軸の到達・安全を表さない。公開の優先度・Loop・状態照会・完了通知・物理緊急停止は提供していない。

## 公開チャンネル

根拠は `src/action/ChannelCatalog.java:35–91`、`src/servo/ServoConverter_*.java`、`src/led/LedConverter_*.java:12–21`。範囲は新APIの公開整数角度であり、個体の物理安全値ではない。LEDの値域は共通で`0..255`。

| 機種 | Servoと公開範囲（度） | LED名 |
|---|---|---|
| Sota | BODY_Y −61..61、L_SHOU −180..60、L_ELBO −90..65、R_SHOU −60..180、R_ELBO −65..90、HEAD_Y −85..85、HEAD_P −27..5、HEAD_R −30..30 | PWR_BTN_R/G/B、R_EYE_R/G/B、L_EYE_R/G/B、MOUTH（ID14） |
| CommU | BODY_P −15..15、BODY_Y −67..67、L_SHOU_P/R_SHOU_P −108..108、L_SHOU_R −45..30、R_SHOU_R −30..45、HEAD_P −20..25、HEAD_R −15..15、HEAD_Y −85..85、EYES_P −22..22、L_EYE_Y −35..20、R_EYE_Y −20..35、EYELID −65..3、MOUTH −3..55 | PWR_BTN_R/G/B、BODY_R/G/B、L_CHEEK、R_CHEEK |
| Dog | BODY_Y −80..80、L_ELBO/R_ELBO/HEAD_P −70..70、HEAD_R −50..50（既存Servo ID順 1/3/5/7/8） | PWR_BTN_R/G/B |

## 旧プロトコルと音声

- `play_pose`（Pose JSON）、`play_motion`（Pose配列）、`play_idle_motion`（旧Idle JSON）、`play_wav`（WAV全体）は本文あり。`stop_pose`、`stop_motion`、`stop_idle_motion`、`stop_wav`、`read_axes`は本文なし。旧`read_axes`だけ成功時に従来の角度JSON 1フレーム、不完全読取ならEOF。その他旧コマンドは成功/失敗ともノーACK。満杯時は停止要求も拒否され得る。EOFだけで受付成功を判断しない。
- 旧値は許容された整数化・クランプを維持。チャンネルを含む`Msec=0`は拒否。空Poseは時間区間のために使え、チャンネルなしの空Motionはno-op、Motionの論理終了は全PoseのMsec合計。空白は発行命令を追加しない。最新の旧Motionを`stop_motion`が取り消し、古いIDへは戻らない。
- `stop_pose`は新旧のServo予定だけを取り消す。完全な全軸raw読みを使いID順に100msの保持を送る。軸読取が失敗した場合は保持なし、途中送信失敗なら残軸打切り、予約取消は維持。LEDとIdle周期を維持するため、Idleは次周期に再動作し得る。`stop_idle_motion`で生成と残予定を止める。旧Idleは互換用途のみで新規利用には推奨しない。
- `audio_stream_v1`は既存の排他・継続接続と`STARTED/ENDED/CANCELLED`を維持。終了通知は旧WAV外部プロセスとは別。固定MOUTH Lock下の口同期との共存はP7で確認。既存の間欠XRUNは未解決。`stop_wav`が他のaplayに影響し得るため共有環境の停止に使わない。旧WAVとPCMには共通装置排他がない。
- 大きい旧本文、接続数、読取/ACK書込停滞は別対策。操作者に限定したネットワークと停止経路を明記。物理的な停止機能と、今後の予定を取り消すソフトウェア機能を区別する。

## 音声ストリーミング（audio_stream_v1）

#### 接続とフレーミング

第1フレームの本文にASCIIの`audio_stream_v1`（15バイト）を送ります。接続を獲得できると`CONNECTION_READY`、他のストリーミング接続が保持中なら`BUSY`を返してその新規接続を閉じます。待機中でも接続枠を保持するため、同時に保持できるストリーミング接続は1つです。

`CONNECTION_READY`は音声用の接続枠を取得した意味です。この時点ではJNIライブラリのロードやALSAのopenは行いません。JVM起動時のロボット初期化による作用がないという意味ではありません。

以後の送信レコード・応答もすべて同じ4バイト長ヘッダ付きです。レコード種別は文字列ではなく本文先頭の1バイトです。JSONやWAVヘッダは送りません。

```text
最初のコマンド: 00 00 00 0F + ASCIIの audio_stream_v1
START:          00 00 00 01 01
DATA:           [4バイト長 = 1 + PCMバイト数] 02 [PCM]
END:            00 00 00 01 03
CANCEL:         00 00 00 01 04
ENDED応答:      00 00 00 02 80 03
```

#### 音声フォーマットと送信速度

| 項目 | 固定仕様 |
|---|---|
| サンプルレート | 24,000 Hz |
| チャンネル | モノラル |
| サンプル | signed 16-bit little-endian PCM（S16_LE） |
| PCMフレーム | 1サンプル＝2バイト |
| PCMデータ速度 | 48,000 bytes/sec |
| DATAのPCM部分 | 2〜960バイト、偶数長 |
| DATA本文全体 | 種別1バイト＋PCM、3〜961バイト |

長さヘッダはbig-endian、PCMサンプルはlittle-endianです。フォーマット交渉やサンプルレート指定のフィールドはありません。異なる形式の音声は送信前に変換してください。

クライアントが48,000 bytes/secを基準にペーシングします。960バイトのPCMは20ミリ秒に相当します。標準クライアントは送信済みバイト数による絶対スケジュールを使い、1チャンク分を超えて遅れた場合は基準を現在時刻に移して追い付きの一括送信を避けます。ファイル全体を無制限に先送りしないでください。

サーバーのPCMキューは25チャンクです。最大長なら24,000バイト（0.5秒相当）ですが、これはALSA側のバッファ・処理中チャンク・TCPバッファを含まない上限です。投入は空き待ち20ミリ秒で失敗すると中止処理に進みます。別途、終端制御用の予約スロットがあります。JNIのALSA設定は遅延100,000マイクロ秒を要求しますが、実際のバッファ・periodサイズはデバイスに依存し、通信プロトコルでは通知しません。

DATAごとのACKも、現在のキュー残量・再生位置の通知もありません。クライアントは送信中もエラーを検出できるよう応答を監視し、エラーを受けたらDATA送信を止めます。

#### 送信レコードと状態遷移

ここでの「待機」は接続獲得後または正常な終端後、「再生中」はSTARTが成功したストリームを表します。

| レコード | 本文の先頭 | 本文長 | 許される状態 | 成功時 |
|---|---|---:|---|---|
| START | `0x01` | 1 | 待機 | 新しいwriter・キュー・ALSAデバイスを用意し、STARTED → 再生中 |
| DATA | `0x02` | 3〜961、PCM部分は偶数長 | 再生中 | PCMを投入。成功応答なし |
| END | `0x03` | 1 | 再生中 | 残りのPCMを処理し、drain・close後にENDED → 待機 |
| CANCEL | `0x04` | 1 | 再生中 | 未処理PCMを破棄し、drop・close後にCANCELLED → 待機 |

STARTEDを待ってからDATAを送ります。ENDまたはCANCELを送ったら、対応する応答を待ってから次のSTARTを送ります。サーバーもこれらの終端処理中は次のレコードを読み進めません。STARTの重複、待機中のDATA・END・CANCELはPROTOCOL_ERRORです。CANCELは待機中に繰り返せる操作ではありません。

内部では開始中・終了処理中・失敗・クローズなどの状態も管理します。音声ごとのgenerationと新しいwriter・キュー・デバイスによって古い音声を分離します。切断時は活動中ストリームの中止・リソース解放を試み、正常に解放できた場合に接続枠を返します。切断は正常な再生完了通知の代替にはなりません。

#### サーバー応答と再生完了の意味

応答本文は**常に2バイト**です。先頭はSTATUS `0x80`またはERROR `0x81`、次がコードです。ヘッダ込みでは6バイトになります。

| 応答 | 本文 | 意味 |
|---|---|---|
| CONNECTION_READY | `80 01` | 接続枠を獲得。まだ音声デバイスを開いていない |
| STARTED | `80 02` | ALSAデバイスのopen・設定が成功し、音声を受け入れる準備が完了 |
| ENDED | `80 03` | 受理済みPCMの処理、ALSAの正常なdrain、closeとwriter終了の待機が成功 |
| CANCELLED | `80 04` | 未処理PCMの破棄、ALSAのdrop・closeとwriter終了の待機が成功 |

DATAの送信成功はTCPへの送信処理が成功したことだけを表し、再生完了を保証しません。STARTEDも発音開始や全音声の再生終了を保証しません。

**ENDに対するENDEDを待つことで、正常な再生終了と次の音声の開始を同期できます。** サーバーは残りのPCMを処理し、`snd_pcm_drain()`と`snd_pcm_close()`の成功を待ってからENDEDを返します。外部マイクなどで物理的な音響出力の終了を直接測定した通知ではありません。

CANCELLEDは正常完走ではなく、中止処理の完了です。既に処理中の書き込みが終わるまで待つ場合があり、CANCELの送信直後に停止したとは判断できません。

#### エラーとタイムアウト

| エラー | 本文 | 現行実装の扱い |
|---|---|---|
| BUSY | `81 01` | 接続枠を取得できず、新規接続を閉じる |
| PROTOCOL_ERROR | `81 02` | 不正な種別・長さ・状態遷移。cleanupを試み、接続を閉じる |
| AUDIO_ERROR | `81 03` | open・write・drain・drop・closeなどの音声処理失敗、または内部待機タイムアウト。接続を閉じる |
| QUEUE_OVERFLOW | `81 04` | PCMキューへの投入失敗。中止・cleanup成功後に返し、接続は待機に戻る |

ストリームのレコード本文は最大961バイトです。空本文、負数長、上限超過、途中で切れたヘッダ・本文、未知の種別、不正なPCM長を拒否します。最初のコマンドフレームには共通の64バイト上限が適用されます。

START・END・CANCELおよびcleanupの内部バリア待機設定は5,000ミリ秒です。これは各処理の待機制御であり、TCP read timeoutやネイティブ呼び出しの強制中断期限ではありません。サーバー側にソケットread timeoutは設定されていないため、クライアントで接続・送信・応答待ちに期限を設けてください。

**ENDが失敗・タイムアウト・切断した場合は、正常終了したものとして次の音声を再生しないでください。** CANCELLEDが得られない場合も中止完了は未確認です。エラー・予期しない応答・EOFでは送信を停止し、接続を閉じて状況を確認します。cleanupの完了が確認できない場合、サーバーは接続枠を保持して後続をBUSYにすることがあります。無制限再試行や強制的なデバイス解放は行わないでください。

QUEUE_OVERFLOW後は実装上同一接続でSTARTできますが、それまでの音声は中止されています。遅れて送ったDATAは待機中の不正入力になります。継続する場合も受信結果と送信状態を確認し、単に残りのPCMを送り続けないでください。ネットワーク障害などではエラー応答自体が届かない場合もあります。

### 音声ストリーミングの通信シーケンス例

以下の矢印はすべて長さヘッダ付きフレームです。DATAには成功応答がありません。

#### 通常の音声再生

```text
クライアント                         RobotController
  |-- audio_stream_v1 ----------------->|
  |<---------------- CONNECTION_READY --|
  |-- START --------------------------->|
  |<------------------------- STARTED --|
  |-- DATA（PCM、速度制御）------------->|
  |-- DATA（PCM、速度制御）------------->|
  |-- END ----------------------------->|
  |                    残りPCM → drain → close → writer終了
  |<--------------------------- ENDED --|
```

#### 再生途中のキャンセルと再開

```text
接続 → audio_stream_v1 → CONNECTION_READY
START → STARTED → DATA → DATA → CANCEL → CANCELLED
START → STARTED → 別の音声のDATA → END → ENDED
```

CANCELLEDを受信するまで新しいSTARTを送りません。CANCELは再生中ストリームを中止し、その続きから再開するpause/resumeではありません。

#### 2文以上の連続再生

```text
接続 → audio_stream_v1 → CONNECTION_READY
START → STARTED → 1文目のDATAを順次送信 → END → ENDEDを確認
START → STARTED → 2文目のDATAを順次送信 → END → ENDEDを確認
START → STARTED → 3文目のDATAを順次送信 → END → ENDEDを確認
接続を閉じる
```

同じTCP接続を維持し、文ごとに新しいSTARTを使います。先のENDEDが確認できなければ次の文に進みません。

既存の同期・ペーシング例は [Phase G音声クライアント](../tools/phase_g_audio_client.py) を参照してください。
