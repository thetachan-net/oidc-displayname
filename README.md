# oidc-displayname

Paper / Leaf 26.3 向けプラグインです。Velocity の `oidc-auth` が MariaDB に保存している `<prefix>_oidcUsers.oidc_username` を参照し、サーバー内の以下の表示名を書き換えます（Minecraft の内部 `GameProfile.name` は変更しません）。

- チャット表示名 (`Player#displayName` および `AsyncChatEvent` の `ChatRenderer` ラップ)
- 入退室メッセージ (`multiplayer.player.joined` / `multiplayer.player.left`)
- 死亡メッセージ（`PlayerDeathEvent` の被害者・加害者名。`SHOW_ENTITY` UUID で一致判定）
- Tab リスト名 (`Player#playerListName`)
- 頭上ネームタグ（Scoreboard Team の `NAME_TAG_VISIBILITY = NEVER` + `TextDisplay` passenger。プレイヤー自身には非表示、スニーク中は半透明化）
- BlueMap のプレイヤーマーカー表示名（BlueMap 導入時のみ `BlueMapAPI` の `PlayerDisplayNameProvider` をフック）

## コマンド
- `/oidcdisplayname reload`（権限: `oidcdisplayname.admin`、デフォルト: `op`）

## ビルド
Java 25 と Gradle 9.2+ が必要です。

```bash
gradle build
```

`v*` タグの push で GitHub Actions がビルドし、GitHub Release に JAR と `checksums.sha256` を公開します。
