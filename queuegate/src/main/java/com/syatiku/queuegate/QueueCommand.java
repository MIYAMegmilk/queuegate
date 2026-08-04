package com.syatiku.queuegate;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/**
 * /queuein /queueout /queue — プレイヤー向けの待機列コマンド。
 *
 * 3つとも同じ状態を触るので1クラスにまとめ、command.getName() で分岐する。
 * **label ではなく getName() で見る。** /qin のようなエイリアスで呼ばれると
 * label にはエイリアスのほうが入るため。
 *
 * 送り出しそのものはここでは行わない。空きの判定と転送は QueueTicker に一本化してある。
 * 2か所から送ると、同じ枠を2人に配る競合が起きる。
 */
public final class QueueCommand implements CommandExecutor, TabCompleter {

    private final QueueGatePlugin plugin;

    public QueueCommand(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(plugin.queueMessage("players-only",
                    "<red>このコマンドはプレイヤーのみ。</red>", 0, plugin.getWaitingQueue().size()));
            return true;
        }
        if (!plugin.isQueueEnabled()) {
            player.sendMessage(plugin.queueMessage("disabled",
                    "<red>待機列は今止まっている。</red>", 0, 0));
            return true;
        }

        WaitingQueue queue = plugin.getWaitingQueue();
        UUID uuid = player.getUniqueId();

        switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "queuein" -> handleJoin(player, queue, uuid);
            case "queueout" -> handleLeave(player, queue, uuid);
            default -> handleStatus(player, queue, uuid);
        }
        return true;
    }

    private void handleJoin(Player player, WaitingQueue queue, UUID uuid) {
        // バイパス勢はここで初めて優遇される。**/queuein を打つことは全員に要求する。**
        // 上限が埋まっていても並ばずに送るのがバイパスの意味。
        if (plugin.isBypassIgnoresLimit() && plugin.isBypassing(player)) {
            queue.remove(uuid);
            if (plugin.sendToTarget(player)) {
                player.sendMessage(plugin.queueMessage("sending",
                        "<green>空きが出た。<white><target></white> へ移動する…</green>", 0, queue.size()));
            } else {
                player.sendMessage(plugin.queueMessage("send-failed",
                        "<red>転送できなかった。</red>", 0, queue.size()));
            }
            return;
        }

        if (!queue.add(uuid)) {
            player.sendMessage(plugin.queueMessage("already",
                    "<yellow>もう並んでいる。</yellow> <white><position></white> 番目 <gray>/ <white><size></white> 人待機中",
                    queue.position(uuid), queue.size()));
            return;
        }

        player.sendMessage(plugin.queueMessage("joined",
                "<green>待機列に並んだ。</green> <yellow><position></yellow> 番目 <gray>/ <white><size></white> 人待機中",
                queue.position(uuid), queue.size()));

        // 人数が取れていないと QueueTicker は誰も送らない。黙って待たせない
        if (plugin.getOccupied() < 0 && !plugin.isUnlimited()) {
            player.sendMessage(plugin.queueMessage("unknown-count",
                    "<gray>本鯖の人数をまだ取得できていない。少し待つと順番が動きます", 0, queue.size()));
        }
    }

    private void handleLeave(Player player, WaitingQueue queue, UUID uuid) {
        if (!queue.remove(uuid)) {
            player.sendMessage(plugin.queueMessage("not-in-queue",
                    "<gray>待機列に並んでいない。<white>/queuein</white> で並べる", 0, queue.size()));
            return;
        }
        player.sendMessage(plugin.queueMessage("left",
                "<yellow>待機列から抜けた。</yellow><gray>並び直すなら /queuein", 0, queue.size()));
    }

    private void handleStatus(Player player, WaitingQueue queue, UUID uuid) {
        int position = queue.position(uuid);
        if (position < 0) {
            player.sendMessage(plugin.queueMessage("not-in-queue",
                    "<gray>待機列に並んでいない。<white>/queuein</white> で並べる", 0, queue.size()));
            return;
        }
        player.sendMessage(plugin.queueMessage("status",
                "<aqua>待機列 <white><size></white> 人<gray> / 自分は <white><position></white> 番目",
                position, queue.size()));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return Collections.emptyList();
    }
}
