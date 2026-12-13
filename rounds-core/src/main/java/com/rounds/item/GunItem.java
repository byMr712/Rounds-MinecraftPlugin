package com.rounds.item;

import com.rounds.RoundsKeys;
import com.rounds.RoundsPlugin;
import com.rounds.entity.RoundsEntities;
import com.rounds.player.PlayerData;
import com.rounds.player.PlayerDataManager.GunCooldowns;
import com.rounds.util.Messages;
import com.rounds.teams.TeamManager.GameTeam;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.*;

public class GunItem implements Listener {

    // Максимум физических пуль на один выстрел: остальное — стеки репрезентативов.
    private static final int MAX_BULLET_REPRESENTATIVES = 20;

    private static RoundsPlugin plugin;
    private static GunItem instance;
    private static final Map<UUID, ReloadTask> reloadTasks = new HashMap<>();
    private static final Map<UUID, Long> shieldCooldowns = new HashMap<>();
    private static final Set<UUID> activeShields = new HashSet<>();
    private static final Map<UUID, Integer> activeShieldTokens = new HashMap<>();
    private static final Map<UUID, Integer> shieldCharges = new HashMap<>();
    private static final Set<UUID> silencedPlayers = new HashSet<>();
    private static final Set<UUID> reloadingPlayers = new HashSet<>();
    private static final Map<UUID, Integer> activeSawTasks = new HashMap<>();
    private static final Set<UUID> shotThisTick = new HashSet<>();
    private static final Set<UUID> partyLocked = new HashSet<>();
    private static final Map<UUID, Long> noPartyCooldowns = new HashMap<>();
    private static final Map<UUID, Long> homingBuffUntil = new HashMap<>();

    private static final double SHIELD_DURATION_TICKS = 20;
    private static final long SHIELD_COOLDOWN_MS = 10000;
    private static final long NO_PARTY_COOLDOWN_MS = 30000;
    private static final long NO_PARTY_LOCK_TICKS = 140;
    private static final double NO_PARTY_RADIUS = 5.0;

    /** Base reload duration in ticks. 70 ticks (3.5 s) is 30% faster than the previous 100 ticks. */
    public static final double BASE_RELOAD_TICKS = 70.0;

    public static void register(RoundsPlugin pl) {
        plugin = pl;
    }

    public static void setInstance(GunItem inst) {
        instance = inst;
    }

    public static GunItem getInstance() {
        return instance;
    }

