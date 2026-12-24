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
import net.kyori.adventure.title.Title;
import net.william278.huskhomes.HuskHomes;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.logging.Level;

/** Immutable, pre-parsed titles. A missing file keeps the original behaviour. */
record SpawnTitle(Title packed, Title plain) {

    static Optional<SpawnTitle> load(@NotNull HuskHomes plugin) {
        final Path path = plugin.getConfigDirectory().resolve("spawn-title.yml");
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            final YamlConfiguration config = new YamlConfiguration();
            config.load(reader);
            if (!config.getBoolean("enabled", false)) {
                return Optional.empty();
            }
            final MiniMessage mini = MiniMessage.miniMessage();
            final Component title = mini.deserialize(config.getString("title", "<aqua>Spawn</aqua>"));
            final String subtitle = config.getString("subtitle", "");
            final String fallback = config.getString("fallback-subtitle", subtitle);
            final Title.Times times = Title.Times.times(
                    duration(config, "fade-in", 6), duration(config, "stay", 40), duration(config, "fade-out", 10)
            );
            return Optional.of(new SpawnTitle(Title.title(title, mini.deserialize(subtitle), times),
                    Title.title(title, mini.deserialize(fallback), times)));
        } catch (Exception e) {
            plugin.log(Level.WARNING, "Invalid spawn-title.yml. Spawn titles disabled.", e);
            return Optional.empty();
        }
    }

    private static Duration duration(YamlConfiguration config, String key, int fallback) {
        if (config.contains(key) && !config.isInt(key)) {
            throw new IllegalArgumentException(key + " must be a whole number of ticks");
        }
        final int ticks = config.getInt(key, fallback);
        if (ticks < 0 || ticks > 1200) {
            throw new IllegalArgumentException(key + " must be between 0 and 1200 ticks");
        }
        return Duration.ofMillis(ticks * 50L);
    }

    void show(Player player) {
        player.showTitle(player.hasResourcePack() ? packed : plain);
    }
}
