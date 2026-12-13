package com.rounds.telemetry;

import com.rounds.RoundsPlugin;
import com.rounds.item.GunItem;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

/**
 * Captures the final damage pipeline and connection lifecycle without changing
 * any gameplay semantics. The listener is always registered; the recorder
 * itself is disabled by default and does no work in that state.
 */
public final class TelemetryListener implements Listener {

    private final RoundsPlugin plugin;

    public TelemetryListener(RoundsPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        GameplayRecorder recorder = plugin.getTelemetry();
        if (recorder == null || !recorder.isActive()) return;

        double hpBefore = victim.getHealth();
        double damage = Math.max(0.0, event.getFinalDamage());
        double hpAfter = Math.max(0.0, hpBefore - damage);
        Entity attacker = null;
        if (event instanceof EntityDamageByEntityEvent byEntity) {
            attacker = byEntity.getDamager();
            if (attacker instanceof Projectile projectile && projectile.getShooter() instanceof Entity shooter) {
                attacker = shooter;
            }
        }
        boolean blocked = GunItem.isShieldActive(victim.getUniqueId());
        boolean saved = com.rounds.listener.LegendaryEffects.wasRecentlySaved(victim.getUniqueId());
        recorder.onDamageTaken(victim, attacker, event.getCause().name(), damage, hpBefore, hpAfter, blocked, saved);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        GameplayRecorder recorder = plugin.getTelemetry();
        if (recorder != null) recorder.onQuit(event.getPlayer());
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        GameplayRecorder recorder = plugin.getTelemetry();
        if (recorder != null) recorder.onJoin(event.getPlayer());
    }
}
