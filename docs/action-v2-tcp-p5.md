# Action v2 TCPクライアント補足

接続ごとに、符号付き32bit big-endianの長さヘッダと本文からなるフレームを使用します。先頭は最大64バイトのコマンド名です。ASCIIの `play_action_v2` または `cancel_action_v2` に続けて、UTF-8のJSON本文を1フレーム送ります。本文上限はplayが65,536バイト、cancelが1,024バイトです。新コマンドの応答はUTF-8 JSON 1フレームで、接続はそこで終了します。

- play成功の `{"Status":"accepted","ActionId":"…"}` は、サーバー発行IDで登録と対象チャンネルの置換が確定した結果です。最初のStep送信はACKより先に起き得ます。補間の完了や物理到達を通知する応答はありません。
- cancelは `{"ActionId":"…"}` を受け取り、現時点でそのActionが所有する予定だけを取り消します。応答のStatusは `cancelled` または `no_op` です。すでに送信済みの補間指令は残ります。
- エラー応答は `Status` が `error` で、`Code` と `Message` を含みます。Codeは `INVALID_REQUEST`、`RESOURCE_LIMIT`、`ENGINE_UNAVAILABLE`、`INTERNAL_ERROR` のいずれかです。

同期クライアントがAの受付ACKを受け取ってからBを送信した場合、受付確定順はA→Bになります。並行接続の所有権はサーバーの受付確定順で決まります。

**応答未受信・切断・タイムアウトでは受付結果が不明です。Actionが受付済みで実行される場合があります。クライアントはplayを自動再送しないでください。** この版にはRequestIdと再送重複排除がありません。
