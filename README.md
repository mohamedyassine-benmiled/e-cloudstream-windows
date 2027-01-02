# e-cloudstream for Windows

An independent, unofficial Windows app forked from [lelouchcodes11/cs3d](https://github.com/lelouchcodes11/cs3d), built on the [CloudStream](https://github.com/recloudstream/cloudstream) engine.

**e-cloudstream is developed around features conceived and architected by [@mohamedyassine-benmiled](https://github.com/mohamedyassine-benmiled).** Its direction includes website-specific account integration and cross-device cloud progress, rather than changes intended for every CloudStream user. These integrations are specific to certain websites: **there is no expectation or plan to submit this fork's features as pull requests to the upstream app.** Upstream fixes and improvements are still merged into this fork before new feature work.

This is not an official CloudStream/cs3d release or an upstream-endorsed project. Please report fork-specific issues [here](../../issues), not to upstream.

## Download

Use [this repository's Releases](https://github.com/mohamedyassine-benmiled/e-cloudstream-windows/releases) for the setup EXE, MSI or portable ZIP and `SHA256SUMS.txt`. The app is named **e-cloudstream**. New versions use numeric labels without `-eimon`; older releases keep their original names. Windows packages are unsigned experimental prereleases.

- **Setup:** recommended for normal installations. The stable installer identity and data location are retained for upgrades. After the repository rename, older apps may require a manually downloaded setup once.
- **MSI:** per-user Windows Installer package, with the same upgrade identity as earlier builds.
- **Portable:** unpack and run `CloudStream.exe`; portable data remains beside the executable.

The executable remains `CloudStream.exe` and installed data stays under `%APPDATA%\CloudStream` for compatibility. Back up before changing installations. The app does not include content sources; install extension repositories separately.

Automatic/manual app updates use **this fork's release repository**, never cs3d's. The updater accepts this fork's prereleases even though version labels no longer contain `-eimon`, selects the correct EXE/MSI/portable package and verifies SHA-256 before installation. The update notification setting remains respected.

### Linux

Linux is experimental; packages are built by the [build workflow](.github/workflows/native-test-build.yml): `.deb`, `.rpm`, `.pkg.tar.xz`, AppImage and `.tar.gz` (see `tools/linux/README-LINUX.txt`). It can also be run from source (`./gradlew :app:runDev`). The bundled player library is for Windows, so the system's **libmpv** must be installed. **Extensions are not sandboxed on Linux:** the isolated extension process uses Windows AppContainer, so there extensions run inside the app with your user's rights. Install only extensions you trust. In an AppImage, E-Cloudstream Sync profile switching/closing is disabled (pairing and listing stay available) because the app runs from a temporary mount.

## Fork features

- Provider-owned account **Continue Watching**, with progress, pagination and episode/timestamp resume. The row is there only while you are signed in to an extension that offers it; signed out, or with any other extension, Home looks as usual.
- Playback positions for an extension that asks for them, so that it can keep your website account up to date.
- Cloud series-page progress: earlier same-season/same-audio episodes are inferred watched in memory, not imported into local history; Resume uses the saved timestamp.
- Native **Watching – New Episodes**: launches the latest eligible episode in the saved audio edition at **00:00** after revalidation.
- Cloud-aware spoiler handling and Windows touchscreen swipe/player controls.
- Touch double-tap seeking on the video: left half rewinds 10 seconds, right half skips 10 seconds. Mouse double-click keeps fullscreen behaviour.
- E-Cloudstream Sync startup profile picker: choose a synced profile or Default at normal startup; direct TV shortcuts, pairing flow and pairing progress reporting. AppImage keeps pairing/listing but disables profile switching.
- **Sync server security:** the [E-Cloudstream Sync server](https://github.com/mohamedyassine-benmiled/e-cloudstream-sync) is for home networks only. Do not forward its port on your router or otherwise expose it to the internet; it has not had an independent security review. Use a VPN such as WireGuard or Tailscale to sync from outside your home.
- Live TV: installed extension channels, with refresh when extension providers change.

Account features are available to extensions that advertise the required host capabilities, such as remote-list reading, exact resume, cloud title progress, and latest-episode discovery. Other extensions continue to work normally without these optional features. Website login, episode matching and optional uploads remain extension responsibilities. Opening details/rows does not advance website progress. An extension that supports progress reporting is told the position about every 20 seconds and on pause, end and exit; whether it uploads that is the extension's own setting. There is no durable offline queue.

## Development

`main` is the maintained default branch. Read [AGENTS.md](AGENTS.md), [CONTRIBUTING.md](CONTRIBUTING.md) and [the native-resume design](docs/NATIVE_EXTENSION_RESUME.md) before changing code. AI-assisted work must follow [AI-POLICY.md](AI-POLICY.md), including an upstream-sync check before implementation.

The release workflow tests and publishes packages on pushes to `main` or manual dispatch. Windows UI/player acceptance has been exercised for cloud resume and latest-episode zero-position playback; full hardware touchscreen acceptance remains device-dependent. Do not confuse automated tests with device verification.

## Credits and license

Credit for the original app, engine and inherited functionality belongs to the cs3d, reCloudStream and other upstream contributors. This fork's product direction does not claim authorship of their code. Original notices and the [GPL-3.0 license](LICENSE) are retained. [Archived pre-rename documentation](docs/LEGACY_README.md) is available for reference; its old community/support links belong to upstream, not this fork.
