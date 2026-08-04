package com.syatiku.queuegate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;

import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

/**
 * /queuegate（/qg）— 管理コマンド。
 *
 * 1.0.0 からある status / on / off / reload / max / bypass に、
 * 2.0.0 で queue（待機列の on/off とクリア）を足した。
 *
 * `on` / `off` はログイン人数ゲートの切り替えで、待機列は止まらない。
 * 待機列を止めるのは `queue off`。**2つは別物なので混ぜない。**
 */
public final class QueueGateCommand implements CommandExecutor, TabCompleter {

    private static final List<String> SUB_COMMANDS =
            List.of("status", "on", "off", "queue", "reload", "max", "bypass");
    private static final List<String> BYPASS_ACTIONS = List.of("list", "add", "remove");
    private static final List<String> QUEUE_ACTIONS = List.of("on", "off", "clear", "list");

    private final QueueGatePlugin plugin;

    public QueueGateCommand(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            sendUsage(sender, label);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "status" -> sendStatus(sender);
            case "off" -> {
                plugin.setGateEnabled(false);
                sender.sendMessage(plugin.message("<yellow>人数制限を停止した。<gray>以降のログインは一切制限しない（サーバー再起動後も停止したまま）。<white>/qg on <gray>で戻す"));
            }
            case "on" -> {
                plugin.setGateEnabled(true);
                sender.sendMessage(plugin.message("<green>人数制限を再開した。</green>"));
                sendStatus(sender);
            }
            case "queue" -> handleQueue(sender, args);
            case "reload" -> {
                plugin.loadSettings();
                sender.sendMessage(plugin.message("<green>config.yml を読み直した。</green>"));
                sendStatus(sender);
            }
            case "max" -> handleMax(sender, args);
            case "bypass" -> handleBypass(sender, args);
            default -> sendUsage(sender, label);
        }
        return true;
    }

    private void sendUsage(CommandSender sender, String label) {
        String name = sanitize(label);
        sender.sendMessage(plugin.message("<yellow>/" + name + " status <gray>— 現在の状態"));
        sender.sendMessage(plugin.message("<yellow>/" + name + " off <gray>— ログイン人数制限を停止（不調時の緊急停止）"));
        sender.sendMessage(plugin.message("<yellow>/" + name + " on <gray>— ログイン人数制限を再開"));
        sender.sendMessage(plugin.message("<yellow>/" + name + " queue on|off|clear|list <gray>— 待機列の操作"));
        sender.sendMessage(plugin.message("<yellow>/" + name + " reload <gray>— 設定を読み直す"));
        sender.sendMessage(plugin.message("<yellow>/" + name + " max <数値> <gray>— 上限を変更（-1で無制限）"));
        sender.sendMessage(plugin.message("<yellow>/" + name + " bypass list|add|remove <名前> <gray>— バイパス設定"));
    }

    private void sendStatus(CommandSender sender) {
        if (!plugin.isGateEnabled()) {
            sender.sendMessage(plugin.message("<yellow>■ ログイン人数制限は停止中<gray>（/qg on で再開）"));
        }
        int used = plugin.countUsedSlots(null);
        sender.sendMessage(plugin.message("<aqua>使用枠 <white>" + used + "<gray>/<white>" + plugin.describeMax()
                + " <gray>(オンライン " + Bukkit.getOnlinePlayers().size()
                + " / バニラ上限 " + Bukkit.getMaxPlayers() + ")"));
        sender.sendMessage(plugin.message("<gray>バイパス勢を枠に数える: <white>" + plugin.isCountBypassInLimit()));
        sender.sendMessage(plugin.message("<gray>バイパス条件: OP=<white>" + plugin.isBypassOpEnabled()
                + "<gray> / 権限(" + QueueGatePlugin.BYPASS_PERMISSION + ")=<white>" + plugin.isBypassPermissionEnabled()));

        List<String> entries = plugin.getBypassEntries();
        sender.sendMessage(plugin.message("<gray>バイパスリスト(" + entries.size() + "): <white>"
                + (entries.isEmpty() ? "なし" : sanitize(String.join(", ", entries)))));
        Set<String> online = plugin.onlineBypassNames();
        sender.sendMessage(plugin.message("<gray>オンライン中のバイパス勢: <white>"
                + (online.isEmpty() ? "なし" : sanitize(String.join(", ", online)))));

        sendQueueStatus(sender);
    }

    private void sendQueueStatus(CommandSender sender) {
        if (!plugin.isQueueEnabled()) {
            sender.sendMessage(plugin.message("<gray>待機列: <white>無効<gray>（/qg queue on で有効化）"));
            return;
        }
        int occupied = plugin.getOccupied();
        sender.sendMessage(plugin.message("<aqua>待機列 <white>" + plugin.getWaitingQueue().size()
                + "<gray> 人 / 送り先 <white>" + sanitize(plugin.getTargetServer())
                + "<gray> / 本鯖側 <white>" + (occupied < 0 ? "?" : String.valueOf(occupied))
                + "<gray>/<white>" + plugin.describeMax()
                + " <dark_gray>(送信中 " + plugin.getReservationCount() + ")"));

        StringBuilder counts = new StringBuilder();
        for (String server : plugin.getCountedServers()) {
            OptionalInt count = plugin.getProxyBridge().lastCount(server);
            if (counts.length() > 0) {
                counts.append("<gray>, ");
            }
            counts.append("<white>").append(sanitize(server)).append("<gray>=")
                    .append(count.isPresent() ? "<white>" + count.getAsInt() : "<red>?");
        }
        sender.sendMessage(plugin.message("<gray>内訳: " + counts));

        if (occupied < 0) {
            sender.sendMessage(plugin.message("<red>人数がまだ取得できていない。</red><gray>"
                    + " velocity.toml の bungee-plugin-message-channel と counted-servers の綴りを確認すること"));
        }
    }

    private void handleQueue(CommandSender sender, String[] args) {
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";
        switch (action) {
            case "on" -> {
                plugin.setQueueEnabled(true);
                sender.sendMessage(plugin.message("<green>待機列を有効にした。</green>"));
                sendQueueStatus(sender);
            }
            case "off" -> {
                plugin.setQueueEnabled(false);
                sender.sendMessage(plugin.message("<yellow>待機列を停止し、並んでいた人を全員外した。<gray>/qg queue on で戻す"));
            }
            case "clear" -> {
                int size = plugin.getWaitingQueue().size();
                plugin.getWaitingQueue().clear();
                sender.sendMessage(plugin.message("<yellow>待機列を空にした（" + size + "人）。</yellow>"));
            }
            case "list" -> {
                List<String> names = new ArrayList<>();
                int index = 1;
                for (var uuid : plugin.getWaitingQueue().snapshot()) {
                    Player player = Bukkit.getPlayer(uuid);
                    names.add(index++ + "." + sanitize(player == null ? uuid.toString() : player.getName()));
                }
                sender.sendMessage(plugin.message("<aqua>待機列(" + names.size() + "): <white>"
                        + (names.isEmpty() ? "なし" : String.join(" ", names))));
            }
            default -> sender.sendMessage(plugin.message("<red>不明なサブコマンド: <white>" + sanitize(action)));
        }
    }

    private void handleMax(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(plugin.message("<red>数値を指定してください。</red>"));
            return;
        }
        int value;
        try {
            value = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            sender.sendMessage(plugin.message("<red>数値ではありません: <white>" + sanitize(args[1])));
            return;
        }
        plugin.setMaxPlayers(value);
        if (plugin.isQueueEnabled()) {
            sender.sendMessage(plugin.message("<green>上限を <white>" + plugin.describeMax()
                    + "<green> に変更した。<gray>（" + sanitize(String.join(" + ", plugin.getCountedServers()))
                    + " の合計。既に入っている人はキックしない）"));
        } else {
            sender.sendMessage(plugin.message("<green>上限を <white>" + plugin.describeMax()
                    + "<green> に変更した。<gray>（オンラインのプレイヤーはキックしない）"));
        }
    }

    private void handleBypass(CommandSender sender, String[] args) {
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "list";

        if ("list".equals(action)) {
            List<String> entries = plugin.getBypassEntries();
            sender.sendMessage(plugin.message("<aqua>バイパスリスト(" + entries.size() + "): <white>"
                    + (entries.isEmpty() ? "なし" : sanitize(String.join(", ", entries)))));
            return;
        }
        if (args.length < 3) {
            sender.sendMessage(plugin.message("<red>名前（またはUUID）を指定してください。</red>"));
            return;
        }
        String entry = args[2];

        if ("add".equals(action)) {
            if (!QueueGatePlugin.isValidBypassEntry(entry)) {
                sender.sendMessage(plugin.message("<red>MCID または UUID として不正: <white>" + sanitize(entry)));
                return;
            }
            if (plugin.addBypassEntry(entry)) {
                sender.sendMessage(plugin.message("<green>追加した: <white>" + sanitize(entry)));
            } else {
                sender.sendMessage(plugin.message("<yellow>既に登録されている: <white>" + sanitize(entry)));
            }
            return;
        }
        if ("remove".equals(action)) {
            if (plugin.removeBypassEntry(entry)) {
                sender.sendMessage(plugin.message("<green>削除した: <white>" + sanitize(entry)));
            } else {
                sender.sendMessage(plugin.message("<yellow>登録されていない: <white>" + sanitize(entry)));
            }
            return;
        }
        sender.sendMessage(plugin.message("<red>不明なサブコマンド: <white>" + sanitize(action)));
    }

    /** MiniMessage のタグとして解釈されないように、プレイヤー入力から山括弧を落とす。 */
    private static String sanitize(String value) {
        return value.replace("<", "").replace(">", "");
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return filter(SUB_COMMANDS, args[0]);
        }
        if (args.length == 2 && "bypass".equalsIgnoreCase(args[0])) {
            return filter(BYPASS_ACTIONS, args[1]);
        }
        if (args.length == 2 && "queue".equalsIgnoreCase(args[0])) {
            return filter(QUEUE_ACTIONS, args[1]);
        }
        if (args.length == 3 && "bypass".equalsIgnoreCase(args[0])) {
            if ("add".equalsIgnoreCase(args[1])) {
                List<String> names = new ArrayList<>();
                for (Player player : Bukkit.getOnlinePlayers()) {
                    names.add(player.getName());
                }
                return filter(names, args[2]);
            }
            if ("remove".equalsIgnoreCase(args[1])) {
                return filter(plugin.getBypassEntries(), args[2]);
            }
        }
        return Collections.emptyList();
    }

    private static List<String> filter(List<String> candidates, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        List<String> matched = new ArrayList<>();
        for (String candidate : candidates) {
            if (candidate != null && candidate.toLowerCase(Locale.ROOT).startsWith(lower)) {
                matched.add(candidate);
            }
        }
        return matched;
    }
}
