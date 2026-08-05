package com.syatiku.queuegate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * QueueGate — 人数制限と待機列。
 *
 * 2つの独立した機能を持つ。片方だけ使う想定なので設定も分けてある。
 *
 * 1. ログイン人数ゲート（enabled: true）
 *    PlayerLoginEvent を見て、上限を超えていたらキックする。1.0.0 からの機能。
 *
 * 2. 待機列（queue.enabled: true）★2.0.0 で追加
 *    queue サーバーに置く。/queuein で並び、hub / main / sigen の合計人数に空きが出たら
 *    並んだ順に target（既定 hub）へ送る。
 *    人数は BungeeCord チャンネルの PlayerCount で Velocity から取り、
 *    転送は Connect で行う（ProxyBridge）。Velocity 側のプラグインは要らない。
 *
 * 本番の構成では queue にだけ置き、待機列だけを有効にする。hub / main / sigen には置かない
 * （3台に置くと台数分の上限が独立にかかる。1.0.0 で実際にそうなっていた）。
 */
public final class QueueGatePlugin extends JavaPlugin {

    /** ログイン処理中の枠取り置きの寿命。ログインが途中で切れた枠を永久に握らないため。 */
    private static final long PENDING_EXPIRE_MS = 120_000L;

    public static final String BYPASS_PERMISSION = "queuegate.bypass";
    public static final String QUEUE_PERMISSION = "queuegate.queue";
    public static final String VANILLA_FULL_KEY = "multiplayer.disconnect.server_full";

    private static final Pattern MCID_PATTERN = Pattern.compile("^[A-Za-z0-9_.]{1,32}$");
    private static final MiniMessage MM = MiniMessage.miniMessage();

    private static final List<String> DEFAULT_COUNTED_SERVERS = List.of("hub", "main", "sigen");

    /** ログイン処理中で、まだ PlayerJoinEvent まで来ていない人。UUID → 開始時刻。 */
    private final Map<UUID, Long> pending = new ConcurrentHashMap<>();
    /** 待機列から送り出したが、まだ人数に反映されていない人。UUID → 送り出した時刻。 */
    private final Map<UUID, Long> reservations = new ConcurrentHashMap<>();

    private final Set<String> bypassNames = ConcurrentHashMap.newKeySet();
    private final Set<UUID> bypassUuids = ConcurrentHashMap.newKeySet();

    private volatile GateListener gateListener;
    private volatile QueueListener queueListener;
    private volatile BukkitTask queueTask;
    private volatile long scheduledTickInterval = -1L;

    private volatile WaitingQueue waitingQueue;
    private volatile ProxyBridge proxyBridge;

    private volatile boolean gateEnabled;
    private volatile int maxPlayers;
    private volatile boolean countBypassInLimit;
    private volatile boolean bypassOp;
    private volatile boolean bypassPermission;
    private volatile boolean overrideServerListMax;
    private volatile boolean overrideVanillaFull;
    private volatile String prefixFormat;
    private volatile String fullMessageFormat;

    private volatile boolean queueEnabled;
    private volatile String targetServer;
    private volatile List<String> countedServers;
    private volatile long pollIntervalTicks;
    private volatile long tickIntervalTicks;
    private volatile int sendPerTick;
    private volatile long reservationExpireMs;
    private volatile long reservationSettleMs;
    private volatile boolean autoJoinOnConnect;
    private volatile boolean bypassIgnoresLimit;
    private volatile String displayMode;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        waitingQueue = new WaitingQueue(this);
        proxyBridge = new ProxyBridge(this);
        proxyBridge.register();

        loadSettings();

        if (!gateEnabled) {
            getLogger().warning("enabled: false のため人数制限は動作しない（/qg on で有効化）");
        }

