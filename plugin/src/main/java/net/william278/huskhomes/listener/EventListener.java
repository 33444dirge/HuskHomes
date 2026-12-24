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

package net.william278.huskhomes.listener;

import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import net.william278.huskhomes.HuskHomes;
import net.william278.huskhomes.command.BackCommand;
import net.william278.huskhomes.config.Settings;
import net.william278.huskhomes.network.Broker;
import net.william278.huskhomes.network.Message;
import net.william278.huskhomes.network.Payload;
import net.william278.huskhomes.position.Position;
import net.william278.huskhomes.position.World;
import net.william278.huskhomes.teleport.Teleport;
import net.william278.huskhomes.teleport.TeleportBuilder;
import net.william278.huskhomes.teleport.TeleportationException;
import net.william278.huskhomes.user.OnlineUser;
import net.william278.huskhomes.user.SavedUser;
import net.william278.huskhomes.user.User;
import org.jetbrains.annotations.Blocking;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A handler for when events take place.
 */
@AllArgsConstructor(access = AccessLevel.PROTECTED)
public abstract class EventListener {

    @NotNull
    private final HuskHomes plugin;

    // One token per connection, independent of the entity wrapper replaced on respawn.
    // Neither the token nor its saved record retains the player or a Bukkit world.
    private final ConcurrentHashMap<UUID, Login> logins = new ConcurrentHashMap<>();

    private static final class Login {
        final User account;
        SavedUser data; // accessed only inside per-key map operations

        Login(OnlineUser online) {
            this.account = User.of(online.getUuid(), online.getName());
        }
    }

    public abstract void register();

    private void release(Login login) {
        if (login.data != null) {
            plugin.getSavedUsers().remove(login.data);
        }
        plugin.getManager().homes().removeUserHomes(login.account);
    }

    public final void closeLogins() {
        logins.forEach((id, login) -> logins.computeIfPresent(id, (key, current) -> {
            release(current);
            return null;
        }));
    }

    /**
     * Handle when a {@link OnlineUser} joins the server.
     *
     * @param onlineUser the joining {@link OnlineUser}
     */
    protected final void handlePlayerJoin(@NotNull OnlineUser onlineUser) {
        // A late database callback must not clear a warmup already started by this login.
        plugin.getCurrentlyOnWarmup().remove(onlineUser.getUuid());
        plugin.getWarmupDamagedUsers().remove(onlineUser.getUuid());
        final Login login = new Login(onlineUser);
        final UUID id = login.account.getUuid();
        logins.compute(id, (key, previous) -> {
            if (previous != null) {
                release(previous);
            }
            return login;
        });
        plugin.runAsync(() -> {
            if (logins.get(id) != login) {
                return;
            }
            plugin.getDatabase().ensureUser(login.account);

            // Handle cross-server checks
            if (plugin.getSettings().getCrossServer().isEnabled()) {
                this.handleInboundTeleport(onlineUser);

                // Synchronize the global player list
                plugin.runSyncDelayed(() -> this.updateUserList(
                                onlineUser,
                                plugin.getOnlineUsers().stream().map(u -> (User) u).toList()),
                        onlineUser,
                        40L
                );

                // Request updated player lists from other servers
                if (plugin.getOnlineUsers().size() == 1) {
                    plugin.getManager().homes().updatePublicHomeCache();
                    plugin.getManager().warps().updateWarpCache();
                }
            }

            // All I/O happens outside the per-login critical section.
            if (logins.get(id) != login) {
                return;
            }
            final Runnable publishHomes = plugin.getManager().homes().loadUserHomes(login.account);
            final Optional<SavedUser> data = plugin.getDatabase().getUser(id);
            logins.computeIfPresent(id, (key, current) -> {
                if (current == login) {
                    publishHomes.run();
                    data.ifPresent(record -> {
                        current.data = record;
                        plugin.getSavedUsers().add(record);
                    });
                }
                return current;
            });
            if (data.filter(SavedUser::isIgnoringTeleports).isPresent() && logins.get(id) == login) {
                plugin.runSync(() -> {
                    if (logins.get(id) == login && plugin.getOnlineUserMap().get(id) == onlineUser) {
                        plugin.getLocales().getRawLocale("tpignore_on_notification", plugin.getLocales()
                                .getRawLocale("tpignore_toggle_button").orElse(""))
                                .ifPresent(locale -> onlineUser.sendMessage(plugin.getLocales().format(locale)));
                    }
                }, onlineUser);
            }
        });
    }

