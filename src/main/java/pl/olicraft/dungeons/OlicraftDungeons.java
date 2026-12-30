package pl.olicraft.dungeons;

import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Container;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;

public final class OlicraftDungeons extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private final Map<UUID, Run> playerRuns = new HashMap<>();
    private final Map<UUID, Run> ownerRuns = new HashMap<>();
    private final Map<UUID, Invite> invites = new HashMap<>();
    private final Map<String, Location> portals = new HashMap<>();
    private final Set<Integer> occupiedSlots = new HashSet<>();
    private final Set<UUID> dungeonDeaths = new HashSet<>();
    private final Map<UUID, Set<String>> openedChests = new HashMap<>();
    private NamespacedKey chestKey;
    private NamespacedKey mobKey;
    private NamespacedKey scrollKey;
    private NamespacedKey menuTierKey;
    private NamespacedKey uniqueLootKey;
    private final Map<Location, String> generatedPortals = new HashMap<>();
    private final Map<UUID, String> scrollSelections = new HashMap<>();
    private BukkitTask portalExpiryTask;
    private static final String COORD_MENU = "§8Olicraft • Dostępne lochy";
    private static final String SCROLL_MENU = "§8Zwój lochu • Wybierz poziom";
    private static final String CONFIRM_MENU = "§cLoch jest zajęty • Potwierdź";
    private Random random = new Random();

    private record Invite(UUID owner, long expires, boolean invasion) {}
    private static final class Run {
        final UUID owner;
        final String tier;
        final int slot;
        final Location center;
        final Set<UUID> members = new HashSet<>();
        final Set<UUID> invaders = new HashSet<>();
        final Set<UUID> mobs = new HashSet<>();
        final List<Location> chests = new ArrayList<>();
        final List<Location> waveRooms = new ArrayList<>();
        Location bossRoom;
        int wave;
        boolean boss;
        boolean finished;
        BukkitTask task;
        Run(Player owner, String tier, int slot, Location center) {
            this.owner = owner.getUniqueId(); this.tier = tier; this.slot = slot; this.center = center;
            members.add(owner.getUniqueId());
        }
    }

    @Override public void onEnable() {
        saveDefaultConfig();
        chestKey = new NamespacedKey(this, "dungeon_chest");
        mobKey = new NamespacedKey(this, "dungeon_mob");
        scrollKey = new NamespacedKey(this, "dungeon_scroll");
        menuTierKey = new NamespacedKey(this, "menu_tier");
        uniqueLootKey = new NamespacedKey(this, "unique_dungeon_loot");
        // Spawn the first set only when players are online; subsequent cycles are 30/60 min.
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (Bukkit.getOnlinePlayers().isEmpty()) return;
            spawnScrollChest();
        }, 20L * 60 * 30, 20L * 60 * 30);
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!Bukkit.getOnlinePlayers().isEmpty()) spawnGeneratedPortals();
        }, 20L * 20);
        Objects.requireNonNull(getCommand("dungeon")).setExecutor(this);
        Objects.requireNonNull(getCommand("dungeon")).setTabCompleter(this);
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("OlicraftDungeons 3.0.0 enabled.");
    }

    @Override public void onDisable() {
        for (Run r : new HashSet<>(ownerRuns.values())) cleanup(r, false);
        removeGeneratedPortals();
    }

    private String c(String s) { return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s); }
    private ConfigurationSection tier(String t) { return getConfig().getConfigurationSection("tiers." + t.toUpperCase(Locale.ROOT)); }
    private boolean validTier(String t) { return tier(t) != null; }
    private void msg(CommandSender s, String m) { s.sendMessage(c("&8[&6Dungeons&8] &r" + m)); }

    @Override public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (a.length == 0) { help(sender); return true; }
        String sub = a[0].toLowerCase(Locale.ROOT);
        if (sub.equals("reload")) {
            if (!sender.hasPermission("olicraftdungeons.admin")) { msg(sender, "&cBrak uprawnień."); return true; }
            reloadConfig(); msg(sender, "&aKonfiguracja przeładowana."); return true;
        }
        if (sub.equals("givescroll")) {
            if (!sender.hasPermission("olicraftdungeons.admin")) { msg(sender, "&cBrak uprawnień."); return true; }
            if (a.length < 3 || !validTier(a[2])) { msg(sender, "&c/dungeon givescroll <gracz> <A|B|E|F|S|S+>"); return true; }
            Player target = Bukkit.getPlayerExact(a[1]);
            if (target == null) { msg(sender, "&cGracz musi być online."); return true; }
            String scrollTier = a[2].toUpperCase(Locale.ROOT);
            target.getInventory().addItem(createScroll(scrollTier));
            msg(sender, "&aPrzekazano zwój Dungeon " + scrollTier + " graczowi " + target.getName() + ".");
            msg(target, "&dOtrzymałeś zwój Dungeon " + scrollTier + "!");
            return true;
        }
        if (!(sender instanceof Player p)) { msg(sender, "&cTej komendy używa gracz."); return true; }
        switch (sub) {
            case "enter" -> {
                if (a.length < 2 || !validTier(a[1])) { msg(p, "&c/dungeon enter <A|B|E|F|S|S+>"); return true; }
                begin(p, a[1].toUpperCase(Locale.ROOT), false);
            }
            case "invite" -> {
                if (a.length < 2) { msg(p, "&c/dungeon invite <gracz>"); return true; }
                Run r = ownerRuns.get(p.getUniqueId());
                Player target = Bukkit.getPlayerExact(a[1]);
                if (r == null || target == null || target.equals(p)) { msg(p, "&cMusisz mieć aktywny loch, a gracz musi być online."); return true; }
                invites.put(target.getUniqueId(), new Invite(p.getUniqueId(), System.currentTimeMillis() + getConfig().getLong("settings.invitation-seconds", 60)*1000, false));
                msg(target, "&eZaproszenie od &6" + p.getName() + "&e. /dungeon join " + p.getName());
                msg(p, "&aZaproszenie wysłane.");
            }
            case "join" -> {
                if (a.length < 2) { msg(p, "&c/dungeon join <właściciel>"); return true; }
                Player owner = Bukkit.getPlayerExact(a[1]);
                Invite in = invites.get(p.getUniqueId());
                if (owner == null || in == null || !in.owner().equals(owner.getUniqueId()) || in.expires() < System.currentTimeMillis()) { msg(p, "&cBrak ważnego zaproszenia."); return true; }
                joinRun(p, owner, false);
                invites.remove(p.getUniqueId());
            }
            case "invade" -> {
                if (a.length < 2) { msg(p, "&c/dungeon invade <właściciel>"); return true; }
                Player owner = Bukkit.getPlayerExact(a[1]);
                if (owner == null) { msg(p, "&cWłaściciel musi być online."); return true; }
                joinRun(p, owner, true);
            }
            case "accept" -> {
                Invite in = invites.get(p.getUniqueId());
                if (in == null || in.expires() < System.currentTimeMillis()) { msg(p, "&cNie masz ważnego zaproszenia."); return true; }
                Player owner = Bukkit.getPlayer(in.owner());
                if (owner == null) { msg(p, "&cWłaściciel jest offline."); return true; }
                joinRun(p, owner, false); invites.remove(p.getUniqueId());
            }
            case "leave" -> {
                Run r = playerRuns.get(p.getUniqueId());
                if (r == null) { msg(p, "&cNie jesteś w lochu."); return true; }
                if (r.owner.equals(p.getUniqueId())) cleanup(r, true);
                else { r.members.remove(p.getUniqueId()); r.invaders.remove(p.getUniqueId()); playerRuns.remove(p.getUniqueId()); teleportOut(p); msg(p, "&eOpuściłeś loch."); }
            }
            case "coordinats", "coordinates", "coords" -> {
                openCoordinates(p);
            }
            case "scroll" -> {
                msg(p, "&cZwoje otwiera się prawym przyciskiem myszy.");
            }
            case "setportal" -> {
                if (!p.hasPermission("olicraftdungeons.admin")) { msg(p, "&cBrak uprawnień."); return true; }
                if (a.length < 2 || !validTier(a[1])) { msg(p, "&c/dungeon setportal <tier>"); return true; }
                Block b = p.getTargetBlockExact(6);
                if (b == null) { msg(p, "&cPatrz na blok, który ma być portalem."); return true; }
                String t = a[1].toUpperCase(Locale.ROOT);
                getConfig().set("portals." + t + ".world", b.getWorld().getName());
                getConfig().set("portals." + t + ".x", b.getX());
                getConfig().set("portals." + t + ".y", b.getY());
                getConfig().set("portals." + t + ".z", b.getZ());
                saveConfig(); portals.put(t, b.getLocation()); msg(p, "&aPortal " + t + " ustawiony.");
            }
            case "end" -> {
                if (!p.hasPermission("olicraftdungeons.admin")) { msg(p, "&cBrak uprawnień."); return true; }
                Run r = ownerRuns.get(p.getUniqueId());
                if (r == null) msg(p, "&cNie masz aktywnego lochu."); else cleanup(r, true);
            }
            case "list" -> {
                msg(p, "&ePoziomy: &fA, B, E, F, S, S+");
                msg(p, "&eKoszty i nagrody: &fplugins/OlicraftDungeons/config.yml");
            }
            default -> help(p);
        }
        return true;
    }

    private void help(CommandSender s) {
        msg(s, "&e/dungeon enter <tier> &7- rozpocznij własny loch");
        msg(s, "&e/dungeon invite <gracz> &7- zaproś do swojej instancji");
        msg(s, "&e/dungeon join <właściciel> &7- dołącz po zaproszeniu");
        msg(s, "&e/dungeon invade <właściciel> &7- najedź cudzy loch (PvP)");
        msg(s, "&e/dungeon accept &7- zaakceptuj zaproszenie");
        msg(s, "&e/dungeon leave &7- opuść loch");
        msg(s, "&e/dungeon coordinats &7- pokaż współrzędne portali");
        msg(s, "&e/dungeon givescroll <gracz> <tier> &7- daj zwój (admin)");
        msg(s, "&e/dungeon setportal <tier> &7- ustaw portal (admin)");
    }

    private void begin(Player p, String t, boolean fromPortal) {
        if (playerRuns.containsKey(p.getUniqueId())) { msg(p, "&cJuż jesteś w lochu."); return; }
        int slot = allocateSlot();
        if (slot < 0) { msg(p, "&cWszystkie instancje są zajęte. Spróbuj później."); return; }
        if (!charge(p, t, 100)) { occupiedSlots.remove(slot); return; }
        World w = Bukkit.getWorld(getConfig().getString("settings.instance-world", "world"));
        if (w == null) { occupiedSlots.remove(slot); msg(p, "&cNie znaleziono świata instancji."); return; }
        int spacing = getConfig().getInt("settings.instance-spacing", 80);
        int cols = 6;
        int x = getConfig().getInt("settings.instance-origin-x", 1000) + (slot % cols) * spacing;
        int z = getConfig().getInt("settings.instance-origin-z", 1000) + (slot / cols) * spacing;
        // Build the instance just above the local surface instead of at a fixed Y=200
        // (which made the dungeon float in the sky).
        int surfaceY = w.getHighestBlockYAt(x, z);
        int baseY = Math.min(w.getMaxHeight() - 12,
                Math.max(w.getMinHeight() + 8, surfaceY + getConfig().getInt("settings.instance-ground-clearance", 3)));
        Location center = new Location(w, x, baseY, z);
        Run r = new Run(p, t, slot, center);
        ownerRuns.put(p.getUniqueId(), r); playerRuns.put(p.getUniqueId(), r);
        buildArena(r);
        p.setGameMode(GameMode.ADVENTURE);
        p.teleport(center.clone().add(-15.5, 1, -30.5));
        msg(p, "&aRozpocząłeś loch &6" + t + "&a. Pokonaj fale i bossa!");
        spawnNextWave(r);
    }

    private int allocateSlot() {
        int max = getConfig().getInt("settings.max-instances", 24);
        for (int i=0;i<max;i++) if (occupiedSlots.add(i)) return i;
        return -1;
    }

    private void buildArena(Run r) {
        World w = r.center.getWorld();
        int cx = r.center.getBlockX(), cy = r.center.getBlockY(), cz = r.center.getBlockZ();

        // Eight connected chambers in a compact snake layout:
        // start -> up to six combat rooms -> boss room.
        // Each room is 23x15 blocks, with a 5-block-wide covered passage.
        int[][] grid = {
                {-15, -30}, // start
                { 15, -30}, // wave 1
                { 15, -10}, // wave 2
                {-15, -10}, // wave 3
                {-15,  10}, // wave 4
                { 15,  10}, // wave 5
                { 15,  30}, // wave 6
                {-15,  30}  // boss
        };
        List<Location> rooms = new ArrayList<>();
        for (int[] pos : grid) {
            Location room = new Location(w, cx + pos[0], cy, cz + pos[1]);
            rooms.add(room);
            buildDungeonRoom(room);
        }

        // Join each neighbouring room with a real, roofed passage.
        for (int i = 0; i < grid.length - 1; i++) {
            int x1 = grid[i][0], z1 = grid[i][1];
            int x2 = grid[i + 1][0], z2 = grid[i + 1][1];
            buildDungeonPassage(w, cx, cy, cz, x1, z1, x2, z2);
        }

        // Start-room marker; there are deliberately no chests in this room.
        w.getBlockAt(cx - 15, cy, cz - 30).setType(Material.GOLD_BLOCK, false);

        int waves = Math.max(1, Math.min(6, tier(r.tier).getInt("waves", 2)));
        for (int wave = 1; wave <= waves; wave++) {
            Location room = rooms.get(wave);
            r.waveRooms.add(room);
            Location chestLoc = room.clone().add(0, 0, 3);
            placeLockedChest(r, chestLoc, Material.CHEST, wave - 1);
            r.chests.add(chestLoc);
        }

        r.bossRoom = rooms.get(7);
        // Two copper chests in the boss chamber, both locked until the boss dies.
        for (int i = 0; i < 2; i++) {
            Location chestLoc = r.bossRoom.clone().add(i == 0 ? -5 : 5, 0, 3);
            placeLockedChest(r, chestLoc, Material.COPPER_CHEST, waves + i);
            r.chests.add(chestLoc);
        }
    }

    private void buildDungeonRoom(Location center) {
        World w = center.getWorld();
        int cx = center.getBlockX(), cy = center.getBlockY(), cz = center.getBlockZ();
        for (int x = -11; x <= 11; x++) {
            for (int z = -7; z <= 7; z++) {
                w.getBlockAt(cx + x, cy - 1, cz + z).setType(Material.DEEPSLATE_BRICKS, false);
                for (int y = 0; y <= 6; y++) {
                    boolean wall = Math.abs(x) == 11 || Math.abs(z) == 7;
                    if (wall) {
                        w.getBlockAt(cx + x, cy + y, cz + z)
                                .setType(Material.POLISHED_BLACKSTONE_BRICKS, false);
                    } else {
                        w.getBlockAt(cx + x, cy + y, cz + z).setType(Material.AIR, false);
                    }
                }
                w.getBlockAt(cx + x, cy + 7, cz + z).setType(Material.DEEPSLATE_TILES, false);
            }
        }
        // Lighting is recessed into the room corners, not placed in the walking path.
        for (int dx : new int[]{-9, 9}) {
            for (int dz : new int[]{-5, 5}) {
                w.getBlockAt(cx + dx, cy + 4, cz + dz).setType(Material.SOUL_LANTERN, false);
            }
        }
    }

    private void buildDungeonPassage(World w, int cx, int cy, int cz,
                                     int x1, int z1, int x2, int z2) {
        boolean horizontal = z1 == z2;
        int from = horizontal ? Math.min(x1, x2) + 12 : Math.min(z1, z2) + 8;
        int to = horizontal ? Math.max(x1, x2) - 12 : Math.max(z1, z2) - 8;
        int fixed = horizontal ? z1 : x1;

        for (int along = from; along <= to; along++) {
            for (int across = -2; across <= 2; across++) {
                int x = cx + (horizontal ? along : fixed + across);
                int z = cz + (horizontal ? fixed + across : along);
                w.getBlockAt(x, cy - 1, z).setType(Material.DEEPSLATE_BRICKS, false);
                for (int y = 0; y <= 4; y++) {
                    boolean side = Math.abs(across) == 2;
                    w.getBlockAt(x, cy + y, z).setType(side ? Material.POLISHED_BLACKSTONE_BRICKS : Material.AIR, false);
                }
                w.getBlockAt(x, cy + 5, z).setType(Material.DEEPSLATE_TILES, false);
            }
        }

        // Open a 5-wide, 5-high doorway at both ends of the passage.
        for (int across = -2; across <= 2; across++) {
            for (int y = 0; y <= 4; y++) {
                if (horizontal) {
                    int z = cz + fixed + across;
                    w.getBlockAt(cx + x1 + (x2 > x1 ? 11 : -11), cy + y, z).setType(Material.AIR, false);
                    w.getBlockAt(cx + x2 + (x1 > x2 ? 11 : -11), cy + y, z).setType(Material.AIR, false);
                } else {
                    int x = cx + fixed + across;
                    w.getBlockAt(x, cy + y, cz + z1 + (z2 > z1 ? 7 : -7)).setType(Material.AIR, false);
                    w.getBlockAt(x, cy + y, cz + z2 + (z1 > z2 ? 7 : -7)).setType(Material.AIR, false);
                }
            }
        }
    }

    private void placeLockedChest(Run r, Location loc, Material material, int index) {
        Block block = loc.getBlock();
        block.setType(material, false);
        if (block.getState() instanceof Container chest) {
            chest.getPersistentDataContainer().set(chestKey, PersistentDataType.STRING,
                    r.owner.toString() + ":" + r.slot + ":" + index);
            chest.update();
        }
    }

    private boolean charge(Player p, String t, int multiplierPercent) {
        ConfigurationSection cost = tier(t).getConfigurationSection("cost");
        if (cost == null) return true;
        Map<Material,Integer> need = new LinkedHashMap<>();
        for (String key : cost.getKeys(false)) {
            Material m = Material.matchMaterial(key);
            if (m == null) continue;
            need.put(m, (int)Math.ceil(cost.getInt(key)*multiplierPercent/100.0));
        }
        for (var e:need.entrySet()) if (count(p,e.getKey()) < e.getValue()) {
            msg(p, "&cBrakuje &f"+e.getValue()+"x "+e.getKey().name()+"&c."); return false;
        }
        need.forEach((m,n)->remove(p,m,n));
        return true;
    }
    private int count(Player p, Material m) {
        int n=0; for(ItemStack it:p.getInventory().getStorageContents()) if(it!=null&&it.getType()==m)n+=it.getAmount(); return n;
    }
    private void remove(Player p, Material m, int n) {
        for(int i=0;i<36&&n>0;i++){ ItemStack it=p.getInventory().getItem(i); if(it==null||it.getType()!=m)continue;
            int take=Math.min(n,it.getAmount()); it.setAmount(it.getAmount()-take); n-=take; if(it.getAmount()==0)p.getInventory().setItem(i,null); }
    }

    private void joinRun(Player p, Player owner, boolean invasion) {
        Run r=ownerRuns.get(owner.getUniqueId());
        if(r==null||r.finished){msg(p,"&cTen gracz nie ma aktywnego lochu.");return;}
        if(playerRuns.containsKey(p.getUniqueId())){msg(p,"&cJuż jesteś w lochu.");return;}
        int percent=invasion?100+getConfig().getInt("settings.invasion-extra-percent",50):100;
        if(!charge(p,r.tier,percent))return;
        r.members.add(p.getUniqueId()); if(invasion)r.invaders.add(p.getUniqueId());
        playerRuns.put(p.getUniqueId(),r);
        p.setGameMode(GameMode.ADVENTURE);
        p.teleport(r.center.clone().add(-15.5,1,-30.5));
        msg(p,invasion?"&cINWAZJA! PvP jest aktywne.":"&aDołączyłeś do lochu.");
        msg(owner,"&e"+p.getName()+(invasion?" &crozpoczął inwazję!":" &adołączył do lochu."));
        if(invasion) for(UUID id:r.members){Player member=Bukkit.getPlayer(id);if(member!=null)msg(member,"&cUwaga! Inwazja w lochu!");}
    }

    private void spawnNextWave(Run r) {
        if(r.finished)return;
        ConfigurationSection sec=tier(r.tier);
        r.wave++;
        int max=sec.getInt("waves",2);
        if(r.wave>max){spawnBoss(r);return;}
        EntityType type=entityType(sec.getString("mob"),EntityType.ZOMBIE);
        int count=sec.getInt("mobs-per-wave",4);
        Location waveRoom = r.waveRooms.get(Math.min(r.wave - 1, r.waveRooms.size() - 1));
        for(int i=0;i<count;i++){
            double angle=2*Math.PI*i/count;
            Location at=waveRoom.clone().add(Math.cos(angle)*5,1,Math.sin(angle)*3);
            LivingEntity mob=(LivingEntity)r.center.getWorld().spawnEntity(at,type);
            mob.setRemoveWhenFarAway(false);
            mob.setCustomName(c("&c"+r.tier+" &7- Fala "+r.wave));
            mob.getPersistentDataContainer().set(mobKey,PersistentDataType.STRING,r.owner.toString());
            r.mobs.add(mob.getUniqueId());
        }
        broadcast(r,"&cFala &f"+r.wave+"/"+max+"&c! Pokonaj wszystkie potwory.");
    }
    private void spawnBoss(Run r) {
        if(r.boss||r.finished)return;r.boss=true;
        ConfigurationSection sec=tier(r.tier);
        EntityType type=entityType(sec.getString("boss"),EntityType.HUSK);
        LivingEntity boss=(LivingEntity)r.center.getWorld().spawnEntity(r.bossRoom.clone().add(0,1,-2),type);
        boss.setCustomNameVisible(true);boss.setCustomName(c(sec.getString("boss-name","&cBoss")));
        var attr=boss.getAttribute(Attribute.MAX_HEALTH);
        if(attr!=null){attr.setBaseValue(sec.getDouble("boss-health",100));boss.setHealth(Math.min(attr.getValue(),attr.getBaseValue()));}
        boss.setRemoveWhenFarAway(false);
        boss.getPersistentDataContainer().set(mobKey,PersistentDataType.STRING,r.owner.toString());
        r.mobs.add(boss.getUniqueId());
        broadcast(r,"&4BOSS! &cPokonaj strażnika, aby odblokować skrzynie.");
    }
    private EntityType entityType(String s,EntityType fallback){try{return EntityType.valueOf(s.toUpperCase(Locale.ROOT));}catch(Exception e){return fallback;}}
    private void broadcast(Run r,String m){for(UUID id:r.members){Player p=Bukkit.getPlayer(id);if(p!=null)msg(p,m);}}

    @EventHandler public void onEntityTransform(EntityTransformEvent e) {
        String ownerId = e.getEntity().getPersistentDataContainer().get(mobKey, PersistentDataType.STRING);
        if (ownerId == null) return;
        Entity transformed = e.getTransformedEntity();
        transformed.getPersistentDataContainer().set(mobKey, PersistentDataType.STRING, ownerId);
        if (transformed instanceof LivingEntity living) living.setRemoveWhenFarAway(false);
        try {
            Run run = ownerRuns.get(UUID.fromString(ownerId));
            if (run != null) {
                run.mobs.remove(e.getEntity().getUniqueId());
                run.mobs.add(transformed.getUniqueId());
            }
        } catch (IllegalArgumentException ignored) {
            getLogger().warning("Invalid dungeon mob owner UUID during entity transform: " + ownerId);
        }
    }

    @EventHandler public void onMobDeath(EntityDeathEvent e) {
        String ownerId=e.getEntity().getPersistentDataContainer().get(mobKey,PersistentDataType.STRING);
        if(ownerId==null)return;
        UUID owner;try{owner=UUID.fromString(ownerId);}catch(Exception ex){return;}
        Run r=ownerRuns.get(owner);if(r==null)return;
        r.mobs.remove(e.getEntity().getUniqueId());e.getDrops().clear();e.setDroppedExp(0);
        if(r.mobs.isEmpty()){
            if(r.boss){
                Player killer=e.getEntity().getKiller();
                if(killer!=null&&r.members.contains(killer.getUniqueId()))giveReward(killer,tier(r.tier).getConfigurationSection("boss-reward"));
                unlockChests(r);
                broadcast(r,"&aBoss pokonany! Skrzynie zostały odblokowane.");
                // The run stays open for looting until owner exits or all members leave.
            } else {
                unlockNextChest(r);
                long delay=getConfig().getLong("settings.wave-delay-ticks",60);
                r.task=Bukkit.getScheduler().runTaskLater(this,()->spawnNextWave(r),delay);
            }
        }
    }

    private void unlockNextChest(Run r) {
        for (Location l : r.chests) {
            if (l.getBlock().getState() instanceof Container chest
                    && chest.getPersistentDataContainer().has(chestKey, PersistentDataType.STRING)) {
                chest.getPersistentDataContainer().remove(chestKey);
                chest.update();
                fillChest(chest.getInventory(), tier(r.tier).getConfigurationSection("reward"));
                broadcast(r, "&aPokój oczyszczony! Skrzynia została odblokowana.");
                return;
            }
        }
    }

    private void unlockChests(Run r) {
        int unlocked = 0;
        for(Location l:r.chests){
            if(l.getBlock().getState() instanceof Container chest
                    && chest.getPersistentDataContainer().has(chestKey, PersistentDataType.STRING)){
                chest.getPersistentDataContainer().remove(chestKey);
                chest.update();
                fillChest(chest.getInventory(),tier(r.tier).getConfigurationSection("boss-reward"));
                unlocked++;
            }
        }
    }
    private void fillChest(Inventory inv,ConfigurationSection rewards) {
        inv.clear();if(rewards==null)return;
        for(String key:rewards.getKeys(false)){
            List<Integer> range=rewards.getIntegerList(key);
            int min=range.size()>0?range.get(0):1,max=range.size()>1?range.get(1):min;
            int amount=min+random.nextInt(Math.max(1,max-min+1));
            if(amount<=0) continue;
            ItemStack reward = createRewardItem(key, amount);
            if(reward!=null) inv.addItem(reward);
        }
        // Randomize inventory slots.
        List<ItemStack> contents=new ArrayList<>();
        for(ItemStack it:inv.getContents())if(it!=null)contents.add(it);
        inv.clear();Collections.shuffle(contents);
        for(ItemStack it:contents){int slot=random.nextInt(inv.getSize());while(inv.getItem(slot)!=null)slot=(slot+1)%inv.getSize();inv.setItem(slot,it);}
    }

    private ItemStack createRewardItem(String key, int amount) {
        if (key.equalsIgnoreCase("DUNGEON_CORE")) {
            ItemStack core = new ItemStack(Material.NETHER_STAR, 1);
            ItemMeta coreMeta = core.getItemMeta();
            coreMeta.setDisplayName(c("&d&lRdzeń Władcy Lochu"));
            coreMeta.setLore(List.of(c("&7Unikalna nagroda z bossa S+."), c("&5Relikt Olicraft Dungeons")));
            coreMeta.getPersistentDataContainer().set(uniqueLootKey, PersistentDataType.BYTE, (byte) 1);
            core.setItemMeta(coreMeta);
            return core;
        }
        Material exactMaterial = Material.matchMaterial(key);
        if (exactMaterial != null) return new ItemStack(exactMaterial, amount);
        if (!key.startsWith("ENCHANTED_")) return null;
        String materialName = key.substring("ENCHANTED_".length());
        Material material = Material.matchMaterial(materialName);
        if (material == null) return null;
        ItemStack item = new ItemStack(material, 1);
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;
        int level = switch (materialName.startsWith("NETHERITE_") ? "S" : "BASE") {
            case "S" -> 5;
            default -> 3;
        };
        // Loot tables are tier-specific; infer enchant strength from material type.
        if (materialName.startsWith("NETHERITE_")) level = 5;
        else if (materialName.startsWith("DIAMOND_")) level = 4;
        else level = 2;
        if (materialName.endsWith("_SWORD") || materialName.endsWith("_AXE")) {
            addEnchant(meta, "sharpness", level);
            addEnchant(meta, "unbreaking", 3);
            if (materialName.endsWith("_SWORD")) addEnchant(meta, "looting", Math.min(3, level - 1));
        } else if (materialName.equals("BOW")) {
            addEnchant(meta, "power", 5);
            addEnchant(meta, "unbreaking", 3);
            addEnchant(meta, "flame", 1);
            addEnchant(meta, "punch", 2);
            addEnchant(meta, "infinity", 1);
        } else {
            addEnchant(meta, "protection", Math.min(4, level));
            addEnchant(meta, "unbreaking", 3);
            if (materialName.endsWith("_BOOTS")) addEnchant(meta, "feather_falling", 4);
        }
        meta.setDisplayName(c("&6Wyposażenie Lochu"));
        item.setItemMeta(meta);
        return item;
    }

    private void addEnchant(ItemMeta meta, String key, int level) {
        Enchantment enchantment = Enchantment.getByKey(NamespacedKey.minecraft(key));
        if (enchantment != null && level > 0) meta.addEnchant(enchantment, level, true);
    }

    private void giveReward(Player p,ConfigurationSection rewards) {
        if(rewards==null)return;
        for(String key:rewards.getKeys(false)){
            List<Integer> range=rewards.getIntegerList(key);
            int min=range.size()>0?range.get(0):1,max=range.size()>1?range.get(1):min;
            int n=min+random.nextInt(Math.max(1,max-min+1));
            if(n<=0) continue;
            ItemStack reward=createRewardItem(key,n);
            if(reward!=null) p.getInventory().addItem(reward);
        }
    }


    private List<String> tiers() { return List.of("A", "B", "E", "F", "S", "S+"); }

    private ItemStack menuItem(String tierName, boolean enabled, String loreLine) {
        Material mat = switch (tierName) {
            case "A" -> Material.IRON_INGOT;
            case "B" -> Material.GOLD_INGOT;
            case "E" -> Material.DIAMOND;
            case "F" -> Material.EMERALD;
            case "S" -> Material.NETHERITE_INGOT;
            default -> Material.NETHER_STAR;
        };
        ItemStack item = new ItemStack(enabled ? mat : Material.GRAY_DYE);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(c((enabled ? "&eDungeon " : "&8Dungeon ") + tierName));
        meta.setLore(Arrays.asList(c("&7Poziom trudności: &f" + tierName),
                c(loreLine == null ? "&7Kliknij, aby wybrać." : loreLine)));
        meta.getPersistentDataContainer().set(menuTierKey, PersistentDataType.STRING, tierName);
        item.setItemMeta(meta);
        return item;
    }

    private void openCoordinates(Player p) {
        Inventory inv = Bukkit.createInventory(null, 27, COORD_MENU);
        int[] slots = {10, 11, 12, 14, 15, 16};
        int index = 0;
        for (String t : tiers()) {
            Location portal = findPortalForTier(t);
            ItemStack item = menuItem(t, portal != null, portal == null ? "&cBrak aktywnego portalu." :
                    "&7Koordy: &f" + portal.getBlockX() + " " + portal.getBlockY() + " " + portal.getBlockZ());
            inv.setItem(slots[index++], item);
        }
        p.openInventory(inv);
    }

    private Location findPortalForTier(String t) {
        for (Map.Entry<Location, String> entry : generatedPortals.entrySet())
            if (entry.getValue().equals(t)) return entry.getKey();
        Location configured = portals.get(t);
        return configured;
    }

    private void openScrollMenu(Player p, String tierName) {
        Inventory inv = Bukkit.createInventory(null, 27, SCROLL_MENU);
        int[] slots = {10, 11, 12, 14, 15, 16};
        int index = 0;
        for (String t : tiers()) {
            boolean allowed = t.equals(tierName);
            ItemStack item = menuItem(t, allowed, allowed ? "&aTen poziom jest zapisany na zwoju." : "&8Ten poziom nie pasuje do zwoju.");
            inv.setItem(slots[index++], item);
        }
        p.openInventory(inv);
    }

    private ItemStack createScroll(String t) {
        ItemStack item = new ItemStack(Material.PAPER);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(c("&dZwój Lochu &f" + t));
        meta.setLore(List.of(c("&7Poziom: &f" + t), c("&ePPM, aby otworzyć menu lochów.")));
        meta.getPersistentDataContainer().set(scrollKey, PersistentDataType.STRING, t);
        item.setItemMeta(meta);
        return item;
    }

    private void spawnScrollChest() {
        if (Bukkit.getOnlinePlayers().isEmpty()) return;
        World world = Bukkit.getWorld(getConfig().getString("settings.spawn-world", "world"));
        if (world == null) world = Bukkit.getWorlds().get(0);
        Location spawn = world.getSpawnLocation();
        int radius = Math.max(5, getConfig().getInt("scrolls.spawn-radius", 35));
        for (int attempt = 0; attempt < 60; attempt++) {
            int x = spawn.getBlockX() + random.nextInt(radius * 2 + 1) - radius;
            int z = spawn.getBlockZ() + random.nextInt(radius * 2 + 1) - radius;
            int y = world.getHighestBlockYAt(x, z) + 1;
            Location chestLoc = new Location(world, x, y, z);
            if (!isSafeSurface(chestLoc) || !chestLoc.getBlock().getType().isAir()) continue;
            Block block = chestLoc.getBlock();
            block.setType(Material.CHEST, false);
            if (block.getState() instanceof Chest chest) {
                chest.getBlockInventory().clear();
                String[] all = {"A", "B", "E", "F", "S", "S+"};
                String tierName = all[random.nextInt(all.length)];
                chest.getBlockInventory().setItem(13, createScroll(tierName));
                chest.update();
                Bukkit.broadcastMessage(c("&8[&6Dungeons&8] &ePojawiła się skrzynia ze zwojem w pobliżu spawnu!"));
                return;
            }
        }
        getLogger().warning("Nie udało się znaleźć bezpiecznego miejsca na skrzynię ze zwojem.");
    }

    private boolean isSafeSurface(Location loc) {
        World w = loc.getWorld();
        if (w == null || loc.getBlockY() < w.getMinHeight() || loc.getBlockY() + 1 >= w.getMaxHeight()) return false;
        return loc.getBlock().isPassable()
                && loc.clone().add(0, 1, 0).getBlock().isPassable()
                && loc.clone().subtract(0, 1, 0).getBlock().getType().isSolid();
    }

    private void spawnGeneratedPortals() {
        if (Bukkit.getOnlinePlayers().isEmpty()) return;
        World world = Bukkit.getWorld(getConfig().getString("settings.portal-world", "world"));
        if (world == null) world = Bukkit.getWorlds().get(0);
        WorldBorder border = world.getWorldBorder();
        Location center = border.getCenter();
        double half = border.getSize() / 2.0 - 8;
        int count = Math.max(1, getConfig().getInt("portals.random-count", 3));
        List<String> all = tiers();
        for (int i = 0; i < count; i++) {
            boolean placed = false;
            for (int attempt = 0; attempt < 80 && !placed; attempt++) {
                int x = (int)Math.round(center.getX() + (random.nextDouble() * 2 - 1) * half);
                int z = (int)Math.round(center.getZ() + (random.nextDouble() * 2 - 1) * half);
                int y = world.getHighestBlockYAt(x, z) + 1;
                Location loc = new Location(world, x, y, z);
                if (!isSafeSurface(loc) || generatedPortals.containsKey(loc)) continue;
                // A compact, visible portal marker on the surface; right-click the crying obsidian.
                loc.getBlock().setType(Material.CRYING_OBSIDIAN, false);
                loc.clone().add(0, 1, 0).getBlock().setType(Material.PURPLE_STAINED_GLASS, false);
                String tierName = all.get(random.nextInt(all.size()));
                generatedPortals.put(loc, tierName);
                placed = true;
            }
        }
        if (!generatedPortals.isEmpty()) {
            Bukkit.broadcastMessage(c("&8[&6Dungeons&8] &dPojawiły się nowe portale do lochów! Użyj /dungeon coordinats."));
            if (portalExpiryTask != null) portalExpiryTask.cancel();
            long lifetime = Math.max(1, getConfig().getLong("portals.lifetime-minutes", 60));
            portalExpiryTask = Bukkit.getScheduler().runTaskLater(this, () -> {
                removeGeneratedPortals();
                if (!Bukkit.getOnlinePlayers().isEmpty()) spawnGeneratedPortals();
            }, lifetime * 60L * 20L);
        }
    }

    private void removeGeneratedPortals() {
        if (portalExpiryTask != null) {
            portalExpiryTask.cancel();
            portalExpiryTask = null;
        }
        for (Location loc : new HashSet<>(generatedPortals.keySet())) {
            if (loc.getBlock().getType() == Material.CRYING_OBSIDIAN) loc.getBlock().setType(Material.AIR, false);
            if (loc.clone().add(0, 1, 0).getBlock().getType() == Material.PURPLE_STAINED_GLASS)
                loc.clone().add(0, 1, 0).getBlock().setType(Material.AIR, false);
        }
        generatedPortals.clear();
    }

    @EventHandler public void onInventoryClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        String title = e.getView().getTitle();
        if (title.equals(COORD_MENU)) {
            e.setCancelled(true);
            ItemStack clicked = e.getCurrentItem();
            if (clicked == null || !clicked.hasItemMeta()) return;
            String t = clicked.getItemMeta().getPersistentDataContainer().get(menuTierKey, PersistentDataType.STRING);
            if (t == null) return;
            Location loc = findPortalForTier(t);
            if (loc == null) { msg(p, "&cBrak aktywnego portalu tego poziomu."); return; }
            p.closeInventory();
            p.teleport(loc.clone().add(0.5, 1, 0.5));
            msg(p, "&aTeleportowano do portalu Dungeon " + t + ".");
            return;
        }
        if (title.equals(SCROLL_MENU)) {
            e.setCancelled(true);
            ItemStack clicked = e.getCurrentItem();
            if (clicked == null || !clicked.hasItemMeta()) return;
            String t = clicked.getItemMeta().getPersistentDataContainer().get(menuTierKey, PersistentDataType.STRING);
            String allowed = scrollSelections.get(p.getUniqueId());
            if (t == null || allowed == null) return;
            if (!t.equals(allowed)) { msg(p, "&cTen zwój nie pozwala wejść do tego poziomu."); return; }
            p.closeInventory();
            scrollSelections.remove(p.getUniqueId());
            Run occupied = ownerRuns.values().stream().filter(r -> r.tier.equals(t) && !r.finished).findFirst().orElse(null);
            if (occupied != null) {
                openOccupiedConfirm(p, occupied);
            } else {
                begin(p, t, false);
                if (playerRuns.containsKey(p.getUniqueId())) consumeOneScroll(p, t);
            }
            return;
        }
        if (title.equals(CONFIRM_MENU)) {
            e.setCancelled(true);
            if (e.getSlot() == 11) {
                Run occupied = ownerRuns.values().stream().filter(r -> r.tier.equals(scrollSelections.get(p.getUniqueId())) && !r.finished).findFirst().orElse(null);
                if (occupied == null) { msg(p, "&cTen loch nie jest już zajęty."); return; }
                Player owner = Bukkit.getPlayer(occupied.owner);
                if (owner == null) { msg(p, "&cWłaściciel lochu jest offline."); return; }
                joinRun(p, owner, false);
                if (playerRuns.containsKey(p.getUniqueId())) consumeOneScroll(p, scrollSelections.get(p.getUniqueId()));
            }
            scrollSelections.remove(p.getUniqueId());
            p.closeInventory();
        }
    }

    private void openOccupiedConfirm(Player p, Run r) {
        scrollSelections.put(p.getUniqueId(), r.tier);
        Inventory inv = Bukkit.createInventory(null, 27, CONFIRM_MENU);
        ItemStack yes = new ItemStack(Material.LIME_WOOL);
        ItemMeta ym = yes.getItemMeta(); ym.setDisplayName(c("&aTAK — dołącz do Dungeon " + r.tier)); yes.setItemMeta(ym);
        ItemStack no = new ItemStack(Material.RED_WOOL);
        ItemMeta nm = no.getItemMeta(); nm.setDisplayName(c("&cNIE — anuluj")); no.setItemMeta(nm);
        inv.setItem(11, yes); inv.setItem(15, no);
        p.openInventory(inv);
    }

    private void consumeOneScroll(Player p, String requiredTier) {
        ItemStack offhand = p.getInventory().getItemInOffHand();
        if (offhand != null && offhand.hasItemMeta()) {
            String offhandTier = offhand.getItemMeta().getPersistentDataContainer().get(scrollKey, PersistentDataType.STRING);
            if (requiredTier != null && requiredTier.equals(offhandTier)) {
                if (offhand.getAmount() > 1) offhand.setAmount(offhand.getAmount() - 1);
                else p.getInventory().setItemInOffHand(null);
                return;
            }
        }
        for (int i = 0; i < 36; i++) {
            ItemStack it = p.getInventory().getItem(i);
            if (it == null || !it.hasItemMeta()) continue;
            String itemTier = it.getItemMeta().getPersistentDataContainer().get(scrollKey, PersistentDataType.STRING);
            if (itemTier != null && itemTier.equals(requiredTier)) {
                if (it.getAmount() > 1) it.setAmount(it.getAmount() - 1);
                else p.getInventory().setItem(i, null);
                return;
            }
        }
    }

    @EventHandler public void onPortal(PlayerInteractEvent e) {
        if (e.getAction() == Action.RIGHT_CLICK_AIR || e.getAction() == Action.RIGHT_CLICK_BLOCK) {
            ItemStack hand = e.getItem();
            if (hand != null && hand.hasItemMeta()) {
                String scrollTier = hand.getItemMeta().getPersistentDataContainer().get(scrollKey, PersistentDataType.STRING);
                if (scrollTier != null) {
                    e.setCancelled(true);
                    scrollSelections.put(e.getPlayer().getUniqueId(), scrollTier);
                    openScrollMenu(e.getPlayer(), scrollTier);
                    return;
                }
            }
        }
        if(e.getAction()!=Action.RIGHT_CLICK_BLOCK||e.getClickedBlock()==null)return;
        Location clicked = e.getClickedBlock().getLocation();
        String generatedTier = generatedPortals.get(clicked);
        if (generatedTier != null) {
            e.setCancelled(true);
            begin(e.getPlayer(), generatedTier, true);
            return;
        }
        for(String t:List.of("F","E","B","A","S","S+")){
            String path="portals."+t;
            if(!getConfig().contains(path+".world"))continue;
            World w=Bukkit.getWorld(getConfig().getString(path+".world"));
            if(w==null)continue;
            Location l=new Location(w,getConfig().getInt(path+".x"),getConfig().getInt(path+".y"),getConfig().getInt(path+".z"));
            if(l.getBlock().equals(e.getClickedBlock())){
                e.setCancelled(true);begin(e.getPlayer(),t,true);return;
            }
        }
    }

    @EventHandler public void onChestOpen(InventoryOpenEvent e) {
        if(!(e.getPlayer() instanceof Player p))return;
        InventoryHolder holder=e.getInventory().getHolder();
        if(!(holder instanceof Container chest))return;
        String token=chest.getPersistentDataContainer().get(chestKey,PersistentDataType.STRING);
        if(token==null)return;
        Run r=playerRuns.get(p.getUniqueId());
        if(r==null||!token.startsWith(r.owner.toString()+":"+r.slot+":")){
            e.setCancelled(true);msg(p,"&cTo nie jest skrzynia Twojego lochu.");return;
        }
        e.setCancelled(true);
        msg(p, "&cTa skrzynia jest jeszcze zamknięta. Pokonaj moby w pokoju!");
    }

    @EventHandler public void onPvp(EntityDamageByEntityEvent e) {
        if(!(e.getEntity() instanceof Player victim))return;
        Player attacker=null;
        if(e.getDamager() instanceof Player p)attacker=p;
        else if(e.getDamager() instanceof Projectile proj && proj.getShooter() instanceof Player p)attacker=p;
        if(attacker==null)return;
        Run vr=playerRuns.get(victim.getUniqueId()), ar=playerRuns.get(attacker.getUniqueId());
        if(vr==null&&ar==null)return;
        if(vr==null||ar==null||vr!=ar||!vr.invaders.contains(attacker.getUniqueId())&&!vr.invaders.contains(victim.getUniqueId())){
            e.setCancelled(true);return;
        }
        if(attacker.getUniqueId().equals(vr.owner)||victim.getUniqueId().equals(vr.owner)||vr.invaders.contains(attacker.getUniqueId())||vr.invaders.contains(victim.getUniqueId()))return;
        e.setCancelled(true);
    }

    @EventHandler public void onDeath(PlayerDeathEvent e) {
        Player p=e.getEntity();Run r=playerRuns.get(p.getUniqueId());if(r==null)return;
        dungeonDeaths.add(p.getUniqueId());
        e.setKeepInventory(false);e.setKeepLevel(false);
        // Full loot includes armor, offhand and storage; avoid duplicate vanilla armor drops.
        List<ItemStack> drops=new ArrayList<>();
        for(ItemStack it:p.getInventory().getContents())if(it!=null&&!it.getType().isAir())drops.add(it.clone());
        for(ItemStack it:p.getInventory().getArmorContents())if(it!=null&&!it.getType().isAir())drops.add(it.clone());
        ItemStack off=p.getInventory().getItemInOffHand();if(!off.getType().isAir())drops.add(off.clone());
        e.getDrops().clear();e.getDrops().addAll(drops);
        p.getInventory().clear();p.getInventory().setArmorContents(null);p.getInventory().setItemInOffHand(null);
        playerRuns.remove(p.getUniqueId());r.members.remove(p.getUniqueId());r.invaders.remove(p.getUniqueId());
        if(r.owner.equals(p.getUniqueId())){broadcast(r,"&cWłaściciel zginął. Instancja zostaje zamknięta.");cleanup(r,false);}
        else broadcast(r,"&c"+p.getName()+" zginął i stracił ekwipunek!");
    }

    @EventHandler public void onRespawn(PlayerRespawnEvent e) {
        if (dungeonDeaths.remove(e.getPlayer().getUniqueId())) {
            Bukkit.getScheduler().runTask(this, () -> e.getPlayer().setGameMode(GameMode.SURVIVAL));
        }
    }

    @EventHandler public void onJoin(PlayerJoinEvent e) {
        // If the server was empty at startup, create portals once the first player arrives.
        if (generatedPortals.isEmpty()) {
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!Bukkit.getOnlinePlayers().isEmpty() && generatedPortals.isEmpty()) spawnGeneratedPortals();
            }, 40L);
        }
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        Player p=e.getPlayer();
        Run r=playerRuns.remove(p.getUniqueId());
        if(r!=null){
            r.members.remove(p.getUniqueId());
            r.invaders.remove(p.getUniqueId());
            if(r.owner.equals(p.getUniqueId())) cleanup(r,false);
            teleportOut(p);
        }
    }
    @EventHandler public void onMove(PlayerMoveEvent e) {
        Run r=playerRuns.get(e.getPlayer().getUniqueId());if(r==null)return;
        if(e.getTo()==null)return;
        Location to = e.getTo();
        if (to.getWorld() != r.center.getWorld()
                || Math.abs(to.getX() - r.center.getX()) > 29
                || Math.abs(to.getZ() - r.center.getZ()) > 39
                || to.getY() < r.center.getY() - 2
                || to.getY() > r.center.getY() + 10) {
            e.setTo(e.getFrom());
            msg(e.getPlayer(), "&cNie możesz opuścić areny lochu.");
        }
    }

    private void teleportOut(Player p) {
        // Always return to the actual server world spawn. Never use fixed Y=80 coordinates:
        // those coordinates may be underground or inside terrain.
        World w = Bukkit.getWorld(getConfig().getString("settings.exit-world", "world"));
        if (w == null && !Bukkit.getWorlds().isEmpty()) w = Bukkit.getWorlds().get(0);
        if (w == null) return;
        Location spawn = w.getSpawnLocation();
        int x = spawn.getBlockX();
        int z = spawn.getBlockZ();
        int y = w.getHighestBlockYAt(x, z) + 1;
        Location safe = new Location(w, x + 0.5, y, z + 0.5, spawn.getYaw(), spawn.getPitch());

        // Search nearby surface blocks if the spawn column is obstructed.
        if (!safe.getBlock().isPassable() || !safe.clone().add(0, 1, 0).getBlock().isPassable()
                || !safe.clone().subtract(0, 1, 0).getBlock().getType().isSolid()) {
            Location found = null;
            for (int radius = 1; radius <= 8 && found == null; radius++) {
                for (int dx = -radius; dx <= radius && found == null; dx++) {
                    for (int dz = -radius; dz <= radius && found == null; dz++) {
                        int sx = x + dx, sz = z + dz;
                        int sy = w.getHighestBlockYAt(sx, sz) + 1;
                        Location candidate = new Location(w, sx + 0.5, sy, sz + 0.5, spawn.getYaw(), spawn.getPitch());
                        if (candidate.getBlock().isPassable()
                                && candidate.clone().add(0, 1, 0).getBlock().isPassable()
                                && candidate.clone().subtract(0, 1, 0).getBlock().getType().isSolid()) {
                            found = candidate;
                        }
                    }
                }
            }
            if (found != null) safe = found;
        }
        p.setGameMode(GameMode.SURVIVAL);
        p.teleport(safe);
    }
    private void cleanup(Run r,boolean teleport) {
        if(r.finished)return;r.finished=true;
        if(r.task!=null)r.task.cancel();
        for(UUID id:new HashSet<>(r.members)){
            Player p=Bukkit.getPlayer(id);playerRuns.remove(id);
            if(p!=null&&teleport)teleportOut(p);
        }
        for(UUID id:r.mobs){Entity ent=Bukkit.getEntity(id);if(ent!=null)ent.remove();}
        // Clear only generated arena volume; blocks are reset to air.
        World w=r.center.getWorld();int cx=r.center.getBlockX(),cy=r.center.getBlockY(),cz=r.center.getBlockZ();
        for (int x = -28; x <= 28; x++) {
            for (int z = -40; z <= 40; z++) {
                for (int y = -1; y <= 7; y++) {
                    w.getBlockAt(cx + x, cy + y, cz + z).setType(Material.AIR, false);
                }
            }
        }
        ownerRuns.remove(r.owner);occupiedSlots.remove(r.slot);r.members.clear();r.mobs.clear();
    }

    @Override public List<String> onTabComplete(CommandSender s,Command c,String a,String[] args) {
        if(args.length==1)return Arrays.asList("enter","invite","join","invade","accept","leave","setportal","givescroll","coordinats","reload","end","list");
        if(args.length==2&&args[0].equalsIgnoreCase("givescroll")) return Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
        if(args.length==2&&(args[0].equalsIgnoreCase("enter")||args[0].equalsIgnoreCase("setportal")))return Arrays.asList("A","B","E","F","S","S+");
        if(args.length==3&&args[0].equalsIgnoreCase("givescroll"))return Arrays.asList("A","B","E","F","S","S+");
        if(args.length==2&&List.of("invite","join","invade").contains(args[0].toLowerCase(Locale.ROOT)))return Bukkit.getOnlinePlayers().stream().map(Player::getName).toList();
        return Collections.emptyList();
    }
}
