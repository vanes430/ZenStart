# ZenStart

Auto-updating launcher/supervisor that **replaces the server jar
(`canvas-server/canvas.jar` by default) as the process
the panel starts**. On every launch (and on every supervised restart) ZenStart
checks the tracked GitHub release, verifies the jar's SHA-256 against the
digest published with the release asset, atomically swaps it in when it
changed, and then launches the real server as a child process with your
custom JVM flags.

| | |
|---|---|
| Package | `com.github.vanes430.zenstart` |
| Build | Gradle 9.9.4 (wrapper included) + Java 25 toolchain |
| Dependencies | none — JDK only (`HttpClient`, Panama-free) |
| Default upstream | `vanes430/Canvas` release tag `latest`, asset `*paperclip*.jar` |
| Velocity upstream | `GemstoneGG/Velocity-CTD` release tag `latest`, asset `*fatjar*.jar` (with `mode: velocity`) |
| Geyser upstream | GeyserMC standalone `latest` download (with `mode: geyser`) |

## Why

Your panel starts one command. When that command is ZenStart, the server can
update itself and **restart without a panel/container restart**:

- touch the file `zenstart.restart` in the server directory, or
- make the server exit with code `42` (configurable)

ZenStart stops the child gracefully, re-checks GitHub for a newer build,
swaps the jar if needed, and relaunches. Panel stop (SIGTERM) is forwarded
to the server gracefully.

## Quick start (Pterodactyl-style volume)

1. Build: `./gradlew clean jar` → `build/libs/ZenStart-1.0.0.jar`
2. Put `ZenStart.jar` in the server volume. The Canvas jar and **all
   server data** (`world/`, `plugins/`, `config/`, `server.properties`, …)
   live in the `canvas-server/` subfolder (created automatically);
   ZenStart launches the server from there, like
   `cd canvas-server && java -jar canvas.jar`.
3. Create a `zenstart_config/` folder next to the jar with `config.yml`
   (settings) and `flags.txt` (child JVM flags, one per line) — copy the
   sample folder from this repo:

   ```
   zenstart_config/
   ├── config.yml   # repo, tag, asset, server-jar, restart behaviour, ...
   └── flags.txt    # JVM flags for the server child process, one per line
   ```

4. Change the panel startup command from
   `java -Xms… -Xmx… -jar canvas-server/canvas.jar nogui` to:

   ```bash
   java -jar ZenStart.jar
   ```

   > The `-Xmx` etc. before `-jar` apply to **ZenStart itself** (tiny), not
   > to the server. Real server flags go in `zenstart_config/flags.txt`.

5. Start the server from the panel. ZenStart logs with the `[ZenStart …]`
   prefix: update check, SHA-256 verification, launch line, restarts.

## Restart without the panel

```bash
touch zenstart.restart   # in the server working directory
```

ZenStart notices within ~0.5s, deletes the touch file, stops the server
(graceful SIGTERM, force-killed after `stop.timeout.seconds`), checks for
updates, and relaunches. This also works from inside the server console
environment (the file lives on the same volume).

## Pterodactyl (container) notes

- `ZenStart.jar`, `zenstart_config/` and `zenstart_jdk/` live in the
  volume root (`/home/container` inside the container); `canvas.jar`
  and **all server data** (`world/`, `plugins/`, `config/`,
  `server.properties`, …) live in the `canvas-server/` subfolder.
  ZenStart launches the server with that folder as its working
  directory — exactly like `cd canvas-server && java -jar canvas.jar`
  (velocity: `cd velocity && java -jar velocity.jar`; geyser:
  `cd geyser && java -jar geyser.jar`) —
  so everything stays together and nothing is written to the root.
  Everything in
  `config.yml` is **container-relative** — never put host paths from the
  build machine (e.g. `/opt/graalvm-25`) in the shipped config.
- Leave `java-path` unset in the deployed config: ZenStart defaults to its
  own JVM's `java` (`java.home`), which inside the container is the image's
  JDK. Only set `java-path` if the image ships multiple JDKs, using the
  *image-internal* path.
- The server's Docker image must provide **Java 25+** (e.g. yolks
  `java_25`): ZenStart is compiled for Java 25 and will not start on a
  Java 21 image.
- Memory: the panel allocation is the cgroup limit shared by ZenStart
  **and** the child server. Put the real `-Xms/-Xmx` in `flags.txt` and
  leave headroom for ZenStart itself; flags in the panel startup command
  apply to ZenStart only.
