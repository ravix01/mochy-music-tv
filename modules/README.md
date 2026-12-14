# Making modules for Mochy

Modules add looks, packs, players, song sources and other extensions to the app. A module is a
folder or a `.mochypck` pack with a `manifest.json` describing what it provides.

## Adding a module

1. Create a folder or `.mochypck` pack with a `manifest.json`.
2. Put your assets (looks, players, fonts, scripts) next to it.
3. Open **Settings → Modules → Add a module** and pick the folder or pack.

## Catalog

The catalog shown under **Add a module** is `catalog.json` in this folder.

## Notes

- Keep a module self-contained; do not rely on files outside its folder.
- Test on the Android versions and GPUs you intend to support (AGSL needs Android 13+; the app
  falls back to GLES 3.0 with Dual-Kawase blur on older devices).
