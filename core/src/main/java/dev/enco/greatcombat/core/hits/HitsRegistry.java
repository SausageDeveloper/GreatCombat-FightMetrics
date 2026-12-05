package dev.enco.greatcombat.core.hits;

import com.google.inject.Singleton;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Singleton
public class HitsRegistry {
    private final Map<UUID, Fight> activeFights = new HashMap<>();

    public synchronized void begin(UUID id, String name) {
        Fight fight = activeFights.computeIfAbsent(id, key -> new Fight());
        fight.players.computeIfAbsent(id, key -> new Participant(key, name));
    }

    public synchronized void link(UUID attacker, String attackerName, UUID target, String targetName) {
        Fight fight = activeFights.get(attacker);
        Fight other = activeFights.get(target);
        if (fight == null) {
            fight = other == null ? new Fight() : other;
        } else if (other != null && other != fight) {
            merge(fight, other);
        }
        fight.players.computeIfAbsent(attacker, id -> new Participant(id, attackerName));
        fight.players.computeIfAbsent(target, id -> new Participant(id, targetName));
        activeFights.put(attacker, fight);
        activeFights.put(target, fight);
    }

    private void merge(Fight fight, Fight other) {
        other.players.forEach((id, participant) -> {
            boolean activeInOther = activeFights.replace(id, other, fight);
            Participant existing = fight.players.putIfAbsent(id, participant);
            if (existing != null) {
                if (activeInOther) {
                    participant.addTotals(existing);
                    fight.players.put(id, participant);
                } else {
                    existing.addTotals(participant);
                }
            }
        });
    }

    public synchronized void meleeAttempt(UUID attacker, UUID target, int tick) {
        Participant player = activeParticipant(attacker);
        if (player != null) {
            player.missedMelee++;
            player.attemptTarget = target;
            player.attemptTick = tick;
        }
    }

    public synchronized void airSwingCandidate(UUID id, int tick) {
        Participant player = activeParticipant(id);
        if (player != null) {
            player.airSwingTick = tick;
            player.airSwingPending = true;
        }
    }

    public synchronized void airSwing(UUID id, int tick, boolean mainHand) {
        Participant player = activeParticipant(id);
        if (player != null && player.airSwingPending) {
            if (mainHand && player.airSwingTick == tick) {
                player.missedMelee++;
            }
            player.airSwingPending = false;
        }
    }

    public synchronized void hit(UUID attacker, UUID target, double damage, boolean critical, boolean melee, int tick) {
        Fight fight = activeFights.get(attacker);
        if (fight == null || fight != activeFights.get(target) || attacker.equals(target) || !(damage > 0)) {
            return;
        }
        Participant source = fight.players.get(attacker);
        Participant victim = fight.players.get(target);
        source.hits++;
        source.damageDealt += damage;
        if (critical) {
            source.criticalHits++;
        }
        if (melee) {
            source.recordMeleeHit(target, tick);
        }
        victim.receivedHits++;
        victim.damageReceived += damage;
        victim.combo = 0;
        victim.comboTarget = null;
    }

    public synchronized Stats get(UUID id) {
        Participant player = activeParticipant(id);
        return player == null ? new Stats(id, "", 0, 0, 0, 0, 0, 0, 0, 0, 0) : player.snapshot();
    }

    public synchronized List<Stats> end(UUID id) {
        Fight fight = activeFights.remove(id);
        if (fight == null) {
            return List.of();
        }
        // Keep an ended participant's totals available to the rest of this fight.
        Participant player = fight.players.get(id);
        player.combo = 0;
        player.comboTarget = null;
        player.attemptTarget = null;
        player.airSwingPending = false;
        return fight.players.values().stream().map(Participant::snapshot).toList();
    }

    public synchronized void clear() {
        activeFights.clear();
    }

    private Participant activeParticipant(UUID id) {
        Fight fight = activeFights.get(id);
        return fight == null ? null : fight.players.get(id);
    }

    private static class Fight {
        private final Map<UUID, Participant> players = new LinkedHashMap<>();
    }

    private static class Participant {
        private final UUID id;
        private final String name;
        private int hits;
        private int receivedHits;
        private int criticalHits;
        private int meleeHits;
        private int missedMelee;
        private int combos;
        private int bestCombo;
        private int combo;
        private int attemptTick;
        private int airSwingTick;
        private boolean airSwingPending;
        private UUID attemptTarget;
        private UUID comboTarget;
        private double damageDealt;
        private double damageReceived;

        private Participant(UUID id, String name) {
            this.id = id;
            this.name = name;
        }

        private void recordMeleeHit(UUID target, int tick) {
            meleeHits++;
            if (target.equals(attemptTarget) && attemptTick == tick) {
                missedMelee--;
                attemptTarget = null;
            }
            combo = target.equals(comboTarget) ? combo + 1 : 1;
            comboTarget = target;
            if (combo == 2) {
                combos++;
            }
            bestCombo = Math.max(bestCombo, combo);
        }

        private void addTotals(Participant other) {
            hits += other.hits;
            receivedHits += other.receivedHits;
            criticalHits += other.criticalHits;
            meleeHits += other.meleeHits;
            missedMelee += other.missedMelee;
            combos += other.combos;
            bestCombo = Math.max(bestCombo, other.bestCombo);
            damageDealt += other.damageDealt;
            damageReceived += other.damageReceived;
        }

        private Stats snapshot() {
            return new Stats(id, name, hits, receivedHits, criticalHits, meleeHits, missedMelee,
                    combos, bestCombo, damageDealt, damageReceived);
        }
    }

    public record Stats(UUID id, String name, int hits, int receivedHits, int criticalHits, int meleeHits,
                        int missedMelee, int combos, int bestCombo, double damageDealt, double damageReceived) {
        public double accuracy() {
            int attempts = meleeHits + missedMelee;
            return attempts == 0 ? 0 : 100.0 * meleeHits / attempts;
        }
    }
}
