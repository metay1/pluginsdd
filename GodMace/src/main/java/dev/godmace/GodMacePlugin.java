package dev.godmace;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.enchantment.EnchantItemEvent;
import org.bukkit.event.enchantment.PrepareItemEnchantEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.inventory.PrepareGrindstoneEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * GodMace: булава растёт с каждым убийством игрока (ударом самой булавы)
 * от 1-го до 9-го уровня. 9-й уровень - Булава бога.
 * После смерти владельца булава возвращается к 1-му уровню.
 */
public final class GodMacePlugin extends JavaPlugin implements Listener {

    private static final int MAX_LEVEL = 9;
    private static final int NO_FALL_LEVEL = 7;

    /** Параметры одного уровня. Для эффектов 0 = эффекта нет, иначе его "номер" (1 = I, 2 = II). */
    private record LevelData(int wind, int density, int breach,
                             int strength, int speed, int regen,
                             boolean fireRes, boolean noFall) {}

    // Индекс = номер уровня (0 не используется, нулевого уровня нет).
    private static final LevelData[] LEVELS = new LevelData[MAX_LEVEL + 1];

    static {
        //                            wind dens breach str spd reg  fire   noFall
        LEVELS[1] = new LevelData(0, 0, 0, 0, 0, 0, false, false);
        LEVELS[2] = new LevelData(0, 1, 0, 0, 0, 0, false, false);
        LEVELS[3] = new LevelData(0, 2, 1, 0, 1, 0, false, false);
        LEVELS[4] = new LevelData(1, 3, 2, 0, 1, 0, true, false);
        LEVELS[5] = new LevelData(2, 4, 3, 1, 1, 0, true, false);
        LEVELS[6] = new LevelData(2, 5, 4, 2, 1, 0, true, false);
        LEVELS[7] = new LevelData(3, 5, 4, 2, 1, 0, true, true);
        LEVELS[8] = new LevelData(3, 5, 4, 2, 1, 1, true, true);
        LEVELS[9] = new LevelData(3, 6, 5, 2, 1, 1, true, true);
    }

    private NamespacedKey levelKey;

    /** Игроки, которым надо выдать новую булаву после смерти (булава не выпадает). */
    private final Set<UUID> pendingMace = new HashSet<>();

    /** Какие эффекты мы сейчас держим на игроке, чтобы снять их, когда булава убрана из руки. */
    private final Map<UUID, Set<PotionEffectType>> appliedEffects = new HashMap<>();

    @Override
    public void onEnable() {
        levelKey = new NamespacedKey(this, "mace_level");
        Bukkit.getPluginManager().registerEvents(this, this);

        // Раз в секунду обновляем бафы. Длительность 3 секунды, так что они не пропадают между обновлениями.
        Bukkit.getScheduler().runTaskTimer(this, this::refreshBuffs, 20L, 20L);
        getLogger().info("GodMace включён.");
    }