    /**
     * Handle when a {@link OnlineUser} leaves the server.
     *
     * @param online the leaving {@link OnlineUser}
     */
    protected final void handlePlayerLeave(@NotNull OnlineUser online) {
        if (plugin.getOnlineUserMap().get(online.getUuid()) != online) {
            return;
        }
        plugin.getOnlineUserMap().remove(online.getUuid());
        logins.computeIfPresent(online.getUuid(), (id, login) -> {
            release(login);
            return null;
        });
        plugin.getCurrentlyOnWarmup().remove(online.getUuid());
        plugin.getWarmupDamagedUsers().remove(online.getUuid());
        final User account = User.of(online.getUuid(), online.getName());
        final Position offlinePosition = online.getPosition();
        online.removeInvulnerabilityIfPermitted();

        plugin.runAsync(() -> {
            // Set offline position
            plugin.getDatabase().setOfflinePosition(account, offlinePosition);

            // Update global lists
            if (plugin.getSettings().getCrossServer().isEnabled()) {
                final List<User> users = plugin.getOnlineUsers().stream().map(u -> (User) u).toList();
                if (plugin.getSettings().getCrossServer().getBrokerType() == Broker.Type.REDIS) {
                    this.updateUserList(online, users);
                    return;
                }

                plugin.getOnlineUsers().stream()
                        .filter(user -> !user.equals(online))
                        .findAny()
                        .ifPresent(player -> this.updateUserList(player, users));
            }
        });
    }

    /**
     * Handle inbound cross-server teleports.
     *
     * @param teleporter user to handle the checks for
     */
    private void handleInboundTeleport(@NotNull OnlineUser teleporter) {
        plugin.getDatabase().getCurrentTeleport(teleporter).ifPresent(teleport -> {
            if (teleport.getType() == Teleport.Type.RESPAWN) {
                handleInboundRespawn(teleporter);
                return;
            }

            try {
                teleporter.teleportLocally(
                        (Position) teleport.getTarget(),
                        plugin.getSettings().getGeneral().isTeleportAsync()
                );
            } catch (TeleportationException e) {
                e.displayMessage(teleporter);
            }
            plugin.getDatabase().clearCurrentTeleport(teleporter);
            teleport.displayTeleportingComplete(teleporter);
            teleporter.handleInvulnerability();
        });
    }

    /**
     * Handle an inbound global respawn.
     *
     * @param teleporter the user to handle the checks for
     */
    private void handleInboundRespawn(@NotNull OnlineUser teleporter) {
        final Optional<Position> bedPosition = teleporter.getBedSpawnPosition();
        if (bedPosition.isEmpty()) {
            plugin.getSpawn().ifPresent(spawn -> {
                if (plugin.getSettings().getCrossServer().isEnabled()
                        && !spawn.getServer().equals(plugin.getServerName())) {
                    plugin.runSyncDelayed(() -> Teleport.builder(plugin)
                            .teleporter(teleporter)
                            .target(spawn)
                            .updateLastPosition(false)
                            .buildAndComplete(false), teleporter, 40L);
                } else {
                    try {
                        teleporter.teleportLocally(spawn, plugin.getSettings().getGeneral().isTeleportAsync());
                    } catch (TeleportationException e) {
                        e.displayMessage(teleporter);
                    }
                }
                teleporter.sendTranslatableMessage("block.minecraft.spawn.not_valid");
            });
        } else {
            try {
                teleporter.teleportLocally(bedPosition.get(), plugin.getSettings().getGeneral().isTeleportAsync());
            } catch (TeleportationException e) {
                e.displayMessage(teleporter);
            }
        }
        plugin.getDatabase().clearCurrentTeleport(teleporter);
        plugin.getDatabase().setRespawnPosition(teleporter, bedPosition.orElse(null));
    }

    // Synchronize the global player list
    private void updateUserList(@NotNull OnlineUser user, @NotNull List<User> localPlayerList) {
        plugin.getBroker().ifPresent(broker -> {
            // Send this server's player list to all servers
            Message.builder()
                    .type(Message.MessageType.UPDATE_USER_LIST)
                    .target(Message.TARGET_ALL, Message.TargetType.SERVER)
                    .payload(Payload.userList(localPlayerList))
                    .build().send(broker, user);

            // Clear cached global player lists and request updated lists from all servers
            if (plugin.getOnlineUsers().size() == 1) {
                plugin.getGlobalUserList().clear();
                Message.builder()
                        .type(Message.MessageType.REQUEST_USER_LIST)
                        .target(Message.TARGET_ALL, Message.TargetType.SERVER)
                        .build().send(broker, user);
            }
        });
    }

