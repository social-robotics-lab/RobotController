# Action v2の運用と終了（P6b）

起動前に[ビルドと静的検証](action-v2-build.md)および[P7の開始条件](action-v2-p7-acceptance.md)を確認します。設定例を隔離先の `System.properties` にコピーし、`ROBOT_TYPE` と割当ポートを確認します。既存の機体設定を上書きしません。設定が欠落または不正な場合は、vendor初期化前に非ゼロで終了します。

## P7で操作者が使う前景起動

対話端末を保持し、承認された隔離先でのみ実行します。P6bではこのコマンドを実行していません。

```sh
java -Djava.library.path=./native -jar RobotController.jar --operator-console
```

`System.console()` が使える端末が必要です。SSHで操作する場合も対話型PTYを保持し、標準入力のリダイレクトやパイプを使わないでください。出力の採取は端末側で行います。引数なしの既存起動ではコンソールを読みません。

停止は大文字の `STOP` を入力しEnterを押します。行は64文字までで、LFとCRLFを許容します。空白付き、他の文字、超過行は行末まで読み捨てます。STOP前のEOF・読取失敗では、終了処理の結果にかかわらず非ゼロ終了になります。初期化中の停止はvendor呼出しの復帰を待ち、受付開始を抑止します。

| マーカー | 意味 |
|---|---|
| `STARTUP AXES` / `STARTUP LOCK` | 同一プロセスのID照合と取得結果。起動診断の正常出力後にREADYを出します。 |
| `READY` | bindが成功し、受付準備が整った時点。bind前に停止した場合は出ません。競合でREADYが先に成立すればSTOP_REQUESTEDが続きます。 |
| `STOP_REQUESTED` | STOPまたは端末喪失に伴う停止要求を記録しました。 |
| `FINAL AXES` / `FINAL LOCK` | 終了処理の結果。Unlockの `RETURNED` は公開APIが復帰したことを示します。 |
| `APP_STOPPED` | Engine終了、Lock解放、TCP handler終了を含むアプリケーションの終了処理が成功しました。 |
| `START_FAILED` / `STOP_FAILED` | 起動条件、起動、端末、出力、終了処理のいずれかが失敗しました。元例外と抑制例外を確認してください。 |

停止要求後は受付を遮断し、Engine終了を待ち、取得済みLockを解放してhandler終了を確認します。正常マーカーに加え、リスナーとプロセスの退出、終了コード、vendorの挙動、物理状態を別々に記録します。永久に戻らないvendor処理では終了を確認できません。Ctrl+C、SIGTERM、強制Unlock、ServoOff、自動再起動を通常の終了手段に使いません。操作者が支持と安全を確認してから停止します。

## 運用制約

- TCPにはリモート認証がありません。明示許可されたクライアントだけが到達する隔離ネットワークを使います。旧本文の大きさ、handler数、読取・ACK書込停滞、ログHandler、解析入力は一般公開前のtransport強化で扱います。
- WAVの共有一時ファイルと `killall aplay`、PCM writerと解放の境界、WAV/PCM間の共通装置所有権、vendor終了フック、XRUN、MOUTH固定Lockと口同期は要確認です。WAVの自然終了を待ち、`stop_wav` には個別の許可を得ます。
- `STOP` とAction取消はソフトウェアの操作です。物理的な非常停止は機体の手順に従います。常駐サービス、無人運用、公開配布、依存JARのライセンスは別途判断が必要です。