    @Override
    public void onDisable() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            clearBuffs(p);
        }
    }

    // ------------------------------------------------------------------
    // Предмет
    // ------------------------------------------------------------------

    private ItemStack createMace(int level) {
        ItemStack item = new ItemStack(Material.MACE);
        applyLevel(item, level);
        return item;
    }

    private boolean isGodMace(ItemStack item) {
        if (item == null || item.getType() != Material.MACE || !item.hasItemMeta()) return false;
        return item.getItemMeta().getPersistentDataContainer().has(levelKey, PersistentDataType.INTEGER);
    }

    private int getLevel(ItemStack item) {
        if (!isGodMace(item)) return 0;
        Integer lvl = item.getItemMeta().getPersistentDataContainer().get(levelKey, PersistentDataType.INTEGER);
        if (lvl == null) return 0;
        return Math.max(1, Math.min(MAX_LEVEL, lvl));
    }

    /** Записывает уровень в предмет: зачарования, название, описание. */
    private void applyLevel(ItemStack item, int level) {
        level = Math.max(1, Math.min(MAX_LEVEL, level));
        LevelData d = LEVELS[level];
        ItemMeta meta = item.getItemMeta();

        meta.getPersistentDataContainer().set(levelKey, PersistentDataType.INTEGER, level);

        meta.removeEnchant(Enchantment.WIND_BURST);
        meta.removeEnchant(Enchantment.DENSITY);
        meta.removeEnchant(Enchantment.BREACH);
        // true = разрешить уровни выше обычного максимума (плотность 6, пробитие 5).
        if (d.wind() > 0) meta.addEnchant(Enchantment.WIND_BURST, d.wind(), true);
        if (d.density() > 0) meta.addEnchant(Enchantment.DENSITY, d.density(), true);
        if (d.breach() > 0) meta.addEnchant(Enchantment.BREACH, d.breach(), true);

        if (level == MAX_LEVEL) {
            meta.displayName(plain("Булава бога", NamedTextColor.GOLD).decoration(TextDecoration.BOLD, true));
        } else {
            meta.displayName(plain("Булава, уровень " + level, NamedTextColor.WHITE));
        }

        List<Component> lore = new ArrayList<>();
        lore.add(plain("Уровень: " + level + " / " + MAX_LEVEL, NamedTextColor.GRAY));
        if (d.strength() > 0) lore.add(plain("Сила " + roman(d.strength()) + " (в руке)", NamedTextColor.RED));
        if (d.speed() > 0) lore.add(plain("Скорость " + roman(d.speed()) + " (в руке)", NamedTextColor.AQUA));
        if (d.regen() > 0) lore.add(plain("Регенерация " + roman(d.regen()) + " (в руке)", NamedTextColor.LIGHT_PURPLE));
        if (d.fireRes()) lore.add(plain("Сопротивление огню (в руке)", NamedTextColor.GOLD));
        if (d.noFall()) lore.add(plain("Нет урона от падения (в руке)", NamedTextColor.GREEN));
        if (level < MAX_LEVEL) {
            lore.add(Component.empty());
            lore.add(plain("Убей игрока этой булавой, чтобы стать сильнее", NamedTextColor.DARK_GRAY));
        }
        meta.lore(lore);

        item.setItemMeta(meta);
    }

    private static Component plain(String text, TextColor color) {
        return Component.text(text, color).decoration(TextDecoration.ITALIC, false);
    }

    private static String roman(int n) {
        return switch (n) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            default -> String.valueOf(n);
        };
    }

    // ------------------------------------------------------------------
    // Убийства и смерть
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        Player killer = victim.getKiller();

        // 1) Повышаем уровень убийце, но только если он убил ударом самой булавы.
        if (killer != null && !killer.equals(victim)) {
            EntityDamageEvent last = victim.getLastDamageCause();
            boolean directHit = last instanceof EntityDamageByEntityEvent byEntity
                    && byEntity.getDamager().equals(killer);
            ItemStack hand = killer.getInventory().getItemInMainHand();
            if (directHit && isGodMace(hand)) {
                int level = getLevel(hand);
                if (level < MAX_LEVEL) {
                    applyLevel(hand, level + 1);
                    killer.getInventory().setItemInMainHand(hand);
                    killer.sendActionBar(level + 1 == MAX_LEVEL
                            ? plain("Ты получил Булаву бога!", NamedTextColor.GOLD)
                            : plain("Булава: уровень " + (level + 1) + " / " + MAX_LEVEL, NamedTextColor.GREEN));
                }
            }
        }

        // 2) Булава погибшего откатывается на 1-й уровень и не выпадает.
        if (e.getKeepInventory()) {
            for (ItemStack it : victim.getInventory().getContents()) {
                if (isGodMace(it)) applyLevel(it, 1);
            }
        } else {
            boolean hadMace = e.getDrops().removeIf(this::isGodMace);
            if (hadMace) pendingMace.add(victim.getUniqueId());
        }
        clearBuffs(victim);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        if (pendingMace.contains(p.getUniqueId())) {
            Bukkit.getScheduler().runTask(this, () -> givePending(p));
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        if (pendingMace.contains(p.getUniqueId()) && !p.isDead()) {
            Bukkit.getScheduler().runTask(this, () -> givePending(p));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        clearBuffs(e.getPlayer());
    }

    private void givePending(Player p) {
        if (!p.isOnline() || p.isDead()) return;
        if (pendingMace.remove(p.getUniqueId())) {
            Map<Integer, ItemStack> left = p.getInventory().addItem(createMace(1));
            for (ItemStack it : left.values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), it);
            }
        }
    }

    // ------------------------------------------------------------------
    // Игроки не могут зачаровывать булаву
    // ------------------------------------------------------------------

    @EventHandler
    public void onPrepareEnchant(PrepareItemEnchantEvent e) {
        if (isGodMace(e.getItem())) e.setCancelled(true);
    }

    @EventHandler
    public void onEnchant(EnchantItemEvent e) {
        if (isGodMace(e.getItem())) e.setCancelled(true);
    }

    @EventHandler
    public void onAnvil(PrepareAnvilEvent e) {
        ItemStack first = e.getInventory().getFirstItem();
        ItemStack second = e.getInventory().getSecondItem();
        ItemStack result = e.getResult();
        if (result == null) return;
        if (isGodMace(first) || isGodMace(second)) {
            // Починка и переименование не трогают зачарования; всё остальное блокируем.
            boolean sameEnchants = first != null
                    && result.getEnchantments().equals(first.getEnchantments());
            if (!sameEnchants) e.setResult(null);
        }
    }

    @EventHandler
    public void onGrindstone(PrepareGrindstoneEvent e) {
        if (isGodMace(e.getInventory().getUpperItem()) || isGodMace(e.getInventory().getLowerItem())) {
            e.setResult(null);
        }
    }

    // ------------------------------------------------------------------
    // Бафы
    // ------------------------------------------------------------------

    private void refreshBuffs() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            ItemStack hand = p.getInventory().getItemInMainHand();
            int level = getLevel(hand);
            Set<PotionEffectType> desired = new HashSet<>();

            if (level > 0) {
                LevelData d = LEVELS[level];
                addEffect(p, desired, PotionEffectType.STRENGTH, d.strength());
                addEffect(p, desired, PotionEffectType.SPEED, d.speed());
                addEffect(p, desired, PotionEffectType.REGENERATION, d.regen());
                if (d.fireRes()) addEffect(p, desired, PotionEffectType.FIRE_RESISTANCE, 1);
            }

            // Снимаем то, что мы выдавали раньше, а сейчас уже не положено.
            Set<PotionEffectType> old = appliedEffects.get(p.getUniqueId());
            if (old != null) {
                for (PotionEffectType t : old) {
                    if (!desired.contains(t)) p.removePotionEffect(t);
                }
            }
            if (desired.isEmpty()) appliedEffects.remove(p.getUniqueId());
            else appliedEffects.put(p.getUniqueId(), desired);
        }
    }

    private void addEffect(Player p, Set<PotionEffectType> desired, PotionEffectType type, int power) {
        if (power <= 0) return;
        // Сила "1" в игре - это amplifier 0.
        p.addPotionEffect(new PotionEffect(type, 60, power - 1, true, false, true));
        desired.add(type);
    }

    private void clearBuffs(Player p) {
        Set<PotionEffectType> old = appliedEffects.remove(p.getUniqueId());
        if (old != null) {
            for (PotionEffectType t : old) p.removePotionEffect(t);
        }
    }

    // ------------------------------------------------------------------
    // Урон от падения с 7 уровня
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFall(EntityDamageEvent e) {
        if (e.getCause() != EntityDamageEvent.DamageCause.FALL) return;
        if (!(e.getEntity() instanceof Player p)) return;
        int level = getLevel(p.getInventory().getItemInMainHand());
        if (level >= NO_FALL_LEVEL) e.setCancelled(true);
    }

    // ------------------------------------------------------------------
    // Команды для админов
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Только для игроков.");
            return true;
        }
        if (args.length == 0) {
            p.sendMessage("Использование: /mace give | /mace setlevel <1-" + MAX_LEVEL + ">");
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "give" -> {
                p.getInventory().addItem(createMace(1));
                p.sendMessage("Ты получил булаву (уровень 1).");
            }
            case "setlevel" -> {
                ItemStack hand = p.getInventory().getItemInMainHand();
                if (!isGodMace(hand)) {
                    p.sendMessage("Возьми булаву в основную руку.");
                    return true;
                }
                int lvl;
                try {
                    lvl = Integer.parseInt(args.length > 1 ? args[1] : "");
                } catch (NumberFormatException ex) {
                    p.sendMessage("Укажи число от 1 до " + MAX_LEVEL + ".");
                    return true;
                }
                if (lvl < 1 || lvl > MAX_LEVEL) {
                    p.sendMessage("Укажи число от 1 до " + MAX_LEVEL + ".");
                    return true;
                }
                applyLevel(hand, lvl);
                p.getInventory().setItemInMainHand(hand);
                p.sendMessage("Уровень булавы: " + lvl + ".");
            }
            default -> p.sendMessage("Использование: /mace give | /mace setlevel <1-" + MAX_LEVEL + ">");
        }
        return true;
    }
}
