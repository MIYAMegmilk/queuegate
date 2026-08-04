package com.syatiku.queuegate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.PluginMessageListener;

/**
 * BungeeCord プラグインメッセージチャンネルの送受信を1か所に閉じる。
 *
 * Velocity 側は velocity.toml の bungee-plugin-message-channel = true が前提。
 * 本番（Velocity 3.5.1）の BungeeCordMessageResponder が Connect / PlayerCount の
 * 両方を扱えることは jar を展開して確認済み。
 *
 * Connect は「メッセージを流したプレイヤー自身」が動くので、他人を飛ばす場合でも
 * 送信は必ず対象プレイヤーの接続に対して行う（ConnectOther は使わない）。
 * XServer と同じ作りにしてある。
 *
 * PlayerCount は要求と応答が別々に流れる。応答は「要求を出したプレイヤーの接続」に
 * 返ってくるので、queue にプレイヤーが1人も居ないと人数は取れない。
 * その場合は誰も送る相手が居ないので実害は無い。
 */
public final class ProxyBridge implements PluginMessageListener {

    public static final String CHANNEL = "BungeeCord";

    private static final String SUB_CONNECT = "Connect";
    private static final String SUB_PLAYER_COUNT = "PlayerCount";

    private final QueueGatePlugin plugin;

    /** サーバー名（小文字）→ 直近の人数。velocity.toml の [servers] のキーは小文字なので揃える。 */
    private final Map<String, Integer> counts = new ConcurrentHashMap<>();
    /** サーバー名（小文字）→ 直近に応答が来た時刻（ミリ秒）。 */
    private final Map<String, Long> updatedAt = new ConcurrentHashMap<>();

    private volatile boolean registered;
    /** 応答が一度も来ないことの警告は1回だけ出す。毎秒ログを流さないため。 */
    private volatile boolean warnedNoResponse;

    public ProxyBridge(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    public void register() {
        if (registered) {
            return;
        }
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        Bukkit.getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
        registered = true;
    }

    public void unregister() {
        if (!registered) {
            return;
        }
        Bukkit.getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
        registered = false;
        counts.clear();
        updatedAt.clear();
    }

    /** 対象プレイヤーを別サーバーへ転送する。送信できたら true（到着したかは分からない）。 */
    public boolean connect(Player player, String server) {
        byte[] payload = build(out -> {
            out.writeUTF(SUB_CONNECT);
            out.writeUTF(server);
        });
        if (payload == null) {
            return false;
        }
        player.sendPluginMessage(plugin, CHANNEL, payload);
        return true;
    }

    /**
     * 指定サーバーの人数を Velocity に問い合わせる。応答は onPluginMessageReceived で受ける。
     * オンラインのプレイヤーが1人も居なければ送れないので false を返す。
     */
    public boolean requestPlayerCount(String server) {
        Player carrier = anyOnlinePlayer();
        if (carrier == null) {
            return false;
        }
        byte[] payload = build(out -> {
            out.writeUTF(SUB_PLAYER_COUNT);
            out.writeUTF(server);
        });
        if (payload == null) {
            return false;
        }
        carrier.sendPluginMessage(plugin, CHANNEL, payload);
        return true;
    }

    /** 直近に受け取った人数。まだ応答が来ていなければ empty。 */
    public OptionalInt lastCount(String server) {
        Integer value = counts.get(key(server));
        return value == null ? OptionalInt.empty() : OptionalInt.of(value);
    }

    /** 直近に応答が来た時刻（ミリ秒）。一度も来ていなければ 0。 */
    public long lastUpdatedAt(String server) {
        Long value = updatedAt.get(key(server));
        return value == null ? 0L : value;
    }

    /** 人数がまだ一度も取れていないことを1回だけ警告する。QueueTicker から呼ぶ。 */
    public void warnOnceIfNoResponse(String server) {
        if (warnedNoResponse) {
            return;
        }
        warnedNoResponse = true;
        plugin.getLogger().warning(
                "Velocity から " + server + " の人数応答が返ってこない。"
                        + " velocity.toml の bungee-plugin-message-channel が true か、"
                        + " queue.counted-servers の綴りが [servers] のキーと一致しているかを確認すること。"
                        + " 人数が取れない間は誰も転送しない");
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel)) {
            return;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
            String subchannel = in.readUTF();
            if (!SUB_PLAYER_COUNT.equals(subchannel)) {
                // 他プラグインが出した要求への応答も同じチャンネルに流れてくる。黙って捨てる
                return;
            }
            String server = in.readUTF();
            int count = in.readInt();
            counts.put(key(server), count);
            updatedAt.put(key(server), System.currentTimeMillis());
            warnedNoResponse = false;
        } catch (IOException e) {
            // 想定外の形のメッセージ。落とさずに捨てる
            plugin.getLogger().warning("プラグインメッセージの読み取りに失敗: " + e.getMessage());
        }
    }

    private Player anyOnlinePlayer() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            return player;
        }
        return null;
    }

    private static String key(String server) {
        return server == null ? "" : server.toLowerCase(Locale.ROOT);
    }

    private byte[] build(PayloadWriter writer) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buf)) {
            writer.write(out);
        } catch (IOException e) {
            // ByteArrayOutputStream 相手なので現実には起きない
            plugin.getLogger().severe("プラグインメッセージの組み立てに失敗: " + e.getMessage());
            return null;
        }
        return buf.toByteArray();
    }

    @FunctionalInterface
    private interface PayloadWriter {
        void write(DataOutputStream out) throws IOException;
    }
}
