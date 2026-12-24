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

package net.william278.huskhomes.user;

import net.william278.huskhomes.PaperHuskHomes;
import net.william278.huskhomes.network.PluginMessageBroker;
import net.william278.huskhomes.position.Location;
import net.william278.huskhomes.position.Position;
import net.william278.huskhomes.teleport.TeleportationException;
import net.william278.huskhomes.util.FoliaScheduler;
import org.bukkit.NamespacedKey;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.persistence.PersistentDataType;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Bukkit's implementation of an {@link OnlineUser}.
 */
public class BukkitUser extends OnlineUser {

    private static final String VANISHED_META_KEY = "vanished";
    private final NamespacedKey INVULNERABLE_KEY = new NamespacedKey((PaperHuskHomes) plugin, "invulnerable");
    private final Player bukkitPlayer;

    private BukkitUser(@NotNull Player bukkitPlayer, @NotNull PaperHuskHomes plugin) {
        super(bukkitPlayer.getUniqueId(), bukkitPlayer.getName(), plugin);
        this.bukkitPlayer = bukkitPlayer;
    }

    @NotNull
    @ApiStatus.Internal
    public static BukkitUser adapt(@NotNull Player player, @NotNull PaperHuskHomes plugin) {
        return new BukkitUser(player, plugin);
    }

    @NotNull
    public Player getPlayer() {
        return bukkitPlayer;
    }

    @Override
    public Position getPosition() {
        return PaperHuskHomes.Adapter.adapt(bukkitPlayer.getLocation(), plugin.getServerName());
    }

    @Override
    public Optional<Position> getBedSpawnPosition() {
        return Optional.ofNullable(bukkitPlayer.getBedSpawnLocation())
                .map(loc -> PaperHuskHomes.Adapter.adapt(loc, plugin.getServerName()));
    }

    @Override
    public double getHealth() {
        return bukkitPlayer.getHealth();
    }

    @Override
    public boolean isPermissionSet(@NotNull String node) {
        return bukkitPlayer.isPermissionSet(node);
    }

    @Override
    public boolean hasPermission(@NotNull String node) {
        return bukkitPlayer.hasPermission(node);
    }

    @Override
    @NotNull
    public Map<String, Boolean> getPermissions() {
        return bukkitPlayer.getEffectivePermissions().stream()
                .collect(Collectors.toMap(
                        PermissionAttachmentInfo::getPermission,
                        PermissionAttachmentInfo::getValue, (a, b) -> b
                ));
    }

    @Override
    public CompletableFuture<Void> dismount() {
        final CompletableFuture<Void> future = new CompletableFuture<>();
        plugin.runSync(() -> {
            bukkitPlayer.leaveVehicle();
            bukkitPlayer.eject();
            future.complete(null);
        }, this);
        return future;
    }

    @Override
    public void validateTeleportTarget(@NotNull Location target) throws TeleportationException {
        final org.bukkit.Location location = PaperHuskHomes.Adapter.adapt(target);
        final org.bukkit.World world = location.getWorld();
        if (world == null) {
            throw new TeleportationException(TeleportationException.Type.WORLD_NOT_FOUND, plugin);
        }

        final WorldBorder border = world.getWorldBorder();
        if (!border.isInside(location)) {
            // Log the offending position so administrators can work out why the target is out of bounds
            final double halfSize = border.getSize() / 2.0;
            plugin.log(Level.WARNING, String.format(Locale.ROOT,
                    "Blocked teleport of %s to %.2f, %.2f, %.2f in world '%s': the position is outside the world "
                            + "border (x: %.1f to %.1f, z: %.1f to %.1f)",
                    getName(), target.getX(), target.getY(), target.getZ(), world.getName(),
                    border.getCenter().getX() - halfSize, border.getCenter().getX() + halfSize,
                    border.getCenter().getZ() - halfSize, border.getCenter().getZ() + halfSize
            ));
            throw new TeleportationException(TeleportationException.Type.ILLEGAL_TARGET_COORDINATES, plugin);
        }
    }

    @Override
    public void teleportLocally(@NotNull Location target, boolean async) throws TeleportationException {
        // Ensure the location is valid (world exists, coordinates are within the world border)
        validateTeleportTarget(target);
        final org.bukkit.Location location = PaperHuskHomes.Adapter.adapt(target);

        plugin.runSync(() -> {
            prepareTeleport();
            if (FoliaScheduler.isFolia()) {
                bukkitPlayer.teleportAsync(location, PlayerTeleportEvent.TeleportCause.PLUGIN);
                return;
            }
            bukkitPlayer.teleport(location, PlayerTeleportEvent.TeleportCause.PLUGIN);
        }, this);
    }

    /** Called on this player's entity thread. Never match a reconnect by UUID alone. */
    public boolean isCurrentSession() {
        return ((PaperHuskHomes) plugin).isEnabled() && plugin.getOnlineUserMap().get(getUuid()) == this
                && bukkitPlayer.isOnline() && !bukkitPlayer.isDead() && isValid();
    }

    /** Start a local teleport from the owning thread and preserve its actual completion result. */
    public CompletableFuture<Boolean> teleportForArrival(@NotNull org.bukkit.Location location) {
        prepareTeleport();
        return bukkitPlayer.teleportAsync(location, PlayerTeleportEvent.TeleportCause.PLUGIN);
    }

    private void prepareTeleport() {
        bukkitPlayer.leaveVehicle();
        bukkitPlayer.eject();
        bukkitPlayer.setFallDistance(0f);
    }

    @Override
    public boolean isMoving() {
        return bukkitPlayer.getVelocity().length() >= 0.1;
    }

    @Override
    public void sendPluginMessage(byte[] message) {
        bukkitPlayer.sendPluginMessage((PaperHuskHomes) plugin, PluginMessageBroker.BUNGEE_CHANNEL_ID, message);
    }

    @Override
    public boolean isVanished() {
        return bukkitPlayer.hasMetadata(VANISHED_META_KEY) && bukkitPlayer.getMetadata(VANISHED_META_KEY).stream()
                .map(MetadataValue::asBoolean).findFirst().orElse(false);
    }

    @Override
    public boolean hasInvulnerability() {
        return markedAsInvulnerable || bukkitPlayer.getPersistentDataContainer()
                .has(INVULNERABLE_KEY, PersistentDataType.INTEGER);
    }

    @Override
    public void handleInvulnerability() {
        final long invulnerableTicks = 20L * plugin.getSettings().getGeneral().getTeleportInvulnerabilityTime();
        if (invulnerableTicks <= 0) {
            return;
        }
        markedAsInvulnerable = true;
        bukkitPlayer.getPersistentDataContainer().set(INVULNERABLE_KEY, PersistentDataType.INTEGER, 1);
        bukkitPlayer.setInvulnerable(true);
        plugin.runSyncDelayed(this::removeInvulnerabilityIfPermitted, this, invulnerableTicks);
    }

    @Override
    public void removeInvulnerabilityIfPermitted() {
        if (this.hasInvulnerability()) {
            bukkitPlayer.setInvulnerable(false);
        }
        bukkitPlayer.getPersistentDataContainer().remove(INVULNERABLE_KEY);
        markedAsInvulnerable = false;
    }

    /**
     * Check if the teleporter can teleport.
     *
     * @return true if the teleport may complete.
     */
    @Override
    public boolean isValid() {
        return getHealth() > 0;
    }
}
