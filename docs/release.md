# リリース手順

公開は `.github/workflows/release.yml` が `v*` タグの push で行う。
ワークフローはタグ名と `gradle.properties` の `VERSION_NAME` を突き合わせ、
食い違っていれば（`-SNAPSHOT` のままでも）publish の前に落ちる。

**Central への公開は取り消せない。** 下の順で 1 つずつ確認すること。

## 1. リリース用のコミットを作る

同じコミットで次の 2 つを行う。**片方だけ変えないこと。**

1. `gradle.properties` の `VERSION_NAME` をリリース版に上げる（`0.1.0-SNAPSHOT` → `0.1.0`）
2. `README.md` のインストール節にある「まだ Maven Central に公開されていない」注記
   （composite build で参照するよう促している引用ブロック）を削除する

2 が漏れると、公開された座標の隣に「まだ公開されていない」と書いてある README が残る。
`release.yml` はバージョンしか検査しないので、この食い違いは自動では止まらない。

`0.1.0` の公開後は、README の「まだ公開されていない」注記は二度と戻さない。

## 2. ローカルで確認する

```bash
./gradlew build
```

## 3. タグを打って push する

```bash
git tag v0.1.0
git push origin v0.1.0
```

`release.yml` が `./gradlew build` を通してから `publishToMavenCentral` を実行する。
GPG 鍵と Central Portal のトークンは GitHub Secrets から環境変数で渡している。

## 4. 次の開発版に戻す

公開を確認したら `VERSION_NAME` を次の開発版（例: `0.2.0-SNAPSHOT`）に戻してコミットする。
composite build（`includeBuild`）で参照している利用側は、この SNAPSHOT の座標を見る。
