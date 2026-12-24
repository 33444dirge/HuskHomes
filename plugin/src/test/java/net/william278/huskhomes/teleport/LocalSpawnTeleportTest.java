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

import net.william278.huskhomes.PaperHuskHomes;
import net.william278.huskhomes.config.Locales;
import net.william278.huskhomes.config.Settings;
import net.william278.huskhomes.database.Database;
import net.william278.huskhomes.event.ITeleportEvent;
import net.william278.huskhomes.event.ITeleportWarmupEvent;
import net.william278.huskhomes.position.Position;
import net.william278.huskhomes.user.BukkitUser;
import net.william278.huskhomes.user.OnlineUser;
import net.william278.huskhomes.user.User;
import net.william278.huskhomes.util.TransactionResolver.Action;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LocalSpawnTeleportTest {
    private static final Action ACTION = Action.SPAWN_TELEPORT;
    private final UUID id = UUID.randomUUID();
    private final PaperHuskHomes plugin = mock(PaperHuskHomes.class);
    private final BukkitUser user = mock(BukkitUser.class);
    private final Player player = mock(Player.class);
    private final World world = mock(World.class);
    private final Location expected = new Location(world, 2, 64, 5);
    private final Position spawn = Position.at(2, 64, 5,
            net.william278.huskhomes.position.World.from("world"), "server");
    private final Runnable title = mock(Runnable.class);
    private final Set<UUID> pending = new HashSet<>();
    private final Set<UUID> damaged = new HashSet<>();
    private final Map<UUID, OnlineUser> online = new HashMap<>();
    private final Settings settings = mock(Settings.class, RETURNS_DEEP_STUBS);
    private final Database db = mock(Database.class);
    private final CompletableFuture<Boolean> transfer = new CompletableFuture<>();
    private final Deque<Runnable> owner = new ArrayDeque<>();
    private final Deque<Runnable> io = new ArrayDeque<>();
    private MockedStatic<PaperHuskHomes.Adapter> adapter;

    @BeforeEach
    void setUp() {
        online.put(id, user);
        when(plugin.getOnlineUserMap()).thenReturn(online);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getCurrentlyOnWarmup()).thenReturn(pending);
        when(plugin.getWarmupDamagedUsers()).thenReturn(damaged);
        when(plugin.getServerName()).thenReturn("server");
        when(plugin.getSettings()).thenReturn(settings);
        when(plugin.getLocales()).thenReturn(mock(Locales.class));
        when(plugin.getDatabase()).thenReturn(db);
        when(plugin.hasFunds(user, ACTION)).thenReturn(true);
        when(plugin.getTeleportEvent(any())).thenReturn(mock(ITeleportEvent.class));
        when(plugin.getTeleportWarmupEvent(any(), anyInt())).thenReturn(mock(ITeleportWarmupEvent.class));
        when(plugin.runSync(any(), same(user))).thenAnswer(call -> {
            owner.add(call.getArgument(0));
            return null;
        });
        when(plugin.runSyncDelayed(any(), same(user), eq(20L))).thenAnswer(call -> {
            owner.add(call.getArgument(0));
            return null;
        });
        when(plugin.supplyAsync(any())).thenAnswer(call -> {
            final Supplier<?> work = call.getArgument(0);
            final CompletableFuture<Object> result = new CompletableFuture<>();
            io.add(() -> {
                try {
                    result.complete(work.get());
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
            return result;
        });
        when(user.getUuid()).thenReturn(id);
        when(user.getName()).thenReturn("Tester");
        when(user.getPlayer()).thenReturn(player);
        when(user.isCurrentSession()).thenReturn(true);
        when(user.getPosition()).thenReturn(spawn);
        when(player.getLocation()).thenReturn(expected.clone());
        when(user.teleportForArrival(any())).thenReturn(transfer);
        adapter = mockStatic(PaperHuskHomes.Adapter.class);
        adapter.when(() -> PaperHuskHomes.Adapter.adapt(spawn)).thenAnswer(call -> expected.clone());
    }

    @AfterEach
    void tearDown() {
        if (adapter != null) {
            adapter.close();
        }
    }

    private LocalSpawnTeleport request() {
        return new LocalSpawnTeleport(plugin, user, spawn, title);
    }

    private void assertReleased() {
        assertTrue(pending.isEmpty());
        assertTrue(damaged.isEmpty());
        assertTrue(io.isEmpty());
        assertTrue(owner.isEmpty());
    }

    private void assertSilent() {
        assertReleased();
        verifyNoInteractions(title);
        verify(plugin, never()).chargeFunds(any(), any());
        verify(user, never()).handleInvulnerability();
    }

    @Test
    void oneSuccessOnlyAfterTheOwnerThreadConfirmsArrival() {
        assertTrue(request().complete());
        assertFalse(request().complete());
        assertTrue(pending.contains(id));
        verify(user).teleportForArrival(expected);
        transfer.complete(true);
        verifyNoInteractions(title);
        owner.remove().run();
        verify(title).run();
        verify(plugin).chargeFunds(user, ACTION);
        verify(user).handleInvulnerability();
        verifyNoInteractions(db);
        assertReleased();
    }

    @Test
    void serverReturnsFalseAndRetryIsPossible() {
        request().execute();
        transfer.complete(false);
        owner.remove().run();
        assertSilent();
        assertTrue(request().complete());
        owner.remove().run();
        assertSilent();
    }

    @Test
    void exceptionalCompletionReleasesBothSets() {
        request().execute();
        damaged.add(id);
        transfer.completeExceptionally(new IllegalStateException("failed"));
        owner.remove().run();
        assertSilent();
    }

    @Test
    void staleCallbackCannotClearTheNewLoginsReservation() {
        request().execute();
        online.put(id, mock(BukkitUser.class));
        transfer.complete(true);
        assertTrue(owner.isEmpty());
        assertTrue(pending.contains(id));
        verifyNoInteractions(title);
    }

    @Test
    void sessionEndingAfterCompletionButBeforeEntityTickIsSilent() {
        request().execute();
        transfer.complete(true);
        when(user.isCurrentSession()).thenReturn(false);
        owner.remove().run();
        assertSilent();
    }

    @Test
    void pluginDisableDoesNotEnqueueLateWork() {
        request().execute();
        when(plugin.isEnabled()).thenReturn(false);
        pending.clear();
        transfer.complete(true);
        assertSilent();
    }

    @Test
    void successfulFutureAtWrongLocationIsSilent() {
        when(player.getLocation()).thenReturn(new Location(world, 30, 64, 5));
        request().execute();
        transfer.complete(true);
        owner.remove().run();
        assertSilent();
    }

    @Test
    void sameCoordinatesInADifferentWorldAreNotArrival() {
        assertFalse(LocalSpawnTeleport.arrived(expected, new Location(mock(World.class), 2, 64, 5)));
        assertFalse(LocalSpawnTeleport.arrived(expected, new Location(null, 2, 64, 5)));
        assertTrue(LocalSpawnTeleport.arrived(expected, new Location(world, 2.1, 64, 5)));
    }

    @Test
    void cancelledTeleportNeverCallsServer() {
        when(plugin.fireIsCancelled(any(ITeleportEvent.class))).thenReturn(true);
        request().execute();
        verify(user, never()).teleportForArrival(any());
        assertSilent();
    }

    @Test
    void cancelledWarmupNeverStartsCountdown() {
        when(user.getMaxTeleportWarmup(anyInt())).thenReturn(3);
        when(plugin.fireIsCancelled(any(ITeleportWarmupEvent.class))).thenReturn(true);
        request().execute();
        verify(user, never()).teleportForArrival(any());
        assertSilent();
    }

    @Test
    void noFundsMeansNoTeleport() {
        when(plugin.hasFunds(user, ACTION)).thenReturn(false);
        request().execute();
        verify(user, never()).teleportForArrival(any());
        assertSilent();
    }

    @Test
    void cooldownWriteHoldsReservationUntilCompleted() {
        when(settings.getCooldowns().getCooldown(ACTION)).thenReturn(20L);
        request().execute();
        verifyNoInteractions(db);
        io.remove().run();
        owner.remove().run();
        transfer.complete(true);
        owner.remove().run();
        verify(title).run();
        assertFalse(request().complete());
        verify(db, never()).setCooldown(any(), any(), any());
        io.remove().run();
        verify(db).setCooldown(eq(ACTION), argThat(u -> u != user && id.equals(u.getUuid())), any(Instant.class));
        owner.remove().run();
        assertReleased();
    }

    @Test
    void movementOnLastTickCancelsBeforeSubmittingTeleport() {
        when(user.getMaxTeleportWarmup(anyInt())).thenReturn(1);
        when(settings.getGeneral().isTeleportWarmupCancelOnMove()).thenReturn(true);
        request().execute();
        when(user.getPosition()).thenReturn(Position.at(3, 64, 5, spawn.getWorld(), "server"));
        owner.remove().run();
        verify(user, never()).teleportForArrival(any());
        assertSilent();
    }

    @Test
    void damageOnLastTickReleasesReservation() {
        when(user.getMaxTeleportWarmup(anyInt())).thenReturn(1);
        when(settings.getGeneral().isTeleportWarmupCancelOnDamage()).thenReturn(true);
        request().execute();
        damaged.add(id);
        when(plugin.hasTakenWarmupDamage(id)).thenReturn(true);
        owner.remove().run();
        verify(user, never()).teleportForArrival(any());
        assertSilent();
    }

    @Test
    void noTaskOrUserStateRetainedByRepeatedRequests() {
        for (int i = 0; i < 500; i++) {
            final CompletableFuture<Boolean> attempt = new CompletableFuture<>();
            when(user.teleportForArrival(any())).thenReturn(attempt);
            request().execute();
            attempt.complete((i & 1) == 0);
            owner.remove().run();
            assertReleased();
        }
        verify(title, times(250)).run();
    }

    @Test
    void readFailureAllowsRetry() {
        when(settings.getCooldowns().getCooldown(ACTION)).thenReturn(5L);
        when(db.getCooldown(eq(ACTION), any(User.class))).thenThrow(new IllegalStateException("offline"));
        request().execute();
        io.remove().run();
        owner.remove().run();
        assertSilent();
    }
}
