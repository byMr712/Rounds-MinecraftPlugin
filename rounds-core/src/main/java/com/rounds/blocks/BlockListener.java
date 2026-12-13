package com.rounds.blocks;

import com.rounds.RoundsKeys;
import com.rounds.RoundsPlugin;
import com.rounds.bot.FakeBot;
import com.rounds.entity.RoundsEntities;
import com.rounds.item.GunItem;
import com.rounds.player.PlayerData;
import com.rounds.teams.TeamManager;
import com.rounds.teams.TeamManager.GameTeam;
import com.rounds.util.Messages;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

public class BlockListener implements Listener {

    private final RoundsPlugin plugin;
    private final File blocksFile;
    private final BlockStorage blockStorage;

    private static final Map<GameTeam, Material> TEAM_BLOCK_COLORS = Map.of(
        GameTeam.BLUE, Material.LIGHT_BLUE_WOOL,
        GameTeam.RED, Material.RED_WOOL,
        GameTeam.YELLOW, Material.YELLOW_WOOL,
        GameTeam.GREEN, Material.LIME_WOOL
    );

    private final Map<Location, GameTeam> joinBlocks = new HashMap<>();
    private final Set<Location> joinNoneBlocks = new HashSet<>();
    private final Set<Location> cdshootBlocks = new HashSet<>();
    private final Set<Location> endBlocks = new HashSet<>();
    private final Set<Location> jumpBlocks = new HashSet<>();
    private final Set<Location> upBlocks = new HashSet<>();
    private final Set<Long> jumpBlockKeys = new HashSet<>();
    private final Set<Long> upBlockKeys = new HashSet<>();
    private final Set<UUID> stepCooldown = new HashSet<>();
    private final Map<UUID, Long> jumpCooldown = new HashMap<>();
    private final Set<UUID> liftingPlayers = new HashSet<>();

    public void cleanupPlayer(UUID uuid) {
        if (uuid == null) return;
        stepCooldown.remove(uuid);
        jumpCooldown.remove(uuid);
        liftingPlayers.remove(uuid);
    }

    private Location jumpPos1;
    private Location jumpPos2;
    private Location upPos1;
    private Location upPos2;

    public BlockListener(RoundsPlugin plugin) {
        this.plugin = plugin;
        File worldDir = Bukkit.getWorlds().isEmpty() ? plugin.getDataFolder() : Bukkit.getWorlds().get(0).getWorldFolder();
        this.blocksFile = new File(worldDir, "rounds-blocks.yml");
        this.blockStorage = new BlockStorage(worldDir);
        File oldFile = new File(plugin.getDataFolder(), "placed-blocks.yml");
        if (oldFile.exists() && !blocksFile.exists()) {
            oldFile.renameTo(blocksFile);
        }
        loadBlocks();
    }

    public BlockStorage getBlockStorage() { return blockStorage; }
    public Set<GameTeam> getJoinBlockTeams() { return new HashSet<>(joinBlocks.values()); }
    public Map<Location, GameTeam> getJoinBlocks() { return Collections.unmodifiableMap(joinBlocks); }
    public Set<Location> getJumpBlocks() { return Collections.unmodifiableSet(jumpBlocks); }
    public Set<Location> getUpBlocks() { return Collections.unmodifiableSet(upBlocks); }