- The restart touch file must be created inside the volume (panel file
  manager, SFTP, or host shell at `volumes/<uuid>/zenstart.restart`).

## Options

```
java -jar ZenStart.jar [options] [server args...]
```

| Option | Meaning |
|---|---|
| `--check-only` | Fetch/verify/install the update, then exit without launching |
| `--skip-update` | Launch the existing jar without contacting GitHub |
| `--help` / `--version` | Show help / version |

Any other argument is forwarded to the server (e.g. `java -jar ZenStart.jar nogui`).

## Configuration

ZenStart reads a **folder** in the working directory:

```
zenstart_config/
├── config.yml   # settings: repo, tag, asset, server-jar, restart behaviour
└── flags.txt    # child-server JVM flags, one per line (# = comment)
```

`config.yml` is a flat `key: value` YAML subset (comments with `#` allowed,
quotes around values supported). Keys use dashes in YAML (`server-jar`,
`restart-exit-code`, …) and dots in `-Dzenstart.*` / env form.

Precedence (highest wins): `-Dzenstart.*` system properties →
`ZENSTART_*` environment variables → `zenstart_config/flags.txt`
(child JVM flags only) + `config.yml` → legacy `./zenstart.properties`
(still honoured as fallback) → built-in defaults. The config directory
defaults to `./zenstart_config` and can be overridden with
`-Dzenstart.config.dir` / `ZENSTART_CONFIG_DIR`.

`mode` selects the target: `canvas` (default) tracks `vanes430/Canvas`
`*paperclip*.jar` into `canvas-server/canvas.jar`; `velocity` tracks
`GemstoneGG/Velocity-CTD` `*fatjar*.jar` into `velocity/velocity.jar` and
runs it from `velocity/` (`velocity.toml` and `plugins/` live there).
For `tag: latest`, a rolling `latest` tag is used when the repo has one
(Canvas); otherwise ZenStart falls back to the repo's newest release
(Velocity-CTD). `geyser` mode instead downloads the Geyser standalone
jar directly from download.geysermc.org (checksum taken from Geyser
build metadata) into `geyser/geyser.jar` and runs it from `geyser/`
(its `config.yml` lives there). `mode: all` runs **all three at once**
from a fresh start — Canvas, Velocity and Geyser each in their own
folder, sharing the one provisioned JDK; the global touch file
restarts all of them, `zenstart-<target>.restart` restarts just one,
and console lines must name their target (`canvas list` or `canvas:list`;
untargeted lines are rejected, never broadcast). Lifecycle lines are
intercepted by ZenStart itself: `canvas:stop` sends Ctrl+C (SIGINT) to
that server only, `restart` waits for a full stop plus a 3-second pause
before relaunching it, `start` launches a stopped target, and plain
`exit` Ctrl+C's every running server, waits for all of them to stop,
then exits ZenStart. In multi-target mode every
child log line is also reprinted with a `[canvas]` / `[velocity]` /
`[geyser]` prefix so the shared console stays readable; single-target
modes keep the server's raw console output untouched.
Mode-specific keys (`velocity.repo`, `velocity.tag`, `velocity.asset`,
`velocity.jar`, `velocity.dir`) override the generic keys in velocity
mode; generic keys override the mode defaults everywhere.

