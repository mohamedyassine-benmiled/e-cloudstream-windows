e-cloudstream is an independent, unofficial fork of CloudStream/cs3d, directed by @mohamedyassine-benmiled.

This version is based on cs3d 1.6.1 and comes for Windows and, for the first time, Linux.

## New
- **TV mode:** a full-screen interface made for a remote or arrow keys, with its own Home, title pages, search, library, player and on-screen keyboard. Turn it on in Settings, or start the app with `--tv`. On Linux there is a separate "CloudStream TV" launcher entry.
- **IPTV with an Xtream login:** live channels, movies and series from your provider, next to M3U playlists. A server on your own network works too, but only the one you added yourself.
- **Account resume:** extensions that support it can show an account "Continue watching" row when you are signed in. Other extensions work as before.
- **Typing from a phone (Linux):** the TV keyboard can take text from the separate gtv-remote-bridge helper. It is not included here and nothing changes without it.

## Please note
- This is an experimental prerelease and the packages are not signed.
- **Linux is new.** It needs mpv/libmpv from your distribution, and has had little testing on real machines.
- Without `https://`, a server address is treated as https. Type `http://` yourself if your provider needs it; that connection is not encrypted.
- Settings and data from earlier versions are kept, but making a backup first is a good idea.

## Which file
| System | File |
|---|---|
| Windows | `-setup.exe` (recommended), `.msi`, or the portable `.zip` |
| Debian, Ubuntu | `.deb` |
| Fedora, openSUSE | `.rpm` |
| Arch, CachyOS, Manjaro | `.pkg.tar.xz` |
| Other Linux | `.AppImage` or `.tar.gz` |

`SHA256SUMS.txt` lists the checksums of all files.
