package com.syatiku.queuegate;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * 待機列の周期処理。tick-interval-ticks ごとにメインスレッドで走る。
 *
 *   1. 予約の後始末（転送に失敗した人を列の先頭に戻す）
 *   2. Velocity へ人数の問い合わせ（poll-interval-ticks ごと）
 *   3. 空きぶんだけ列の先頭を送り出す
 *   4. 待っている人に順番を見せる
 *
 * **人数が取れていない間は誰も送らない。** getFreeSlots() が 0 を返すため。
 * 推測で送ると上限を無視して全員流し込むことになる。
 */
public final class QueueTicker implements Runnable {

    private final QueueGatePlugin plugin;

    /** 応答が無いことを警告するまでの猶予。1回目の問い合わせ直後に出さないため。 */
    private static final long NO_RESPONSE_GRACE_MS = 30_000L;

    private long lastPollAt;
    private long firstPollAt;
    /** chat 表示のとき、同じ順番を何度も送らないための直前値。 */
    private final Map<UUID, Integer> lastShownPosition = new ConcurrentHashMap<>();

    public QueueTicker(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void run() {
        if (!plugin.isQueueEnabled()) {
            return;
        }

        plugin.expireReservations();
        pollCountsIfDue();
        promote();
        showPositions();
    }

    private void pollCountsIfDue() {
        long intervalMs = plugin.getPollIntervalTicks() * 50L;
        long now = System.currentTimeMillis();
        if (now - lastPollAt < intervalMs) {
            return;
        }
        lastPollAt = now;
        if (firstPollAt == 0L) {
            firstPollAt = now;
        }

        ProxyBridge bridge = plugin.getProxyBridge();
        for (String server : plugin.getCountedServers()) {
            bridge.requestPlayerCount(server);
        }

        // 応答は非同期で返るので、1回目の直後に見ても必ず 0。猶予を置いてから疑う
        if (now - firstPollAt < NO_RESPONSE_GRACE_MS || Bukkit.getOnlinePlayers().isEmpty()) {
            return;
        }
        for (String server : plugin.getCountedServers()) {
            if (bridge.lastUpdatedAt(server) == 0L) {
                bridge.warnOnceIfNoResponse(server);
                return;
            }
        }
    }

    private void promote() {
        WaitingQueue queue = plugin.getWaitingQueue();
        int sent = 0;

        // 空きは1周期の中で変わらない前提で先に読む。sendToTarget が予約を積むので、
        // 毎回読み直すと送った人数ぶんだけ空きが減っていき、二重に差し引くことになる
        int free = plugin.getFreeSlots();
        int budget = Math.min(free, plugin.getSendPerTick());

        while (sent < budget) {
            UUID head = queue.peek().orElse(null);
            if (head == null) {
                return;
            }
            Player player = Bukkit.getPlayer(head);
            if (player == null || !player.isOnline()) {
                // 切断済みの残骸。枠を消費せずに捨てて次へ
                queue.remove(head);
                continue;
            }

            queue.remove(head);
            lastShownPosition.remove(head);

            if (!plugin.sendToTarget(player)) {
                // 送信自体に失敗した。順番は失わせない
                queue.addFirst(head);
                return;
            }
            player.sendMessage(plugin.queueMessage("sending",
                    "<green>空きが出た。<white><target></white> へ移動する…</green>", 0, queue.size()));
            sent++;
        }
    }

    private void showPositions() {
        String mode = plugin.getDisplayMode();
        if ("none".equals(mode)) {
            return;
        }

        List<UUID> snapshot = plugin.getWaitingQueue().snapshot();
        lastShownPosition.keySet().retainAll(snapshot);

        int size = snapshot.size();
        int position = 0;
        for (UUID uuid : snapshot) {
            position++;
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) {
                continue;
            }

            if ("chat".equals(mode)) {
                Integer previous = lastShownPosition.get(uuid);
                if (previous != null && previous == position) {
                    continue;
                }
                lastShownPosition.put(uuid, position);
                player.sendMessage(plugin.queueMessage("position",
                        "<yellow><position></yellow> 番目 <gray>/ <white><size></white> 人待機中", position, size));
                continue;
            }

            // 既定は actionbar。接頭辞は付けない（幅が狭いため）
            player.sendActionBar(plugin.plain(rawPosition(position, size)));
        }
    }

    private String rawPosition(int position, int size) {
        int occupied = plugin.getOccupied();
        return plugin.rawQueueMessage("position",
                        "<yellow><position></yellow> 番目 <gray>/ <white><size></white> 人待機中")
                .replace("<position>", String.valueOf(position))
                .replace("<size>", String.valueOf(size))
                .replace("<online>", occupied < 0 ? "?" : String.valueOf(occupied))
                .replace("<max>", plugin.describeMax())
                .replace("<target>", plugin.getTargetServer());
    }
}