        PluginCommand adminCommand = getCommand("queuegate");
        if (adminCommand != null) {
            QueueGateCommand executor = new QueueGateCommand(this);
            adminCommand.setExecutor(executor);
            adminCommand.setTabCompleter(executor);
        } else {
            getLogger().warning("コマンド queuegate が plugin.yml に登録されていない");
        }

        QueueCommand queueCommand = new QueueCommand(this);
        // queue / q は queuein のエイリアスなので個別に登録しない（getCommand は null を返す）
        for (String name : List.of("queuein", "queueout")) {
            PluginCommand command = getCommand(name);
            if (command == null) {
                getLogger().warning("コマンド " + name + " が plugin.yml に登録されていない");
                continue;
            }
            command.setExecutor(queueCommand);
            command.setTabCompleter(queueCommand);
        }

        getLogger().info("有効化: 上限=" + describeMax()
                + " / バイパス(OP=" + bypassOp + ", 権限=" + bypassPermission
                + ", リスト=" + (bypassNames.size() + bypassUuids.size()) + "件)"
                + " / 待機列=" + (queueEnabled ? "有効(送り先 " + targetServer + ")" : "無効"));
    }

    @Override
    public void onDisable() {
        stopQueueTask();
        unregisterQueueListener();
        if (proxyBridge != null) {
            proxyBridge.unregister();
        }
        pending.clear();
        reservations.clear();
    }

    // ------------------------------------------------------------------ 設定

    public void loadSettings() {
        reloadConfig();

        gateEnabled = getConfig().getBoolean("enabled", true);

        if (getConfig().isSet("max-players") && !getConfig().isInt("max-players")) {
            getLogger().warning("max-players が数値ではない（" + getConfig().get("max-players")
                    + "）。既定値 20 を使う");
        }
        maxPlayers = getConfig().getInt("max-players", 20);
        countBypassInLimit = getConfig().getBoolean("count-bypass-in-limit", true);
        bypassOp = getConfig().getBoolean("bypass.op", true);
        bypassPermission = getConfig().getBoolean("bypass.permission", true);
        overrideServerListMax = getConfig().getBoolean("server-list.override-max", true);
        overrideVanillaFull = getConfig().getBoolean("override-vanilla-full", true);
        prefixFormat = getConfig().getString("messages.prefix", "");
        fullMessageFormat = getConfig().getString("messages.full", "<red>サーバーが満員です。</red>");

        queueEnabled = getConfig().getBoolean("queue.enabled", false);
        targetServer = getConfig().getString("queue.target", "hub");
        List<String> counted = getConfig().getStringList("queue.counted-servers");
        if (counted.isEmpty()) {
            if (getConfig().isSet("queue.counted-servers")) {
                getLogger().warning("queue.counted-servers が空かリストになっていない。既定値 "
                        + DEFAULT_COUNTED_SERVERS + " を使う");
            }
            counted = DEFAULT_COUNTED_SERVERS;
        }
        countedServers = List.copyOf(counted);
        pollIntervalTicks = Math.max(20L, getConfig().getLong("queue.poll-interval-ticks", 40L));
        tickIntervalTicks = Math.max(5L, getConfig().getLong("queue.tick-interval-ticks", 20L));
        sendPerTick = Math.max(1, getConfig().getInt("queue.send-per-tick", 1));
        reservationExpireMs = Math.max(3_000L, getConfig().getLong("queue.reservation-expire-ms", 15_000L));
        reservationSettleMs = Math.max(500L, getConfig().getLong("queue.reservation-settle-ms", 5_000L));
        autoJoinOnConnect = getConfig().getBoolean("queue.auto-join-on-connect", false);
        bypassIgnoresLimit = getConfig().getBoolean("queue.bypass-ignores-limit", true);
        if (getConfig().isSet("queue.bypass-auto-send")) {
            getLogger().warning("queue.bypass-auto-send は 2.0.1 で廃止した（参加しただけで送られてしまうため）。"
                    + "queue.bypass-ignores-limit に置き換わっている。この項目は無視する");
        }
        displayMode = getConfig().getString("queue.display", "actionbar").toLowerCase(Locale.ROOT);

        if (queueEnabled && !containsIgnoreCase(countedServers, targetServer)) {
            getLogger().warning("queue.target (" + targetServer + ") が queue.counted-servers "
                    + countedServers + " に含まれていない。"
                    + "送り先が人数に数えられないと、上限を超えて送り続けることになる");
        }

        if (getConfig().isSet("bypass.players") && !getConfig().isList("bypass.players")) {
            getLogger().warning("bypass.players がリストになっていない（" + getConfig().get("bypass.players")
                    + "）。「- 名前」の形で書くこと。このままだと jar 同梱の既定値が使われる");
        }
        bypassNames.clear();
        bypassUuids.clear();
        for (String entry : getConfig().getStringList("bypass.players")) {
            addBypassEntryToCache(entry);
        }

        warnIfVanillaLimitIsLower();
        applyGateState();
        applyQueueState();
    }

    private static boolean containsIgnoreCase(List<String> values, String target) {
        for (String value : values) {
            if (value != null && value.equalsIgnoreCase(target)) {
                return true;
            }
        }
        return false;
    }

    private void warnIfVanillaLimitIsLower() {
        if (isUnlimited()) {
            return;
        }
        int vanilla = Bukkit.getMaxPlayers();
        if (queueEnabled) {
            // 待機列側では、この上限は「送り先（hub / main / sigen の合計）」に対する値であって
            // このサーバー自身の収容人数ではない。比べる意味が無いので黙る
            return;
        }
        if (vanilla < maxPlayers) {
            getLogger().warning("server.properties の max-players (" + vanilla
                    + ") が QueueGate の上限 (" + maxPlayers + ") より小さい。"
                    + "バニラ側が先に満員判定を出すので、max-players は QueueGate 上限 + バイパス人数以上にすること");
        }
    }

    // ------------------------------------------------------------------ ゲートの有効・無効

    public void setGateEnabled(boolean enabled) {
        reloadConfig();
        getConfig().set("enabled", enabled);
        saveConfig();
        loadSettings();
    }

    public boolean isGateEnabled() {
        return gateEnabled;
    }

    private void applyGateState() {
        if (gateEnabled) {
            registerGateListener();
        } else {
            unregisterGateListener();
        }
    }

    private void registerGateListener() {
        if (gateListener != null) {
            return;
        }
        GateListener listener = new GateListener(this);
        getServer().getPluginManager().registerEvents(listener, this);
        gateListener = listener;
    }

    private void unregisterGateListener() {
        GateListener listener = gateListener;
        if (listener == null) {
            return;
        }
        HandlerList.unregisterAll(listener);
        gateListener = null;
        pending.clear();
    }

    // ------------------------------------------------------------------ 待機列の有効・無効

    public void setQueueEnabled(boolean enabled) {
        reloadConfig();
        getConfig().set("queue.enabled", enabled);
        saveConfig();
        loadSettings();
    }

    public boolean isQueueEnabled() {
        return queueEnabled;
    }

    private void applyQueueState() {
        if (queueEnabled) {
            registerQueueListener();
            startQueueTask();
        } else {
            stopQueueTask();
            unregisterQueueListener();
            waitingQueue.clear();
            reservations.clear();
        }
    }

    private void registerQueueListener() {
        if (queueListener != null) {
            return;
        }
        QueueListener listener = new QueueListener(this);
        getServer().getPluginManager().registerEvents(listener, this);
        queueListener = listener;
    }

    private void unregisterQueueListener() {
        QueueListener listener = queueListener;
        if (listener == null) {
            return;
        }
        HandlerList.unregisterAll(listener);
        queueListener = null;
    }

    private void startQueueTask() {
        // 間隔が変わっていなければ組み直さない。/qg bypass add などでも loadSettings が走るため
        if (queueTask != null && !queueTask.isCancelled() && scheduledTickInterval == tickIntervalTicks) {
            return;
        }
        stopQueueTask();
        queueTask = Bukkit.getScheduler().runTaskTimer(this, new QueueTicker(this),
                tickIntervalTicks, tickIntervalTicks);
        scheduledTickInterval = tickIntervalTicks;
    }

    private void stopQueueTask() {
        BukkitTask task = queueTask;
        if (task != null) {
            task.cancel();
        }
        queueTask = null;
        scheduledTickInterval = -1L;
    }

    // ------------------------------------------------------------------ 待機列の中身

    public WaitingQueue getWaitingQueue() {
        return waitingQueue;
    }

    public ProxyBridge getProxyBridge() {
        return proxyBridge;
    }

    public String getTargetServer() {
        return targetServer;
    }

    public List<String> getCountedServers() {
        return countedServers;
    }

    public long getPollIntervalTicks() {
        return pollIntervalTicks;
    }

    public long getTickIntervalTicks() {
        return tickIntervalTicks;
    }

    public int getSendPerTick() {
        return sendPerTick;
    }

    public boolean isAutoJoinOnConnect() {
        return autoJoinOnConnect;
    }

    /** バイパス対象が /queuein したとき、上限を無視してその場で送るか。 */
    public boolean isBypassIgnoresLimit() {
        return bypassIgnoresLimit;
    }

    public String getDisplayMode() {
        return displayMode;
    }

    public int getReservationCount() {
        return reservations.size();
    }

    /**
     * 送り先側（counted-servers の合計）の使用人数 + 送り出し済みで未反映の予約。
     * 人数がまだ1つでも取れていなければ -1 を返す。**推測で 0 を返さない。**
     * 分からないまま送ると上限を無視して全員流し込むことになるため。
     */
    public int getOccupied() {
        ProxyBridge bridge = proxyBridge;
        if (bridge == null) {
            return -1;
        }
        int total = 0;
        for (String server : countedServers) {
            OptionalInt count = bridge.lastCount(server);
            if (count.isEmpty()) {
                return -1;
            }
            total += count.getAsInt();
        }
        return total + reservations.size();
    }

    /** 送れる残り枠。無制限なら Integer.MAX_VALUE、人数が不明なら 0（＝送らない）。 */
    public int getFreeSlots() {
        if (isUnlimited()) {
            return Integer.MAX_VALUE;
        }
        int occupied = getOccupied();
        if (occupied < 0) {
            return 0;
        }
        return Math.max(0, maxPlayers - occupied);
    }

    /** 予約に積んでから転送する。送信できなければ予約を戻して false。 */
    public boolean sendToTarget(Player player) {
        UUID uuid = player.getUniqueId();
        reservations.put(uuid, System.currentTimeMillis());
        if (!proxyBridge.connect(player, targetServer)) {
            reservations.remove(uuid);
            return false;
        }
        return true;
    }

    /**
     * 予約の後始末。QueueTicker から毎周期呼ぶ。
     *
     * 予約を落とす条件は2つ。
     *   1. **このサーバーから居なくなった**うえで、予約より後の人数サンプルが全サーバーぶん揃った
     *      （＝転送が成立し、人数にも反映された）
     *   2. reservation-expire-ms を過ぎた（人数が止まっている場合の保険）
     *
     * **「人数サンプルが更新された」だけで成否を判定してはいけない。**
     * 本番の実測で、参加から送り先に接続完了するまで約4秒かかっていた。
     * その間に人数の問い合わせ（2秒間隔）は何度も往復するので、
     * サンプルの更新だけを見ると転送中の人を「失敗」と誤判定して列に戻してしまう。
     * 実際に 2026-08-04 の初回投入でこれが起きた。
     *
     * 失敗と断定するのは **reservation-expire-ms を過ぎてもまだ居るとき** だけにする。
     */
    public void expireReservations() {
        if (reservations.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long oldestSample = oldestCountSample();

        for (Map.Entry<UUID, Long> entry : reservations.entrySet()) {
            UUID uuid = entry.getKey();
            long reservedAt = entry.getValue();

            Player player = Bukkit.getPlayer(uuid);
            boolean gone = player == null || !player.isOnline();
            boolean counted = oldestSample > 0 && oldestSample > reservedAt + reservationSettleMs;
            boolean stale = now - reservedAt > reservationExpireMs;

            // 成功: 居なくなり、かつ送り先の人数にも乗ったはず
            if (gone && counted) {
                reservations.remove(uuid, reservedAt);
                continue;
            }
            if (!stale) {
                continue;
            }
            if (!reservations.remove(uuid, reservedAt)) {
                continue;
            }
            if (gone || !queueEnabled) {
                // 期限切れだが既に居ない。転送は成立している（人数の反映が遅れているだけ）
                continue;
            }
            // 期限を過ぎてもまだ居る = 本当に転送されなかった
            if (waitingQueue.addFirst(uuid)) {
                player.sendMessage(message(rawQueueMessage("send-failed",
                        "<red>転送できなかった。<gray>列の先頭に戻した")));
                getLogger().warning(player.getName() + " を " + targetServer
                        + " へ送れなかった。送り先の server.properties の max-players と"
                        + " whitelist を確認すること");
            }
        }
    }

    /** counted-servers のうち、いちばん古い人数サンプルの時刻。1つでも未取得なら 0。 */
    private long oldestCountSample() {
        ProxyBridge bridge = proxyBridge;
        if (bridge == null) {
            return 0L;
        }
        long oldest = Long.MAX_VALUE;
        for (String server : countedServers) {
            long at = bridge.lastUpdatedAt(server);
            if (at == 0L) {
                return 0L;
            }
            oldest = Math.min(oldest, at);
        }
        return oldest == Long.MAX_VALUE ? 0L : oldest;
    }

    // ------------------------------------------------------------------ 上限とバイパス

    public int getMaxPlayersSetting() {
        return maxPlayers;
    }

    public boolean isCountBypassInLimit() {
        return countBypassInLimit;
    }

    public boolean isBypassOpEnabled() {
        return bypassOp;
    }

    public boolean isBypassPermissionEnabled() {
        return bypassPermission;
    }

    public boolean isOverrideServerListMax() {
        return overrideServerListMax;
    }

    public boolean isOverrideVanillaFull() {
        return overrideVanillaFull;
    }

    public boolean isUnlimited() {
        return maxPlayers < 0;
    }

    public String describeMax() {
        return isUnlimited() ? "無制限" : String.valueOf(maxPlayers);
    }

    public void setMaxPlayers(int value) {
        reloadConfig();
        getConfig().set("max-players", value);
        saveConfig();
        loadSettings();
    }

    public List<String> getBypassEntries() {
        return new ArrayList<>(getConfig().getStringList("bypass.players"));
    }

    public static boolean isValidBypassEntry(String entry) {
        String trimmed = entry.trim();
        return parseUuid(trimmed) != null || MCID_PATTERN.matcher(trimmed).matches();
    }

    public boolean addBypassEntry(String entry) {
        String trimmed = entry.trim();
        if (!isValidBypassEntry(trimmed)) {
            return false;
        }
        reloadConfig();
        if (findBypassEntry(trimmed) != null) {
            return false;
        }
        List<String> entries = getBypassEntries();
        entries.add(trimmed);
        getConfig().set("bypass.players", entries);
        saveConfig();
        loadSettings();
        return true;
    }

    public boolean removeBypassEntry(String entry) {
        reloadConfig();
        String found = findBypassEntry(entry.trim());
        if (found == null) {
            return false;
        }
        List<String> entries = getBypassEntries();
        entries.removeIf(value -> value != null && value.trim().equalsIgnoreCase(found));
        getConfig().set("bypass.players", entries);
        saveConfig();
        loadSettings();
        return true;
    }

    private String findBypassEntry(String entry) {
        for (String value : getBypassEntries()) {
            if (value != null && value.trim().equalsIgnoreCase(entry)) {
                return value.trim();
            }
        }
        return null;
    }

    private void addBypassEntryToCache(String entry) {
        if (entry == null) {
            return;
        }
        String trimmed = entry.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        UUID uuid = parseUuid(trimmed);
        if (uuid != null) {
            bypassUuids.add(uuid);
        } else {
            bypassNames.add(trimmed.toLowerCase(Locale.ROOT));
        }
    }

    private static UUID parseUuid(String value) {
        if (value.length() != 36) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public boolean isBypassing(Player player) {
        if (bypassOp && player.isOp()) {
            return true;
        }
        if (bypassUuids.contains(player.getUniqueId())) {
            return true;
        }
        if (bypassNames.contains(player.getName().toLowerCase(Locale.ROOT))) {
            return true;
        }
        return bypassPermission && player.hasPermission(BYPASS_PERMISSION);
    }

    public Set<String> onlineBypassNames() {
        Set<String> names = new LinkedHashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (isBypassing(player)) {
                names.add(player.getName());
            }
        }
        return names;
    }

    // ------------------------------------------------------------------ ログインゲートの枠計算

    /** このサーバーで使われている枠。uuid を渡すとその人は数えない（本人のログイン判定用）。 */
    public int countUsedSlots(UUID uuid) {
        int used = 0;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getUniqueId().equals(uuid)) {
                continue;
            }
            if (!countBypassInLimit && isBypassing(player)) {
                continue;
            }
            used++;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, Long> entry : pending.entrySet()) {
            UUID candidate = entry.getKey();
            if (now - entry.getValue() > PENDING_EXPIRE_MS) {
                pending.remove(candidate, entry.getValue());
                continue;
            }
            if (candidate.equals(uuid) || Bukkit.getPlayer(candidate) != null) {
                continue;
            }
            used++;
        }
        return used;
    }

    public void markPending(UUID uuid) {
        pending.put(uuid, System.currentTimeMillis());
    }

    public void clearPending(UUID uuid) {
        pending.remove(uuid);
    }

    // ------------------------------------------------------------------ メッセージ

    public Component buildFullMessage(int online) {
        String text = fullMessageFormat
                .replace("<online>", String.valueOf(online))
                .replace("<max>", describeMax());
        return render(text);
    }

    /** messages.queue.<key> を取る。無ければ fallback。 */
    public String rawQueueMessage(String key, String fallback) {
        return getConfig().getString("messages.queue." + key, fallback);
    }

    /**
     * 待機列のメッセージを組み立てる。&lt;position&gt; &lt;size&gt; &lt;online&gt; &lt;max&gt;
     * &lt;target&gt; を実際の値に置き換える。position が 0 以下なら「-」。
     */
    public Component queueMessage(String key, String fallback, int position, int size) {
        int occupied = getOccupied();
        String text = rawQueueMessage(key, fallback)
                .replace("<position>", position > 0 ? String.valueOf(position) : "-")
                .replace("<size>", String.valueOf(size))
                .replace("<online>", occupied < 0 ? "?" : String.valueOf(occupied))
                .replace("<max>", describeMax())
                .replace("<target>", targetServer);
        return message(text);
    }

    public Component message(String miniMessage) {
        return render(prefixFormat + miniMessage);
    }

    /** 接頭辞を付けずに描画する。アクションバー用。 */
    public Component plain(String miniMessage) {
        return render(miniMessage);
    }

    private Component render(String text) {
        try {
            return MM.deserialize(text);
        } catch (RuntimeException e) {
            getLogger().warning("MiniMessage の解釈に失敗: " + e.getMessage());
            return Component.text(text);
        }
    }
}
