# Mochy Music (clean source)

Android music player source code.

## Build

Requirements: JDK 21, Android SDK 36, NDK 27.0.12077973.

```sh
./gradlew :app:assembleArm64FossDebug
```

Other variants are defined in `app/build.gradle.kts`.

## Project layout

- `app/` — Android application
- `modules/` — source, pack and integration modules
- `providers/` — Last.fm and ShazamKit providers
- `tools/` — native and build helpers

## License

GNU General Public License v3.0. See `LICENSE`.

Upstream copyright notices and attributions are listed in `NOTICE`.
