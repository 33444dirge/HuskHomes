# Optional spawn arrival title

Create `plugins/HuskHomes/spawn-title.yml` to opt in. Omit the file or set
`enabled: false` to keep the original teleport path. Reload with `/huskhomes reload`.

```yaml
enabled: true
title: '<aqua>Spawn</aqua>'
subtitle: '<gold>!</gold> <gray>Welcome back!</gray>'
fallback-subtitle: '<gray>Welcome back!</gray>'
fade-in: 6
stay: 40
fade-out: 10
```

The title and subtitles use MiniMessage. Each time is a whole number of ticks
between 0 and 1200. A client reporting a loaded server resource pack receives
`subtitle`. Other clients receive `fallback-subtitle`, which defaults to the
same subtitle. Pack status cannot identify a specific font or a cached pack version.

A player must issue `/spawn` with no arguments. Menus dispatching the same player
command work too. A successful local teleport and the same living session in the
destination world within two blocks are required. Teleports for another player,
proxy transfers, other destinations, walking, joining and respawning do not
trigger this title. Existing command permissions and configured warmups apply.

The result is checked on the player's entity scheduler. Countdown work is
bounded to one pending task per request. Database reads and writes use async
tasks with account snapshots. A stalled completion times out after 30 seconds.
A config reload discards a pending old title without cancelling the teleport.
