# OMA Launcher extended module

The `upstream/` directory is a Git submodule pointing directly to SimonSchubert/omalauncher. Upstream files are not patched or copied into Universal Application. Local additions live in sibling directories and therefore survive upstream updates.

## Components
- Original Core: untouched OMA Android application, including OWL, native code, assets, and its own Linux implementation.
- Voice: isolated extension area; it must use a versioned adapter contract and must not edit upstream files.
- Bridge: isolated Universal Application integration layer; it must not accidentally create a second Linux/PRoot installation.

## Upstream pin
- Repository: https://github.com/SimonSchubert/omalauncher
- Branch: main
- Initial commit: fb430d0d1cf37f9397199063639ab7a7a3c7e07f

A scheduled workflow proposes updates as pull requests. It changes only the Git submodule pointer, never the Voice or Bridge directories.

OMA is an Android application, not a DEX plugin. It needs its own manifest, resources, Kotlin/Compose runtime, native libraries, and APK packaging. Do not add it to the host's DEX compilation loop.
