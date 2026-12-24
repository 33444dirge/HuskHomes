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

package net.william278.huskhomes.command;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.william278.huskhomes.HuskHomes;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SpawnTitleTest {

    @TempDir Path folder;
    private final HuskHomes plugin = mock(HuskHomes.class);
    private Path file;

    @BeforeEach
    void setUp() {
        when(plugin.getConfigDirectory()).thenReturn(folder);
        file = folder.resolve("spawn-title.yml");
    }

    @Test
    void disabledUnlessExplicitlyEnabled() throws IOException {
        assertTrue(SpawnTitle.load(plugin).isEmpty());
        Files.writeString(file, "title: Optional");
        assertTrue(SpawnTitle.load(plugin).isEmpty());
        Files.writeString(file, "enabled: false");
        assertTrue(SpawnTitle.load(plugin).isEmpty());
    }

    @Test
    void packedAndFallbackAreParsedOnceAndSelectedPerPlayer() throws IOException {
        Files.writeString(file, "enabled: true\ntitle: '<aqua>Spawn</aqua>'\n"
                + "subtitle: '<font:example:notice>!</font> Lobby！'\nfallback-subtitle: '! Lobby！'\n");
        final SpawnTitle title = SpawnTitle.load(plugin).orElseThrow();
        Files.delete(file);
        assertEquals(MiniMessage.miniMessage().deserialize("<aqua>Spawn</aqua>"), title.packed().title());
        assertEquals(Component.text("! Lobby！"), title.plain().subtitle());
        assertEquals(MiniMessage.miniMessage().deserialize("<font:example:notice>!</font> Lobby！"),
                title.packed().subtitle());
        assertEquals(Duration.ofMillis(300), title.packed().times().fadeIn());
        assertEquals(Duration.ofSeconds(2), title.packed().times().stay());
        assertEquals(Duration.ofMillis(500), title.packed().times().fadeOut());
        final Player player = mock(Player.class);
        when(player.hasResourcePack()).thenReturn(false, true);
        title.show(player);
        title.show(player);
        verify(player).showTitle(title.packed());
        verify(player).showTitle(title.plain());
    }

    @Test
    void customDurationsIncludeZeroAndUpperBound() throws IOException {
        Files.writeString(file, "enabled: true\nfade-in: 0\nstay: 1200\nfade-out: 3\n");
        final SpawnTitle title = SpawnTitle.load(plugin).orElseThrow();
        assertEquals(title.packed(), title.plain());
        assertEquals(Duration.ZERO, title.plain().times().fadeIn());
        assertEquals(Duration.ofSeconds(60), title.plain().times().stay());
        assertEquals(Duration.ofMillis(150), title.plain().times().fadeOut());
    }

    @Test
    void invalidFileOrTimeDisablesTitles() throws IOException {
        for (String setting : new String[]{"stay: 1201", "fade-out: -1", "stay: two", "subtitle: ["}) {
            Files.writeString(file, "enabled: true\n" + setting);
            assertTrue(SpawnTitle.load(plugin).isEmpty(), setting);
        }
    }
}
