<div align="center">

# e-cloudstream for Windows and Linux

**A desktop and TV-screen app for CloudStream extensions, with Live TV, account resume and synced household profiles.**

[![Download](https://img.shields.io/badge/download-Releases-2ea44f.svg)](https://github.com/mohamedyassine-benmiled/e-cloudstream-windows/releases)
![Platform: Windows and Linux](https://img.shields.io/badge/platform-Windows%20%7C%20Linux-0078d4.svg)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)

[**Download**](https://github.com/mohamedyassine-benmiled/e-cloudstream-windows/releases) · [Screenshots](#screenshots) · [Features](#features) · [Install](#install) · [Sync](#sync-between-devices) · [Android app](https://github.com/mohamedyassine-benmiled/e-cloudstream-android)

<img src="docs/screenshots/desktop-home.png" width="900" alt="Desktop Home showing a featured live channel and a News row from a demo playlist">

</div>

> [!IMPORTANT]
> This is an **independent, unofficial** fork of [lelouchcodes11/cs3d](https://github.com/lelouchcodes11/cs3d), built on the [CloudStream](https://github.com/recloudstream/cloudstream) engine. It is not an official CloudStream/cs3d release or an upstream-endorsed project. Please report fork-specific issues [here](../../issues), not to upstream.

> [!WARNING]
> - **Packages are unsigned** experimental prereleases.
> - **Extensions are not sandboxed on Linux.** The isolated extension process uses Windows AppContainer, so on Linux extensions run inside the app with your user's rights. Install only extensions you trust.
> - **Never expose the sync server to the internet.** The [E-Cloudstream Sync server](https://github.com/mohamedyassine-benmiled/e-cloudstream-sync) is for home networks only. Do not forward its port on your router or otherwise expose it to the internet; it has not had an independent security review. Use a VPN such as WireGuard or Tailscale to sync from outside your home.

The app does not include content sources; install extension repositories or add your own TV playlists separately.

## Screenshots

All screenshots use made-up channels, logos and profiles.

<table>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/screenshots/profile-picker.png" alt="Who is watching screen with the Default profile and synced profiles Alex, Kids and Sam">
      <br><sub><b>Who is watching?</b> Pick a synced profile, or Default for this device.</sub>
    </td>
    <td width="50%" valign="top">
      <img src="docs/screenshots/desktop-live-tv.png" alt="Desktop Live TV page with 14 demo channels and category filters">
      <br><sub><b>Live TV</b>: channels with their categories.</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <img src="docs/screenshots/tv-home.png" alt="TV mode Home with large navigation, a focused featured channel and News and Kids rows">
      <br><sub><b>TV mode Home</b>, made for a remote.</sub>
    </td>
    <td width="50%" valign="top">
      <img src="docs/screenshots/tv-live-tv.png" alt="TV mode Live TV grid with the first demo channel focused">
      <br><sub><b>TV mode Live TV</b>.</sub>
    </td>
  </tr>
  <tr>
    <td colspan="2" align="center">
      <img src="docs/screenshots/sync-profiles.png" width="70%" alt="Sync profiles settings with the connect form and the synced profiles Alex, Kids and Sam">
      <br><sub><b>Sync profiles</b>: connect this computer and open a synced profile.</sub>
    </td>
  </tr>
</table>

## Features

### Added by this fork

- **Account Continue Watching**, owned by the provider, with progress, pagination and episode/timestamp resume. The row is there only while you are signed in to an extension that offers it; signed out, or with any other extension, Home looks as usual.
- **Website progress**: playback positions for an extension that asks for them, so that it can keep your website account up to date.
- **Cloud series-page progress**: earlier same-season/same-audio episodes are inferred watched in memory, not imported into local history; Resume uses the saved timestamp.
- **Watching – New Episodes**: launches the latest eligible episode in the saved audio edition at **00:00** after revalidation.
- **Sync profiles**: a startup profile picker (a synced profile or Default), direct TV shortcuts, a pairing flow and pairing progress reporting.
- **Live TV**: channels from installed extensions that support it, alongside M3U and Xtream playlists, with refresh when extension providers change. Switch channels with Channel Up/Down on a remote or Page Up/Down on a keyboard.
- **TV mode**: a full-screen interface for a remote or arrow keys, with its own Home, title pages, search, library, player and on-screen keyboard. Turn it on in **Settings > General > TV mode** or start the app with `--tv`.
- **Touch and spoilers**: cloud-aware spoiler handling and Windows touchscreen swipe/player controls. Double-tap the left half of the video to rewind 10 seconds, the right half to skip 10 seconds. A mouse double-click still toggles fullscreen.

<details>
<summary>What account features need from an extension</summary>

Account features are available to extensions that advertise the required host capabilities, such as remote-list reading, exact resume, cloud title progress, and latest-episode discovery. Other extensions continue to work normally without these optional features. Website login, episode matching and optional uploads remain extension responsibilities. Opening details/rows does not advance website progress. An extension that supports progress reporting is told the position about every 20 seconds and on pause, end and exit; whether it uploads that is the extension's own setting. There is no durable offline queue.

</details>

## Install

Get packages and `SHA256SUMS.txt` from [**Releases**](https://github.com/mohamedyassine-benmiled/e-cloudstream-windows/releases). The app is named **e-cloudstream**. New versions use numeric labels without `-eimon`; older releases keep their original names.

### Windows

| Package | Notes |
| --- | --- |
| `-setup.exe` | Recommended for normal installations. The stable installer identity and data location are retained for upgrades. After the repository rename, older apps may require a manually downloaded setup once. |
| `.msi` | Per-user Windows Installer package, with the same upgrade identity as earlier builds. |
| Portable `.zip` | Unpack and run `CloudStream.exe`; portable data remains beside the executable. |

The executable remains `CloudStream.exe` and installed data stays under `%APPDATA%\CloudStream` for compatibility. Back up before changing installations.

Automatic and manual app updates use **this fork's release repository**, never cs3d's. The updater accepts this fork's prereleases even though version labels no longer contain `-eimon`, selects the correct EXE/MSI/portable package and verifies SHA-256 before installation. The update notification setting remains respected.

### Linux

Linux is experimental. Releases from the [build workflow](.github/workflows/native-test-build.yml) include `.deb`, `.rpm`, `.pkg.tar.xz`, AppImage and `.tar.gz` packages (x86-64). The bundled player library is for Windows, so your system's **libmpv** must be installed. New versions are not installed from inside the app on Linux. It can also be [run from source](#development).

| System | Command |
| --- | --- |
| Debian, Ubuntu | `sudo apt install ./CloudStream-*-linux-x64.deb` |
| Fedora, RHEL | `sudo dnf install ./CloudStream-*-linux-x64.rpm` |
| openSUSE | `sudo zypper install --allow-unsigned-rpm ./CloudStream-*-linux-x64.rpm` |
| Arch, CachyOS, Manjaro | `sudo pacman -U ./CloudStream-*-linux-x64.pkg.tar.xz` |
| Any (AppImage) | `chmod +x CloudStream-*-linux-x64.AppImage`, then run it |
| Any (archive) | `tar xzf CloudStream-*-linux-x64.tar.gz`, then `./CloudStream/bin/CloudStream` |

In an **AppImage**, E-Cloudstream Sync profile switching/closing is disabled (pairing and listing stay available) because the app runs from a temporary mount. Use an installed package if you want to switch profiles.

See [README-LINUX.txt](tools/linux/README-LINUX.txt) for libmpv package names, TV launchers and other differences from Windows.

## Sync between devices

[E-Cloudstream Sync](https://github.com/mohamedyassine-benmiled/e-cloudstream-sync) is a server you host yourself, with a separate profile for each person. It syncs history and playback positions, favourites, extension repositories, IPTV playlists and more between this app and the [Android app](https://github.com/mohamedyassine-benmiled/e-cloudstream-android). Website logins and cookies stay on each device. See the [server repository](https://github.com/mohamedyassine-benmiled/e-cloudstream-sync#what-it-syncs) for the full list.

1. [Set up the server](https://github.com/mohamedyassine-benmiled/e-cloudstream-sync#quick-start-with-docker-compose) on your home network.
2. In its owner page, choose **Pair a device** to get a short code.
3. In the app, open **Settings > Sync profiles > Connect this device** and enter the server address and the code.
4. Type the number shown by the app into the owner page and approve.

Each synced profile has its own data folder; Default is never synced or changed. Switching profiles restarts the app. The in-app sync features need a packaged build, which includes the sync launcher.

**Keep the server off the internet** (see the warning at the top).

## Development

`main` is the maintained default branch. Read [AGENTS.md](AGENTS.md), [CONTRIBUTING.md](CONTRIBUTING.md) and [the native-resume design](docs/NATIVE_EXTENSION_RESUME.md) before changing code. AI-assisted work must follow [AI-POLICY.md](AI-POLICY.md), including an upstream-sync check before implementation.

Run from source with JDK 21 (on Linux, with libmpv installed). `-PdataDir` keeps a development run's data apart from your installed app:

```sh
./gradlew :app:runDev -PdataDir=<dir>        # Windows: .\gradlew.bat
```

The release workflow tests and publishes packages on pushes to `main` or manual dispatch. Windows UI/player acceptance has been exercised for cloud resume and latest-episode zero-position playback; full hardware touchscreen acceptance remains device-dependent. Do not confuse automated tests with device verification.

## About this fork

**e-cloudstream is developed around features conceived and architected by [@mohamedyassine-benmiled](https://github.com/mohamedyassine-benmiled).** Its direction includes website-specific account integration and cross-device cloud progress, rather than changes intended for every CloudStream user. These integrations are specific to certain websites: **there is no expectation or plan to submit this fork's features as pull requests to the upstream app.** Upstream fixes and improvements are still merged into this fork before new feature work.

## Credits and license

Credit for the original app, engine and inherited functionality belongs to the cs3d, reCloudStream and other upstream contributors. This fork's product direction does not claim authorship of their code. Original notices and the [GPL-3.0 license](LICENSE) are retained. [Archived pre-rename documentation](docs/LEGACY_README.md) is available for reference; its old community/support links belong to upstream, not this fork.
