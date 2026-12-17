# OMA Launcher extended module

The `upstream/` directory is a Git submodule pointing directly to SimonSchubert/omalauncher. Upstream files are not patched or copied into Universal Application. Local additions live in sibling directories.

## Components
- Original Core: untouched OMA Android application, including OWL, native code, assets, and its own Linux implementation.
- Voice: isolated extension area; it must use a versioned adapter contract and must not edit upstream files.
- Bridge: isolated Universal Application integration layer; it must not accidentally create a second Linux/PRoot installation.

## Upstream pin
- Repository: https://github.com/SimonSchubert/omalauncher
- Branch: main
- Initial commit: fb430d0d1cf37f9397199063639ab7a7a3c7e07f

A scheduled workflow proposes upstream updates as pull requests. It changes only the Git submodule pointer, never the Voice or Bridge directories.

## Packaging
OMA is an Android application, not a DEX plugin. It needs its own manifest, resources, Kotlin/Compose runtime, native libraries, and APK packaging. The `build-oma-extended.yml` workflow builds the original FOSS APK as a separate artifact. The Universal host's DEX compiler does not process this source tree.

The host-side installer/launcher integration and the Voice/Bridge runtime adapters are follow-up implementation stages; the current PR establishes the source-isolated module and its independent APK build.


## Universal Application launcher entry

The host exposes OMA Launcher as a built-in module-grid entry. It does not load
OMA classes through the DEX plugin loader: tapping the entry starts the
installed `dev.omalauncher` application through Android's package manager.

When OMA is not installed, the entry opens the dedicated
[`oma-latest` release](https://github.com/vladyslavbokovnia/Universal-application/releases/tag/oma-latest).
The OMA workflow publishes `oma-launcher-foss.apk` there on successful builds
from `main`. This release is deliberately separate from the host's `latest`
release and does not replace the Universal Application APK or DEX modules.

The current host integration is a launch/deep-link entry only. In-app APK
download, installation status UI, version checks, Voice IPC, and Universal
Bridge IPC remain future implementation work.

The CI build uses the repository's persistent debug signing certificate for
the OMA APK. This keeps the package signature stable across builds, which is
required for Android's normal in-place update flow; users should not need to
uninstall OMA before installing a newer CI APK.

## Installation from the host

If OMA is not installed, the host launcher downloads the APK from the dedicated
`oma-latest` release and opens an Android `PackageInstaller` session. Android
shows the normal confirmation UI; if installation from the host is not allowed,
the host opens Android's per-app unknown-sources settings. After a successful
installation, the host launches OMA.

The download/install path is implemented, but it depends on the first
`oma-latest` release being published from a successful build on `main`.
