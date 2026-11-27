package dev.clans;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Clans: кланы до 5 человек.
 * Команды: /create, /invite, /accept, /leave, /delete, /cc.
 * Члены одного клана не наносят друг другу урон (удары, стрелы, взрывы).
 */
public final class ClansPlugin extends JavaPlugin implements Listener, TabCompleter {

    private static final int MAX_MEMBERS = 5;
    private static final long INVITE_LIFETIME_MS = 2 * 60 * 1000L;
    private static final Pattern NAME_RULE = Pattern.compile("[A-Za-z0-9_]{3,16}");

    private static final class Clan {
        final String name;
        final UUID leader;
        final Set<UUID> members = new LinkedHashSet<>();

        Clan(String name, UUID leader) {
            this.name = name;
            this.leader = leader;
            this.members.add(leader);
        }
    }

    /** Клан по названию в нижнем регистре. */
    private final Map<String, Clan> clans = new HashMap<>();
    /** Клан по игроку. */
    private final Map<UUID, Clan> byPlayer = new HashMap<>();
    /** Приглашения: кого пригласили -> (клан в нижнем регистре -> время окончания). */
    private final Map<UUID, Map<String, Long>> invites = new HashMap<>();

    private File dataFile;

    @Override
    public void onEnable() {
        dataFile = new File(getDataFolder(), "clans.yml");
        load();
        Bukkit.getPluginManager().registerEvents(this, this);
        for (String cmd : List.of("create", "invite", "accept", "leave", "delete", "cc")) {
            var c = getCommand(cmd);
            if (c != null) c.setTabCompleter(this);
        }
        getLogger().info("Clans включён. Кланов: " + clans.size());
    }

    // ------------------------------------------------------------------
    // Сохранение
    // ------------------------------------------------------------------

    private void load() {
        if (!dataFile.exists()) return;
        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection root = cfg.getConfigurationSection("clans");
        if (root == null) return;
        for (String key : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(key);
            if (s == null) continue;
            String name = s.getString("name");
            String leaderStr = s.getString("leader");
            if (name == null || leaderStr == null) continue;
            try {
                Clan clan = new Clan(name, UUID.fromString(leaderStr));
                for (String m : s.getStringList("members")) {
                    clan.members.add(UUID.fromString(m));
                }
                clans.put(name.toLowerCase(Locale.ROOT), clan);
                for (UUID u : clan.members) byPlayer.put(u, clan);
            } catch (IllegalArgumentException ex) {
                getLogger().warning("Пропущен повреждённый клан: " + key);
            }
        }
    }

    private void save() {
        YamlConfiguration cfg = new YamlConfiguration();
        int i = 0;
        for (Clan c : clans.values()) {
            String p = "clans." + i++;
            cfg.set(p + ".name", c.name);
            cfg.set(p + ".leader", c.leader.toString());
            List<String> ids = new ArrayList<>();
            for (UUID u : c.members) ids.add(u.toString());
            cfg.set(p + ".members", ids);
        }
        try {
            getDataFolder().mkdirs();
            cfg.save(dataFile);
        } catch (IOException ex) {
            getLogger().severe("Не удалось сохранить clans.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Команды
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Только для игроков.");
            return true;
        }
        switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "create" -> cmdCreate(p, args);
            case "invite" -> cmdInvite(p, args);
            case "accept" -> cmdAccept(p, args);
            case "leave" -> cmdLeave(p);
            case "delete" -> cmdDelete(p, args);
            case "cc" -> cmdChat(p, args);
            default -> { return false; }
        }
        return true;
    }

    private void cmdCreate(Player p, String[] args) {
        if (byPlayer.containsKey(p.getUniqueId())) {
            say(p, "Ты уже в клане. Сначала выйди: /leave", NamedTextColor.RED);
            return;
        }
        if (args.length != 1 || !NAME_RULE.matcher(args[0]).matches()) {
            say(p, "Использование: /create <название>. Название: 3-16 символов, английские буквы, цифры и _.",
                    NamedTextColor.RED);
            return;
        }
        String name = args[0];
        if (clans.containsKey(name.toLowerCase(Locale.ROOT))) {
            say(p, "Клан с таким названием уже существует.", NamedTextColor.RED);
            return;
        }
        Clan clan = new Clan(name, p.getUniqueId());
        clans.put(name.toLowerCase(Locale.ROOT), clan);
        byPlayer.put(p.getUniqueId(), clan);
        save();
        say(p, "Клан " + name + " создан. Ты его создатель. Приглашай игроков: /invite <ник>", NamedTextColor.GREEN);
    }

