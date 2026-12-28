# Sunposed

<p>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22io.github.minuga_rc.sunposed%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2FMinuga-RC%2Fsunposed%22%2C%22author%22%3A%22Minuga-RC%22%2C%22name%22%3A%22Sunposed%22%7D">
    <img src="assets/badge_obtainium.png" alt="Get it on Obtainium" height="54" />
  </a>
</p>

[Sunbird](https://sunbird.tools) as an **LSPosed / Xposed** module, forked from
[sunbird-tools/morphe-patches](https://github.com/sunbird-tools/morphe-patches) with Android
startup optimizations inspired by [astral](https://github.com/astral-app/astral).

Instead of repatching and re-signing Discord's APK, Sunposed hooks unmodified stock `com.discord` at
runtime to launch Phoenix and load the Sunbird native runtime.

## How it works

Scoped to `com.discord`, Sunposed provides:

1. **Force Phoenix launcher (`PhoenixLauncherHook` + `DexLauncherFinder`)** — Scans Discord's
   `base.apk` DEX for `com.discord.phoenix_launch.PhoenixLaunch`'s boolean launcher check (mirroring
   `sunbird/crates/patcher/src/dex.rs`, with a fallback to the older `"Phoenix didn't stay up for "`
   anchor), caches the resolved method per APK stamp, and hooks it to return `true`.
2. **Pin Phoenix preferences & prune dead RN OTAs (`PhoenixPrefsGuard`)** — Keeps
   `shared_prefs/discord_fat_client.xml` pinned to `phoenix`, clears Phoenix crash-loop fallback
   counters, and removes stale React Native OTA bundles (`files/otas`) in the background.
3. **Skip idle React Native startup (`ReactNativeSkipper`)** — Prevents Discord from spinning up
   `PreInitReactHost` and loading idle React Native native libraries (`libhermesvm.so`,
   `libappmodules.so`, `libhermestooling.so`, `libreact_codegen_*`) while running Phoenix, and stubs
   `OpenSourceMergedSoMapping` entry points for faster startup and lower RAM usage.
4. **Load & self-update Sunbird runtime (`LoaderInjector` + `LoaderUpdater`)** — Bundles `libplm.so`
   (`libphoenix-android-*.so`) and `libshadowhook_nothing.so` for `arm64-v8a` and `armeabi-v7a`
   inside the module APK as an offline fallback, and **automatically downloads newer Sunbird
   loaders in the background** from `https://assets.sunbird.tools/` (respecting Sunbird's own
   `files/phoenix/launcher.conf` `stable` / `prerelease` channel toggle). Downloads are verified
   against `\x7fELF`, `phoenix-version:`, and exact unsigned CRC32 from `version.json`, then loaded
   directly via `System.load()` from Discord's `files/sunposed/loaders/` directory (keeping
   `libshadowhook_nothing.so` in the module's linker namespace) — no APK rebuild or reinstall
   required for Sunbird loader updates. If a downloaded loader ever fails or triggers a crash loop,
   Sunposed rolls back automatically to the APK-bundled loader.
5. **Restore icon aliases (`IconAliasesHook` + `IconAliases`)** — Hooks `AssetManager.open` for
   `phoenix_fat_client_aliases.txt` and appends fallback aliases for older Sunbird icon names
   dropped by Discord's redesigned drawable set.
6. **Safe mode & crash-loop guard (`SafeMode`)** — Press **Volume Down** within the first 10 seconds
   of launching Discord to pause Sunbird on the next launch. If loading `libplm.so` crashes natively
   twice within 60 seconds (e.g. after a breaking Discord update), Sunposed automatically enters
   one-shot safe mode on the next launch.

Because Discord's APK remains untouched on disk, Play Store updates and Discord's original signature
stay intact. The client-access gate is opened in memory by Sunbird's loader.

## Requirements

- Rooted Android 8.0+ (API 26+) device with LSPosed / Vector (Xposed API 82+)
- Stock `com.discord` (must carry `libapp.so` or `liblibdiscord_wasm_host.so`)

## Known Upstream Issue

- **Sunbird settings toggles not animating visually (Discord >= 358202):** On newer Discord builds,
  the switch animation worklet descriptor changed. Sunbird's fallback template uses the older
  descriptor until it observes one of Discord's native switches in the current session. Toggles
  still work functionally; to fix the visual state, open any native Discord Settings page containing
  a switch (e.g. **Appearance**, **Accessibility**, or **Chat**) once per session before opening
  Sunbird's settings.

## Installation & Auto-Updates

1. Install the Sunposed APK (`sunposed-*.apk` or `app-release.apk`).
2. Open LSPosed Manager, enable **Sunposed**, and ensure **Discord (`com.discord`)** is checked in
   its scope.
3. Force-stop and relaunch Discord.

For module code updates, `.github/workflows/release.yml` builds signed GitHub Releases (and
`.github/workflows/loader.yml` keeps the bundled fallback loader fresh). Point **Obtainium** at
your repository's GitHub Releases for Sunposed module updates; day-to-day Sunbird loader updates
happen automatically inside Discord without reinstalling the APK.

## Building

Gradle automatically downloads the current Sunbird loaders (`libphoenix-android-{arm64,armv7}.so`
and `libshadowhook_nothing-{arm64,armv7}.so`) from `https://assets.sunbird.tools/plugins/` before
building:

```sh
./gradlew :app:assembleRelease
```

The APK lands in `app/build/outputs/apk/release/app-release.apk`.

To re-fetch the latest loaders from `assets.sunbird.tools`:

```sh
./gradlew :app:fetchLoaders -PforceFetchLoaders
```

To run unit tests (optionally pointing at a real Discord `base.apk` to verify the DEX scanner):

```sh
./gradlew :app:testDebugUnitTest -Dsunposed.test.discordApk=/path/to/base.apk
```

## License

GPLv3 — see [LICENSE](LICENSE) and [NOTICE](NOTICE).
