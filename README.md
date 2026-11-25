# RobotController

RobotControllerは、Sota・CommU・Dogの姿勢、LED、音声をTCP経由で制御するJava 8のサーバーです。Action v2は、チャンネルごとに独立したStep列を受け付けます。旧9コマンドとPCMストリーミングは引き続き利用できます。

| 対象 | 状態と参照先 |
|---|---|
| 旧公開版 `v2026.11.12` | [旧Release](https://github.com/social-robotics-lab/RobotController/releases/tag/v2026.11.12) · [旧README](https://github.com/social-robotics-lab/RobotController/blob/v2026.11.12/README.md) · [旧ビルド資料](docs/build-details.md) · [Sota音声受入記録](docs/phase-g-result-2026-09-16.md) |
| Action v2 開発ビルド | WindowsのJava 8 JDKと固定6依存JARを使用します。[ビルド手順](docs/action-v2-build.md) |
| Action v2 受入候補 | 固定ソースと承認済みポリシーから隔離環境でビルドします。P6bの生成物は `TEST_ONLY` です。[検証手順](docs/action-v2-build.md) |
| P7実機受入・正式Release | P7は未実施です。実機での受入と正式公開にはそれぞれ承認が必要です。[P7手順](docs/action-v2-p7-acceptance.md) |

- [Action v2プロトコル](docs/action-v2-protocol.md)に、フレーム、ACK、チャンネル表、旧コマンドとの互換条件、ストリーミングを記載しています。ACKが得られない場合は受付結果が不明です。自動再送は行わないでください。
- [運用と終了](docs/action-v2-operations.md)に、設定、対話端末、`STOP`、隔離条件を記載しています。起動時にServoOnと初期動作を伴います。
- [旧TCP仕様](RobotController_TCP_Server_Documentation_ja.md)と[Action v2 TCP補足](docs/action-v2-tcp-p5.md)は版を確認して参照してください。

旧版のPCMストリーミング実機受入はIntel Edison版Sotaが対象です。間欠的なALSA XRUNは未解決です。Action v2はSota・CommU・Dogの定義を備え、P6bではFakeで検証します。CommU・Dogの物理受入とPythonクライアントのP8は今後の工程です。

既存の[従来型クライアント例](https://github.com/social-robotics-lab/robotcontroller_client)は旧コマンド向けです。[Phase G音声クライアント](tools/phase_g_audio_client.py)は受入済みのPCMフレーミング、ペーシング、終端待ちの参照例です。
