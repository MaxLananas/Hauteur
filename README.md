# Hauteur

Hauteur is a [Geyser](https://geysermc.org) extension. It lets Bedrock players build and move at Java-world
heights that the Bedrock client cannot display natively (for example around Y = 1950 on a BuildTheEarth-style
world), by shifting the vertical window the client sees as the player climbs.

> **Hard limit.** The Bedrock client only renders a fixed vertical range, set by the client itself
> (`minecraft:dimension_bounds`). No server-side software can extend it. Hauteur does not bypass that range;
> it moves the window along the world. Content outside the current window is not displayed, and the window
> is re-homed with a short, visible adjustment.

Status: **experimental**. The translation logic is covered by automated tests and a Python oracle, but it has
**not** been verified against a real Bedrock client on a live server. See [Verification](docs/VERIFICATION.md).

## What it does

- Keeps one integer per player, the offset `O` (a multiple of 16). Client Y = real Y − `O`.
- Translates every absolute-Y packet at one point in Geyser's Java-side pipeline. Relative quantities
  (motion, cursor offsets, relative teleports) are never shifted.
- Caches the original chunk packets and the block changes received since, so a window switch rebuilds the
  client's view without asking the server again.
- Holds, resolves or drops client packets sent during a switch's short freeze. Each decision is explicit
  (see [Architecture](docs/ARCHITECTURE.md) and [Packet matrix](docs/PACKET-MATRIX.md)).
- Does nothing on ordinary worlds: when the real dimension already fits the client window, no chunk is
  cached and no packet is changed.

## Requirements

| Component | Version | Status |
|---|---|---|
| Java | 21 | Used by CI (Temurin 21). |
| Maven | 3.9.11 | Provided by the Maven Wrapper (`./mvnw`); CI and release use it. A local Maven 3.9+ also works. |
| Geyser | `2.12.2-SNAPSHOT` (`geyser.version` in `pom.xml`) | Development target for Minecraft Java 26.3; use a matching Geyser build. Live compatibility is not yet verified. |
| Server | A Geyser-supported platform (Spigot/Paper, Fabric, Velocity, BungeeCord, standalone) | Windowing is exercised by automated tests only. No live server has been tested for any platform. |
| Bedrock client | Current release | Not tested in this repository. |

Hauteur has not been tested alongside the 3.x Bukkit plugin or any other plugin that rewrites chunks or player
positions. Do not assume the two coexist.

## Installation

1. Install Geyser on your server (see the [Geyser setup guide](https://geysermc.org/wiki/geyser/setup/)).
2. Download `hauteur-<version>.jar` from the [releases page](https://github.com/MaxLananas/Hauteur/releases) and verify it:
   ```sh
   sha256sum -c SHA256SUMS.txt
   ```
3. Copy the jar into the Geyser extensions folder:
   - Spigot/Paper: `plugins/Geyser-Spigot/extensions/`
   - Standalone: `extensions/` next to the Geyser jar
4. Start the server. A `config.properties` file is written to `extensions/hauteur/`.
5. From a Bedrock client, run `/hauteur doctor`. It reports whether the pipeline and the world-manager wrapper
   are attached.

Upgrading from 1.0.x: the configuration in `extensions/skywindow/` is copied to `extensions/hauteur/` on the
first start (the old file is kept), and the old commands `/skywindow`, `/sw` and `/bho` remain as aliases.

## Configuration

Edit `extensions/hauteur/config.properties` (see the sample written on first start). Unknown keys and invalid
values produce a startup warning and keep the default. A value outside a key's range is clamped to the nearest
limit and the change is logged the same way. Most keys are reloaded with `/geyser reload`.

| Key | Default | Meaning |
|---|---|---|
| `enabled` | `true` | Master switch. |
| `switch-margin-blocks` | `64` | Re-home the window when the player is this close to its edge (32–256). Capped at half the window height minus 16 (so 112 for a 256-high window): above the cap every section boundary would switch again. Values near the cap switch often. |
| `switch-cooldown-ms` | `2000` | Minimum time between two switches for one player (250–60000). Never delays a switch while the player is already outside the window. |
| `freeze-ms` | `400` | Length of the freeze after a switch (100–5000). |
| `freeze-hold-actions` | `true` | Hold block actions sent during a freeze and replay them when their frame is unambiguous. `false` drops them, with a block re-send for dropped digs. |
| `freeze-hold-movement` | `true` | Hold movement sent during a freeze and replay it in the frame it was sent in. `false` drops it. |
| `announce-switches` | `false` | Chat message on each switch. |
| `chunk-cache-max-chunks` | `2048` | Maximum cached chunks per player (64–32768). |
| `chunk-cache-max-megabytes` | `96` | Byte budget for cached chunks per player, strict (8–1024). |
| `max-offset-blocks` | `0` | Cap on the absolute offset in either direction, aligned down to 16. `0` derives it from the world. |
| `rewrite-commands` | `tp,tppos,teleport` | Unsigned chat commands whose absolute Y is shifted. Names without the slash; empty disables it. |
| `log-switches` | `true` | One log line per switch. |

## Commands

`/hauteur` (aliases `/skywindow`, `/sw`, `/bho`), Bedrock players only:

- `info`: offset, window bounds, cached chunks.
- `watch on|off`, `recent`: the last translated packets, for debugging.
- `doctor`: attachment and world-manager status, packet types quarantined in this session, Geyser build.
- `stats [reset]`: counters for this session (translations, replays, switches, held and dropped packets,
  journal overflows, chunks evicted to fit the cache budget, dropped destroys that did not fit the re-check list,
  transform failures). The counters that say "not replayed" or "not re-checked" are the ones to read first when a
  player reports terrain or blocks that look wrong after a switch.
- `window <realY>`: force a window switch around a real Y (builder tooling).

## Known limitations

These are current, tested-or-documented facts, not promises:

- **Not verified on a real Bedrock client.** Automated tests cover the Java-side translation and the decision
  logic only. Freeze timing, client adoption of the snap and visual results need the manual procedure in
  [VERIFICATION.md](docs/VERIFICATION.md).
- **Custom dimensions and Nullscape are not verified on a live client.** Hauteur uses the current dimension’s
  Java and Bedrock bounds for the window, including negative heights, but datapack interactions and dimension
  transitions still need the staging checks below.
- **Existing entities and waypoints are only partially re-homed on a window switch.** On a switch, Hauteur now
  repositions ordinary entities already known to Geyser (mobs, other players, vehicles, dropped items, projectiles,
  and similar entities) and makes a best-effort attempt to reposition coordinate waypoints. **Item frames and
  paintings are not re-homed** because they depend on Geyser-internal block-position caches / painting spawn
  packets; moving them naively would risk desync. Vehicles being client-simulated, entity interpolation and real
  Bedrock rendering still need live validation. New absolute entity/waypoint positions are translated as they
  arrive. This reduces the problem but is **not** proof that every entity type is correct after a switch.
- **Client adoption is inferred from time.** Hauteur does not receive an acknowledgement that the Bedrock client
  has adopted a new frame. The freeze lasts `freeze-ms`, and held packets are resolved by plausibility.
- **Ambiguous packets are dropped.** When a switch is small (for example a clamp at the world edge) and both
  frames are plausible, held movement is dropped rather than guessed. The player may stall briefly.
- **Chunks above the cache budget are not replayed.** A chunk larger than `chunk-cache-max-megabytes` on its
  own is not cached. When the cached total exceeds the budget, the oldest chunks are evicted until it fits. Both
  cases leave the client with its old frame for that chunk until the server sends it again. A chunk whose
  block-change journal exceeds 4096 positions is evicted for the same reason. `/hauteur stats` counts the budget
  evictions and the journal overflows separately, so a player who sees missing terrain after a switch can tell
  which limit was hit. A large `chunk-cache-max-megabytes` is the fix for the first.
- **Light data is not re-homed.** Geyser's core has no reference to light updates in a code search of its default
  branch, so this should not affect Bedrock output. That is evidence, not a live test, and it is re-checked on every
  Geyser bump. The data is kept with the chunk and counted against the budget.
- **Death location is written unshifted and is not re-sent after a switch.** Geyser writes the death position into
  the Bedrock player metadata at login and respawn. Hauteur resets the offset in `startNewWorld` before it forwards
  those packets, so the value is in the real frame. A later window switch does not change it. Whether the compass or
  the death screen then disagrees with the shifted player position has not been tested live.
- **World reads for collision and containers depend on the wrapper.** Hauteur wraps Geyser's `WorldManager`
  by reflection. On Geyser-Spigot the manager is published after post-init, so Hauteur now defers installation and
  retries on session init/join plus a short conditional check. `/hauteur doctor` reports its status. If the wrapper
  is not installed, direct world reads may disagree with the window; collision and container behaviour at shifted
  heights is not reliable. The integration test asserts wrapper installation on Paper/Geyser, but this is still not
  a real-Bedrock gameplay proof (collisions, swimming, ladders, containers at altitude).
- **Not translated:** packets without an absolute Y (the server's own `ChunksBiomes` payload is ignored by
  Geyser and not windowed), test-block debugging packets, and signed chat commands (rewriting would break
  their signature). See [PACKET-MATRIX.md](docs/PACKET-MATRIX.md).
- **Failure policy.** When a packet type fails to transform while the window is active, that type is dropped
  for the session (fail closed) and logged once. The quarantine belongs to the session: a reconnect starts with
  an empty list.
- **Replay performance is not measured for 26.3 on a live server.** A window switch replays cached chunks on
  the event loop; the synthetic codec benchmark does not include Geyser translation, networking or client cost.
  Test with realistic render distances and monitor the server before deploying.

## Verification

Reproduce the automated checks:

```sh
python3 dev/verify/oracle.py 5   # coordinate-math and codec oracle, no dependencies
python3 -m unittest discover -s dev/verify -p 'test_*.py'   # test summary tool
python3 -m unittest discover -s dev/release -p 'test_*.py'  # release check
./mvnw -B verify               # compiles against Geyser, runs JUnit (Java 21)
```

CI runs all of them on every push (`.github/workflows/build.yml`) and publishes the Surefire summary on the job page.
The current state of each check is in [docs/VERIFICATION.md](docs/VERIFICATION.md).

## Reporting problems

- Security issues: see [SECURITY.md](SECURITY.md). Do not open a public issue.
- Bugs: open an issue with the Geyser build, the server platform, the Minecraft Java and Bedrock versions,
  the output of `/hauteur doctor` and `/hauteur stats`, and, if possible, the output of `/hauteur watch on` followed
  by `/hauteur recent` right after the problem.

## Documentation

- [Architecture](docs/ARCHITECTURE.md): model, freeze protocol, failure policy.
- [Packet matrix](docs/PACKET-MATRIX.md): what is translated, held, dropped or left alone, packet by packet.
- [Verification](docs/VERIFICATION.md): automated checks and the manual procedure.
- [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)
- Decision records: [docs/adr](docs/adr/).

## Licence

Hauteur is released under the [MIT License](LICENSE). Copyright (c) 2026 MaxLananas.
