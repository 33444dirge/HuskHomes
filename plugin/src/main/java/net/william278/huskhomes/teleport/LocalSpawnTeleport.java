/*
 * This file is part of HuskHomes, licensed under the Apache License 2.0.
 *
 *  Copyright (c) William278 <will27528@gmail.com>
 *  Copyright (c) contributors
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package net.william278.huskhomes.teleport;

import net.william278.huskhomes.HuskHomes;
import net.william278.huskhomes.PaperHuskHomes;
import net.william278.huskhomes.database.Database;
import net.william278.huskhomes.position.Position;
import net.william278.huskhomes.user.BukkitUser;
import net.william278.huskhomes.user.User;
import net.william278.huskhomes.util.TransactionResolver;
import net.william278.huskhomes.util.TransactionResolver.Action;
import org.bukkit.Location;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * Self /spawn with confirmed arrival. All player work runs on the owning entity,
 * including rechecks after I/O. Never track a command by a delayed UUID lookup.
 */
public final class LocalSpawnTeleport extends TimedTeleport {

    private static final Action ACTION = Action.SPAWN_TELEPORT;
    private final BukkitUser user;
    private final User identity;
    private final Position spawn;
    private final Runnable onArrival;
    private boolean finished;

    public LocalSpawnTeleport(@NotNull HuskHomes plugin, @NotNull BukkitUser user,
                              @NotNull Position spawn, @NotNull Runnable onArrival) {
        super(user, user, spawn, Type.TELEPORT, user.getMaxTeleportWarmup(
                plugin.getSettings().getGeneral().getTeleportWarmupTime()), true, List.of(ACTION), plugin);
        this.user = user;
        this.identity = User.of(user.getUuid(), user.getName());
        this.spawn = spawn;
        this.onArrival = onArrival;
    }

    @Override
    public void execute() {
        if (!plugin.getCurrentlyOnWarmup().add(identity.getUuid())) {
            throw new TeleportationException(TeleportationException.Type.ALREADY_WARMING_UP, plugin);
        }
        plugin.getWarmupDamagedUsers().remove(identity.getUuid());
        guarded(() -> {
            validateLocalTarget(user);
            if (!plugin.hasFunds(user, ACTION)) {
                finish();
                return;
            }
            if (warmupTime <= 0 || user.hasPermission(BYPASS_PERMISSION)) {
                checkCooldown(this::transfer, false);
                return;
            }
            if (user.isMoving()) {
                throw new TeleportationException(TeleportationException.Type.WARMUP_ALREADY_MOVING, plugin);
            }
            checkCooldown(this::beginWarmup, false);
        });
    }

    private void beginWarmup() {
        if (plugin.fireIsCancelled(plugin.getTeleportWarmupEvent(this, warmupTime))) {
            finish();
            return;
        }
        plugin.getLocales().getLocale("teleporting_warmup_start", Integer.toString(warmupTime))
                .ifPresent(user::sendMessage);
        run();
    }

    @Override
    public void run() {
        guarded(() -> {
            if (shouldCancelWarmup()) {
                finish();
            } else if (!advanceWarmup()) {
                // A single pending entity task. The scheduler retires it on disconnect.
                plugin.runSyncDelayed(this, user, 20L);
            } else {
                checkCooldown(this::transfer, true);
            }
        });
    }

    private long cooldownSeconds() {
        final long seconds = plugin.getSettings().getCooldowns().getCooldown(ACTION);
        return seconds > 0 && !user.hasPermission(Action.BYPASS_COOLDOWNS_PERMISSION) ? seconds : 0;
    }

    private void checkCooldown(Runnable next, boolean recheckMovement) {
        if (cooldownSeconds() == 0) {
            next.run();
            return;
        }
        final Database db = plugin.getDatabase();
        final User account = identity;
        // The I/O task only needs an immutable account snapshot, never a live player.
        await(plugin.supplyAsync(() -> {
            final Optional<Instant> until = db.getCooldown(ACTION, account);
            if (until.isPresent() && !until.get().isAfter(Instant.now())) {
                db.removeCooldown(ACTION, account);
                return Optional.<Instant>empty();
            }
            return until;
        }), until -> {
            final Instant now = Instant.now();
            if (until.isPresent() && until.get().isAfter(now)) {
                plugin.getLocales().getLocale("error_on_cooldown", TransactionResolver.formatDuration(
                        Duration.between(now, until.get()))).ifPresent(user::sendMessage);
                finish();
            } else if (recheckMovement && shouldCancelWarmup()) {
                finish();
            } else {
                next.run();
            }
        });
    }

    private void transfer() {
        if (!plugin.hasFunds(user, ACTION)) {
            finish();
            return;
        }
        final Location expected = PaperHuskHomes.Adapter.adapt(spawn);
        if (plugin.fireIsCancelled(plugin.getTeleportEvent(this)) || !user.isCurrentSession()) {
            finish();
            return;
        }
        validateLocalTarget(user);
        final Position previous = updateLastPosition ? user.getPosition() : null;
        final long cooldown = cooldownSeconds();
        // Time out our copy only. Never cancel or complete a future owned by the server.
        await(user.teleportForArrival(PaperHuskHomes.Adapter.adapt(spawn)).copy(), moved -> {
            if (!Boolean.TRUE.equals(moved) || !arrived(expected, user.getPlayer().getLocation())) {
                finish();
                return;
            }
            plugin.chargeFunds(user, ACTION);
            persist(previous, cooldown);
            displayTeleportingComplete(user);
            user.handleInvulnerability();
            onArrival.run();
        });
    }

    static boolean arrived(Location destination, Location actual) {
        // Allow a small amount of movement between the server callback and the next entity tick.
        return actual.getWorld() != null && actual.getWorld() == destination.getWorld()
                && actual.distanceSquared(destination) <= 4.0;
    }

    private void persist(Position previous, long cooldown) {
        final boolean saveBack = previous != null
                && plugin.getSettings().getGeneral().getBackCommand().canReturnToWorld(previous.getWorld());
        if (!saveBack && cooldown == 0) {
            finish();
            return;
        }
        final Database db = plugin.getDatabase();
        final User account = identity;
        final Instant expiry = Instant.now().plusSeconds(cooldown);
        // Keep the slot until the cooldown is committed. A fast second /spawn cannot race the write.
        await(plugin.supplyAsync(() -> {
            if (cooldown > 0) {
                db.setCooldown(ACTION, account, expiry);
            }
            if (saveBack) {
                db.setLastPosition(account, previous);
            }
            return null;
        }), ignored -> finish());
    }

    private <T> void await(CompletableFuture<T> result, Consumer<T> next) {
        result.orTimeout(30, TimeUnit.SECONDS).whenComplete((value, error) -> {
            if (sameSession() && ((PaperHuskHomes) plugin).isEnabled()) {
                plugin.runSync(() -> guarded(() -> {
                    if (error == null) {
                        next.accept(value);
                    } else {
                        fail(error);
                    }
                }), user);
            }
        });
    }

    private void guarded(Runnable step) {
        if (finished) {
            return;
        }
        try {
            if (user.isCurrentSession()) {
                step.run();
            } else {
                finish();
            }
        } catch (TeleportationException failure) {
            finish();
            failure.displayMessage(user);
        } catch (RuntimeException failure) {
            fail(failure);
        }
    }

    private void fail(Throwable failure) {
        finish();
        plugin.log(Level.WARNING, "Could not complete local /spawn", failure);
    }

    private void finish() {
        if (!finished) {
            finished = true;
            releaseWarmup();
        }
    }
}
