# Tablo2HDHomeRun

A HDHomeRun-compatible proxy for TabloTV DVR devices.

Tablo2HDHomeRun exposes a TabloTV DVR as an HDHomeRun tuner, enabling compatibility with media applications like Plex, Jellyfin, Channels DVR, and any software that supports HDHomeRun devices.

## Project Vision

The primary vision for Tablo2HDHomeRun is to make your network TV viewing experience feel like a **traditional standard TV set**: you tune into a station, and it just plays until you turn it off. Just like a standard TV, poor reception or periodic atmospheric events might cause the broadcast to drop or corrupt temporarily. However, as long as you keep the TV tuned to that station, it recovers on its own and continues playing. 

Our goal is to allow you to leave a fringe channel playing all day in Plex completely uninterrupted, while the `tablo2hdhomerun` service seamlessly manages the complexity of re-tuning and keeping the stream active behind the scenes.

## Features

- HDHomeRun device emulation for TabloTV
- 4th Generation Tablo support (Tablo account / Lighthouse auth)
- Live TV streaming via MPEG-TS with cold-start keepalive to eliminate client timeouts
- Resilient HLS session management with automatic tuner recovery, zero seen-content replay at live edge, idle grace retention, and Direct Stream / Roku Matroska hardening (adaptive live-edge HLS segment pacing, bounded recent-GOP fast-attach replay, pre-keyframe silent audio priming, and in-band MPEG-2 sequence header injection)
- Plex-optimized stream resilience: keeps clients playing with frozen video during background tuner re-tunes, preventing fatal playback error modals
- Periodic stream quality operational logging (`[stream:metrics]`) and SiliconDust HDHomeRun `GET /status.json` tuner telemetry endpoint (`SignalStrengthPercent`, `SignalQualityPercent`, `SymbolQualityPercent`, `NetworkRate`)
- XMLTV program guide generation
- Channel lineup in HDHomeRun format
- Docker support with native image builds
- Optional media file transcoding with Intel QSV acceleration

## Requirements

- Java 24+ and Scala 3.10.1 (JVM mode)
- GraalVM CE (native image mode; Docker uses GraalVM CE 25 Innovation 5)
- FFmpeg (optional by default; required when `STREAM_BACKEND=ffmpeg`)
- Network access to TabloTV device

## Quick Start

### Using Environment Variables

```bash
export TABLO_EMAIL=your@email.com       # Required (default is 4th gen Tablo)
export TABLO_PASSWORD=yourpassword
export TABLO_IP=192.168.1.100           # Your Tablo device IP
export PROXY_IP=0.0.0.0                 # Bind to all interfaces
./tablo2hdhomerun -d
```

For legacy Tablo set `TABLO_GEN=legacy` (no cloud credentials). See [Usage Guide](docs/USAGE.md).

### Using Docker

```bash
docker build -f Dockerfile.native --tag tablo2hdhomerun:latest .
docker run -d \
  --name tablo-proxy \
  -e TABLO_EMAIL=your@email.com \
  -e TABLO_PASSWORD=yourpassword \
  -e TABLO_IP=192.168.1.100 \
  -e PROXY_IP=0.0.0.0 \
  -p 8080:8080 \
  tablo2hdhomerun:latest
```

For legacy Tablo add `-e TABLO_GEN=legacy` (credentials not required).

## Building

Use `gradle` or `./gradlew` if using the Gradle wrapper.

### Create Shadow JAR

```bash
gradle shadowJar
java -jar build/libs/tablo2hdhomerun-<version>.jar
```

### Create Native Image

```bash
gradle nativeImage
./build/tablo2hdhomerun -d
```

### Docker Build (Native)

```bash
./docker-build-image.sh native --tag tablo2hdhomerun:<version>
```

### Docker Build (JVM)

```bash
./docker-build-image.sh jvm --tag tablo2hdhomerun:<version>
```

`./docker-build-image.sh` diff-syncs locally published `~/.m2` dependencies (e.g., `com.scalarometer:scalarometer_3:0.0.3`) into gitignored `.m2-local/` before invoking `docker build` (preserving Docker layer caches; once synced, plain `docker build -f Dockerfile.native ... .` also works directly).

### Incremental Dev & Test in Docker

```bash
./docker-build-test.sh              # Incremental test with persistent Gradle cache volume & read-only ~/.m2
./docker-build-test.sh clean test   # Full clean test run (add -PtestReports=true for HTML/XML reports)
```

### Clean Release Verification

On a clean Git commit or tag, Gradle and Docker builds automatically resolve a clean version without a `.dirty` suffix. Both Dockerfiles warm Gradle plugins and dependencies in a cached layer before copying project sources and compile offline. To fail fast if uncommitted or untracked changes are present:

```bash
gradle -PrequireCleanVersion=true shadowJar
./docker-build-image.sh native --build-arg REQUIRE_CLEAN_VERSION=true --tag tablo2hdhomerun:latest
```

## Configuration