| Key | Env | Default |
|---|---|---|
| `repo` | `ZENSTART_REPO` | `vanes430/Canvas` |
| `tag` | `ZENSTART_TAG` | `latest` |
| `asset` | `ZENSTART_ASSET` | `*paperclip*.jar` |
| `server.jar` | `ZENSTART_SERVER_JAR` | `canvas-server/canvas.jar` |
| `server.dir` | `ZENSTART_SERVER_DIR` | server jar's folder (default: `canvas-server`) |
| `mode` | `ZENSTART_MODE` | `canvas` (or `velocity` / `geyser` / `all` = all three at once) |
| `velocity.repo` | `ZENSTART_VELOCITY_REPO` | `GemstoneGG/Velocity-CTD` (velocity mode) |
| `velocity.tag` | `ZENSTART_VELOCITY_TAG` | `latest` |
| `velocity.asset` | `ZENSTART_VELOCITY_ASSET` | `*fatjar*.jar` (velocity mode) |
| `velocity.jar` | `ZENSTART_VELOCITY_JAR` | `velocity/velocity.jar` (velocity mode) |
| `velocity.dir` | `ZENSTART_VELOCITY_DIR` | `velocity` (velocity mode) |
| `geyser.url` | `ZENSTART_GEYSER_URL` | GeyserMC latest standalone (geyser mode) |
| `geyser.sha256` | `ZENSTART_GEYSER_SHA256` | _(empty)_ — optional pin; empty uses build-metadata checksum |
| `geyser.jar` | `ZENSTART_GEYSER_JAR` | `geyser/geyser.jar` (geyser mode) |
| `geyser.dir` | `ZENSTART_GEYSER_DIR` | `geyser` (geyser mode) |
| `java.path` | `ZENSTART_JAVA` | current JVM's `java` (or `zenstart_jdk/bin/java` when `jdk.url` is set) |
| `jdk.url` | `ZENSTART_JDK_URL` | Amazon Corretto 25 `latest` URL (mandatory vendor; `none` disables provisioning) |
| `jdk.sha256` | `ZENSTART_JDK_SHA256` | _(empty)_ — optional pin; empty follows the URL as-is (no pin) |
| `jdk.dir` | `ZENSTART_JDK_DIR` | `zenstart_jdk` |
| `jvm.flags` | `ZENSTART_JVM_FLAGS` | _(empty)_ — but see `flags.txt` below |
| `server.args` | `ZENSTART_SERVER_ARGS` | _(empty)_ |
| `skip.update` | `ZENSTART_SKIP_UPDATE` | `false` |
| `keep.backup` | `ZENSTART_KEEP_BACKUP` | `true` (keeps `canvas.jar.prev`) |
| `restart.exit.code` | `ZENSTART_RESTART_EXIT_CODE` | `42` (`-1` disables) |
| `max.restarts` | `ZENSTART_MAX_RESTARTS` | `0` (unlimited) |
| `restart.file` | `ZENSTART_RESTART_FILE` | `zenstart.restart` |
| `stop.timeout.seconds` | `ZENSTART_STOP_TIMEOUT` | `15` |

### Bring your own Java (custom vendor)

ZenStart defaults to provisioning **Amazon Corretto 25** — the mandatory
vendor for this launcher. If the panel's Docker image only ships a Java
you don't want (or none of the allowed images have your vendor), ZenStart
**brings its own JDK inside the volume** — no image change and no shell
access needed:

```yaml
# zenstart_config/config.yml (defaults set in code; shown for clarity)
jdk-url: https://corretto.aws/downloads/latest/amazon-corretto-25-x64-linux-jdk.tar.gz
```

On first launch ZenStart downloads the tarball (verifying its SHA-256 only
when `jdk-sha256` is configured), extracts it into `zenstart_jdk/` in the
volume, and launches the server with `zenstart_jdk/bin/java`. Later starts
reuse it as-is. Notes:

- The default URL is Amazon's mutable `latest` alias, followed directly
  with **no hash pinning** — a fresh install always gets whatever Corretto
  25 build is current then. Pin `jdk-sha256` together with a versioned
  tarball URL only if byte-exact pinning is wanted. With no `jdk-sha256`
  configured for a custom URL, ZenStart tries the `<url>.sha256` sidecar,
  then warns and proceeds unverified (Corretto publishes no sidecar for
  the `latest` alias).
- Set `jdk-url: none` to disable provisioning entirely and use the
  image/system Java (`java-path` then defaults to the launcher JVM's java).
- The provisioned JDK counts against the server's disk quota
  (~200 MB tarball → ~0.6–1 GB extracted, tarball deleted after install).
- `java-path` in `config.yml` still wins when set explicitly, e.g. to a
  JDK you uploaded/extracted into the volume yourself.

The GitHub token is read **only** from the environment
(`ZENSTART_GITHUB_TOKEN`, fallback `GH_TOKEN`) — never from files. It is
only needed for private repos or to raise API rate limits; the default
public release works without one.

## Safety properties

- SHA-256 of the downloaded jar must match the digest published with the
  release asset; on mismatch the download is discarded and the existing jar
  is kept (and still launched).
- Install is atomic (temp file + atomic move) in the same directory; the
  previous jar is kept as `canvas.jar.prev`.
- If the update check fails (offline/API error) and a jar already exists,
  ZenStart launches the existing jar instead of refusing to start.
- Panel stop forwards SIGTERM to the server child and waits politely.

## Example startup command (panel)

```bash
java -jar ZenStart.jar
```

with a `zenstart_config/` folder next to the jar
(`config.yml` for settings, `flags.txt` for the flags above, one per line).

Custom flags can also be injected per-start via environment, e.g.
`ZENSTART_JVM_FLAGS="-Xmx12G"` in the panel's environment variables —
no container restart needed to change them beyond the usual start.