    private void cmdInvite(Player p, String[] args) {
        Clan clan = byPlayer.get(p.getUniqueId());
        if (clan == null) {
            say(p, "Ты не в клане.", NamedTextColor.RED);
            return;
        }
        if (!clan.leader.equals(p.getUniqueId())) {
            say(p, "Приглашать может только создатель клана.", NamedTextColor.RED);
            return;
        }
        if (args.length != 1) {
            say(p, "Использование: /invite <ник>", NamedTextColor.RED);
            return;
        }
        Player target = Bukkit.getPlayerExact(args[0]);
        if (target == null) {
            say(p, "Игрок " + args[0] + " не в сети.", NamedTextColor.RED);
            return;
        }
        if (target.equals(p)) {
            say(p, "Себя приглашать не нужно.", NamedTextColor.RED);
            return;
        }
        if (byPlayer.containsKey(target.getUniqueId())) {
            say(p, target.getName() + " уже в клане.", NamedTextColor.RED);
            return;
        }
        if (clan.members.size() >= MAX_MEMBERS) {
            say(p, "В клане уже " + MAX_MEMBERS + " человек, это максимум.", NamedTextColor.RED);
            return;
        }
        invites.computeIfAbsent(target.getUniqueId(), k -> new HashMap<>())
                .put(clan.name.toLowerCase(Locale.ROOT), System.currentTimeMillis() + INVITE_LIFETIME_MS);
        say(p, "Приглашение отправлено игроку " + target.getName() + ".", NamedTextColor.GREEN);
        say(target, p.getName() + " приглашает тебя в клан " + clan.name
                + ". Напиши /accept " + clan.name + " (приглашение действует 2 минуты).", NamedTextColor.YELLOW);
    }

    private void cmdAccept(Player p, String[] args) {
        if (byPlayer.containsKey(p.getUniqueId())) {
            say(p, "Ты уже в клане.", NamedTextColor.RED);
            return;
        }
        Map<String, Long> mine = invites.get(p.getUniqueId());
        long now = System.currentTimeMillis();
        if (mine != null) {
            mine.entrySet().removeIf(en -> en.getValue() < now || !clans.containsKey(en.getKey()));
        }
        if (mine == null || mine.isEmpty()) {
            say(p, "У тебя нет приглашений.", NamedTextColor.RED);
            return;
        }

        String key;
        if (args.length == 0) {
            if (mine.size() > 1) {
                List<String> names = new ArrayList<>();
                for (String k : mine.keySet()) names.add(clans.get(k).name);
                say(p, "У тебя несколько приглашений: " + String.join(", ", names)
                        + ". Напиши /accept <название клана>.", NamedTextColor.YELLOW);
                return;
            }
            key = mine.keySet().iterator().next();
        } else {
            key = args[0].toLowerCase(Locale.ROOT);
            if (!mine.containsKey(key)) {
                say(p, "Приглашения от клана " + args[0] + " нет.", NamedTextColor.RED);
                return;
            }
        }

        Clan clan = clans.get(key);
        if (clan == null) {
            say(p, "Этот клан уже не существует.", NamedTextColor.RED);
            return;
        }
        if (clan.members.size() >= MAX_MEMBERS) {
            say(p, "В клане " + clan.name + " уже нет мест.", NamedTextColor.RED);
            return;
        }

        clan.members.add(p.getUniqueId());
        byPlayer.put(p.getUniqueId(), clan);
        invites.remove(p.getUniqueId());
        save();
        say(p, "Ты вступил в клан " + clan.name + ".", NamedTextColor.GREEN);
        broadcastClan(clan, p.getName() + " вступил в клан.", NamedTextColor.GREEN, p.getUniqueId());
    }

    private void cmdLeave(Player p) {
        Clan clan = byPlayer.get(p.getUniqueId());
        if (clan == null) {
            say(p, "Ты не в клане.", NamedTextColor.RED);
            return;
        }
        if (clan.leader.equals(p.getUniqueId())) {
            // Создатель вышел: клан распускается.
            disband(clan, p.getName() + " (создатель) вышел, клан " + clan.name + " распущен.");
            return;
        }
        clan.members.remove(p.getUniqueId());
        byPlayer.remove(p.getUniqueId());
        save();
        say(p, "Ты вышел из клана " + clan.name + ".", NamedTextColor.YELLOW);
        broadcastClan(clan, p.getName() + " вышел из клана.", NamedTextColor.YELLOW, null);
    }

