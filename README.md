# Barn Watch 9000

Lightweight JavaFX RTSP wall viewer for barn cameras. Developed with assistance from Codex using GPT-5.4 and later models.

Version **0.3.0** (in development)

## Current Scope

- SQLite-backed camera device list
- SQLite-backed app settings for persisted grid selection
- Arbitrary wall viewing with substream grid mode and mainstream focus mode
- Multiple grid views, including equal-tile and emphasis layouts
- Paging for layouts with fewer visible slots than configured cameras
- Double-click a tile to focus a single camera
- Theater mode that fills the selected display without relying on JavaFX fullscreen
- Mouse wheel zoom on a tile
- Click-and-drag pan while zoomed
- Drag-and-drop camera reordering with persistent saved order
- Right-click a tile to reconnect. A warning appears after five seconds without a fresh frame.
- Focused PTZ controls for compatible cameras:
  - click-and-drag pan/tilt
  - preset dropdown with `Go`
  - `Reset`
  - optical `Zoom - / +`
- Bottom overlay labels with camera name and active stream
- Automatic VLC detection for 64-bit Windows installs
- PTZ control is currently implemented against the Foscam CGI/API path, not a generic camera-control standard

## Requirements

The Windows x64 bundle includes Java. Install 64-bit VLC separately. Automated playback
tests for 0.3.0 use VLC 3.0.24, including a local H.264 RTSP stream. The previous
release was tested with VLC 3.0.23.

For development, use JDK 25 (25.0.4 or a newer 25.x patch), Maven 3.9.x and a
Windows desktop session. For portable VLC, set `BARNWATCH9000_VLC_DIR` to the
directory containing `libvlc.dll` and its `plugins` folder.

## Camera data

Enter only a hostname or IP address in Host. The Port field applies to both RTSP
and Foscam HTTP controls. The SQLite database stores camera passwords in plain
text and the Foscam controls use HTTP. Use a trusted camera network and restrict
access to the data folder. The default is `data` under the working directory.
Set `BARNWATCH9000_DATA_DIR` to keep the database and log in a dedicated location
across upgrades. Keep that folder outside `target`, which Maven clears during a clean build.

## Run

```bash
mvn javafx:run
```

## Build

```bash
mvn clean verify
```

This runs the standard tests, including JavaFX wall interactions, SQLite migration
and rollback, and a loopback Foscam HTTP server. Use `mvn clean verify -Pplayback`
to include native playback and reconnect tests with the available VLC installation.
Open `target/site/jacoco/index.html` for line and branch coverage.

## Release Bundle

```powershell
./scripts/package-release.ps1
```

The Windows app image is written under `target/dist`. The distributable ZIP and its SHA-256
checksum are written under `target/release`.

For release verification, run the following command. It requires VLC 3.0.24 by default,
runs both test suites, verifies the SHA-256 file and version, then launches the extracted
ZIP with a fresh test database. No saved cameras or credentials are used.

```powershell
./scripts/verify.ps1
```

## License

Barn Watch 9000 is released under the MIT License. See [LICENSE](LICENSE).
