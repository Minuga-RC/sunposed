# Sunposed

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
4. **Load Sunbird runtime (`LoaderInjector`)** — Bundles `libplm.so` (`libphoenix-android-*.so`) and
   `libshadowhook_nothing.so` for `arm64-v8a` and `armeabi-v7a` inside the module APK. Right after
   Discord maps `libapp.so` (or `liblibdiscord_wasm_host.so` on pre-358207 builds) and before
   Phoenix evaluates the access gate, it loads `libplm.so` via the module's ClassLoader so
   ShadowHook resolves `libshadowhook_nothing.so` from the same linker namespace.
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

For automatic loader updates, `.github/workflows/loader.yml` polls
`https://assets.sunbird.tools/version.json` every 15 minutes and publishes a new signed GitHub
Release via `.github/workflows/release.yml` whenever Sunbird ships a new loader. Point **Obtainium**
at your repository's GitHub Releases (with optional `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`,
`KEY_ALIAS`, and `KEY_PASSWORD` secrets configured for a stable signing key).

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
