<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="mockup/svg/tampus-horizontal-banner-dark.svg" width="250">
    <img alt="Tampus" title="Tampus" src="mockup/svg/tampus-horizontal-banner.svg" width="250">
  </picture>
</p>

---

<p align="center">
  <b>Access your music library on all your Android devices</b>
</p>

<div align="center">
<a href="https://github.com/tamlok/tampus/releases/">
    <img alt="Releases" src="https://img.shields.io/github/v/release/tamlok/tampus?color=4B95DE&style=flat">
</a>
<a href="https://www.gnu.org/licenses/gpl-3.0">
    <img src="https://img.shields.io/badge/license-GPL%20v3-2B6DBE.svg?style=flat">
</a>
</div>

**Tampus** is a fork of [Tempus](https://github.com/eddyizm/tempus), an open-source and privacy-focused music client for Subsonic built natively for Android. It lets you browse, stream, and download your Subsonic music library with support for gapless playback, ReplayGain, playlists, podcasts, internet radio, transcoding, multiple libraries, and widgets.

It installs alongside upstream Tempus as a separate app. Prebuilt APKs are published on [tamlok/tampus releases](https://github.com/tamlok/tampus/releases):

- `tampus.apk` — standard build with Android Auto, Chromecast, and GitHub update checks.
- `tampus-degoogled.apk` — Google-free build without Android Auto, Chromecast, or GitHub update checks.

## Highlights Beyond Upstream

- **Resilient playback & queue restore**: Auto play on start with offline/network outage recovery, saved queue restoration across service restarts, and foreground Play/Pause media key handling.
- **Lyrics & landscape layout**: 3-state lyrics toggle with persistence and landscape inline mode, fixed two-column landscape album/playlist header, and an option to keep the navigation bar visible in landscape.
- **Home shortcuts & recommendations**: Server radio stations and Favorite songs shuffle on Home, plus OpenSubsonic `getSonicSimilarTracks` support (when supported by your server) for track Instant Mix and Continuous Play.
- **Storage & diagnostics**: Streaming cache limits up to 10 GiB and 20 GiB, plus an optional local redacted debug log recorder in Debugging settings.

## Docs

- [Changelog](CHANGELOG.md)
- [Usage Guide](USAGE.md)

## License

Released under the [GNU General Public License v3.0](LICENSE).

## Credits

Forked from [Tempus](https://github.com/eddyizm/tempus) by eddyizm, originally forked from [Tempo](https://github.com/CappielloAntonio/tempo) by CappielloAntonio.
