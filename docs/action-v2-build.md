# Action v2ビルドと静的検証（P6b）

旧正式ビルドの23ソース・49クラス基準、Phase F/G記録、公開版のハッシュを維持します。開発ビルドは変更中のソースの確認に使います。候補ビルドは指定コミットと別途承認されたポリシーを入力とし、すべての検査に通ったバイト列を記録します。P7受入と正式Releaseにはそれぞれ別の承認が必要です。

## Windows開発ビルド

Java/Javac/Jar 8と既存の固定依存6 JARを用意します。出力先はリポジトリ外の新規ディレクトリです。

```powershell
.\tools\build_java_dev.ps1 -DependencyDirectory $deps -OutputDirectory $newDevOutput
```

成功時は `java-dev-build-report.txt` の `Build status: PASS` を確認します。候補の作成・承認は後続P6cで行います。P6bで用いるテストfixtureは隔離したローカルGitリポジトリの `[TEST_ONLY]` コミットです。

## オフライン候補ビルド

今後の承認済みソースをLFのままcheckoutし、信頼済みのツールを実行します。外部から受け取った40桁のcommitと64桁のポリシーSHA-256を指定します。出力には各worktree・Git管理ディレクトリの外を使い、既存の親を指定します。空白入りパスを引用できます。UNC、ネットワーク割当やSUBSTによるドライブ別名、reparse、短縮名・曖昧なパス、出力の再利用およびGit/Javaの環境オーバーライドは拒否します。

```powershell
.\tools\build_action_v2_candidate.ps1 -ExpectedCommit $approvedCommit `
    -ExpectedPolicySha256 $approvedPolicy -DependencyDirectory $deps `
    -NativeFile $approvedNative -OutputDirectory $newCandidateOutput
```

ポリシー全体のSHA-256は、`tools/action-v2-candidate/` の `artifacts-policy.json`、`expected-classes.txt`、`expected-inputs.txt` の順に、各ファイルの生バイトSHA-256を小文字で計算し、`<hash><半角空白2個><ルート相対POSIXパス><LF>` の3行（UTF-8、BOMなし）を連結して求めます。対象ファイル自身に全体のハッシュを持たせません。ポリシー案の独立照合はP6cの承認事項です。

隔離cloneはGitのcheckoutで改行変換を無効化し、detached HEADと各ファイルのGit blobを照合します。さらに実バイトのSHA-256を前後で比較します。旧開発スクリプトにJavaコンパイルを委ね、クラス一覧、Java 8構造、JARのエントリとコンパイル結果、マニフェスト、試験プログラムと結果を別途照合します。nativeは旧固定SHA-256のELF32/i386のみを静的に検査し、ビルド・ロードを行いません。依存JARと実機設定はtarに含めません。

失敗した実行は `INCOMPLETE` とログを残します。正常時のみ外部の `CANDIDATE_RECORD.txt` が現れ、`PASS OFFLINE_VERIFIED_CANDIDATE P7=NOT_RUN` を出します。試験専用経路は `-TestOnly -FixtureSourceDirectory $fixture` を要求し、`PASS TEST_ONLY P7=NOT_RUN` を出します。外部記録にはtar、単体JAR、内部manifest、各payloadのSHA-256を含みます。配布には出力のstagingやログを含めません。

## POSIX静的検証

信頼済みの検証スクリプトと、別経路で受け取った承認済み候補記録およびそのSHA-256を使います。archive構成を確認してから、承認された新規の隔離先を別途用意します。検証スクリプトは既存デプロイに展開しません。

```sh
sh verify_action_v2_candidate.sh "$record" "$record_sha" --archive "$archive"
sh verify_action_v2_candidate.sh "$record" "$record_sha" --deployment "$root" --settings-sha256 "$settings_sha"
```

archiveでは `PASS OFFLINE_VERIFIED_CANDIDATE ARCHIVE P7=NOT_RUN`、個別設定と6依存を揃えたデプロイでは `PASS OFFLINE_VERIFIED_CANDIDATE DEPLOYMENT P7=NOT_RUN` が静的検証の成功です。試験専用記録は明示的な `--allow-test-only` をモードの前に置いた場合だけ受け付けます。SHA-256は `sha256sum`、`shasum`、OpenSSLの順で利用可能な手段を選び、実行・形式エラーで失敗します。対象Edisonでのツール互換性、Java、ABI、ALSA、動作はP7で確認します。

| 旧版での検査 | Action v2での対応 |
|---|---|
| フルSHA、クリーンな作業ツリー、23/49 | 外部SHA・ポリシー、隔離clone、入力と全クラスの一覧、ビルド前後の同一性 |
| Java 8、固定ライブラリ、Manifest | 固定開発ビルド、正確な依存順、クラス構造とJARバイトの独立照合 |
| 未承認ソース・既存出力の拒否 | Gitパスと作業ファイル、属性とリンク、境界内出力、異常入力の拒否試験 |
| Phase Gの検証と配布記録 | 固定nativeの静的ABI、全Fake試験、tar・外部記録・展開済み構成の検証 |