    public boolean isJumpBlock(Location loc) {
        if (loc == null || jumpBlockKeys.isEmpty()) return false;
        return jumpBlockKeys.contains(org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
    }

    public boolean isUpBlock(Location loc) {
        if (loc == null || upBlockKeys.isEmpty()) return false;
        return upBlockKeys.contains(org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
    }

    public boolean isLocationTouchingJumpBlock(Location loc) {
        if (loc == null || jumpBlockKeys.isEmpty()) return false;
        double minX = loc.getX() - 0.35;
        double maxX = loc.getX() + 0.35;
        double minZ = loc.getZ() - 0.35;
        double maxZ = loc.getZ() + 0.35;
        int y1 = (int) Math.floor(loc.getY() - 0.5);
        int y2 = (int) Math.floor(loc.getY() + 0.2);

        for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
            for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                for (int y = y1; y <= y2; y++) {
                    if (jumpBlockKeys.contains(org.bukkit.block.Block.getBlockKey(x, y, z))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public boolean isLocationTouchingUpBlock(Location loc) {
        if (loc == null || upBlockKeys.isEmpty()) return false;
        double minX = loc.getX() - 0.35;
        double maxX = loc.getX() + 0.35;
        double minZ = loc.getZ() - 0.35;
        double maxZ = loc.getZ() + 0.35;
        int y1 = (int) Math.floor(loc.getY() - 0.5);
        int y2 = (int) Math.floor(loc.getY() + 0.2);

        for (int x = (int) Math.floor(minX); x <= (int) Math.floor(maxX); x++) {
            for (int z = (int) Math.floor(minZ); z <= (int) Math.floor(maxZ); z++) {
                for (int y = y1; y <= y2; y++) {
                    if (upBlockKeys.contains(org.bukkit.block.Block.getBlockKey(x, y, z))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public void broadcastMapBlocks() {
        if (jumpBlocks.isEmpty() && upBlocks.isEmpty()) return;
        StringBuilder sb = new StringBuilder("[ROUNDS_MAP] JUMP:");
        for (Location loc : jumpBlocks) {
            String entry = loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ";";
            if (sb.length() + entry.length() > 1000) {
                plugin.getServer().broadcastMessage(sb.toString());
                sb = new StringBuilder("[ROUNDS_MAP] JUMP:");
            }
            sb.append(entry);
        }
        if (sb.length() > "[ROUNDS_MAP] JUMP:".length()) {
            plugin.getServer().broadcastMessage(sb.toString());
        }

        sb = new StringBuilder("[ROUNDS_MAP] UP:");
        for (Location loc : upBlocks) {
            String entry = loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ";";
            if (sb.length() + entry.length() > 1000) {
                plugin.getServer().broadcastMessage(sb.toString());
                sb = new StringBuilder("[ROUNDS_MAP] UP:");
            }
            sb.append(entry);
        }
        if (sb.length() > "[ROUNDS_MAP] UP:".length()) {
            plugin.getServer().broadcastMessage(sb.toString());
        }
    }

    public Location getJumpPos1() { return jumpPos1; }
    public Location getJumpPos2() { return jumpPos2; }
    public void setJumpPos1(Location loc) { jumpPos1 = loc.clone(); }
    public void setJumpPos2(Location loc) { jumpPos2 = loc.clone(); }

    public Set<Location> fillJumpBlocks() {
        Set<Location> filled = new HashSet<>();
        if (jumpPos1 == null || jumpPos2 == null) return filled;
        World world = jumpPos1.getWorld();
        if (world == null || jumpPos2.getWorld() != world) return filled;
        int x1 = Math.min(jumpPos1.getBlockX(), jumpPos2.getBlockX());
        int y1 = Math.min(jumpPos1.getBlockY(), jumpPos2.getBlockY());
        int z1 = Math.min(jumpPos1.getBlockZ(), jumpPos2.getBlockZ());
        int x2 = Math.max(jumpPos1.getBlockX(), jumpPos2.getBlockX());
        int y2 = Math.max(jumpPos1.getBlockY(), jumpPos2.getBlockY());
        int z2 = Math.max(jumpPos1.getBlockZ(), jumpPos2.getBlockZ());
        for (int x = x1; x <= x2; x++) {
            for (int y = y1; y <= y2; y++) {
                for (int z = z1; z <= z2; z++) {
                    Location loc = new Location(world, x, y, z);
                    loc.getBlock().setType(Material.COAL_BLOCK);
                    jumpBlocks.add(loc);
                    jumpBlockKeys.add(org.bukkit.block.Block.getBlockKey(x, y, z));
                    filled.add(loc);
                }
            }
        }
        saveBlocks();
        return filled;
    }

    public Location getUpPos1() { return upPos1; }
    public Location getUpPos2() { return upPos2; }
    public void setUpPos1(Location loc) { upPos1 = loc.clone(); }
    public void setUpPos2(Location loc) { upPos2 = loc.clone(); }

    public Set<Location> fillUpBlocks() {
        Set<Location> filled = new HashSet<>();
        if (upPos1 == null || upPos2 == null) return filled;
        World world = upPos1.getWorld();
        if (world == null || upPos2.getWorld() != world) return filled;
        int x1 = Math.min(upPos1.getBlockX(), upPos2.getBlockX());
        int y1 = Math.min(upPos1.getBlockY(), upPos2.getBlockY());
        int z1 = Math.min(upPos1.getBlockZ(), upPos2.getBlockZ());
        int x2 = Math.max(upPos1.getBlockX(), upPos2.getBlockX());
        int y2 = Math.max(upPos1.getBlockY(), upPos2.getBlockY());
        int z2 = Math.max(upPos1.getBlockZ(), upPos2.getBlockZ());
        for (int x = x1; x <= x2; x++) {
            for (int y = y1; y <= y2; y++) {
                for (int z = z1; z <= z2; z++) {
                    Location loc = new Location(world, x, y, z);
                    loc.getBlock().setType(Material.PURPLE_GLAZED_TERRACOTTA);
                    upBlocks.add(loc);
                    upBlockKeys.add(org.bukkit.block.Block.getBlockKey(x, y, z));
                    filled.add(loc);
                }
            }
        }
        saveBlocks();
        return filled;
    }

    private static List<String> loreLines(String key) {
        String raw = Messages.get(key);
        if (raw == null || raw.isEmpty() || raw.equals(key)) return Collections.emptyList();
        List<String> lines = new ArrayList<>();
        for (String line : raw.split("\\n")) {
            lines.add(line);
        }
        return lines;
    }

    private static void applyLore(ItemMeta meta, String key) {
        List<String> lore = loreLines(key);
        if (!lore.isEmpty()) {
            meta.setLore(lore);
        }
    }

    public static ItemStack createJoinBlock(GameTeam team) {
        Material mat = TEAM_BLOCK_COLORS.getOrDefault(team, Material.WHITE_WOOL);
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        String teamName = Messages.get("team." + team.name().toLowerCase());
        String adjGen = Messages.get("team.adj-gen-" + team.name().toLowerCase());
        meta.setDisplayName(team.getColor() + Messages.get("team.join-block", teamName, adjGen));
        applyLore(meta, "block.join-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.JOIN_BLOCK, PersistentDataType.STRING, team.name());
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createJoinBlockNone() {
        ItemStack item = new ItemStack(Material.WHITE_WOOL);
        ItemMeta meta = item.getItemMeta();
        String teamName = Messages.get("team.none");
        meta.setDisplayName(ChatColor.WHITE + Messages.get("team.join-block", teamName, teamName));
        applyLore(meta, "block.join-none-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.JOIN_BLOCK, PersistentDataType.STRING, "NONE");
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createStartBlock() {
        ItemStack item = new ItemStack(Material.IRON_BLOCK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.GRAY + Messages.get("block.start-block"));
        applyLore(meta, "block.start-block-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.CDSHOOT_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createEndBlock() {
        ItemStack item = new ItemStack(Material.REDSTONE_BLOCK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.RED + Messages.get("block.end-block"));
        applyLore(meta, "block.end-block-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.END_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createLobbyBlock() {
        ItemStack item = new ItemStack(Material.EMERALD_BLOCK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.GREEN + Messages.get("block.lobby-block"));
        applyLore(meta, "block.lobby-block-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.LOBBY_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createMapCenterBlock() {
        ItemStack item = new ItemStack(Material.DIAMOND_BLOCK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.AQUA + Messages.get("block.map-center"));
        applyLore(meta, "block.map-center-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.MAP_BLOCK, PersistentDataType.INTEGER, BlockStorage.DEFAULT_MAP_SIZE);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createMapBorderBlock() {
        ItemStack item = new ItemStack(Material.LAPIS_BLOCK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.BLUE + Messages.get("block.map-border"));
        applyLore(meta, "block.map-border-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.MAP_BORDER_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createSpawnBlock() {
        ItemStack item = new ItemStack(Material.OBSIDIAN);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.RED + Messages.get("block.spawn-block"));
        applyLore(meta, "block.spawn-block-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.SPAWN_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createJumpBlock() {
        ItemStack item = new ItemStack(Material.COAL_BLOCK);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.YELLOW + Messages.get("block.jump-block"));
        applyLore(meta, "block.jump-block-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.JUMP_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static ItemStack createUpBlock() {
        ItemStack item = new ItemStack(Material.PURPLE_GLAZED_TERRACOTTA);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.LIGHT_PURPLE + Messages.get("block.up-block"));
        applyLore(meta, "block.up-block-lore");
        meta.getPersistentDataContainer().set(RoundsKeys.UP_BLOCK, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    public static void giveAllBlocks(Player player) {
        for (GameTeam team : GameTeam.values()) {
            addItem64(player, createJoinBlock(team));
        }
        addItem64(player, createJoinBlockNone());
        addItem64(player, createStartBlock());
        addItem64(player, createEndBlock());
        addItem64(player, createLobbyBlock());
        addItem64(player, createMapCenterBlock());
        addItem64(player, createMapBorderBlock());
        addItem64(player, createSpawnBlock());
        addItem64(player, createJumpBlock());
        addItem64(player, createUpBlock());
    }

    private static void addItem64(Player player, ItemStack item) {
        item.setAmount(64);
        player.getInventory().addItem(item);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!event.hasChangedPosition()) return;

        Location to = event.getTo();
        if (to == null) return;

        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.SPECTATOR) return;

        int toX = to.getBlockX();
        int toY = to.getBlockY();
        int toZ = to.getBlockZ();
        long keyBelow = org.bukkit.block.Block.getBlockKey(toX, toY - 1, toZ);
        long keyAt = org.bukkit.block.Block.getBlockKey(toX, toY, toZ);

        // 1. Jump pad check (triggered whenever stepping/falling on it)
        if (isLocationTouchingJumpBlock(to) || jumpBlockKeys.contains(keyBelow) || jumpBlockKeys.contains(keyAt)) {
            handleJumpBlock(player);
        }

        // 2. Up block check
        if (isLocationTouchingUpBlock(to) || upBlockKeys.contains(keyBelow) || upBlockKeys.contains(keyAt)) {
            handleUpBlock(player);
        }

        // 3. For team join, start/end blocks, only check when changing block coordinates
        Location from = event.getFrom();
        if (from.getBlockX() == toX
                && from.getBlockY() == toY
                && from.getBlockZ() == toZ) return;

        Location locBelow = to.getBlock().getRelative(org.bukkit.block.BlockFace.DOWN).getLocation();
        Location locAt = to.getBlock().getLocation();
        Location loc = locBelow;
        boolean isNoneJoin = joinNoneBlocks.contains(locBelow) || joinNoneBlocks.contains(locAt);
        if (isNoneJoin) {
            if (stepCooldown.contains(player.getUniqueId())) return;
            stepCooldown.add(player.getUniqueId());
            Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> stepCooldown.remove(player.getUniqueId()), 20L);

            if (!player.hasPermission("rounds.join")) return;
            if (plugin.getGameManager().isGameStarted()
                    || plugin.getGameManager().isGameActive()) {
                player.sendMessage(ChatColor.RED + Messages.get("team.game-in-progress"));
                return;
            }
            if (plugin.getTeamManager().getPlayerTeam(player.getUniqueId()) == null) {
                return;
            }
            plugin.getTeamManager().leaveTeam(player.getUniqueId());
            PlayerData pdata = plugin.getPlayerDataManager().getData(player);
            if (pdata != null) {
                pdata.resetStats();
                pdata.resetAllCards();
            }
            plugin.getPlayerDataManager().clearPDC(player);
            plugin.getPlayerDataManager().removePlayerData(player.getUniqueId());
            plugin.getPlayerDataManager().removeActivePlayer(player.getUniqueId());
            plugin.getGameManager().applyTeamColor(player);
            plugin.getGameManager().buildScoreboard(player);
            plugin.getGameManager().updateScoreboard();
            com.rounds.hud.HudEngineCustomRealisation.refresh();
            String teamName = Messages.get("team.none");
            String msg = ChatColor.WHITE + "\u00A7l" + Messages.get("team.joined", teamName);
            player.sendActionBar(msg);
            player.getWorld().playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, SoundCategory.RECORDS, 0.7f, 1.5f);
            plugin.getGameManager().sendJoinPrompt(player);
            return;
        }

        GameTeam team = joinBlocks.get(loc);
        if (team == null) team = joinBlocks.get(locAt);
        if (team != null) {
            if (stepCooldown.contains(player.getUniqueId())) return;
            stepCooldown.add(player.getUniqueId());
            Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> stepCooldown.remove(player.getUniqueId()), 20L);

            if (!player.hasPermission("rounds.join")) return;
            com.rounds.game.GameManager gm = plugin.getGameManager();
            boolean inProgress = gm != null && (gm.isGameStarted() || gm.isGameActive());
            GameTeam currentTeam = plugin.getTeamManager().getPlayerTeam(player.getUniqueId());

            if (inProgress) {
                if (currentTeam != null) {
                    if (currentTeam == team) return;
                    player.sendMessage(ChatColor.GOLD + Messages.get("team.already-has-team"));
                    return;
                }
                UUID uuid = player.getUniqueId();
                boolean returning = plugin.getPlayerDataManager().isActive(uuid);
                plugin.getTeamManager().joinTeam(uuid, team);
                if (!returning) {
                    plugin.getPlayerDataManager().trackPlayer(uuid);
                    plugin.getPlayerDataManager().savePlayerFullData(uuid, team, null);
                }
                gm.ensureTeamSpawn(team);
                gm.markPendingCardJoiner(uuid, returning);
                gm.applyTeamColor(player);
                gm.buildScoreboard(player);
                gm.updateScoreboard();

                if (gm.getState() == com.rounds.game.GameManager.GameState.CARDS) {
                    Location spawn = gm.getTeamSpawns().get(team);
                    if (spawn == null) spawn = gm.getCurrentZoneCenter();
                    if (spawn != null) player.teleport(spawn);
                    gm.removeDeadPlayer(uuid);
                    plugin.getCardManager().openCardSelection(player, team);
                    player.setGameMode(GameMode.ADVENTURE);
                    player.setAllowFlight(false);
                    player.setFlying(false);
                    player.setInvulnerable(true);
                } else {
                    player.setGameMode(GameMode.SPECTATOR);
                    player.setInvulnerable(true);
                    Location spawn = gm.getTeamSpawns().get(team);
                    if (spawn == null) spawn = gm.getCurrentZoneCenter();
                    if (spawn != null) player.teleport(spawn);
                }
                String teamName = Messages.get("team." + team.name().toLowerCase());
                String msgKey = returning ? "team.restored-team" : "team.joined-team";
                player.sendMessage(ChatColor.GOLD + Messages.get(msgKey, team.getColor() + teamName));
                player.getWorld().playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, SoundCategory.RECORDS, 0.7f, 1.5f);
                return;
            }

            if (currentTeam == team) {
                return;
            }
            if (plugin.getTeamManager().joinTeam(player.getUniqueId(), team)) {
                PlayerData pdata = plugin.getPlayerDataManager().getData(player);
                if (pdata != null) {
                    pdata.resetStats();
                    pdata.resetAllCards();
                }
                plugin.getPlayerDataManager().clearPDC(player);
                plugin.getPlayerDataManager().removePlayerData(player.getUniqueId());
                plugin.getGameManager().applyTeamColor(player);
                plugin.getGameManager().buildScoreboard(player);
                String teamName = Messages.get("team." + team.name().toLowerCase());
                String msg = team.getColor() + "\u00A7l" + Messages.get("team.joined", teamName);
                player.sendActionBar(msg);
                player.getWorld().playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, SoundCategory.RECORDS, 0.7f, 1.5f);
            }
            return;
        }

        if (cdshootBlocks.contains(locBelow) || cdshootBlocks.contains(locAt)) {
            handleStartEndBlockStep(player, true);
        }

        if (endBlocks.contains(locBelow) || endBlocks.contains(locAt)) {
            handleStartEndBlockStep(player, false);
        }
    }

    private static final long JUMP_BLOCK_COOLDOWN_MS = 500;

    public void handleJumpBlock(Player player) {
        if (player.getGameMode() == GameMode.SPECTATOR) return;
        if (plugin.getGameManager().getState() == com.rounds.game.GameManager.GameState.CARDS) return;
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long last = jumpCooldown.get(uuid);
        if (last != null && now - last < JUMP_BLOCK_COOLDOWN_MS) return;
        jumpCooldown.put(uuid, now);

        // If player or bot has an active shield (raised prior to impact), damage is parried cleanly
        boolean parried = GunItem.isShieldActive(uuid);

        if (!parried) {
            try {
                double maxHp = player.getMaxHealth();
            double damage = maxHp * plugin.getRoundsConfig().getJumpBlockDamagePercent() / 100.0;
            double hpBefore = player.getHealth();
            player.setNoDamageTicks(0);
            player.damage(damage);
            if (!player.isInvulnerable() && player.getHealth() >= hpBefore && damage > 0.0 && !player.isDead()) {
                if (com.rounds.listener.LegendaryEffects.hasDecay(player.getUniqueId())) {
                    // Handled by LegendaryEffects.onDamage: damage converted to damage-over-time
                } else {
                    player.setHealth(Math.min(Math.max(0.0, hpBefore - damage), player.getMaxHealth()));
                }
            }
            RoundsEntities.applyHitRedEffects(player, player.getLocation().clone().add(0, -1, 0), player.getLocation());
            } catch (Throwable ignored) {}
        } else {
            player.getWorld().playSound(player.getLocation(), Sound.ITEM_SHIELD_BLOCK, SoundCategory.RECORDS, 0.7f, 1.2f);
        }

        plugin.getTelemetry().onJumpPad(player, parried);
        double launchHeight = plugin.getRoundsConfig().getJumpBlockLaunchHeight();
        float velocityY = (float) (launchHeight * 0.2);

        player.setFallDistance(0f);
        org.bukkit.util.Vector initV = player.getVelocity();
        initV.setY(Math.max(initV.getY(), velocityY));
        player.setVelocity(initV);

        com.rounds.bot.FakeBot bot = (plugin.getBotManager() != null) ? plugin.getBotManager().getBot(player.getName()) : null;
        if (bot != null) {
            bot.applyJumpPad(launchHeight);
        }

        new org.bukkit.scheduler.BukkitRunnable() {
            int ticks = 1;
            @Override
            public void run() {
                if (ticks >= 3 || !player.isOnline() || player.isDead()) {
                    cancel();
                    return;
                }
                org.bukkit.util.Vector v = player.getVelocity();
                v.setY(Math.max(v.getY(), velocityY));
                player.setVelocity(v);
                ticks++;
            }
        }.runTaskTimer(plugin, 1L, 1L);
        player.getWorld().playSound(player.getLocation(), Sound.ENTITY_PLAYER_ATTACK_CRIT, SoundCategory.RECORDS, 0.7f, 0.5f);
    }

    public void handleUpBlock(Player player) {
        if (player.getGameMode() == GameMode.SPECTATOR) return;
        if (plugin.getGameManager().getState() == com.rounds.game.GameManager.GameState.CARDS) return;
        if (liftingPlayers.contains(player.getUniqueId())) return;
        liftingPlayers.add(player.getUniqueId());
        double speed = plugin.getRoundsConfig().getUpBlockLiftSpeed();
        int duration = plugin.getRoundsConfig().getUpBlockDurationTicks();
        FakeBot bot = plugin.getBotManager() != null ? plugin.getBotManager().getBot(player.getName()) : null;

        new org.bukkit.scheduler.BukkitRunnable() {
            int ticks = 0;
            @Override
            public void run() {
                if (ticks >= duration || !player.isOnline() || player.isDead()) {
                    liftingPlayers.remove(player.getUniqueId());
                    cancel();
                    return;
                }
                if (bot != null) {
                    bot.applyUpBlock(speed);
                } else {
                    player.setVelocity(new org.bukkit.util.Vector(0, speed, 0));
                }
                ticks++;
            }
        }.runTaskTimer(plugin, 0L, 1L);
    }

    private void handleStartEndBlockStep(Player player, boolean start) {
        if (stepCooldown.contains(player.getUniqueId())) return;
        stepCooldown.add(player.getUniqueId());
        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> stepCooldown.remove(player.getUniqueId()), 20L);
        boolean admin = player.hasPermission("rounds.admin");
        if (!admin && !plugin.getRoundsConfig().isFreeplay()) return;
        com.rounds.game.GameManager gm = plugin.getGameManager();
        if (start) {
            if (gm.isGameStarted() || gm.isGameActive()) {
                player.sendMessage(ChatColor.RED + Messages.get("debug.game-already-started"));
                return;
            }
            gm.startGame();
            if (admin) player.sendMessage(ChatColor.GREEN + Messages.get("block.game-started-admin"));
        } else {
            if (!gm.isGameStarted()) {
                player.sendMessage(ChatColor.RED + Messages.get("debug.game-not-started"));
                return;
            }
            stopGameFromBlock(gm);
            if (admin) player.sendMessage(ChatColor.YELLOW + Messages.get("block.game-stopped-admin"));
        }
    }

    private void stopGameFromBlock(com.rounds.game.GameManager gm) {
        gm.stopGame();
        plugin.getTeamManager().clearAll();
        plugin.getPlayerDataManager().clearActivePlayers();
        gm.getStateManager().clear();
        Location lobbyLoc = blockStorage.getLobbyBlock();
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.getInventory().clear();
            var attr = p.getAttribute(org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH);
            if (attr != null) attr.setBaseValue(20);
            com.rounds.player.PlayerDataManager.syncPlayerScale(p, null);
            p.setHealth(20);
            p.setFoodLevel(20);
            p.setGameMode(GameMode.ADVENTURE);
            gm.clearCardEffects(p);
            if (lobbyLoc != null) {
                p.teleport(lobbyLoc.clone().add(0, 1, 0));
            }
        }
    }

    @EventHandler
    public void onBlockPlace(BlockPlaceEvent event) {
        if (plugin.getGameManager().isGameStarted()
                && !plugin.getGameManager().isParticipant(event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
            return;
        }
        ItemStack item = event.getItemInHand();
        if (!item.hasItemMeta()) return;
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return;
        org.bukkit.persistence.PersistentDataContainer pdc = meta.getPersistentDataContainer();
        Location loc = event.getBlock().getLocation();
        Player placer = event.getPlayer();

        String joinTeam = pdc.get(RoundsKeys.JOIN_BLOCK, PersistentDataType.STRING);
        if (joinTeam != null) {
            if (joinTeam.equalsIgnoreCase("NONE")) {
                joinNoneBlocks.add(loc);
                placer.sendMessage(ChatColor.GREEN + Messages.get("team.join-block", Messages.get("team.none"), Messages.get("team.none")));
                saveBlocks();
                return;
            }
            try {
                joinBlocks.put(loc, GameTeam.valueOf(joinTeam));
            } catch (IllegalArgumentException e) { return; }
            saveBlocks();
            return;
        }
        if (pdc.has(RoundsKeys.CDSHOOT_BLOCK, PersistentDataType.BYTE)) {
            cdshootBlocks.add(loc);
            saveBlocks();
            return;
        }
        if (pdc.has(RoundsKeys.LOBBY_BLOCK, PersistentDataType.BYTE)) {
            blockStorage.setLobbyBlock(loc);
            placer.sendMessage(ChatColor.GREEN + Messages.get("block.lobby-placed", loc.getBlockX() + ", " + loc.getBlockY() + ", " + loc.getBlockZ()));
            return;
        }
        Integer mapSize = pdc.get(RoundsKeys.MAP_BLOCK, PersistentDataType.INTEGER);
        if (mapSize != null) {
            blockStorage.addMapBlock(loc, mapSize);
            placer.sendMessage(ChatColor.GREEN + Messages.get("block.map-placed", mapSize));
            return;
        }
        if (pdc.has(RoundsKeys.MAP_BORDER_BLOCK, PersistentDataType.BYTE)) {
            blockStorage.addBorderBlock(loc);
            placer.sendMessage(ChatColor.BLUE + Messages.get("block.map-border-placed"));
            return;
        }
        if (pdc.has(RoundsKeys.SPAWN_BLOCK, PersistentDataType.BYTE)) {
            blockStorage.addSpawnBlock(loc);
            placer.sendMessage(ChatColor.GREEN + Messages.get("block.spawn-placed"));
            return;
        }
        if (pdc.has(RoundsKeys.JUMP_BLOCK, PersistentDataType.BYTE)) {
            jumpBlocks.add(loc);
            jumpBlockKeys.add(org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
            placer.sendMessage(ChatColor.GREEN + Messages.get("block.jump-placed"));
            saveBlocks();
            return;
        }
        if (pdc.has(RoundsKeys.UP_BLOCK, PersistentDataType.BYTE)) {
            upBlocks.add(loc);
            upBlockKeys.add(org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
            placer.sendMessage(ChatColor.GREEN + Messages.get("block.up-placed"));
            saveBlocks();
            return;
        }
        if (pdc.has(RoundsKeys.END_BLOCK, PersistentDataType.BYTE)) {
            endBlocks.add(loc);
            placer.sendMessage(ChatColor.GREEN + Messages.get("block.end-placed"));
            saveBlocks();
            return;
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (event.getCause() == BlockIgniteEvent.IgniteCause.LIGHTNING) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onBlockBreak(BlockBreakEvent event) {
        Location loc = event.getBlock().getLocation();
        long bKey = org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
        boolean removed = joinBlocks.remove(loc) != null;
        removed |= joinNoneBlocks.remove(loc);
        removed |= cdshootBlocks.remove(loc);
        removed |= endBlocks.remove(loc);
        if (jumpBlocks.remove(loc)) {
            jumpBlockKeys.remove(bKey);
            removed = true;
        }
        if (upBlocks.remove(loc)) {
            upBlockKeys.remove(bKey);
            removed = true;
        }
        if (blockStorage.getLobbyBlock() != null && blockStorage.getLobbyBlock().equals(loc)) {
            blockStorage.setLobbyBlock(null);
            removed = true;
        }
        removed |= blockStorage.removeMapBlock(loc);
        removed |= blockStorage.removeBorderBlock(loc);
        removed |= blockStorage.removeSpawnBlock(loc);
        if (removed) saveBlocks();
    }

    private void saveBlocks() {
        YamlConfiguration config = new YamlConfiguration();
        int i = 0;
        for (Map.Entry<Location, GameTeam> entry : joinBlocks.entrySet()) {
            String path = "join." + i;
            if (entry.getKey().getWorld() == null) { i++; continue; }
            config.set(path + ".world", entry.getKey().getWorld().getName());
            config.set(path + ".x", entry.getKey().getBlockX());
            config.set(path + ".y", entry.getKey().getBlockY());
            config.set(path + ".z", entry.getKey().getBlockZ());
            config.set(path + ".team", entry.getValue().name());
            i++;
        }
        i = 0;
        for (Location loc : cdshootBlocks) {
            String path = "cdshoot." + i;
            if (loc.getWorld() == null) { i++; continue; }
            config.set(path + ".world", loc.getWorld().getName());
            config.set(path + ".x", loc.getBlockX());
            config.set(path + ".y", loc.getBlockY());
            config.set(path + ".z", loc.getBlockZ());
            i++;
        }
        i = 0;
        for (Location loc : endBlocks) {
            String path = "end." + i;
            if (loc.getWorld() == null) { i++; continue; }
            config.set(path + ".world", loc.getWorld().getName());
            config.set(path + ".x", loc.getBlockX());
            config.set(path + ".y", loc.getBlockY());
            config.set(path + ".z", loc.getBlockZ());
            i++;
        }
        i = 0;
        for (Location loc : jumpBlocks) {
            String path = "jump." + i;
            if (loc.getWorld() == null) { i++; continue; }
            config.set(path + ".world", loc.getWorld().getName());
            config.set(path + ".x", loc.getBlockX());
            config.set(path + ".y", loc.getBlockY());
            config.set(path + ".z", loc.getBlockZ());
            i++;
        }
        i = 0;
        for (Location loc : upBlocks) {
            String path = "up." + i;
            if (loc.getWorld() == null) { i++; continue; }
            config.set(path + ".world", loc.getWorld().getName());
            config.set(path + ".x", loc.getBlockX());
            config.set(path + ".y", loc.getBlockY());
            config.set(path + ".z", loc.getBlockZ());
            i++;
        }
        i = 0;
        for (Location loc : joinNoneBlocks) {
            String path = "join_none." + i;
            if (loc.getWorld() == null) { i++; continue; }
            config.set(path + ".world", loc.getWorld().getName());
            config.set(path + ".x", loc.getBlockX());
            config.set(path + ".y", loc.getBlockY());
            config.set(path + ".z", loc.getBlockZ());
            i++;
        }
        try {
            config.save(blocksFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to save placed blocks: " + e.getMessage());
        }
    }

    private void loadBlocks() {
        if (!blocksFile.exists()) return;
        YamlConfiguration config = YamlConfiguration.loadConfiguration(blocksFile);

        var joinSection = config.getConfigurationSection("join");
        if (joinSection != null) {
            for (String key : joinSection.getKeys(false)) {
                try {
                    String world = joinSection.getString(key + ".world");
                    int x = joinSection.getInt(key + ".x");
                    int y = joinSection.getInt(key + ".y");
                    int z = joinSection.getInt(key + ".z");
                    String teamName = joinSection.getString(key + ".team");
                    if (world == null || teamName == null) continue;
                    World w = Bukkit.getWorld(world);
                    if (w == null) continue;
                    Location loc = new Location(w, x, y, z);
                    joinBlocks.put(loc, GameTeam.valueOf(teamName));
                } catch (Exception ignored) {}
            }
        }

        loadLocationSet(config, "cdshoot", cdshootBlocks);
        loadLocationSet(config, "end", endBlocks);
        loadLocationSet(config, "jump", jumpBlocks);
        loadLocationSet(config, "up", upBlocks);
        loadLocationSet(config, "join_none", joinNoneBlocks);
        syncBlockKeys();
    }

    public void reload() {
        joinBlocks.clear();
        joinNoneBlocks.clear();
        cdshootBlocks.clear();
        endBlocks.clear();
        jumpBlocks.clear();
        upBlocks.clear();
        jumpBlockKeys.clear();
        upBlockKeys.clear();
        loadBlocks();
        syncBlockKeys();
        if (blockStorage != null) {
            blockStorage.load();
        }
    }

    private void syncBlockKeys() {
        jumpBlockKeys.clear();
        for (Location loc : jumpBlocks) {
            jumpBlockKeys.add(org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
        }
        upBlockKeys.clear();
        for (Location loc : upBlocks) {
            upBlockKeys.add(org.bukkit.block.Block.getBlockKey(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ()));
        }
    }

    private void loadLocationSet(YamlConfiguration config, String sectionName, Set<Location> set) {
        var section = config.getConfigurationSection(sectionName);
        if (section == null) return;
        for (String key : section.getKeys(false)) {
            try {
                String world = section.getString(key + ".world");
                int x = section.getInt(key + ".x");
                int y = section.getInt(key + ".y");
                int z = section.getInt(key + ".z");
                if (world == null) continue;
                World w = Bukkit.getWorld(world);
                if (w == null) continue;
                set.add(new Location(w, x, y, z));
            } catch (Exception ignored) {}
        }
    }
}
