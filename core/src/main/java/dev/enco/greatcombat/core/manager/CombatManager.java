package dev.enco.greatcombat.core.manager;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import dev.enco.greatcombat.api.events.*;
import dev.enco.greatcombat.api.managers.ICombatManager;
import dev.enco.greatcombat.api.managers.IScoreboardManager;
import dev.enco.greatcombat.api.managers.ITaskManager;
import dev.enco.greatcombat.api.models.IUser;
import dev.enco.greatcombat.api.models.WrappedTask;
import dev.enco.greatcombat.core.config.ConfigManager;
import dev.enco.greatcombat.core.hits.HitsRegistry;
import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDamageEvent.DamageModifier;
import org.bukkit.plugin.PluginManager;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manager responsible for managing players combat state
 */
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class CombatManager implements ICombatManager {
    private final Map<UUID, IUser> playersInCombat = new ConcurrentHashMap<>();
    private final PluginManager pm = Bukkit.getPluginManager();
    private final IScoreboardManager scoreboardManager;
    private final ITaskManager taskManager;
    private final ConfigManager configManager;
    private final HitsRegistry hitsRegistry;

    /**
     * Stops all active combat modes
     */
    @Override
    public void stop() {
        for (IUser user : playersInCombat.values()) {
            user.deleteBossbar();
            scoreboardManager.resetScoreboard(user);
            WrappedTask<?> runnable = user.getRunnable();
            if (runnable != null) {
                runnable.cancel();
            }
        }
        playersInCombat.clear();
        hitsRegistry.clear();
    }

    public void stopAllCombat() {
        for (IUser user : List.copyOf(playersInCombat.values())) {
            if (taskManager.isFolia()) {
                taskManager.getEntityScheduler(user.asPlayer()).run(() -> stopCombat(user));
            } else {
                stopCombat(user);
            }
        }
    }

    /**
     * Checks if the player with the specified UUID is in combat
     *
     * @param uuid UUID of checkable player
     * @return true if player in combat, false otherwise
     */
    @Override
    public boolean isInCombat(@NotNull UUID uuid) {
        return playersInCombat.containsKey(uuid);
    }

    /**
     * Removes specified user from combat map
     *
     * @param user User that will be removed
     */
    @Override
    public void removeFromCombatMap(@NotNull IUser user) {
        this.playersInCombat.computeIfPresent(user.getPlayerUUID(), (id, current) -> current == user ? null : current);
    }

    /**
     * Gets User from combat map with the specified player UUID
     *
     * @param uuid player UUID
     * @return User or null if not in combat
     */
    @Override
    public IUser getUser(@NotNull UUID uuid) {
        return playersInCombat.get(uuid);
    }

    /**
     * Initiates combat between two players and calls appropriate combat events.
     *
     * @param damager player giving the damage
     * @param target  player receiving the damage
     */
    @Override
    public void startCombat(@NotNull Player damager, @NotNull Player target) {
        startCombat(damager, target, null);
    }

    public void startCombat(Player damager, Player target, EntityDamageByEntityEvent damageEvent) {
        UUID damagerUUID = damager.getUniqueId();
        UUID targetUUID = target.getUniqueId();
        if (damagerUUID.equals(targetUUID)) {
            return;
        }

        IUser damagerUser = playersInCombat.get(damagerUUID);
        IUser targetUser = playersInCombat.get(targetUUID);

        boolean isDamagerInCombat = damagerUser != null;
        boolean isTargetInCombat = targetUser != null;

        if (!isDamagerInCombat) {
            damagerUser = getOrCreateUser(damagerUUID);
        }
        if (!isTargetInCombat) {
            targetUser = getOrCreateUser(targetUUID);
        }

        boolean alreadyOpponents = damagerUser.containsOpponent(targetUser);

        if (!alreadyOpponents) {
            CombatPreStartEvent preStartEvent = new CombatPreStartEvent(damager, target);
            pm.callEvent(preStartEvent);
            if (preStartEvent.isCancelled()) {
                if (!isDamagerInCombat) {
                    removeFromCombatMap(damagerUser);
                }
                if (!isTargetInCombat) {
                    removeFromCombatMap(targetUser);
                }
                return;
            }
        }

        CombatDamageEvent event;

        if (alreadyOpponents) {
            event = new CombatContinueEvent(damagerUser, targetUser);
        } else if (!isDamagerInCombat && !isTargetInCombat) {
            event = new CombatStartEvent(damagerUser, targetUser);
        } else if (isDamagerInCombat && isTargetInCombat) {
            event = new CombatMergeEvent(damagerUser, targetUser);
        } else {
            event = new CombatJoinEvent(
                    damagerUser,
                    targetUser,
                    isTargetInCombat
            );
        }

        pm.callEvent(event);
        if (event.isCancelled()) {
            if (!isDamagerInCombat) {
                removeFromCombatMap(damagerUser);
            }
            if (!isTargetInCombat) {
                removeFromCombatMap(targetUser);
            }
            return;
        }
        String damagerName = damager.getName();
        String targetName = target.getName();
        double damage = 0;
        boolean melee = false;
        boolean critical = false;
        if (damageEvent != null) {
            // Absorption still takes damage even when the player's regular health stays intact.
            double absorbed = damageEvent.isApplicable(DamageModifier.ABSORPTION)
                    ? -damageEvent.getDamage(DamageModifier.ABSORPTION) : 0;
            damage = Math.min(damageEvent.getFinalDamage(), target.getHealth()) + absorbed;
            melee = damageEvent.getDamager() instanceof Player && damageEvent.getCause() == DamageCause.ENTITY_ATTACK;
            critical = damageEvent.isCritical();
        }
        int tick = Bukkit.getCurrentTick();
        synchronized (hitsRegistry) {
            if (getUser(damagerUUID) != damagerUser || getUser(targetUUID) != targetUser) {
                return;
            }
            hitsRegistry.link(damagerUUID, damagerName, targetUUID, targetName);
            if (damage > 0) {
                hitsRegistry.hit(damagerUUID, targetUUID, damage, critical, melee, tick);
            }
        }
    }

    /**
     * Starts combat for single player without precombat checks and events calls
     *
     * @param player player to start combat for
     * @apiNote This method don't call any events, use {@link #startCombat(Player, Player)} for 2 players instead
     */
    @Override
    public void startSingle(@NotNull Player player) {
        UUID playerUUID = player.getUniqueId();
        IUser user = getOrCreateUser(playerUUID);
        String name = player.getName();
        synchronized (hitsRegistry) {
            if (getUser(playerUUID) != user) {
                return;
            }
            hitsRegistry.begin(playerUUID, name);
        }
        user.refresh(System.currentTimeMillis());
    }

    /**
     * Gets existing user or creates new one if not found
     *
     * @param uuid player UUID
     * @return existing or new User
     */
    @Override
    public @NotNull IUser getOrCreateUser(@NotNull UUID uuid) {
        IUser user = getUser(uuid);
        if (user != null) {
            return user;
        }
        Player player = Bukkit.getPlayer(uuid);
        User u = new User(
                player,
                uuid,
                this,
                taskManager.getEntityScheduler(player),
                configManager,
                scoreboardManager,
                hitsRegistry
        );
        IUser existing = playersInCombat.putIfAbsent(uuid, u);
        return existing == null ? u : existing;
    }

    /**
     * Calls CombatEndEvent for specified user
     *
     * @param user User for whom combat ends
     */
    @Override
    public void stopCombat(@NotNull IUser user) {
        if (getUser(user.getPlayerUUID()) == user) {
            pm.callEvent(new CombatEndEvent(user));
        }
    }
}