    private void cmdDelete(Player p, String[] args) {
        Clan clan = byPlayer.get(p.getUniqueId());
        if (clan == null) {
            say(p, "Ты не в клане.", NamedTextColor.RED);
            return;
        }
        if (!clan.leader.equals(p.getUniqueId())) {
            say(p, "Удалить клан может только создатель.", NamedTextColor.RED);
            return;
        }
        if (args.length != 1 || !args[0].equalsIgnoreCase(clan.name)) {
            say(p, "Чтобы удалить клан, напиши его название: /delete " + clan.name, NamedTextColor.RED);
            return;
        }
        disband(clan, "Клан " + clan.name + " удалён создателем.");
    }

    private void cmdChat(Player p, String[] args) {
        Clan clan = byPlayer.get(p.getUniqueId());
        if (clan == null) {
            say(p, "Ты не в клане.", NamedTextColor.RED);
            return;
        }
        if (args.length == 0) {
            say(p, "Использование: /cc <сообщение>", NamedTextColor.RED);
            return;
        }
        String text = String.join(" ", args);
        Component line = Component.text("[" + clan.name + "] ", NamedTextColor.AQUA)
                .append(Component.text(p.getName() + ": ", NamedTextColor.WHITE))
                .append(Component.text(text, NamedTextColor.GRAY));
        for (UUID u : clan.members) {
            Player m = Bukkit.getPlayer(u);
            if (m != null) m.sendMessage(line);
        }
    }

    private void disband(Clan clan, String message) {
        broadcastClan(clan, message, NamedTextColor.YELLOW, null);
        clans.remove(clan.name.toLowerCase(Locale.ROOT));
        for (UUID u : clan.members) byPlayer.remove(u);
        save();
    }

    private void broadcastClan(Clan clan, String text, TextColor color, UUID except) {
        for (UUID u : clan.members) {
            if (u.equals(except)) continue;
            Player m = Bukkit.getPlayer(u);
            if (m != null) say(m, text, color);
        }
    }

    private static void say(Player p, String text, TextColor color) {
        p.sendMessage(Component.text(text, color));
    }

    // ------------------------------------------------------------------
    // Свои не бьют друг друга
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent e) {
        if (!(e.getEntity() instanceof Player victim)) return;
        Player attacker = resolveAttacker(e);
        if (attacker == null || attacker.equals(victim)) return; // сам себе урон можно получить
        if (!sameClan(attacker.getUniqueId(), victim.getUniqueId())) return;

        EntityDamageEvent.DamageCause cause = e.getCause();
        boolean explosion = cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                || cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION;
        if (explosion) {
            // Взрыв: урона нет, но отбрасывание остаётся как у всех.
            e.setDamage(0);
        } else {
            e.setCancelled(true);
        }
    }

    private Player resolveAttacker(EntityDamageByEntityEvent e) {
        var damager = e.getDamager();
        if (damager instanceof Player pl) return pl;
        if (damager instanceof Projectile proj) {
            ProjectileSource src = proj.getShooter();
            if (src instanceof Player pl) return pl;
        }
        if (damager instanceof TNTPrimed tnt && tnt.getSource() instanceof Player pl) return pl;
        if (damager instanceof AreaEffectCloud cloud && cloud.getSource() instanceof Player pl) return pl;
        return null;
    }

    private boolean sameClan(UUID a, UUID b) {
        Clan ca = byPlayer.get(a);
        return ca != null && ca == byPlayer.get(b);
    }

    /** Для других плагинов (например, орбитальной пушки): в одном ли клане два игрока. */
    public boolean areInSameClan(UUID a, UUID b) {
        return sameClan(a, b);
    }

    // ------------------------------------------------------------------
    // Подсказки по Tab
    // ------------------------------------------------------------------

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!(sender instanceof Player p) || args.length != 1) return out;
        String prefix = args[0].toLowerCase(Locale.ROOT);
        switch (command.getName().toLowerCase(Locale.ROOT)) {
            case "invite" -> {
                for (Player o : Bukkit.getOnlinePlayers()) {
                    if (o.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) out.add(o.getName());
                }
            }
            case "accept" -> {
                Map<String, Long> mine = invites.get(p.getUniqueId());
                if (mine != null) {
                    for (String k : mine.keySet()) {
                        Clan c = clans.get(k);
                        if (c != null && k.startsWith(prefix)) out.add(c.name);
                    }
                }
            }
            case "delete" -> {
                Clan c = byPlayer.get(p.getUniqueId());
                if (c != null && c.name.toLowerCase(Locale.ROOT).startsWith(prefix)) out.add(c.name);
            }
            default -> { }
        }
        return out;
    }
}