    /**
     * Handle when a {@link OnlineUser} dies.
     *
     * @param onlineUser the {@link OnlineUser} who died
     */
    protected final void handlePlayerDeath(@NotNull OnlineUser onlineUser) {
        final Position lastPosition = onlineUser.getPosition();
        final World lastWorld = lastPosition.getWorld();

        // Check the user can use /back to return here
        final BackCommand command = plugin.getCommand(BackCommand.class).orElse(null);
        if (command == null || !onlineUser.hasPermission(command.getPermission()) ||
                !onlineUser.hasPermission(command.getPermission("death"))) {
            return;
        }
        final Settings.GeneralSettings.BackCommandSettings back = plugin.getSettings().getGeneral().getBackCommand();
        if (!back.isReturnByDeath() || !back.canReturnToWorld(lastWorld)) {
            return;
        }

        // Update the player's last position
        plugin.runAsync(() -> {
            plugin.getDatabase().setLastPosition(onlineUser, lastPosition);
            plugin.getLocales().getLocale("return_by_death_notification")
                    .ifPresent(onlineUser::sendMessage);
        });
    }

    /**
     * Handle when a {@link OnlineUser} respawns after dying.
     *
     * @param onlineUser the respawning {@link OnlineUser}
     */
    protected final void handlePlayerRespawn(@NotNull OnlineUser onlineUser) {
        final Settings.CrossServerSettings crossServer = plugin.getSettings().getCrossServer();
        if (!crossServer.isEnabled() || !crossServer.isGlobalRespawning()) {
            return;
        }
        plugin.runAsync(() -> this.respawnGlobally(onlineUser));
    }

    // Respawn a player to where they should be
    @Blocking
    private void respawnGlobally(@NotNull OnlineUser onlineUser) {
        final TeleportBuilder builder = Teleport.builder(plugin)
                .teleporter(onlineUser)
                .type(Teleport.Type.RESPAWN)
                .updateLastPosition(false);

        plugin.getDatabase()
                .getRespawnPosition(onlineUser)
                .flatMap(pos -> {
                    if (pos.getServer().equals(plugin.getServerName()) && onlineUser.getBedSpawnPosition().isEmpty()) {
                        return Optional.empty();
                    }
                    return Optional.of(pos);
                })
                .or(() -> {
                    builder.type(Teleport.Type.TELEPORT);
                    return plugin.getSpawn();
                })
                .ifPresent(pos -> {
                    builder.target(pos);
                    try {
                        builder.toTeleport().execute();
                    } catch (TeleportationException e) {
                        e.displayMessage(onlineUser);
                    }
                });
    }

    /**
     * Handle when a player teleports.
     * When save_on_teleport_event in config is true and the world can be return, set user's last position.
     *
     * @param onlineUser     the {@link OnlineUser} who teleported
     * @param sourcePosition the source {@link Position} they came from
     */
    protected final void handlePlayerTeleport(@NotNull OnlineUser onlineUser, @NotNull Position sourcePosition) {
        final Settings.GeneralSettings.BackCommandSettings back = plugin.getSettings().getGeneral().getBackCommand();
        if (back.isSaveOnTeleportEvent() && back.canReturnToWorld(sourcePosition.getWorld())) {
        // Set the player's last position
        plugin.runAsync(() -> plugin.getDatabase().setLastPosition(onlineUser, sourcePosition));
        }

    }

    /**
     * Handle when an {@link OnlineUser}'s spawn point is updated.
     *
     * @param onlineUser the {@link OnlineUser} whose spawn point was updated
     * @param position   the new spawn point
     */
    protected final void handlePlayerUpdateSpawnPoint(@NotNull OnlineUser onlineUser, @NotNull Position position) {
        if (!plugin.getSettings().getGeneral().isAlwaysRespawnAtSpawn()
                && plugin.getSettings().getCrossServer().isEnabled()
                && plugin.getSettings().getCrossServer().isGlobalRespawning()) {
            plugin.getDatabase().setRespawnPosition(onlineUser, position);
        }
    }

    @NotNull
    protected HuskHomes getPlugin() {
        return plugin;
    }

}
