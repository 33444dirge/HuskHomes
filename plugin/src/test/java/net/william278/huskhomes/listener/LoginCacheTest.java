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

import net.william278.huskhomes.PaperHuskHomes;
import net.william278.huskhomes.config.Settings;
import net.william278.huskhomes.database.Database;
import net.william278.huskhomes.manager.HomesManager;
import net.william278.huskhomes.manager.Manager;
import net.william278.huskhomes.position.Home;
import net.william278.huskhomes.user.OnlineUser;
import net.william278.huskhomes.user.SavedUser;
import net.william278.huskhomes.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoginCacheTest {
    private final PaperHuskHomes plugin = mock(PaperHuskHomes.class);
    private final PaperEventListener events = new PaperEventListener(plugin);
    private final Map<UUID, OnlineUser> online = new ConcurrentHashMap<>();
    private final Set<SavedUser> saved = ConcurrentHashMap.newKeySet();
    private final UUID id = UUID.randomUUID();
    private final Database db = mock(Database.class);
    private final Manager manager = mock(Manager.class);
    private final Deque<Runnable> tasks = new ArrayDeque<>();
    private HomesManager homes;

    @BeforeEach
    void setUp() {
        final Settings settings = mock(Settings.class, RETURNS_DEEP_STUBS);
        when(plugin.getPlugin()).thenReturn(plugin);
        when(plugin.getSettings()).thenReturn(settings);
        when(plugin.getDatabase()).thenReturn(db);
        when(plugin.getManager()).thenReturn(manager);
        when(plugin.getOnlineUserMap()).thenReturn(online);
        when(plugin.getSavedUsers()).thenReturn(saved);
        when(plugin.getCurrentlyOnWarmup()).thenReturn(new HashSet<>());
        when(plugin.getWarmupDamagedUsers()).thenReturn(new HashSet<>());
        when(plugin.runAsync(any())).thenAnswer(call -> {
            tasks.add(call.getArgument(0));
            return null;
        });
        homes = new HomesManager(plugin) {};
        when(manager.homes()).thenReturn(homes);
        when(db.getUser(id)).thenAnswer(call -> Optional.of(new SavedUser(User.of(id, "Test"), 3, false)));
        when(plugin.getSavedUser(any())).thenCallRealMethod();
        doCallRealMethod().when(plugin).editSavedUser(any(), any());
    }

    private OnlineUser join() {
        final OnlineUser user = mock(OnlineUser.class);
        when(user.getUuid()).thenReturn(id);
        when(user.getName()).thenReturn("Test");
        online.put(id, user);
        events.handlePlayerJoin(user);
        return user;
    }

    private void assertEmpty() {
        assertTrue(saved.isEmpty());
        assertTrue(homes.getUserHomes().isEmpty());
        assertTrue(plugin.getCurrentlyOnWarmup().isEmpty());
        assertTrue(plugin.getWarmupDamagedUsers().isEmpty());
    }

    @Test
    void everyDisconnectReleasesAccountAndPersonalHomes() {
        for (int i = 0; i < 100; i++) {
            final OnlineUser user = join();
            tasks.remove().run();
            assertEquals(1, saved.size());
            assertTrue(homes.getUserHomes().containsKey("Test"));
            plugin.getCurrentlyOnWarmup().add(id);
            plugin.getWarmupDamagedUsers().add(id);
            events.handlePlayerLeave(user);
            assertEmpty();
            tasks.remove().run();
            assertTrue(online.isEmpty());
        }
    }

    @Test
    void lateDatabaseResultCannotRestoreDisconnectedAccount() {
        final OnlineUser user = join();
        when(db.getHomes(any())).thenAnswer(call -> {
            events.handlePlayerLeave(user);
            return List.of();
        });
        tasks.remove().run();
        assertEmpty();
    }

    @Test
    void oldQueryAndOldQuitCannotOverwriteReconnectedPlayer() {
        final OnlineUser old = join();
        final Home first = mock(Home.class);
        final Home next = mock(Home.class);
        when(first.getName()).thenReturn("old");
        when(next.getName()).thenReturn("current");
        when(db.getHomes(any())).thenAnswer(call -> {
            if (online.get(id) == old) {
                events.handlePlayerLeave(old);
                join();
                tasks.removeLast().run();
                return List.of(first);
            }
            return List.of(next);
        });
        tasks.remove().run();
        events.handlePlayerLeave(old);
        tasks.remove().run();
        assertEquals(1, saved.size());
        assertEquals(List.of("current"), homes.getUserHomes().get("Test"));
        assertNotSame(old, online.get(id));
    }

    @Test
    void acceptedEditStillPersistsAfterQuit() {
        final OnlineUser user = join();
        tasks.remove().run();
        final SavedUser active = saved.iterator().next();
        plugin.editSavedUser(user, account -> account.setIgnoringTeleports(true));
        events.handlePlayerLeave(user);
        assertEmpty();
        tasks.remove().run();
        verify(db).updateUserData(same(active));
        assertTrue(active.isIgnoringTeleports());
    }

    @Test
    void respawnReplacesWrapperButKeepsTheConnectionData() {
        join();
        final OnlineUser respawned = mock(OnlineUser.class);
        when(respawned.getUuid()).thenReturn(id);
        when(respawned.getName()).thenReturn("Test");
        online.put(id, respawned);
        events.handlePlayerRespawn(respawned);
        tasks.remove().run();
        assertEquals(1, saved.size());
        events.handlePlayerLeave(respawned);
        assertEmpty();
    }

    @Test
    void shutdownInvalidatesPendingReadsAndLoadedSessions() {
        join();
        tasks.remove().run();
        assertEquals(1, saved.size());
        events.closeLogins();
        assertEmpty();
        join();
        events.closeLogins();
        tasks.remove().run();
        assertEmpty();
    }
}
