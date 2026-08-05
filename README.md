# QueueGate

人数制限と待機列。Paper / Purpur 1.21.8 用。

**1.0.0 のソースは失われていた。** 本番の `QueueGate-1.0.0.jar`（md5 `a7bfc0fa…`）を
CFR で逆コンパイルし、挙動を保ったまま書き起こしたうえで 2.0.0 の待機列を足したものがこれ。
**次に失わないためにこのリポジトリがある。**

## 2つの機能

独立していて、片方だけ使う。設定も分かれている。

| | 設定 | 何をするか |
|---|---|---|
| ログイン人数ゲート | `enabled` | このサーバーへの参加を `max-players` で制限し、超えたらキックする（1.0.0 からの機能） |
| 待機列 | `queue.enabled` | `/queuein` で並ばせ、送り先に空きが出たら**並んだ順に**転送する（2.0.0 で追加） |

## 本番での置き場所

**queue サーバー（`9fe34b48…` / 25569 / Purpur）にだけ置く。**
hub / main / sigen には置かない。3台に置くと台数分の上限が独立にかかる
（1.0.0 で実際に「上限300 × 3台 = 実質900枠」になっていた）。

queue 側の設定は `enabled: false` / `queue.enabled: true`。
`max-players` は **hub + main + sigen の合計**の上限を意味する。

```
接続 → Velocity が try=["queue"] で queue へ
     → /queuein で待機列に登録
     → counted-servers の合計人数に空きが出たら、並んだ順に target（hub）へ Connect
```

## 動く前提

- `velocity.toml` の `bungee-plugin-message-channel = true`
- `queue.target` と `queue.counted-servers` の綴りが `velocity.toml` の `[servers]` のキーと一致
  （Velocity は知らないサーバー名を黙って無視する。人数が `?` のままなら綴りを疑う）
- 送り先の `server.properties` の `max-players` が `queue.max-players` + バイパス人数以上。
  足りないと転送がバニラ上限で弾かれ、queue に跳ね返って詰まる

人数は BungeeCord チャンネルの `PlayerCount`、転送は `Connect` で行う。
**Velocity 側のプラグインは要らない。** サブチャンネルの実在は Velocity 3.5.1 の
`BungeeCordMessageResponder` を展開して確認済み。

**人数が取れていない間は誰も送らない。** 推測で送ると上限を無視して全員流し込むことになる。

## コマンド

| | 権限 | |
|---|---|---|
| `/queuein`（`/qin` `/queue` `/q`） | `queuegate.queue`（既定 true） | 待機列に並ぶ。並んだ状態で打つと自分の順番と待機人数が返る |
| `/queueout`（`/qout`） | `queuegate.queue` | 待機列から抜ける |
| `/qg status` | `queuegate.admin` | 上限・バイパス・待機列・各サーバーの人数 |
| `/qg max <数値>` | `queuegate.admin` | 上限を変更（`-1` で無制限） |
| `/qg queue on\|off\|clear\|list` | `queuegate.admin` | 待機列の操作 |
| `/qg on` / `/qg off` | `queuegate.admin` | **ログイン人数ゲート**の切り替え。待機列は止まらない |

**2.1.0 で `/queue` と `/q` を `/queuein` のエイリアスにした。** それまで `/queue` は
「順番を見るだけ」の別コマンドだったが、打っても並べないのは直感に反するので廃止した。
順番は並んだ状態でもう一度打てば `already` で返るので、見る手段は失われていない。

エイリアスにしているので `command.getName()` は常に `queuein` になる。別コマンドとして
登録し直さないこと（`QueueGatePlugin` の登録ループにも入れない）。

queue サーバーでロードされている jar は 7 個（`floodgate` / `QueueGate` / `ViaVersion` /
`ViaBackwards` / `ViaRewind` / `WorldEdit` / `WorldGuard`）で、`q` や `queue` を登録する
ものは無いことを確認済み（2026-08-06 実測）。万一あとから衝突したら `/queuegate:q` で呼べる。

## 設計上、外してはいけないところ

- **送り出しの判定は `QueueTicker` の1か所だけ。** コマンド側からも送れるようにすると、
  同じ枠を2人に配る競合が起きる
- **予約（reservation）を外さない。** 送った直後は `PlayerCount` にまだ反映されていない。
  予約で枠を押さえておかないと、反映されるまでの数秒で同じ枠を配り続ける
- **転送に失敗した人は列の先頭に戻す**（`WaitingQueue.addFirst`）。
  最後尾に回すと、失敗した人がいつまでも入れない
- **`queue.target` は必ず `queue.counted-servers` に含める。**
  送り先が人数に数えられないと、上限を無視して送り続ける

## ビルド

```bash
cd queuegate
gradle build
# → build/libs/QueueGate-2.1.0.jar
```

Gradle 9.6.1 / Java 21 / `io.papermc.paper:paper-api:1.21.8-R0.1-SNAPSHOT`。

**ビルド成果物（`build/` `.gradle/`）はこのツリーに残さない。** 同期対象なので、
数十個の小ファイルがそのまま配られることになる。

## 関連

| | |
|---|---|
| プラグインの振り分け仕様 | `docs/Velocity構成-プラグイン振り分け仕様.md`（サーバー側） |
| サーバー間転送 | `plugin_source_code/xserver/`（`Connect` の使い方はこれと同じ） |