    public static ItemStack createGunItem() {
        String materialName = (plugin != null && plugin.getRoundsConfig() != null)
                ? plugin.getRoundsConfig().getGunMaterial()
                : "STICK";
        Material mat;
        try {
            mat = Material.valueOf(materialName.toUpperCase());
        } catch (IllegalArgumentException e) {
            mat = Material.STICK;
        }
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.YELLOW + Messages.get("gun.name"));
        meta.setUnbreakable(true);
        List<String> lore = new ArrayList<>();
        lore.add(ChatColor.GRAY + Messages.get("gun.lore-1"));
        lore.add(ChatColor.GRAY + Messages.get("gun.lore-2"));
        meta.setLore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        meta.addAttributeModifier(Attribute.GENERIC_ATTACK_DAMAGE, new AttributeModifier(UUID.nameUUIDFromBytes("rounds_gun_damage".getBytes()), "rounds_gun_damage", 0.0, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlot.HAND));
        meta.getPersistentDataContainer().set(RoundsKeys.GUN, PersistentDataType.BYTE, (byte) 1);
        int customModelData = (plugin != null && plugin.getConfig() != null)
                ? plugin.getConfig().getInt("gun.custom-model-data", 1)
                : 1;
        if (customModelData > 0) {
            meta.setCustomModelData(customModelData);
        }
        item.setItemMeta(meta);
        return item;
    }

    public static Material getGunMaterial() {
        if (plugin != null && plugin.getRoundsConfig() != null) {
            try {
                return Material.valueOf(plugin.getRoundsConfig().getGunMaterial().toUpperCase());
            } catch (Exception ignored) {}
        }
        return Material.STICK;
    }

    public static boolean isGun(ItemStack item) {
        if (item == null || item.getType() != getGunMaterial()) return false;
        if (!item.hasItemMeta()) return false;
        PersistentDataContainer pdc = item.getItemMeta().getPersistentDataContainer();
        return pdc.has(RoundsKeys.GUN, PersistentDataType.BYTE);
    }

    public static ItemStack createShieldItem() {
        ItemStack item = new ItemStack(Material.SHIELD);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(ChatColor.AQUA + Messages.get("gun.shield-name"));
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
            try {
                meta.setUnbreakable(true);
            } catch (Throwable ignored) {}
            meta.getPersistentDataContainer().set(RoundsKeys.SHIELD, PersistentDataType.BYTE, (byte) 1);
            item.setItemMeta(meta);
        }
        return item;
    }

    public static boolean isShield(ItemStack item) {
        return item != null && item.getType() == Material.SHIELD;
    }

    public static int getMaxShieldCharges(UUID uuid) {
        if (plugin == null) return 1;
        PlayerData data = plugin.getPlayerDataManager().getData(uuid);
        if (data == null) return 1;
        return 1 + (int) Math.max(data.shieldCharge + data.doubleBlock, 0);
    }

    public static void initPlayerShield(Player player) {
        if (player == null || !player.isOnline()) return;
        UUID uuid = player.getUniqueId();
        int maxCharges = getMaxShieldCharges(uuid);
        shieldCharges.put(uuid, maxCharges);
        shieldCooldowns.remove(uuid);
        player.getInventory().setItemInOffHand(createShieldItem());
        player.setLevel(maxCharges);
        player.setExp(1.0f);
    }

    public static void resetPlayerHud(Player player) {
        if (player == null) return;
        if (isShield(player.getInventory().getItemInOffHand())) {
            player.getInventory().setItemInOffHand(null);
        }
        player.setLevel(0);
        player.setExp(0.0f);
    }

    @EventHandler
    public void onInteract(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (player.getGameMode() == GameMode.CREATIVE || player.getGameMode() == GameMode.SPECTATOR) return;

        if (event.getHand() == EquipmentSlot.OFF_HAND) {
            ItemStack offItem = player.getInventory().getItemInOffHand();
            if (isShield(offItem)) {
                event.setCancelled(true);
                if (plugin != null && plugin.getGameManager().getState() == com.rounds.game.GameManager.GameState.PLAYING) {
                    doBlock(player);
                }
            }
            return;
        }

        if (event.getHand() != EquipmentSlot.HAND) return;

        ItemStack item = player.getInventory().getItemInMainHand();
        if (!isGun(item)) return;

        Action action = event.getAction();

        if (action == Action.LEFT_CLICK_AIR || action == Action.LEFT_CLICK_BLOCK) {
            event.setCancelled(true);
            if (plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.PLAYING) return;
            if (plugin.getCardDisplay() != null && (plugin.getCardDisplay().hasActiveScene(player.getUniqueId())
                    || plugin.getCardDisplay().isCardClickRecent(player.getUniqueId()))) {
                return;
            }
            PlayerData pData = plugin.getPlayerDataManager().getData(player);
            if (pData != null) {
                double effectiveAtkSpeed = Math.max(1.0 + pData.atkSpeed, 0.2);
                double cooldownTicks = Math.max(pData.atks / effectiveAtkSpeed, 1);
                boolean isReload = isReloading(player.getUniqueId()) || reloadingPlayers.contains(player.getUniqueId());
                boolean canShootDuringReload = (pData.bloodCartridge > 0 || pData.overheat > 0);
                if (!GunCooldowns.canShoot(player.getUniqueId(), cooldownTicks) || (isReload && !canShootDuringReload)) {
                    if (!player.hasCooldown(item.getType())) {
                        long remMs = GunCooldowns.getRemainingMs(player.getUniqueId(), cooldownTicks);
                        int remTicks = (int) Math.ceil(remMs / 50.0);
                        if (remTicks > 0) player.setCooldown(item.getType(), remTicks);
                    }
                    return;
                }
            }
            shotThisTick.add(player.getUniqueId());
            doShoot(player);
        } else if (action == Action.RIGHT_CLICK_AIR || action == Action.RIGHT_CLICK_BLOCK) {
            event.setCancelled(true);
            if (plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.PLAYING) return;
            if (plugin.getCardDisplay() != null && plugin.getCardDisplay().hasActiveScene(player.getUniqueId())) {
                return;
            }
            doBlock(player);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerAnimation(org.bukkit.event.player.PlayerAnimationEvent event) {
        if (event.getAnimationType() != org.bukkit.event.player.PlayerAnimationType.ARM_SWING) return;
        Player player = event.getPlayer();
        ItemStack item = player.getInventory().getItemInMainHand();
        if (!isGun(item)) return;
        UUID uuid = player.getUniqueId();
        PlayerData data = plugin.getPlayerDataManager().getData(player);
        if (data == null) return;
        double effectiveAtkSpeed = Math.max(1.0 + data.atkSpeed, 0.2);
        double cooldownTicks = Math.max(data.atks / effectiveAtkSpeed, 1);
        boolean isReload = isReloading(uuid) || reloadingPlayers.contains(uuid);
        boolean canShootDuringReload = (data.bloodCartridge > 0 || data.overheat > 0);
        if (!GunCooldowns.canShoot(uuid, cooldownTicks) || (isReload && !canShootDuringReload)) {
            event.setCancelled(true);
            if (!player.hasCooldown(item.getType())) {
                long remMs = GunCooldowns.getRemainingMs(uuid, cooldownTicks);
                int remTicks = (int) Math.ceil(remMs / 50.0);
                if (remTicks > 0) player.setCooldown(item.getType(), remTicks);
            }
        }
    }

    public void doShoot(Player player) {
        if (!isGun(player.getInventory().getItemInMainHand())) {
            return;
        }
        UUID uuid = player.getUniqueId();

        if (silencedPlayers.contains(uuid)) {
            player.sendActionBar(ChatColor.RED + Messages.get("gun.silenced"));
            return;
        }

        PlayerData data = plugin.getPlayerDataManager().getData(player);
        if (data == null) {
            return;
        }
        double ammoBefore = data.ammo;
        double hpBeforeShot = player.getHealth();
        plugin.getTelemetry().onActionIntent(player, "shoot", "weapon");

        boolean isReload = isReloading(uuid) || reloadingPlayers.contains(uuid);
        boolean canShootDuringReload = (data.bloodCartridge > 0 || data.overheat > 0);
        if (isReload && !canShootDuringReload) {
            return;
        }

        boolean overheated = false;
        boolean bloodShot = false;
        if (data.ammo < 1.0 || isReload) {
            if (isReload && data.overheat > 0) {
                // Overheat: shoot during reload at HP cost only; never allow shooting without reload.
                overheated = true;
            } else if (isReload && data.bloodCartridge > 0) {
                double hpCostPercent = data.bloodCartridgeHpCost > 0 ? data.bloodCartridgeHpCost : 0.07;
                double cost = player.getHealth() * hpCostPercent;
                double newHp = player.getHealth() - cost;
                if (newHp > 0.5) {
                    player.setHealth(Math.max(0.5, newHp));
                    player.getWorld().playSound(player.getLocation(), Sound.ENTITY_PLAYER_HURT, SoundCategory.RECORDS, 0.7f, 1.4f);
                    player.getWorld().spawnParticle(Particle.CRIT, player.getEyeLocation(), 6, 0.2, 0.2, 0.2, 0.05);
                    bloodShot = true;
                } else {
                    if (!isReloading(uuid) && !reloadingPlayers.contains(uuid)) {
                        startReload(player, data);
                    }
                    return;
                }
            } else {
                if (!isReloading(uuid) && !reloadingPlayers.contains(uuid)) {
                    startReload(player, data);
                }
                return;
            }
        }

        double effectiveAtkSpeed = Math.max(1.0 + data.atkSpeed, 0.2);
        double cooldownTicks = Math.max(data.atks / effectiveAtkSpeed, 1);
        if (!GunCooldowns.canShoot(uuid, cooldownTicks)) {
            return;
        }

        int bulletCount = (int) Math.max(data.bullets, 1);
        Vector direction = player.getLocation().getDirection();
        final Location bulletOrigin = player.getEyeLocation();
        double speed = 3.0 * Math.max(data.bulletSpeed, com.rounds.DefaultStats.get().bulletSpeed * 0.3);
        Vector baseVel = direction.clone().normalize().multiply(speed);

        double dmgMult = bloodShot ? (1.0 + data.bloodCartridgeDmgBonus) : 1.0;
        long cohortId = RoundsEntities.nextCohortId();
        int reps = Math.min(bulletCount, MAX_BULLET_REPRESENTATIVES);
        int baseStack = bulletCount / reps;

        com.rounds.entity.Bullet primaryBullet = RoundsEntities.createBullet(
            player, bulletOrigin, baseVel, data, cohortId, baseStack, dmgMult
        );
        List<com.rounds.api.entity.RoundsBullet> initialBullets = new ArrayList<>();
        initialBullets.add(primaryBullet);

        var customData = plugin.getCustomDataManager() != null
            ? plugin.getCustomDataManager().getOrCreate(uuid)
            : new com.rounds.api.impl.CustomDataContainerImpl();

        com.rounds.api.event.RoundsWeaponShootEvent shootEvent = new com.rounds.api.event.RoundsWeaponShootEvent(
            player, primaryBullet, initialBullets, customData, bulletCount, 0.05
        );
        Bukkit.getPluginManager().callEvent(shootEvent);

        if (plugin.getRoundsService() != null) {
            for (com.rounds.api.card.CustomCard cc : plugin.getRoundsService().getRegisteredCards()) {
                try {
                    cc.onShoot(shootEvent);
                } catch (Throwable t) {
                    plugin.getLogger().warning("Error in onShoot for card " + cc.getKey() + ": " + t.getMessage());
                }
            }
        }

        if (shootEvent.isCancelled()) {
            return;
        }

        GunCooldowns.recordShot(uuid);
        player.setCooldown(player.getInventory().getItemInMainHand().getType(), Math.max(1, (int) Math.ceil(cooldownTicks)));
        com.rounds.stats.MatchStatsManager.recordShot(uuid);
        if (!bloodShot) {
            cancelReload(uuid);
        }
        data.executeTriggers(com.rounds.cards.CardTrigger.ON_SHOOT, player, null, 1.0);

        int configuredBulletCount = shootEvent.getBulletCount();
        reps = Math.min(configuredBulletCount, MAX_BULLET_REPRESENTATIVES);
        baseStack = configuredBulletCount / reps;
        int remainder = configuredBulletCount % reps;
        double spread = shootEvent.getSpread();
        double speedMultiplier = shootEvent.getSpeedMultiplier();
        var configurators = shootEvent.getBulletConfigurators();

        for (int i = 0; i < reps; i++) {
            Vector vel = direction.clone();
            vel.setX(vel.getX() + (Math.random() - 0.5) * spread);
            vel.setY(vel.getY() + (Math.random() - 0.5) * spread);
            vel.setZ(vel.getZ() + (Math.random() - 0.5) * spread);

            vel = vel.normalize().multiply(speed * speedMultiplier);

            int stackForBullet = baseStack + (i < remainder ? 1 : 0);
            com.rounds.entity.Bullet bullet;
            if (i == 0) {
                bullet = primaryBullet;
                bullet.setVelocity(vel);
            } else {
                bullet = RoundsEntities.createBullet(player, bulletOrigin, vel, data, cohortId, stackForBullet, dmgMult);
            }
            for (var conf : configurators) {
                try { conf.accept(bullet); } catch (Throwable ignored) {}
            }
            RoundsEntities.addBullet(bullet);
        }
        data.consumeEmpowerCharge();

        if (!overheated && !bloodShot) {
            data.ammo -= 1;
            if (data.ammo < 0) data.ammo = 0;
            if (data.ammo < 1.0 && !isReloading(uuid) && !reloadingPlayers.contains(uuid)) {
                startReload(player, data);
            }
        }
        if (data.hpCost > 0 && player.isOnline() && player.isValid()) {
            player.setNoDamageTicks(0);
            double cost = player.getMaxHealth() * data.hpCost;
            double newHp = player.getHealth() - cost;
            if (newHp > 0.5) {
                player.setHealth(newHp);
                try { player.playHurtAnimation(0.0f); } catch (Throwable ignored) {}
                RoundsEntities.showDamageVignette(player);
                player.getWorld().playSound(player.getLocation(), Sound.ENTITY_PLAYER_HURT, SoundCategory.RECORDS, 0.7f, 1.2f);
                player.getWorld().spawnParticle(Particle.CRIT, player.getEyeLocation(), 6, 0.2, 0.2, 0.2, 0.05);
            } else {
                player.setNoDamageTicks(0);
                player.damage(cost);
            }
        }
        if (overheated && player.isOnline() && player.isValid()) {
            player.setNoDamageTicks(0);
            double cost = player.getMaxHealth() * data.overheat;
            double newHp = player.getHealth() - cost;
            if (newHp > 0.5) {
                player.setHealth(newHp);
                try { player.playHurtAnimation(0.0f); } catch (Throwable ignored) {}
                RoundsEntities.showDamageVignette(player);
                player.getWorld().playSound(player.getLocation(), Sound.ENTITY_PLAYER_HURT, SoundCategory.RECORDS, 0.7f, 1.2f);
                player.getWorld().spawnParticle(Particle.LAVA, player.getEyeLocation(), 4, 0.2, 0.2, 0.2, 0.05);
            } else {
                player.setNoDamageTicks(0);
                player.damage(cost);
            }
        }
        if (!isReloading(uuid) && !reloadingPlayers.contains(uuid)) {
            player.sendActionBar(ChatColor.GRAY + Messages.get("gun.ammo-display", (int) data.ammo, (int) data.maxAmmo));
        }
        player.getWorld().playSound(bulletOrigin, Sound.ENTITY_FIREWORK_ROCKET_BLAST, SoundCategory.RECORDS, 0.7f, 1.5f);

        if (data.shieldsUp > 0 && data.ammo <= 0) {
            doBlock(player);
        }

        com.rounds.telemetry.GameplayRecorder.ShotTarget shotTarget = plugin.getTelemetry().resolveShotTarget(player);
        plugin.getTelemetry().onShot(player, shotTarget.entity(), shotTarget.source(), cohortId, ammoBefore, data.ammo, isReload,
                Math.max(0.0, hpBeforeShot - player.getHealth()), configuredBulletCount,
                String.valueOf(shootEvent.getSpread()));
        plugin.getTelemetry().onActionResult(player, "shoot", "success", "bullets=" + configuredBulletCount);
    }

    public void doBlock(Player player) {
        if (!isGun(player.getInventory().getItemInMainHand())) {
            return;
        }
        if (plugin != null && plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.PLAYING) {
            return;
        }
        UUID uuid = player.getUniqueId();

        if (silencedPlayers.contains(uuid)) {
            player.sendActionBar(ChatColor.RED + Messages.get("gun.silenced"));
            return;
        }

        if (partyLocked.contains(uuid)) {
            player.sendActionBar(ChatColor.RED + Messages.get("gun.party-locked"));
            return;
        }

        if (activeShields.contains(uuid)) {
            player.sendActionBar(ChatColor.YELLOW + Messages.get("gun.shield-active"));
            return;
        }

        PlayerData data = plugin.getPlayerDataManager().getData(uuid);
        plugin.getTelemetry().onActionIntent(player, "block", "shield");
        long actualCooldown = getActualShieldCooldownMs(plugin, data);

        Long lastUse = shieldCooldowns.get(uuid);
        long now = System.currentTimeMillis();
        int maxCharges = getMaxShieldCharges(uuid);
        int currentCharges = shieldCharges.getOrDefault(uuid, lastUse == null ? maxCharges : 0);

        if (lastUse != null && now - lastUse >= actualCooldown) {
            shieldCooldowns.remove(uuid);
            currentCharges = maxCharges;
            shieldCharges.put(uuid, maxCharges);
            lastUse = null;
        }

        if (currentCharges <= 0) {
            long remaining = (lastUse != null) ? (actualCooldown - (now - lastUse)) / 1000 + 1 : 1;
            player.sendActionBar(ChatColor.YELLOW + Messages.get("gun.shield-cooldown", remaining));
            return;
        }

        currentCharges--;
        shieldCharges.put(uuid, currentCharges);
        if (lastUse == null) {
            shieldCooldowns.put(uuid, now);
        }

        if (currentCharges <= 0) {
            player.getInventory().setItemInOffHand(null);
            player.setLevel(0);
            player.setExp(0.0f);
        } else {
            player.setLevel(currentCharges);
        }

        executeBlockPulse(player, data, false);

        if (data.echo > 0) {
            int echoCount = (int) Math.max(1, Math.round(data.echo));
            for (int i = 1; i <= echoCount; i++) {
                long delayTicks = 20L * i; // 1.0s (20 ticks)
                Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
                    if (!player.isOnline() || player.isDead()) return;
                    if (plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.PLAYING) return;
                    if (silencedPlayers.contains(uuid) || partyLocked.contains(uuid)) return;
                    executeBlockPulse(player, data, true);
                }, delayTicks);
            }
        }
    }

    public void executeBlockPulse(Player player, PlayerData data, boolean isEcho) {
        UUID uuid = player.getUniqueId();
        activeShields.add(uuid);
        if (data != null) data.shieldActive = true;
        int token = activeShieldTokens.merge(uuid, 1, Integer::sum);

        long shieldDuration = (plugin != null) ? plugin.getRoundsConfig().getShieldDurationTicks() : (long) SHIELD_DURATION_TICKS;
        if (data.shieldsUp > 0) {
            shieldDuration += (long) (data.shieldsUp * 20);
        }
        plugin.getTelemetry().onBlockStart(player, getShieldCharges(uuid), getActualShieldCooldownMs(data));
        plugin.getTelemetry().onActionResult(player, "block", "success", "shield");
        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
            if (activeShieldTokens.getOrDefault(uuid, 0) == token) {
                activeShields.remove(uuid);
                if (data != null) data.shieldActive = false;
                plugin.getTelemetry().onBlockEnd(player, "expired");
            }
        }, shieldDuration);

        if (data.noParty > 0) {
            long lastParty = noPartyCooldowns.getOrDefault(uuid, 0L);
            long nowMs = System.currentTimeMillis();
            long noPartyCd = (plugin != null) ? plugin.getRoundsConfig().getNoPartyCooldownMs() : NO_PARTY_COOLDOWN_MS;
            if (nowMs - lastParty >= noPartyCd) {
                noPartyCooldowns.put(uuid, nowMs);
                applyNoParty(player);
            }
        }

        if (data.empower > 0) {
            data.empowerCharge = 1;
        }

        if (data.homingOnBlock > 0) {
            homingBuffUntil.put(uuid, System.currentTimeMillis() + (long) (data.homingOnBlock * 1000L));
        }

        player.addPotionEffect(new org.bukkit.potion.PotionEffect(
            PotionEffectType.DAMAGE_RESISTANCE, 20, 255, true, false, false));

        if (data.bombOnBlock > 0) {
            Location bombCenter = player.getLocation();
            int bombCount = Math.max((int) data.bombOnBlock, 1);
            double bombDamage = data.getEffectiveDamage() * 0.3;
            for (int i = 0; i < bombCount; i++) {
                double angle = 2 * Math.PI * i / bombCount;
                Location bombLoc = bombCenter.clone().add(Math.cos(angle) * 3.0, 0.5, Math.sin(angle) * 3.0);
                RoundsEntities.spawnBomb(bombLoc, uuid, bombDamage);
            }
        }

        if (data.teleport > 0 && plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.ROUND_END && plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.GAME_END) {
            Location from = player.getLocation();
            Vector dir = from.getDirection().multiply(5.0);
            Location target = from.clone().add(dir);
            target.setY(target.getY() + 1.0);
            Block blockBelow = target.clone().subtract(0, 1, 0).getBlock();
            if (blockBelow.getType().isSolid()) {
                target.setY(blockBelow.getY() + 1.0);
            }
            if (!target.getBlock().getType().isSolid()) {
                player.teleport(target);
                player.setVelocity(new Vector(0, 0.3, 0));
            }
        }

        if (data.shieldCharge > 0) {
            Vector launchDir = player.getLocation().getDirection().multiply(1.5);
            player.setVelocity(player.getVelocity().add(launchDir));
        }

        if (data.tacticalReload > 0) {
            data.ammo = data.maxAmmo;
            cancelReload(uuid);
            GunCooldowns.clear(uuid);
        }

        Location blockLoc = player.getLocation();

        if (data.saw > 0) {
            Integer oldSawTaskId = activeSawTasks.remove(uuid);
            if (oldSawTaskId != null) {
                Bukkit.getScheduler().cancelTask(oldSawTaskId);
            }
            try {
                player.getWorld().playSound(player, "rounds:saw", SoundCategory.RECORDS, 0.7f, 1.0f);
            } catch (Throwable t) {
                try {
                    player.getWorld().playSound(blockLoc, "rounds:saw", SoundCategory.RECORDS, 0.7f, 1.0f);
                } catch (Throwable ignored) {
                    player.getWorld().playSound(blockLoc, Sound.ENTITY_IRON_GOLEM_ATTACK, SoundCategory.RECORDS, 0.7f, 0.5f);
                }
            }
            BukkitRunnable sawTask = new BukkitRunnable() {
                int ticks = 0;
                @Override
                public void run() {
                    Player p = plugin.getServer().getPlayer(uuid);
                    if (p == null || !p.isOnline() || p.isDead() || ticks >= 90) {
                        activeSawTasks.remove(uuid);
                        cancel();
                        stopSawSound();
                        return;
                    }
                    if (ticks > 0 && ticks % 52 == 0) {
                        try {
                            p.getWorld().playSound(p, "rounds:saw", SoundCategory.RECORDS, 0.7f, 1.0f);
                        } catch (Throwable t) {
                            try {
                                p.getWorld().playSound(p.getLocation(), "rounds:saw", SoundCategory.RECORDS, 0.7f, 1.0f);
                            } catch (Throwable ignored) {}
                        }
                    }
                    Location sawLoc = p.getLocation();
                    if (ticks % 5 == 0) {
                        for (Entity entity : sawLoc.getNearbyEntities(5.0, 5.0, 5.0)) {
                            if (entity instanceof LivingEntity target && !target.getUniqueId().equals(uuid)) {
                                if (target instanceof Player tp && tp.getGameMode() == GameMode.SPECTATOR) continue;
                                GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
                                GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(target.getUniqueId());
                                if (myTeam != null && targetTeam != null && myTeam != targetTeam) {
                                    target.damage(data.saw * 1.0);
                                }
                            }
                        }
                    }
                    sawLoc.getWorld().spawnParticle(Particle.FLAME, sawLoc.add(0, 1, 0),
                        10, 0.5, 0.5, 0.5, 0.02);
                    ticks++;
                }
            };
            sawTask.runTaskTimer(plugin, 0L, 1L);
            activeSawTasks.put(uuid, sawTask.getTaskId());
        }

        if (data.radiance > 0) {
            // Сияние: при блоке все враги в радиусе 8 блоков светятся 5 секунд ТОЛЬКО для блокирующего игрока.
            com.rounds.nms.NmsBridge bridge = plugin.getNmsBridge();
            for (Entity entity : blockLoc.getNearbyEntities(8.0, 8.0, 8.0)) {
                if (!(entity instanceof Player glowTarget) || glowTarget.getUniqueId().equals(uuid)) continue;
                if (glowTarget.getGameMode() == GameMode.SPECTATOR) continue;
                GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
                GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(glowTarget.getUniqueId());
                if (myTeam != null && targetTeam != null && myTeam != targetTeam) {
                    if (bridge != null) {
                        byte flags = plugin.getGameManager().getEntitySharedFlags(glowTarget, true);
                        bridge.sendEntityFlags(player, glowTarget, flags);
                        final UUID targetId = glowTarget.getUniqueId();
                        Bukkit.getScheduler().runTaskLater(plugin, () -> {
                            if (player.isOnline()) {
                                Player t = Bukkit.getPlayer(targetId);
                                if (t != null && t.isOnline()) {
                                    byte clearFlags = plugin.getGameManager().getEntitySharedFlags(t, t.hasPotionEffect(PotionEffectType.GLOWING));
                                    bridge.sendEntityFlags(player, t, clearFlags);
                                }
                            }
                        }, 100L);
                    } else {
                        glowTarget.addPotionEffect(new org.bukkit.potion.PotionEffect(
                            PotionEffectType.GLOWING, 100, 0));
                    }
                }
            }
            player.getWorld().playSound(blockLoc, Sound.BLOCK_BEACON_ACTIVATE, SoundCategory.RECORDS, 0.7f, 1.5f);
        }

        if (data.emp > 0) {
            for (Entity entity : blockLoc.getNearbyEntities(5.0, 5.0, 5.0)) {
                if (entity instanceof LivingEntity target && !target.getUniqueId().equals(uuid)) {
                    if (target instanceof Player tp && tp.getGameMode() == GameMode.SPECTATOR) continue;
                    GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
                    GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(target.getUniqueId());
                    if (myTeam != null && targetTeam != null && myTeam != targetTeam) {
                        target.addPotionEffect(new org.bukkit.potion.PotionEffect(
                            PotionEffectType.SLOW, 60, 2));
                    }
                }
            }
            Location empCenter = blockLoc.clone().add(0, 0.5, 0);
            empCenter.getWorld().spawnParticle(Particle.SMOKE_LARGE, empCenter,
                40, 2.5, 0.5, 2.5, 0.03);
            player.getWorld().playSound(blockLoc, Sound.BLOCK_BEACON_POWER_SELECT, SoundCategory.RECORDS, 0.7f, 0.5f);
        }

        if (data.shockwave > 0) {
            GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
            for (Entity entity : blockLoc.getNearbyEntities(5.0, 5.0, 5.0)) {
                if (entity instanceof LivingEntity target && !target.getUniqueId().equals(uuid)) {
                    if (target instanceof Player tp) {
                        if (tp.getGameMode() == GameMode.SPECTATOR) continue;
                        GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(tp.getUniqueId());
                        if (myTeam != null && targetTeam != null && myTeam == targetTeam) continue;
                    }
                    Vector push = target.getLocation().toVector()
                        .subtract(blockLoc.toVector());
                    if (push.lengthSquared() > 0.001) {
                        push.normalize().multiply(1.5);
                        push.setY(0.5);
                        Vector newVel = target.getVelocity().add(push);
                        if (Double.isFinite(newVel.getX()) && Double.isFinite(newVel.getY()) && Double.isFinite(newVel.getZ())) {
                            target.setVelocity(newVel);
                        }
                    }
                }
            }
            player.getWorld().playSound(blockLoc, Sound.ENTITY_PLAYER_ATTACK_KNOCKBACK, SoundCategory.RECORDS, 0.7f, 0.5f);
        }

        if (data.implode > 0) {
            GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
            for (Entity entity : blockLoc.getNearbyEntities(5.0, 5.0, 5.0)) {
                if (entity instanceof LivingEntity target && !target.getUniqueId().equals(uuid)) {
                    if (target instanceof Player tp) {
                        if (tp.getGameMode() == GameMode.SPECTATOR) continue;
                        GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(tp.getUniqueId());
                        if (myTeam != null && targetTeam != null && myTeam == targetTeam) continue;
                    }
                    Vector pull = blockLoc.toVector()
                        .subtract(target.getLocation().toVector());
                    if (pull.lengthSquared() > 0.001) {
                        pull.normalize().multiply(1.0);
                        pull.setY(0.3);
                        Vector newVel = target.getVelocity().add(pull);
                        if (Double.isFinite(newVel.getX()) && Double.isFinite(newVel.getY()) && Double.isFinite(newVel.getZ())) {
                            target.setVelocity(newVel);
                        }
                    }
                }
            }
            player.getWorld().playSound(blockLoc, Sound.ENTITY_ENDERMAN_TELEPORT, SoundCategory.RECORDS, 0.7f, 0.5f);
        }

        if (data.silence > 0) {
            for (Entity entity : blockLoc.getNearbyEntities(5.0, 5.0, 5.0)) {
                if (entity instanceof LivingEntity target && !target.getUniqueId().equals(uuid)) {
                    if (target instanceof Player tp && tp.getGameMode() == GameMode.SPECTATOR) continue;
                    GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
                    GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(target.getUniqueId());
                    if (myTeam != null && targetTeam != null && myTeam != targetTeam && target instanceof Player silenceTarget) {
                        silencePlayer(silenceTarget.getUniqueId());
                        activeShields.remove(silenceTarget.getUniqueId());
                        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> {
                            unsilencePlayer(silenceTarget.getUniqueId());
                        }, (long) (data.silence * 40));
                    }
                }
            }
            player.getWorld().playSound(blockLoc, Sound.BLOCK_GLASS_BREAK, SoundCategory.RECORDS, 0.7f, 2.0f);
        }

        if (data.overpower > 0) {
            double playerHP = player.getHealth();
            for (Entity entity : blockLoc.getNearbyEntities(5.0, 5.0, 5.0)) {
                if (entity instanceof LivingEntity target && !target.getUniqueId().equals(uuid)) {
                    if (target instanceof Player tp && tp.getGameMode() == GameMode.SPECTATOR) continue;
                    GameTeam myTeam = plugin.getTeamManager().getPlayerTeam(uuid);
                    GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(target.getUniqueId());
                    if (myTeam != null && targetTeam != null && myTeam != targetTeam) {
                        double dmg = playerHP * data.overpower * 0.15;
                        target.setNoDamageTicks(0);
                        target.damage(dmg);
                    }
                }
            }
            player.getWorld().playSound(blockLoc, Sound.ENTITY_WITHER_HURT, SoundCategory.RECORDS, 0.7f, 1.5f);
        }

        if (data.heal > 0) {
            player.addPotionEffect(new org.bukkit.potion.PotionEffect(
                PotionEffectType.REGENERATION, 100, 2));
        }

        boolean recallActivated = false;
        long recallRemaining = 0;
        if (!isEcho && data.temporalRecall > 0) {
            long nowRecall = System.currentTimeMillis();
            Long lastRecall = com.rounds.listener.LegendaryEffects.getRecallCooldown(uuid);
            if (lastRecall != null && nowRecall - lastRecall < 15000L) {
                recallRemaining = (15000L - (nowRecall - lastRecall)) / 1000 + 1;
            } else {
                recallActivated = com.rounds.listener.LegendaryEffects.tryTemporalRecall(player, data);
            }
        }

        if (isEcho) {
            player.getWorld().playSound(blockLoc, Sound.BLOCK_CONDUIT_ACTIVATE, SoundCategory.RECORDS, 0.7f, 1.8f);
            player.getWorld().playSound(blockLoc, Sound.BLOCK_ANVIL_PLACE, SoundCategory.RECORDS, 0.7f, 1.8f);
            player.getWorld().spawnParticle(Particle.SOUL_FIRE_FLAME, blockLoc.clone().add(0, 1.0, 0), 16, 0.4, 0.4, 0.4, 0.05);
            player.sendActionBar(ChatColor.AQUA + "✦ ECHO ✦ " + ChatColor.BLUE + Messages.get("gun.shield-activated"));
        } else {
            player.getWorld().playSound(blockLoc, Sound.BLOCK_ANVIL_PLACE, SoundCategory.RECORDS, 0.7f, 1.5f);
            if (recallActivated) {
                // Action bar and title already set by tryTemporalRecall
            } else if (recallRemaining > 0) {
                player.sendActionBar(ChatColor.YELLOW + Messages.get("card.recall-cooldown", recallRemaining)
                        + ChatColor.DARK_GRAY + " | " + ChatColor.BLUE + Messages.get("gun.shield-activated"));
            } else {
                player.sendActionBar(ChatColor.BLUE + Messages.get("gun.shield-activated"));
            }
        }
        data.executeTriggers(com.rounds.cards.CardTrigger.ON_SHIELD_BLOCK, player, null, 1.0);
    }

    @EventHandler
    public void onDrop(PlayerDropItemEvent event) {
        ItemStack item = event.getItemDrop().getItemStack();
        if (isGun(item)) {
            event.setCancelled(true);
            Player player = event.getPlayer();
            if (plugin.getGameManager().getState() != com.rounds.game.GameManager.GameState.PLAYING) return;
            UUID uuid = player.getUniqueId();
            if (silencedPlayers.contains(uuid) || partyLocked.contains(uuid)) return;
            PlayerData data = plugin.getPlayerDataManager().getData(player);
            if (data == null || isReloading(uuid)) return;
            if (data.ammo < data.maxAmmo) {
                startReload(player, data);
            } else {
                player.sendActionBar(ChatColor.GRAY + Messages.get("gun.ammo-display", (int) data.ammo, (int) data.maxAmmo));
            }
            return;
        }
        if (isShield(item)) {
            event.setCancelled(true);
            return;
        }
        return;
    }


    @EventHandler(priority = EventPriority.HIGHEST)
    public void onSwapHandItems(PlayerSwapHandItemsEvent event) {
        Player player = event.getPlayer();
        ItemStack main = player.getInventory().getItemInMainHand();
        ItemStack off = player.getInventory().getItemInOffHand();
        if (isGun(main) || isGun(off) || isShield(main) || isShield(off)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getClick() == ClickType.SWAP_OFFHAND
                || event.getSlot() == 40 || event.getRawSlot() == 45) {
            event.setCancelled(true);
            return;
        }
        if (event.getCurrentItem() != null && (isGun(event.getCurrentItem()) || isShield(event.getCurrentItem()))) {
            if (event.getClick() == ClickType.DROP
                    || event.getClick() == ClickType.CONTROL_DROP
                    || isShield(event.getCurrentItem())) {
                event.setCancelled(true);
                return;
            }
        }
        if (event.getCursor() != null && (isGun(event.getCursor()) || isShield(event.getCursor()))) {
            if (event.getSlot() == -999 || isShield(event.getCursor())) {
                event.setCancelled(true);
                return;
            }
        }
    }

    public void startReload(Player player, PlayerData data) {
        UUID uuid = player.getUniqueId();
        if (partyLocked.contains(uuid)) {
            player.sendActionBar(ChatColor.RED + Messages.get("gun.party-locked"));
            return;
        }
        if (isReloading(uuid)) {
            return;
        }
        cancelReload(uuid);
        reloadingPlayers.add(uuid);
        // Крупная пуля замедляет перезарядку: +30% за каждую выбранную карту.
        double bigPenalty = data.bigBullet > 0 ? 1.0 + 0.3 * data.bigBullet : 1.0;
        double reloadDurationTicks = Math.max(
                BASE_RELOAD_TICKS * (1.0 - Math.min(data.reloadSpeed, 0.95)) * (1.0 + data.atksReload * 0.1) * bigPenalty, 4);

        ReloadTask task = new ReloadTask(player, data, (int) reloadDurationTicks);
        reloadTasks.put(uuid, task);
        plugin.getTelemetry().onActionIntent(player, "reload", "weapon");
        plugin.getTelemetry().onReloadStart(player, (int) reloadDurationTicks);
        task.start();
    }

    public static void cancelReload(UUID uuid) {
        reloadingPlayers.remove(uuid);
        ReloadTask task = reloadTasks.remove(uuid);
        if (task != null) task.cancel();
    }

    public static void clearPlayer(UUID uuid) {
        cancelReload(uuid);
        shieldCooldowns.remove(uuid);
        activeShields.remove(uuid);
        activeShieldTokens.remove(uuid);
        shieldCharges.remove(uuid);
        silencedPlayers.remove(uuid);
        Integer sawTaskId = activeSawTasks.remove(uuid);
        if (sawTaskId != null) {
            Bukkit.getScheduler().cancelTask(sawTaskId);
            stopSawSound();
        }
        shotThisTick.remove(uuid);
        partyLocked.remove(uuid);
        noPartyCooldowns.remove(uuid);
        homingBuffUntil.remove(uuid);
        Player p = Bukkit.getPlayer(uuid);
        if (p != null) resetPlayerHud(p);
    }

    public static boolean isReloading(UUID uuid) {
        ReloadTask task = reloadTasks.get(uuid);
        return task != null && task.isRunning();
    }

    public static boolean isShieldActive(UUID uuid) {
        return activeShields.contains(uuid);
    }

    public static boolean isSawActive(UUID uuid) {
        return activeSawTasks.containsKey(uuid);
    }

    public static long getActualShieldCooldownMs(PlayerData data) {
        return getActualShieldCooldownMs(plugin, data);
    }

    public static long getActualShieldCooldownMs(RoundsPlugin plugin, PlayerData data) {
        long baseCd = (plugin != null && plugin.getRoundsConfig() != null)
                ? plugin.getRoundsConfig().getShieldCooldownMs()
                : SHIELD_COOLDOWN_MS;
        if (data == null) return baseCd;
        double mult = data.blockCdMult > 0 ? data.blockCdMult : Math.max(0.05, 1.0 + data.blockCd);
        if (data.shieldCooldown > 0) {
            mult = Math.max(0.05, mult - data.shieldCooldown * 0.1);
        }
        return Math.max(500L, (long) (baseCd * mult));
    }

    public static double getShieldDurationSeconds(PlayerData data) {
        return getShieldDurationSeconds(plugin, data);
    }

    public static double getShieldDurationSeconds(RoundsPlugin plugin, PlayerData data) {
        long durationTicks = (plugin != null && plugin.getRoundsConfig() != null)
                ? plugin.getRoundsConfig().getShieldDurationTicks()
                : (long) SHIELD_DURATION_TICKS;
        if (data != null && data.shieldsUp > 0) {
            durationTicks += (long) (data.shieldsUp * 20);
        }
        return durationTicks / 20.0;
    }

    public static int getShieldCharges(UUID uuid) {
        return shieldCharges.getOrDefault(uuid, getMaxShieldCharges(uuid));
    }

    public static double getAttackCooldownSeconds(PlayerData data) {
        if (data == null) return 1.0;
        double effectiveAtkSpeed = Math.max(1.0 + data.atkSpeed, 0.2);
        double cooldownTicks = Math.max(data.atks / effectiveAtkSpeed, 1);
        return cooldownTicks / 20.0;
    }

    public static double getReloadDurationSeconds(PlayerData data) {
        if (data == null) return BASE_RELOAD_TICKS / 20.0;
        double bigPenalty = data.bigBullet > 0 ? 1.0 + 0.3 * data.bigBullet : 1.0;
        double reloadDurationTicks = Math.max(
                BASE_RELOAD_TICKS * (1.0 - Math.min(data.reloadSpeed, 0.95)) * (1.0 + data.atksReload * 0.1) * bigPenalty, 4);
        return reloadDurationTicks / 20.0;
    }

    public static boolean canBlock(UUID uuid, com.rounds.player.PlayerData data) {
        if (silencedPlayers.contains(uuid) || activeShields.contains(uuid)) return false;
        long actualCooldown = getActualShieldCooldownMs(plugin, data);
        Long lastUse = shieldCooldowns.get(uuid);
        int maxCharges = (data != null) ? 1 + (int) Math.max(data.shieldCharge + data.doubleBlock, 0) : 1;
        int currentCharges = shieldCharges.getOrDefault(uuid, lastUse == null ? maxCharges : 0);
        return currentCharges > 0 || lastUse == null || (System.currentTimeMillis() - lastUse >= actualCooldown);
    }

    public static void silencePlayer(UUID uuid) { silencedPlayers.add(uuid); }
    public static void unsilencePlayer(UUID uuid) { silencedPlayers.remove(uuid); }
    public static boolean isSilenced(UUID uuid) { return silencedPlayers.contains(uuid); }

    private static final double HOMING_BUFF_STRENGTH = 1.0;

    public static double getBonusHoming(UUID uuid) {
        Long until = homingBuffUntil.get(uuid);
        if (until == null) return 0;
        if (System.currentTimeMillis() >= until) {
            homingBuffUntil.remove(uuid);
            return 0;
        }
        return HOMING_BUFF_STRENGTH;
    }

    private void applyNoParty(Player player) {
        UUID casterId = player.getUniqueId();
        GameTeam casterTeam = plugin.getTeamManager().getPlayerTeam(casterId);
        Location center = player.getLocation();
        int locked = 0;

        double radius = (plugin != null) ? plugin.getRoundsConfig().getNoPartyRadius() : NO_PARTY_RADIUS;
        for (Entity entity : center.getNearbyEntities(radius, radius, radius)) {
            if (!(entity instanceof Player target)) continue;
            if (target.getUniqueId().equals(casterId)) continue;
            if (target.getGameMode() == GameMode.SPECTATOR) continue;
            GameTeam targetTeam = plugin.getTeamManager().getPlayerTeam(target.getUniqueId());
            if (casterTeam != null && targetTeam != null && casterTeam == targetTeam) continue;
            partyLockPlayer(target.getUniqueId(), NO_PARTY_LOCK_TICKS);
            target.sendActionBar(ChatColor.RED + Messages.get("gun.party-locked"));
            locked++;
        }

        if (locked > 0) {
            player.getWorld().playSound(center, Sound.BLOCK_GLASS_BREAK, SoundCategory.RECORDS, 0.7f, 0.6f);
        }
    }

    public static boolean isPartyLocked(UUID uuid) {
        return partyLocked.contains(uuid);
    }

    public static void partyLockPlayer(UUID uuid, long durationTicks) {
        partyLocked.add(uuid);
        cancelReload(uuid);
        Bukkit.getScheduler().scheduleSyncDelayedTask(plugin, () -> partyLocked.remove(uuid), durationTicks);
    }

    public static void resetBlockCooldown(UUID uuid) {
        shieldCooldowns.remove(uuid);
        int maxCharges = getMaxShieldCharges(uuid);
        shieldCharges.put(uuid, maxCharges);
        Player p = Bukkit.getPlayer(uuid);
        if (p != null && p.isOnline() && plugin != null && plugin.getGameManager().getState() == com.rounds.game.GameManager.GameState.PLAYING) {
            p.setLevel(maxCharges);
            p.setExp(1.0f);
            p.getInventory().setItemInOffHand(createShieldItem());
            p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, SoundCategory.PLAYERS, 0.6f, 1.8f);
        }
    }

    public static void resetShieldActive(UUID uuid) {
        activeShields.remove(uuid);
        activeShieldTokens.remove(uuid);
    }

    public static void resetRoundState() {
        for (ReloadTask task : new ArrayList<>(reloadTasks.values())) {
            task.cancel();
        }
        reloadTasks.clear();
        reloadingPlayers.clear();
        for (int sawTaskId : new ArrayList<>(activeSawTasks.values())) {
            Bukkit.getScheduler().cancelTask(sawTaskId);
        }
        activeSawTasks.clear();
        stopSawSound();
        activeShields.clear();
        activeShieldTokens.clear();
        shieldCooldowns.clear();
        shieldCharges.clear();
        silencedPlayers.clear();
        shotThisTick.clear();
        partyLocked.clear();
        noPartyCooldowns.clear();
        if (Bukkit.getServer() != null) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                resetPlayerHud(p);
            }
        }
    }

    public static void tickShields() {
        if (plugin == null) return;
        long now = System.currentTimeMillis();
        for (Player p : plugin.getServer().getOnlinePlayers()) {
            if (!p.isValid() || p.isDead() || p.getGameMode() == GameMode.SPECTATOR) continue;
            if (plugin.getTeamManager().getPlayerTeam(p.getUniqueId()) == null) continue;
            tickPlayerShield(p, now);
        }
    }

    private static void tickPlayerShield(Player player, long now) {
        UUID uuid = player.getUniqueId();
        PlayerData data = plugin.getPlayerDataManager().getData(uuid);
        if (data == null) return;

        int maxCharges = getMaxShieldCharges(uuid);
        Long lastUse = shieldCooldowns.get(uuid);

        if (lastUse == null) {
            int curCharges = shieldCharges.getOrDefault(uuid, maxCharges);
            if (curCharges > 0) {
                if (!isShield(player.getInventory().getItemInOffHand())) {
                    player.getInventory().setItemInOffHand(createShieldItem());
                }
                if (player.getLevel() != curCharges) {
                    player.setLevel(curCharges);
                }
                if (player.getExp() < 0.999f) {
                    player.setExp(1.0f);
                }
            }
            return;
        }

        long actualCooldown = getActualShieldCooldownMs(plugin, data);
        long elapsed = now - lastUse;

        if (elapsed < actualCooldown) {
            float progress = (float) Math.min(1.0, Math.max(0.0, (double) elapsed / (double) Math.max(actualCooldown, 100L)));
            player.setExp(progress);
            int curCharges = shieldCharges.getOrDefault(uuid, 0);
            if (curCharges <= 0) {
                if (isShield(player.getInventory().getItemInOffHand())) {
                    player.getInventory().setItemInOffHand(null);
                }
                if (player.getLevel() != 0) {
                    player.setLevel(0);
                }
            } else {
                if (!isShield(player.getInventory().getItemInOffHand())) {
                    player.getInventory().setItemInOffHand(createShieldItem());
                }
                if (player.getLevel() != curCharges) {
                    player.setLevel(curCharges);
                }
            }
        } else {
            shieldCooldowns.remove(uuid);
            shieldCharges.put(uuid, maxCharges);
            player.setLevel(maxCharges);
            player.setExp(1.0f);
            player.getInventory().setItemInOffHand(createShieldItem());
            player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, SoundCategory.PLAYERS, 0.6f, 1.8f);
        }
    }

    private static void stopSawSound() {
        if (activeSawTasks.isEmpty() && Bukkit.getServer() != null) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                try {
                    p.stopSound("rounds:saw", SoundCategory.RECORDS);
                } catch (Throwable ignored) {}
            }
        }
    }

    public static boolean consumeShotThisTick(UUID uuid) {
        return shotThisTick.remove(uuid);
    }

    public static class ReloadTask {
        private final UUID uuid;
        private final PlayerData data;
        private final int totalTicks;
        private int currentTick = 0;
        private int taskId = -1;
        private boolean running = false;
        private boolean completed = false;

        ReloadTask(Player player, PlayerData data, int totalTicks) {
            this.uuid = player.getUniqueId();
            this.data = data;
            this.totalTicks = totalTicks;
        }

        void start() {
            running = true;
            taskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(plugin, () -> {
                Player player = Bukkit.getPlayer(uuid);
                if (player == null || !player.isOnline() || !running) {
                    cancel();
                    return;
                }

                currentTick++;
                double remSec = (totalTicks - currentTick) / 20.0;
                String remStr = (remSec >= 10.0) ? ((int) Math.ceil(remSec) + "s") : String.format(java.util.Locale.US, "%.1fs", Math.max(0.1, remSec));
                int progress = (int) ((currentTick / (double) totalTicks) * 10);

                StringBuilder bar = new StringBuilder(ChatColor.RED + "[");
                for (int i = 0; i < 10; i++) {
                    bar.append(i < progress ? ChatColor.GREEN + "|" : ChatColor.GRAY + "|");
                }
                bar.append(ChatColor.RED + "] ");

                if (currentTick >= totalTicks) {
                    data.maxAmmo = Math.max(data.maxAmmo, 1);
                    data.ammo = data.maxAmmo;
                    data.executeTriggers(com.rounds.cards.CardTrigger.ON_RELOAD, player, null, 1.0);
                    reloadingPlayers.remove(uuid);
                    reloadTasks.remove(uuid);
                    GunCooldowns.clear(uuid);
                    player.sendActionBar(ChatColor.GREEN + Messages.get("gun.reloaded", (int) data.ammo));
                    player.playSound(player.getLocation(), Sound.ITEM_CROSSBOW_LOADING_END, SoundCategory.RECORDS, 0.7f, 1.2f);
                    plugin.getTelemetry().onReloadEnd(player);
                    plugin.getTelemetry().onActionResult(player, "reload", "success", "ammo=" + (int) data.ammo);
                    completed = true;
                    cancel();
                    return;
                }

                player.sendActionBar(bar.toString() + ChatColor.YELLOW + Messages.get("gun.reloading") + " " + ChatColor.GRAY + remStr);
            }, 0L, 1L);
        }

        void cancel() {
            if (running && !completed) {
                Player player = Bukkit.getPlayer(uuid);
                if (player != null) plugin.getTelemetry().onReloadCancel(player, "cancelled");
            }
            running = false;
            reloadingPlayers.remove(uuid);
            reloadTasks.remove(uuid);
            if (taskId != -1) {
                Bukkit.getScheduler().cancelTask(taskId);
                taskId = -1;
            }
        }

        boolean isRunning() {
            return running;
        }
    }
}
