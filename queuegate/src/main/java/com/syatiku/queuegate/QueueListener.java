package com.syatiku.queuegate;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * 待機列の保守。queue サーバーに着いた人への案内と、抜けた人の後片付け。
 *
 * **転送が成功したときも PlayerQuitEvent が飛ぶ**（このサーバーから居なくなるため）。
 * つまり「送り出し → 列から外す」は QueueTicker 側で既に済んでいて、
 * ここでの remove は「自分で切断した人」「転送が成功した人」の両方を拾う保険になる。
 *
 * 予約（reservations）はここでは触らない。転送が成功した人の枠を
 * 人数に反映される前に手放してしまうと、同じ枠を二重に配ることになる。
 */
public final class QueueListener implements Listener {

    private final QueueGatePlugin plugin;

    public QueueListener(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (!plugin.isQueueEnabled()) {
            return;
        }
        Player player = event.getPlayer();

        // **参加しただけでは誰も送らない。バイパス対象も同じ。**
        // 2.0.0 はここでバイパス勢を即転送していたが、queue の OP が全員バイパス対象だったため
        // 「/queuein を打っていないのに hub へ飛ぶ」状態になっていた。
        // バイパスの効き先は「/queuein したときに上限を無視する」ことだけにした。
        if (plugin.isAutoJoinOnConnect()) {
            plugin.getWaitingQueue().add(player.getUniqueId());
        }

        int position = plugin.getWaitingQueue().position(player.getUniqueId());
        int size = plugin.getWaitingQueue().size();
        String key = position > 0 ? "joined" : "guide";
        String fallback = position > 0
                ? "<green>待機列に並んだ。</green> <yellow><position></yellow> 番目 <gray>/ <white><size></white> 人待機中"
                : "<yellow>/queuein</yellow> <gray>で待機列に並べます。（現在 <white><size></white> 人待ち）";
        player.sendMessage(plugin.queueMessage(key, fallback, position, size));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        plugin.getWaitingQueue().remove(event.getPlayer().getUniqueId());
    }
}
