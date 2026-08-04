package com.syatiku.queuegate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 待機列。/queuein を打った順に並ぶ。
 *
 * 実体は LinkedHashSet。「同じ人が二重に並ばない」ことと「登録順が保たれる」ことの
 * 両方が要るため。列の長さはせいぜい数百なので、addFirst で作り直す O(n) は問題にならない。
 *
 * すべての操作を1つのロックで直列化している。読み出し中に列が変わると
 * 順番の表示と実際の送り出しがズレるため、スナップショットを返す形にしてある。
 */
public final class WaitingQueue {

    private final QueueGatePlugin plugin;
    private final Object lock = new Object();
    private final LinkedHashSet<UUID> order = new LinkedHashSet<>();

    public WaitingQueue(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    /** 列の最後尾に足す。既に並んでいれば false。 */
    public boolean add(UUID uuid) {
        synchronized (lock) {
            return order.add(uuid);
        }
    }

    /**
     * 列の先頭に戻す。転送に失敗した人を最後尾へ回さないため。
     * 既に並んでいれば false（順番は動かさない）。
     */
    public boolean addFirst(UUID uuid) {
        synchronized (lock) {
            if (order.contains(uuid)) {
                return false;
            }
            List<UUID> rest = new ArrayList<>(order);
            order.clear();
            order.add(uuid);
            order.addAll(rest);
            return true;
        }
    }

    public boolean remove(UUID uuid) {
        synchronized (lock) {
            return order.remove(uuid);
        }
    }

    public boolean contains(UUID uuid) {
        synchronized (lock) {
            return order.contains(uuid);
        }
    }

    /** 1 始まりの順番。並んでいなければ -1。 */
    public int position(UUID uuid) {
        synchronized (lock) {
            int index = 1;
            for (UUID entry : order) {
                if (entry.equals(uuid)) {
                    return index;
                }
                index++;
            }
            return -1;
        }
    }

    public int size() {
        synchronized (lock) {
            return order.size();
        }
    }

    public Optional<UUID> peek() {
        synchronized (lock) {
            for (UUID entry : order) {
                return Optional.of(entry);
            }
            return Optional.empty();
        }
    }

    /** 列の写し。表示や集計はこれを回す。 */
    public List<UUID> snapshot() {
        synchronized (lock) {
            return new ArrayList<>(order);
        }
    }

    public void clear() {
        synchronized (lock) {
            if (!order.isEmpty()) {
                plugin.getLogger().info("待機列を空にした（" + order.size() + "人）");
            }
            order.clear();
        }
    }
}
