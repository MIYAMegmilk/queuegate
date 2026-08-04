package com.syatiku.queuegate;

import java.util.UUID;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerListPingEvent;

/**
 * ログイン人数ゲート。1.0.0 からの機能で、挙動は変えていない。
 *
 * このサーバー自身への参加を max-players で制限し、超えていればキックする。
 * 待機列（QueueListener / QueueTicker）とは独立していて、queue サーバーでは使わない。
 *
 * 判定は synchronized で直列化する。ログインは複数スレッドから同時に来るため、
 * 数えている間に別のログインが通ると上限を超える。
 */
public final class GateListener implements Listener {

    private final QueueGatePlugin plugin;
    private final Object lock = new Object();

    public GateListener(QueueGatePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onLogin(PlayerLoginEvent event) {
        if (!plugin.isGateEnabled()) {
            return;
        }
        PlayerLoginEvent.Result result = event.getResult();
        // 他プラグインが既に BAN や whitelist で弾いているものは覆さない。
        // 覆してよいのはバニラの満員（KICK_FULL）だけ
        if (result != PlayerLoginEvent.Result.ALLOWED && result != PlayerLoginEvent.Result.KICK_FULL) {
            return;
        }

        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        synchronized (lock) {
            boolean bypassing = plugin.isBypassing(player);

            if (plugin.isUnlimited()) {
                if (bypassing) {
                    allowIfVanillaFull(event);
                }
                return;
            }

            if (bypassing) {
                allowIfVanillaFull(event);
                if (plugin.isCountBypassInLimit()) {
                    plugin.markPending(uuid);
                }
                return;
            }

            int used = plugin.countUsedSlots(uuid);
            if (used >= plugin.getMaxPlayersSetting()) {
                plugin.clearPending(uuid);
                event.disallow(PlayerLoginEvent.Result.KICK_FULL, plugin.buildFullMessage(used));
                return;
            }

            allowIfVanillaFull(event);
            plugin.markPending(uuid);
        }
    }

    /**
     * バニラが満員で弾いていたら、QueueGate 側に空きがある前提で許可し直す。
     *
     * **バニラ自身の満員メッセージだったときだけ覆す。** 他プラグインが
     * KICK_FULL を使ってメンテナンス表示などを出していることがあり、
     * それを黙って通すと意図しない参加を許すことになる。
     */
    private void allowIfVanillaFull(PlayerLoginEvent event) {
        if (event.getResult() != PlayerLoginEvent.Result.KICK_FULL) {
            return;
        }
        if (!plugin.isOverrideVanillaFull()) {
            return;
        }
        Component kickMessage = event.kickMessage();
        if (!(kickMessage instanceof TranslatableComponent translatable)
                || !QueueGatePlugin.VANILLA_FULL_KEY.equals(translatable.key())) {
            plugin.getLogger().warning("KICK_FULL だがバニラの満員メッセージではないため許可しない: "
                    + event.getPlayer().getName());
            return;
        }
        event.allow();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        plugin.clearPending(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        plugin.clearPending(event.getPlayer().getUniqueId());
    }

    /** ログインの途中で切れた場合、PlayerJoinEvent も PlayerQuitEvent も来ない。ここで枠を返す。 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onConnectionClose(PlayerConnectionCloseEvent event) {
        plugin.clearPending(event.getPlayerUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPing(ServerListPingEvent event) {
        if (!plugin.isGateEnabled() || !plugin.isOverrideServerListMax() || plugin.isUnlimited()) {
            return;
        }
        event.setMaxPlayers(plugin.getMaxPlayersSetting());
    }
}