| Environment Variable | Default | Description |
|---------------------|---------|-------------|
| `TABLO_IP` | `127.0.0.1` | IP address of the Tablo DVR |
| `TABLO_GEN` | `4thgen` | Tablo generation: `4thgen` or `legacy` |
| `TABLO_EMAIL` | (required for 4th gen) | Tablo account email |
| `TABLO_PASSWORD` | (required for 4th gen) | Tablo account password |
| `TABLO_DEVICE_NAME` | (none) | Optional filter for 4th Gen device by name |
| `PROXY_IP` | `127.0.0.1` | IP address for proxy to bind |
| `STREAM_BACKEND` | `hls` | Live stream backend: `hls` or `ffmpeg` |
| `STREAM_PRE_ROLL_KEEP_ALIVE` | `true` | Emit MPEG-TS null packets during cold tune to prevent client timeouts |
| `SESSION_IDLE_GRACE_SEC` | `180` | Idle grace period (in seconds) to retain tuner session |
| `STREAM_METRICS_INTERVAL_SEC` | `30` | Periodic `[stream:metrics]` operational log interval in seconds (`<= 0` disables periodic logs) |
| `SERVICE_METRICS_INTERVAL_SEC` | `60` | Idle-gated `[service:metrics]` periodic log interval in seconds (`<= 0` disables) |
| `ENABLE_METRICS_ENDPOINT` | `true` | Enable read-only `GET /metrics.json` service telemetry endpoint |
| `STREAM_RECOVERY_TIMEOUT_SEC` | `0` | Total outage duration before ending stream (`0` = indefinite while viewer is tuned) |
| `STREAM_HLS_PACE_SEGMENTS` | `true` | Enable adaptive live-edge intra-segment HLS pacing (`false` disables) |
| `STREAM_HLS_PACE_RATIO` | `0.88` | Live-edge segment drain ratio of `#EXTINF` duration (clamped `0.50–0.98`) |
| `STREAM_HLS_PACE_TICK_MS` | `25` | Tick interval in ms for TS-aligned paced slices (clamped `10–100`) |
| `STREAM_HLS_INITIAL_BURST_SEGMENTS` | `2` | Initial unpaced segments per stream for fast startup (clamped `0–10`) |
| `STREAM_PRIME_AUDIO_BEFORE_KEYFRAME` | `true` | Emit codec-matched silent audio primer before first keyframe (`false` disables) |
| `STREAM_PRE_AUDIO_MAX_PACKETS` | `4096` | Max cold-tune packets held while learning primary audio format (clamped `0–8192`) |
| `STREAM_GOP_REPLAY_ENABLED` | `true` | Enable bounded per-session `RecentGopBuffer` fast-attach (`false` disables) |
| `STREAM_GOP_REPLAY_MAX_MB` | `8` | Max MiB retained in `RecentGopBuffer` per session (clamped `0–32`; `0` disables) |
| `STREAM_GOP_REPLAY_MAX_SEC` | `4.5` | Max seconds retained in `RecentGopBuffer` per session (clamped `0.0–10.0`; `0.0` disables) |
| `MEDIA_ROOT` | (none) | Optional media transcoding path |

## API Endpoints

| Endpoint | Description |
|----------|-------------|
| `GET /discover.json` | Device discovery metadata |
| `GET /status.json` | Per-tuner signal/feed/symbol quality and network bitrate status |
| `GET /metrics.json` | Read-only service-wide Scalarometer JSON telemetry snapshot (includes `stream.audio_primed`, `stream.seq_headers_injected`, `stream.gop_replay.attaches`, `stream.gop_replay.bytes`, `hls.segs.paced`) |
| `GET /lineup.json` | Channel lineup |
| `GET /lineup_status.json` | Scan status |
| `GET /channel/{id}` | Live MPEG-TS stream |
| `GET /auto/v{major}.{minor}` | Live MPEG-TS stream by virtual channel number |
| `GET /guide.xml` | XMLTV program guide |

## Documentation

- [Architecture Guide](docs/ARCHITECTURE.md) - System design, components, and data flows
- [Usage Guide](docs/USAGE.md) - Deployment, configuration, and troubleshooting
- [OpenAPI: Legacy Tablo API](docs/openapi/tablo-legacy.yaml) - Legacy Tablo TV device native API specification
- [OpenAPI: Tablo 4th Gen API](docs/openapi/tablo-4thgen.yaml) - Tablo 4th Generation API specification (cloud + local device)
- [Tablo 4th Gen API Guide](docs/tablo-api-guide.md) - Authentication, workflows, and PCAP regeneration
- [OpenAPI: HDHomeRun API](docs/openapi/hdhomerun.yaml) - HDHomeRun-compatible proxy API specification

## Integration

### Plex

1. Settings > Live TV & DVR > Set Up Plex DVR
2. Enter `http://<proxy-ip>:8080` as the tuner address

> **Resilience & Playback Experience**: The proxy is specifically optimized for Plex clients. During broadcast drops or tuner hiccups, it trickles MPEG-TS null packets to keep Plex grabbers warm (displaying a brief frozen frame instead of crashing with playback error dialogs) while cold re-tuning the Tablo tuner in the background. Streams recover cleanly at the live edge without repeating previously viewed footage, staying tuned indefinitely (`STREAM_RECOVERY_TIMEOUT_SEC=0` default) until the viewer stops playback or changes the channel.

### Jellyfin

1. Dashboard > Live TV > Add Tuner Device
2. Select "HD Homerun" and enter `http://<proxy-ip>:8080`

### Channels DVR

1. Settings > Sources > Add Source > HDHomeRun
2. Enter the proxy IP address

## License

See [LICENSE](LICENSE) for details.
