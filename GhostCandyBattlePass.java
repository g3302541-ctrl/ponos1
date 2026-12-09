package net.ghostcandy.battlepass;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerStatisticIncrementEvent;
import org.bukkit.Statistic;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.GameMode;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * GhostCandy Battle Pass: /bp. 30 уровней, верхняя линия BP+ (платная), нижняя бесплатная,
 * опыт даётся за ежедневные и еженедельные задания. Меню рисуется через фон в заголовке (ресурс-пак).
 */
public final class GhostCandyBattlePass extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final String BUILD = "2026-12-09 bp7";
    private static final String BG_MAIN = "";
    private static final String BG_QUESTS = "";
    private static final int MENU_SIZE = 45;
    private static final int QUESTS_SIZE = 54;
    private static final int VISIBLE = 9;

    // main menu slots (6 rows)
    private static final int SLOT_CLOCK = 0, SLOT_BADGE = 1, SLOT_XP = 2, SLOT_CLAIM_ALL = 6, SLOT_PREMIUM = 8;
    private static final int PREMIUM_ROW = 9, NODE_ROW = 18, FREE_ROW = 27;
    private static final int SLOT_LABEL_PREMIUM = 43, SLOT_LABEL_FREE = 44;
    private static final int SLOT_LEFT = 39, SLOT_RIGHT = 41;
    private static final int SLOT_DAILY = 36, SLOT_WEEKLY = 37, SLOT_CLOSE = -100;
    // quest menus: two groups of three quests, a progress bar under each
    private static final int KIND_MAIN = 0, KIND_DAILY = 1, KIND_WEEKLY = 2;
    private static final int[] QUEST_SLOTS = {11, 13, 15, 38, 40, 42};

    private final Map<UUID, PData> players = new HashMap<>();
    private final Map<String, Quest> dailyPool = new LinkedHashMap<>();
    private final Map<String, Quest> weeklyPool = new LinkedHashMap<>();
    private boolean seasonActive;
    private long seasonStart;
    private long seasonEnd;
    private int seasonNumber;
    private boolean dirty;
    private File dataFile;

    // ------------------------------------------------------------------ data classes

    private static final class QuestState {
        long period = -1;
        List<String> ids = new ArrayList<>();
        Map<String, Integer> progress = new HashMap<>();
        Set<String> done = new HashSet<>();
    }

    private static final class PData {
        String name = "";
        long xp;
        boolean premium;
        Set<Integer> freeClaimed = new TreeSet<>();
        Set<Integer> premiumClaimed = new TreeSet<>();
        QuestState daily = new QuestState();
        QuestState weekly = new QuestState();
    }

    private record Quest(String id, String type, int amount, int xp, String name, String desc, Material icon, Set<Material> blocks) {
    }

    private static final class BpHolder implements InventoryHolder {
        private final UUID owner;
        private final int kind;
        private int page;
        private Inventory inventory;

        private BpHolder(UUID owner, int kind, int page) {
            this.owner = owner;
            this.kind = kind;
            this.page = page;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        loadQuests();
        loadData();
        if (!dataFile.exists() && getConfig().getBoolean("season.auto-start-first-run", true)) {
            startSeason(getConfig().getInt("season.days", 30));
        }
        Bukkit.getPluginManager().registerEvents(this, this);
        if (getCommand("bp") != null) {
            getCommand("bp").setExecutor(this);
            getCommand("bp").setTabCompleter(this);
        }
        // playtime quests: +1 minute for every online player
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) addProgress(p, "PLAYTIME", 1);
        }, 1200L, 1200L);
        // live refresh of open menus
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getOpenInventory().getTopInventory().getHolder() instanceof BpHolder holder) refresh(p, holder);
            }
        }, 20L, 20L);
        // autosave
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (dirty) saveData();
        }, 600L, 600L);
        getLogger().info("GhostCandyBattlePass " + BUILD + " включён.");
    }

    @Override
    public void onDisable() {
        saveData();
    }

    // ------------------------------------------------------------------ config / data

    private void loadQuests() {
        dailyPool.clear();
        weeklyPool.clear();
        readPool("quests.daily", dailyPool);
        readPool("quests.weekly", weeklyPool);
    }

    private void readPool(String path, Map<String, Quest> target) {
        ConfigurationSection section = getConfig().getConfigurationSection(path);
        if (section == null) return;
        for (String id : section.getKeys(false)) {
            ConfigurationSection q = section.getConfigurationSection(id);
            if (q == null) continue;
            Material icon = Material.matchMaterial(q.getString("icon", "PAPER"));
            if (icon == null) icon = Material.PAPER;
            Set<Material> blocks = new HashSet<>();
            for (String b : q.getStringList("blocks")) {
                Material bm = Material.matchMaterial(b);
                if (bm != null) blocks.add(bm);
            }
            target.put(id, new Quest(id, q.getString("type", "PLAYTIME").toUpperCase(Locale.ROOT),
                    Math.max(1, q.getInt("amount", 1)), q.getInt("xp", 100),
                    q.getString("name", id), q.getString("desc", ""), icon, blocks));
        }
    }

    private void loadData() {
        players.clear();
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        seasonActive = y.getBoolean("season.active", false);
        seasonStart = y.getLong("season.start", 0L);
        seasonEnd = y.getLong("season.end", 0L);
        seasonNumber = y.getInt("season.number", 0);
        ConfigurationSection ps = y.getConfigurationSection("players");
        if (ps == null) return;
        for (String key : ps.getKeys(false)) {
            UUID id;
            try {
                id = UUID.fromString(key);
            } catch (IllegalArgumentException ex) {
                continue;
            }
            String p = "players." + key;
            PData d = new PData();
            d.name = y.getString(p + ".name", "");
            d.xp = y.getLong(p + ".xp", 0L);
            d.premium = y.getBoolean(p + ".premium", false);
            d.freeClaimed.addAll(y.getIntegerList(p + ".free"));
            d.premiumClaimed.addAll(y.getIntegerList(p + ".prem"));
            readQuestState(y, p + ".daily", d.daily);
            readQuestState(y, p + ".weekly", d.weekly);
            players.put(id, d);
        }
    }

    private void readQuestState(YamlConfiguration y, String path, QuestState s) {
        s.period = y.getLong(path + ".period", -1L);
        s.ids = new ArrayList<>(y.getStringList(path + ".ids"));
        s.done = new HashSet<>(y.getStringList(path + ".done"));
        ConfigurationSection pr = y.getConfigurationSection(path + ".progress");
        if (pr != null) for (String k : pr.getKeys(false)) s.progress.put(k, pr.getInt(k));
    }

    private void writeQuestState(YamlConfiguration y, String path, QuestState s) {
        y.set(path + ".period", s.period);
        y.set(path + ".ids", s.ids);
        y.set(path + ".done", new ArrayList<>(s.done));
        for (Map.Entry<String, Integer> e : s.progress.entrySet()) y.set(path + ".progress." + e.getKey(), e.getValue());
    }

    private void saveData() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("season.active", seasonActive);
        y.set("season.start", seasonStart);
        y.set("season.end", seasonEnd);
        y.set("season.number", seasonNumber);
        for (Map.Entry<UUID, PData> e : players.entrySet()) {
            String p = "players." + e.getKey();
            PData d = e.getValue();
            y.set(p + ".name", d.name);
            y.set(p + ".xp", d.xp);
            y.set(p + ".premium", d.premium);
            y.set(p + ".free", new ArrayList<>(d.freeClaimed));
            y.set(p + ".prem", new ArrayList<>(d.premiumClaimed));
            writeQuestState(y, p + ".daily", d.daily);
            writeQuestState(y, p + ".weekly", d.weekly);
        }
        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            y.save(dataFile);
            dirty = false;
        } catch (IOException ex) {
            getLogger().severe("Не удалось сохранить data.yml: " + ex.getMessage());
        }
    }

    private PData data(UUID id, String name) {
        PData d = players.computeIfAbsent(id, k -> new PData());
        if (name != null && !name.isEmpty()) d.name = name;
        return d;
    }

    private PData data(Player p) {
        return data(p.getUniqueId(), p.getName());
    }

    // ------------------------------------------------------------------ season / levels

    private boolean seasonRunning() {
        return seasonActive && System.currentTimeMillis() < seasonEnd;
    }

    private void startSeason(int days) {
        players.clear();
        seasonNumber++;
        seasonActive = true;
        seasonStart = System.currentTimeMillis();
        seasonEnd = seasonStart + days * 86_400_000L;
        saveData();
    }

    private int maxLevel() {
        return Math.max(1, getConfig().getInt("levels", 30));
    }

    private int xpPerLevel() {
        return Math.max(1, getConfig().getInt("xp-per-level", 1000));
    }

    private int levelOf(PData d) {
        return (int) Math.min(maxLevel(), d.xp / xpPerLevel());
    }

    private boolean isPremium(Player p, PData d) {
        return d.premium || p.hasPermission("bp.premium");
    }

    private void addXp(UUID id, String name, long amount) {
        PData d = data(id, name);
        int before = levelOf(d);
        long cap = (long) maxLevel() * xpPerLevel();
        d.xp = Math.max(0, Math.min(cap, d.xp + amount));
        dirty = true;
        int after = levelOf(d);
        Player online = Bukkit.getPlayer(id);
        if (online != null && after > before) {
            for (int lvl = before + 1; lvl <= after; lvl++) {
                msg(online, "level-up", "%level%", String.valueOf(lvl));
            }
            online.playSound(online.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 0.8f, 1.1f);
        }
    }

    // ------------------------------------------------------------------ quests

    private long dayPeriod() {
        return LocalDate.now(zone()).toEpochDay();
    }

    private long weekPeriod() {
        return (dayPeriod() + 3) / 7;
    }

    private ZoneId zone() {
        try {
            String tz = getConfig().getString("timezone", "");
            return tz.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(tz);
        } catch (Exception ex) {
            return ZoneId.systemDefault();
        }
    }

    private void ensureQuests(UUID id, PData d) {
        long dp = dayPeriod();
        if (d.daily.period != dp || brokenState(d.daily, dailyPool, getConfig().getInt("quests.daily-count", 6))) {
            d.daily = roll(dailyPool, getConfig().getInt("quests.daily-count", 6), id, dp);
            dirty = true;
        }
        long wp = weekPeriod();
        if (d.weekly.period != wp || brokenState(d.weekly, weeklyPool, getConfig().getInt("quests.weekly-count", 6))) {
            d.weekly = roll(weeklyPool, getConfig().getInt("quests.weekly-count", 6), id, wp + 1_000_000L);
            d.weekly.period = wp;
            dirty = true;
        }
    }

    /** True when the stored quests no longer match the config (quest ids changed or count differs). */
    private boolean brokenState(QuestState state, Map<String, Quest> pool, int count) {
        if (pool.isEmpty()) return false;
        if (state.ids.size() != Math.min(Math.min(count, 6), pool.size())) return true;
        for (String id : state.ids) if (!pool.containsKey(id)) return true;
        return false;
    }

    private String fmtValue(Quest q, int value) {
        if (q.type().equals("PLAYTIME")) {
            int h = value / 60;
            int m = value % 60;
            if (h > 0 && m > 0) return h + "ч " + m + "м";
            if (h > 0) return h + "ч";
            return m + "м";
        }
        return String.valueOf(value);
    }

    private QuestState roll(Map<String, Quest> pool, int count, UUID id, long period) {
        QuestState s = new QuestState();
        s.period = period >= 1_000_000L ? period - 1_000_000L : period;
        List<String> ids = new ArrayList<>(pool.keySet());
        Collections.shuffle(ids, new Random(id.getMostSignificantBits() ^ id.getLeastSignificantBits() ^ (period * 31L)));
        for (int i = 0; i < Math.min(Math.min(count, 6), ids.size()); i++) s.ids.add(ids.get(i));
        return s;
    }

    private final Map<UUID, int[]> cmRemainder = new HashMap<>();

    private void addProgress(Player p, String type, int amount) {
        addProgress(p, type, amount, null);
    }

    private void addProgress(Player p, String type, int amount, Material block) {
        if (!seasonRunning() || amount <= 0) return;
        UUID id = p.getUniqueId();
        PData d = data(p);
        ensureQuests(id, d);
        progressOn(p, d, d.daily, dailyPool, type, amount, block);
        progressOn(p, d, d.weekly, weeklyPool, type, amount, block);
    }

    private void addDistance(Player p, String type, int cm) {
        if (!seasonRunning() || cm <= 0) return;
        int[] rem = cmRemainder.computeIfAbsent(p.getUniqueId(), k -> new int[2]);
        int idx = type.equals("WALK") ? 0 : 1;
        rem[idx] += cm;
        int meters = rem[idx] / 100;
        if (meters > 0) {
            rem[idx] -= meters * 100;
            addProgress(p, type, meters, null);
        }
    }

    private void progressOn(Player p, PData d, QuestState state, Map<String, Quest> pool, String type, int amount, Material block) {
        for (String qid : state.ids) {
            Quest q = pool.get(qid);
            if (q == null || !q.type().equals(type) || state.done.contains(qid)) continue;
            if (type.equals("MINE") && (block == null || !q.blocks().contains(block))) continue;
            int now = Math.min(q.amount(), state.progress.getOrDefault(qid, 0) + amount);
            state.progress.put(qid, now);
            dirty = true;
            if (now >= q.amount()) {
                state.done.add(qid);
                msg(p, "quest-done", "%quest%", q.name(), "%xp%", String.valueOf(q.xp()));
                p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 0.7f, 1.0f);
                addXp(p.getUniqueId(), p.getName(), q.xp());
            }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent e) {
        if (e.getPlayer().getGameMode() == GameMode.CREATIVE) return;
        addProgress(e.getPlayer(), "MINE", 1, e.getBlock().getType());
    }

    @EventHandler
    public void onDeath(EntityDeathEvent e) {
        Player killer = e.getEntity().getKiller();
        if (killer == null || killer.equals(e.getEntity())) return;
        if (e.getEntity() instanceof Player) addProgress(killer, "PLAYER_KILLS", 1);
    }

    @EventHandler(ignoreCancelled = true)
    public void onStatistic(PlayerStatisticIncrementEvent e) {
        Statistic st = e.getStatistic();
        int delta = e.getNewValue() - e.getPreviousValue();
        if (delta <= 0) return;
        if (st == Statistic.JUMP) addProgress(e.getPlayer(), "JUMPS", delta);
        else if (st == Statistic.WALK_ONE_CM || st == Statistic.SPRINT_ONE_CM) addDistance(e.getPlayer(), "WALK", delta);
        else if (st == Statistic.AVIATE_ONE_CM) addDistance(e.getPlayer(), "ELYTRA", delta);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (dirty) saveData();
    }

    // ------------------------------------------------------------------ rewards

    private ConfigurationSection rewardSection(boolean premiumTrack, int level) {
        return getConfig().getConfigurationSection("rewards." + (premiumTrack ? "premium." : "free.") + level);
    }

    private boolean isClaimed(PData d, boolean premiumTrack, int level) {
        return (premiumTrack ? d.premiumClaimed : d.freeClaimed).contains(level);
    }

    private boolean canClaim(Player p, PData d, boolean premiumTrack, int level) {
        if (level < 1 || level > levelOf(d)) return false;
        if (isClaimed(d, premiumTrack, level)) return false;
        if (premiumTrack && !isPremium(p, d)) return false;
        if (rewardSection(premiumTrack, level) == null) return false;
        return seasonRunning() || getConfig().getBoolean("claim-after-end", true);
    }

    private boolean claim(Player p, PData d, boolean premiumTrack, int level, boolean quiet) {
        if (!canClaim(p, d, premiumTrack, level)) return false;
        ConfigurationSection r = rewardSection(premiumTrack, level);
        if (r == null) return false;
        for (String spec : r.getStringList("items")) {
            String[] parts = spec.split(":");
            Material m = Material.matchMaterial(parts[0].trim());
            if (m == null) {
                getLogger().warning("Неизвестный предмет в награде: " + spec);
                continue;
            }
            int amount = 1;
            if (parts.length > 1) {
                try {
                    amount = Math.max(1, Integer.parseInt(parts[1].trim()));
                } catch (NumberFormatException ignored) {
                    amount = 1;
                }
            }
            giveItem(p, new ItemStack(m, amount));
        }
        for (String cmd : r.getStringList("commands")) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("%player%", p.getName()));
        }
        (premiumTrack ? d.premiumClaimed : d.freeClaimed).add(level);
        dirty = true;
        if (!quiet) {
            msg(p, "reward-claimed", "%reward%", color(r.getString("name", "награда")), "%level%", String.valueOf(level));
            p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        }
        return true;
    }

    private int claimAll(Player p, PData d) {
        int count = 0;
        int level = levelOf(d);
        for (int l = 1; l <= level; l++) {
            if (claim(p, d, false, l, true)) count++;
            if (claim(p, d, true, l, true)) count++;
        }
        return count;
    }

    private int claimableCount(Player p, PData d) {
        int count = 0;
        int level = levelOf(d);
        for (int l = 1; l <= level; l++) {
            if (canClaim(p, d, false, l)) count++;
            if (canClaim(p, d, true, l)) count++;
        }
        return count;
    }

    private void giveItem(Player p, ItemStack item) {
        Map<Integer, ItemStack> left = p.getInventory().addItem(item);
        if (!left.isEmpty()) {
            left.values().forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
            msg(p, "inventory-full");
        }
    }

    // ------------------------------------------------------------------ menus

    private int pages() {
        return (int) Math.ceil(maxLevel() / (double) VISIBLE);
    }

    private int firstLevel(int page) {
        return Math.max(1, Math.min(1 + VISIBLE * page, maxLevel() - VISIBLE + 1));
    }

    private void openMain(Player p) {
        PData d = data(p);
        ensureQuests(p.getUniqueId(), d);
        int page = Math.min(pages() - 1, levelOf(d) / VISIBLE);
        BpHolder holder = new BpHolder(p.getUniqueId(), KIND_MAIN, page);
        Inventory inv = Bukkit.createInventory(holder, MENU_SIZE, title(BG_MAIN));
        holder.inventory = inv;
        fillMain(p, d, holder);
        p.openInventory(inv);
    }

    private void openQuests(Player p, int kind) {
        PData d = data(p);
        ensureQuests(p.getUniqueId(), d);
        BpHolder holder = new BpHolder(p.getUniqueId(), kind, 0);
        Inventory inv = Bukkit.createInventory(holder, QUESTS_SIZE, title(BG_QUESTS));
        holder.inventory = inv;
        fillQuests(p, d, holder);
        p.openInventory(inv);
    }

    private Component title(String glyph) {
        return LegacyComponentSerializer.legacySection().deserialize("§f" + glyph);
    }

    private void refresh(Player p, BpHolder holder) {
        PData d = data(p);
        ensureQuests(p.getUniqueId(), d);
        if (holder.kind != KIND_MAIN) fillQuests(p, d, holder);
        else fillMain(p, d, holder);
    }

    private void fillMain(Player p, PData d, BpHolder h) {
        Inventory inv = h.inventory;
        inv.clear();
        int level = levelOf(d);
        int per = xpPerLevel();
        boolean premium = isPremium(p, d);
        boolean running = seasonRunning();
        long into = level >= maxLevel() ? per : d.xp % per;

        // header
        List<String> clock = new ArrayList<>();
        if (running) {
            clock.add("&7До конца сезона: &f" + formatDuration(seasonEnd - System.currentTimeMillis()));
        } else {
            clock.add("&cСезон не активен.");
        }
        clock.add("&7Всего уровней: &f" + maxLevel());
        inv.setItem(SLOT_CLOCK, icon(Material.PAPER, "ghostcandy:bp_clock", "&eСезон #" + seasonNumber, clock, 1, false));

        List<String> badge = new ArrayList<>();
        badge.add("&7Опыт: &f" + into + "&7/&f" + per);
        badge.add(bar(level >= maxLevel() ? 1.0 : into / (double) per, 12));
        if (level >= maxLevel()) badge.add("&aМаксимальный уровень!");
        inv.setItem(SLOT_BADGE, icon(Material.PAPER, "ghostcandy:bp_level_badge", "&6Уровень &f" + level, badge, Math.max(1, level), false));

        List<String> xp = new ArrayList<>();
        xp.add("&7Всего опыта: &f" + d.xp);
        xp.add("&7До следующего уровня: &f" + (level >= maxLevel() ? 0 : per - into));
        xp.add("");
        xp.add("&7Опыт даётся за выполнение заданий.");
        inv.setItem(SLOT_XP, icon(Material.PAPER, "ghostcandy:bp_xp", "&aОпыт", xp, 1, false));

        int claimable = claimableCount(p, d);
        List<String> ca = new ArrayList<>();
        ca.add("&7Доступно наград: &f" + claimable);
        ca.add(claimable > 0 ? "&aНажмите, чтобы забрать всё." : "&7Пока нечего забирать.");
        inv.setItem(SLOT_CLAIM_ALL, icon(Material.PAPER, "ghostcandy:bp_claim_all", "&aЗабрать все награды", ca, 1, claimable > 0));

        List<String> pr = new ArrayList<>(color(getConfig().getStringList(premium ? "premium.active-lore" : "premium.info-lore")));
        inv.setItem(SLOT_PREMIUM, icon(Material.PAPER, "ghostcandy:bp_premium_ticket",
                premium ? "&6BP+ активен" : "&6Активировать BP+", pr, 1, premium));

        inv.setItem(SLOT_LABEL_PREMIUM, icon(Material.PAPER, "ghostcandy:bp_label_premium", "&6BP+ награды",
                List.of(premium ? "&aУ вас активирован BP+." : "&7Требуется BP+."), 1, false));
        inv.setItem(SLOT_LABEL_FREE, icon(Material.PAPER, "ghostcandy:bp_label_free", "&bБесплатные награды",
                List.of("&7Доступны всем игрокам."), 1, false));
        inv.setItem(SLOT_LEFT, icon(Material.PAPER, "ghostcandy:bp_arrow_left", "&fНазад",
                List.of("&7Страница " + (h.page + 1) + "/" + pages()), 1, false));
        inv.setItem(SLOT_RIGHT, icon(Material.PAPER, "ghostcandy:bp_arrow_right", "&fВперёд",
                List.of("&7Страница " + (h.page + 1) + "/" + pages()), 1, false));

        // levels
        int first = firstLevel(h.page);
        for (int i = 0; i < VISIBLE; i++) {
            int lvl = first + i;
            if (lvl > maxLevel()) break;
            inv.setItem(PREMIUM_ROW + i, rewardItem(p, d, true, lvl));
            inv.setItem(FREE_ROW + i, rewardItem(p, d, false, lvl));
            inv.setItem(NODE_ROW + i, nodeItem(d, lvl));
        }

        // footer
        QuestState daily = d.daily;
        QuestState weekly = d.weekly;
        inv.setItem(SLOT_DAILY, icon(Material.PAPER, "ghostcandy:bp_quest_daily", "&eЕжедневные задания",
                List.of("&7Выполнено: &f" + daily.done.size() + "&7/&f" + daily.ids.size(), "&aНажмите, чтобы открыть."), 1, false));
        inv.setItem(SLOT_WEEKLY, icon(Material.PAPER, "ghostcandy:bp_quest_weekly", "&dЕженедельные задания",
                List.of("&7Выполнено: &f" + weekly.done.size() + "&7/&f" + weekly.ids.size(), "&aНажмите, чтобы открыть."), 1, false));
    }

    private ItemStack nodeItem(PData d, int lvl) {
        int level = levelOf(d);
        int per = xpPerLevel();
        double partial = level >= maxLevel() ? 0.0 : (d.xp % per) / (double) per;
        double left = segment(level, lvl - 1, partial);
        double right = lvl >= maxLevel() ? (level >= lvl ? 1.0 : 0.0) : segment(level, lvl, partial);
        String state = level >= lvl ? "d" : "l";
        String model = "ghostcandy:bp_node_" + state + "_" + quant(Math.max(0.0, 2 * left - 1)) + "_" + quant(Math.min(1.0, 2 * right));
        List<String> lore = new ArrayList<>();
        lore.add(level >= lvl ? "&aДостигнут" : "&7Нужно опыта: &f" + (long) lvl * xpPerLevel());
        return icon(Material.PAPER, model, (level >= lvl ? "&a" : "&7") + "Уровень " + lvl, lore, lvl, false);
    }

    /** Fill (0..1) of the bar segment between node i and node i+1. */
    private double segment(int level, int i, double partial) {
        if (i < 0) return 1.0;
        if (level >= i + 1) return 1.0;
        if (level == i) return partial;
        return 0.0;
    }

    private int quant(double v) {
        if (v <= 0.0) return 0;
        if (v >= 0.999) return 100;
        return 50;
    }

    private ItemStack rewardItem(Player p, PData d, boolean premiumTrack, int lvl) {
        ConfigurationSection r = rewardSection(premiumTrack, lvl);
        String track = premiumTrack ? "&6BP+" : "&bБесплатно";
        if (r == null) {
            return icon(Material.PAPER, "ghostcandy:bp_claimed", "&7Награды нет", List.of("&7Уровень " + lvl), 1, false);
        }
        boolean claimed = isClaimed(d, premiumTrack, lvl);
        List<String> lore = new ArrayList<>();
        String name = r.getString("name", "Награда");
        lore.add("&7Уровень: &f" + lvl + " &8| " + track);
        for (String line : r.getStringList("lore")) lore.add(line);
        lore.add("");
        boolean can = canClaim(p, d, premiumTrack, lvl);
        if (claimed) {
            lore.add("&aНаграда получена.");
            return icon(Material.PAPER, "ghostcandy:bp_claimed", "&a✔ " + name, lore, 1, false);
        } else if (can) {
            lore.add("&aНажмите, чтобы забрать!");
        } else if (levelOf(d) >= lvl && premiumTrack && !isPremium(p, d)) {
            lore.add("&cТребуется BP+.");
        } else {
            lore.add("&7Откроется на &f" + lvl + " &7уровне.");
        }
        Material mat = Material.matchMaterial(r.getString("icon", "PAPER"));
        if (mat == null) mat = Material.PAPER;
        String model = r.getString("model", null);
        int amount = Math.max(1, r.getInt("amount", 1));
        return icon(mat, model, name, lore, amount, can);
    }

    private void fillQuests(Player p, PData d, BpHolder h) {
        Inventory inv = h.inventory;
        inv.clear();
        boolean weekly = h.kind == KIND_WEEKLY;
        inv.setItem(0, icon(Material.PAPER, "ghostcandy:bp_arrow_left", "&fНазад к Battle Pass", List.of(), 1, false));
        long left;
        if (weekly) {
            left = LocalDate.now(zone()).plusDays(8 - LocalDate.now(zone()).getDayOfWeek().getValue()).atStartOfDay(zone())
                    .toInstant().toEpochMilli() - System.currentTimeMillis();
        } else {
            left = LocalDate.now(zone()).plusDays(1).atStartOfDay(zone()).toInstant().toEpochMilli() - System.currentTimeMillis();
        }
        QuestState state = weekly ? d.weekly : d.daily;
        inv.setItem(9, icon(Material.PAPER, weekly ? "ghostcandy:bp_quest_weekly" : "ghostcandy:bp_quest_daily",
                weekly ? "&dЕженедельные задания" : "&eЕжедневные задания",
                List.of("&7Выполнено: &f" + state.done.size() + "&7/&f" + state.ids.size(),
                        "&7Обновятся через: &f" + formatDuration(left)), 1, false));
        inv.setItem(8, icon(Material.PAPER, weekly ? "ghostcandy:bp_quest_daily" : "ghostcandy:bp_quest_weekly",
                weekly ? "&eЕжедневные задания" : "&dЕженедельные задания", List.of("&aНажмите, чтобы переключить."), 1, false));
        if (!seasonRunning()) {
            inv.setItem(4, icon(Material.PAPER, "ghostcandy:bp_clock", "&cСезон не активен", List.of("&7Опыт сейчас не начисляется."), 1, false));
        }
        placeQuests(inv, state, weekly ? weeklyPool : dailyPool, QUEST_SLOTS);
    }

    private void placeQuests(Inventory inv, QuestState state, Map<String, Quest> pool, int[] slots) {
        for (int i = 0; i < slots.length && i < state.ids.size(); i++) {
            Quest q = pool.get(state.ids.get(i));
            if (q == null) continue;
            int progress = state.progress.getOrDefault(q.id(), 0);
            boolean done = state.done.contains(q.id());
            double frac = Math.min(1.0, progress / (double) q.amount());
            List<String> lore = new ArrayList<>();
            lore.add("&7" + q.desc());
            lore.add("");
            lore.add("&7Прогресс: &f" + fmtValue(q, progress) + "&7/&f" + fmtValue(q, q.amount()));
            lore.add(bar(frac, 12));
            lore.add("&7Награда: &a+" + q.xp() + " XP");
            lore.add(done ? "&a✔ Выполнено" : "&eВ процессе");
            inv.setItem(slots[i], icon(q.icon(), null, (done ? "&a" : "&e") + q.name(), lore, 1, done));
            int pct = done ? 100 : Math.min(80, (int) (frac * 5) * 20);
            inv.setItem(slots[i] + 9, icon(Material.PAPER, (i >= 3 ? "ghostcandy:bp_barb_" : "ghostcandy:bp_bar_") + pct, done ? "&aВыполнено" : "&7" + fmtValue(q, progress) + " / " + fmtValue(q, q.amount()),
                    List.of(), 1, false));
        }
    }

    private ItemStack icon(Material mat, String model, String name, List<String> lore, int amount, boolean glint) {
        ItemStack item = new ItemStack(mat, Math.max(1, Math.min(64, amount)));
        ItemMeta meta = item.getItemMeta();
        if (model != null && !model.isEmpty()) {
            NamespacedKey key = NamespacedKey.fromString(model);
            if (key != null) meta.setItemModel(key);
        }
        meta.setDisplayName(color("&r" + name));
        List<String> lines = new ArrayList<>();
        for (String line : lore) lines.add(color("&r" + line));
        meta.setLore(lines);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS, ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
        if (glint) meta.setEnchantmentGlintOverride(true);
        item.setItemMeta(meta);
        return item;
    }

    private String bar(double frac, int length) {
        int filled = (int) Math.round(Math.max(0.0, Math.min(1.0, frac)) * length);
        StringBuilder sb = new StringBuilder("&a");
        for (int i = 0; i < length; i++) {
            if (i == filled) sb.append("&8");
            sb.append("█");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ clicks

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (!(top.getHolder() instanceof BpHolder holder)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() == null || !e.getClickedInventory().equals(top)) return;
        int slot = e.getRawSlot();
        if (holder.kind != KIND_MAIN) {
            if (slot == 0) {
                click(p);
                openMain(p);
            } else if (slot == 8) {
                click(p);
                openQuests(p, holder.kind == KIND_WEEKLY ? KIND_DAILY : KIND_WEEKLY);
            }
            return;
        }
        PData d = data(p);
        if (slot == SLOT_LEFT) {
            holder.page = Math.max(0, holder.page - 1);
            click(p);
        } else if (slot == SLOT_RIGHT) {
            holder.page = Math.min(pages() - 1, holder.page + 1);
            click(p);
        } else if (slot == SLOT_CLAIM_ALL) {
            int n = claimAll(p, d);
            if (n > 0) {
                msg(p, "claimed-all", "%count%", String.valueOf(n));
                p.playSound(p.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
            } else {
                msg(p, "nothing-to-claim");
                p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.6f, 1.0f);
            }
        } else if (slot == SLOT_PREMIUM) {
            click(p);
            if (!isPremium(p, d)) {
                for (String line : getConfig().getStringList("premium.click-message")) p.sendMessage(color(line));
            }
        } else if (slot == SLOT_DAILY || slot == SLOT_WEEKLY) {
            click(p);
            openQuests(p, slot == SLOT_DAILY ? KIND_DAILY : KIND_WEEKLY);
            return;
        } else if (slot == SLOT_CLOSE) {
            p.closeInventory();
            return;
        } else if (slot >= PREMIUM_ROW && slot < PREMIUM_ROW + VISIBLE) {
            tryClaim(p, d, true, firstLevel(holder.page) + (slot - PREMIUM_ROW));
        } else if (slot >= FREE_ROW && slot < FREE_ROW + VISIBLE) {
            tryClaim(p, d, false, firstLevel(holder.page) + (slot - FREE_ROW));
        }
        refresh(p, holder);
    }

    private void tryClaim(Player p, PData d, boolean premiumTrack, int level) {
        if (claim(p, d, premiumTrack, level, false)) return;
        if (isClaimed(d, premiumTrack, level)) return;
        if (levelOf(d) >= level && premiumTrack && !isPremium(p, d)) msg(p, "need-premium");
        else if (levelOf(d) < level) msg(p, "level-too-low", "%level%", String.valueOf(level));
        p.playSound(p.getLocation(), Sound.ENTITY_VILLAGER_NO, 0.6f, 1.0f);
    }

    private void click(Player p) {
        p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.7f, 1.15f);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof BpHolder) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("menu")) {
            if (!(sender instanceof Player viewer)) {
                sender.sendMessage("Только для игроков.");
                return true;
            }
            openMain(viewer);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "quests", "tasks", "zadaniya" -> {
                if (sender instanceof Player p) openQuests(p, args.length > 1 && args[1].equalsIgnoreCase("weekly") ? KIND_WEEKLY : KIND_DAILY);
                return true;
            }
            case "claim" -> {
                if (sender instanceof Player p) {
                    int n = claimAll(p, data(p));
                    if (n > 0) msg(p, "claimed-all", "%count%", String.valueOf(n));
                    else msg(p, "nothing-to-claim");
                }
                return true;
            }
            case "help" -> {
                help(sender);
                return true;
            }
            default -> {
            }
        }
        if (!sender.hasPermission("bp.admin")) {
            msg(sender, "no-permission");
            return true;
        }
        switch (sub) {
            case "start", "restart" -> {
                if (sub.equals("start") && seasonRunning()) {
                    msg(sender, "season-already");
                    return true;
                }
                int days = getConfig().getInt("season.days", 30);
                if (args.length > 1) days = parseInt(args[1], days);
                startSeason(Math.max(1, days));
                msg(sender, "season-started", "%days%", String.valueOf(days), "%number%", String.valueOf(seasonNumber));
            }
            case "stop" -> {
                seasonActive = false;
                saveData();
                msg(sender, "season-stopped");
            }
            case "extend" -> {
                int days = args.length > 1 ? parseInt(args[1], 1) : 1;
                if (seasonEnd < System.currentTimeMillis()) seasonEnd = System.currentTimeMillis();
                seasonEnd += days * 86_400_000L;
                seasonActive = true;
                saveData();
                msg(sender, "season-extended", "%days%", String.valueOf(days));
            }
            case "status" -> {
                sender.sendMessage(color("&dGhostCandy BP &7сборка " + BUILD));
                sender.sendMessage(color("&7Сезон #" + seasonNumber + ": " + (seasonRunning() ? "&aактивен" : "&cне активен")));
                if (seasonEnd > 0) {
                    sender.sendMessage(color("&7До конца: &f" + formatDuration(seasonEnd - System.currentTimeMillis())));
                }
                sender.sendMessage(color("&7Игроков в данных: &f" + players.size()));
            }
            case "reload" -> {
                reloadConfig();
                loadQuests();
                msg(sender, "reloaded");
            }
            case "save" -> {
                saveData();
                msg(sender, "saved");
            }
            case "xp" -> adminXp(sender, args);
            case "level" -> adminLevel(sender, args);
            case "premium" -> adminPremium(sender, args);
            case "reset" -> adminReset(sender, args);
            default -> help(sender);
        }
        return true;
    }

    private void adminXp(CommandSender sender, String[] args) {
        // /bp xp <give|take|set> <player> <amount>
        if (args.length < 4) {
            sender.sendMessage(color("&cИспользование: /bp xp <give|take|set> <игрок> <число>"));
            return;
        }
        OfflinePlayer target = target(args[2]);
        if (target == null) {
            msg(sender, "player-not-found");
            return;
        }
        long amount = parseInt(args[3], 0);
        PData d = data(target.getUniqueId(), target.getName());
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "give" -> addXp(target.getUniqueId(), target.getName(), amount);
            case "take" -> addXp(target.getUniqueId(), target.getName(), -amount);
            case "set" -> {
                d.xp = 0;
                addXp(target.getUniqueId(), target.getName(), amount);
            }
            default -> {
                sender.sendMessage(color("&cИспользование: /bp xp <give|take|set> <игрок> <число>"));
                return;
            }
        }
        saveData();
        msg(sender, "xp-changed", "%player%", String.valueOf(target.getName()), "%xp%", String.valueOf(d.xp),
                "%level%", String.valueOf(levelOf(d)));
    }

    private void adminLevel(CommandSender sender, String[] args) {
        // /bp level set <player> <level>
        if (args.length < 4 || !args[1].equalsIgnoreCase("set")) {
            sender.sendMessage(color("&cИспользование: /bp level set <игрок> <уровень>"));
            return;
        }
        OfflinePlayer target = target(args[2]);
        if (target == null) {
            msg(sender, "player-not-found");
            return;
        }
        int lvl = Math.max(0, Math.min(maxLevel(), parseInt(args[3], 0)));
        PData d = data(target.getUniqueId(), target.getName());
        d.xp = (long) lvl * xpPerLevel();
        saveData();
        msg(sender, "xp-changed", "%player%", String.valueOf(target.getName()), "%xp%", String.valueOf(d.xp),
                "%level%", String.valueOf(levelOf(d)));
    }

    private void adminPremium(CommandSender sender, String[] args) {
        // /bp premium <give|take> <player>
        if (args.length < 3) {
            sender.sendMessage(color("&cИспользование: /bp premium <give|take> <игрок>"));
            return;
        }
        OfflinePlayer target = target(args[2]);
        if (target == null) {
            msg(sender, "player-not-found");
            return;
        }
        boolean give = args[1].equalsIgnoreCase("give");
        PData d = data(target.getUniqueId(), target.getName());
        d.premium = give;
        saveData();
        msg(sender, give ? "premium-given" : "premium-taken", "%player%", String.valueOf(target.getName()));
        Player online = target.getPlayer();
        if (online != null && give) msg(online, "premium-activated");
    }

    private void adminReset(CommandSender sender, String[] args) {
        // /bp reset <player> [quests]
        if (args.length < 2) {
            sender.sendMessage(color("&cИспользование: /bp reset <игрок> [quests]"));
            return;
        }
        OfflinePlayer target = target(args[1]);
        if (target == null) {
            msg(sender, "player-not-found");
            return;
        }
        PData d = data(target.getUniqueId(), target.getName());
        if (args.length > 2 && args[2].equalsIgnoreCase("quests")) {
            d.daily = new QuestState();
            d.weekly = new QuestState();
        } else {
            boolean premium = d.premium;
            players.put(target.getUniqueId(), new PData());
            PData fresh = data(target.getUniqueId(), target.getName());
            fresh.premium = premium;
        }
        saveData();
        msg(sender, "player-reset", "%player%", String.valueOf(target.getName()));
    }

    private OfflinePlayer target(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online;
        OfflinePlayer off = Bukkit.getOfflinePlayer(name);
        return off.hasPlayedBefore() ? off : null;
    }

    private void help(CommandSender sender) {
        sender.sendMessage(color("&d/bp &7- открыть Battle Pass"));
        sender.sendMessage(color("&d/bp quests &7- задания, &d/bp claim &7- забрать все награды"));
        if (sender.hasPermission("bp.admin")) {
            sender.sendMessage(color("&d/bp start|restart [дней] &7- запуск / перезапуск сезона"));
            sender.sendMessage(color("&d/bp stop &7- остановка, &d/bp extend <дней> &7- продлить, &d/bp status"));
            sender.sendMessage(color("&d/bp xp <give|take|set> <игрок> <число>"));
            sender.sendMessage(color("&d/bp level set <игрок> <уровень>"));
            sender.sendMessage(color("&d/bp premium <give|take> <игрок>"));
            sender.sendMessage(color("&d/bp reset <игрок> [quests] &7- сброс, &d/bp reload"));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(List.of("quests", "claim", "help"));
            if (sender.hasPermission("bp.admin")) {
                out.addAll(List.of("start", "stop", "restart", "extend", "status", "xp", "level", "premium", "reset", "reload", "save"));
            }
        } else if (sender.hasPermission("bp.admin")) {
            String first = args[0].toLowerCase(Locale.ROOT);
            if (args.length == 2) {
                if (first.equals("xp")) out.addAll(List.of("give", "take", "set"));
                else if (first.equals("level")) out.add("set");
                else if (first.equals("premium")) out.addAll(List.of("give", "take"));
                else if (first.equals("reset")) Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
            } else if (args.length == 3 && List.of("xp", "level", "premium").contains(first)) {
                Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
            }
        }
        String last = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(s -> !s.toLowerCase(Locale.ROOT).startsWith(last));
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private String formatDuration(long millis) {
        if (millis < 0) millis = 0;
        long minutes = millis / 60_000L;
        long days = minutes / 1440;
        long hours = (minutes % 1440) / 60;
        long mins = minutes % 60;
        if (days > 0) return days + "д " + hours + "ч";
        if (hours > 0) return hours + "ч " + mins + "м";
        return mins + "м";
    }

    private void msg(CommandSender to, String key, String... replacements) {
        String prefix = getConfig().getString("messages.prefix", "&dBP &8» &r");
        String text = getConfig().getString("messages." + key, "&cСообщение не найдено: " + key);
        for (int i = 0; i + 1 < replacements.length; i += 2) text = text.replace(replacements[i], replacements[i + 1]);
        to.sendMessage(color(prefix + text));
    }

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private List<String> color(List<String> list) {
        List<String> out = new ArrayList<>();
        for (String s : list) out.add(color(s));
        return out;
    }
}
