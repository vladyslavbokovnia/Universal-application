# OMA Launcher extended module

The `upstream/` directory is a pinned Git submodule of SimonSchubert/omalauncher. Upstream files are not patched or copied into Universal Application. Local additions live in sibling directories.

## Components

- **Original Core** — original OMA Android application, including OWL, native code, assets, and its own Linux implementation.
- **Voice** — isolated extension area. The runtime adapter and panel UI are not implemented yet.
- **Universal Bridge** — isolated host integration area. IPC and shared Linux/USB capability APIs are not implemented yet.

## Upstream and builds

- Upstream: https://github.com/SimonSchubert/omalauncher
- Pinned commit: `fb430d0d1cf37f9397199063639ab7a7a3c7e07f`
- OMA application ID: `dev.omalauncher`
- OMA minSdk: 29 (Android 10+); Universal host minSdk remains 24.

A scheduled workflow proposes upstream pin updates as pull requests. It changes only the submodule pointer, not the Voice or Bridge directories.

OMA is a full Android application, not a DEX plugin. The independent `build-oma-extended.yml` workflow builds its FOSS APK, including the native PRoot runtime, terminal engine, and speech engine. The host DEX compiler does not process OMA source code.

## Universal Application integration

The host exposes OMA Launcher as a built-in entry. It does not load OMA classes through the DEX loader; it launches the separate `dev.omalauncher` package.

If OMA is not installed, the host installer downloads `oma-launcher-foss.apk` from the dedicated `oma-latest` GitHub release and opens an Android `PackageInstaller` session. Android displays its normal installation confirmation. If the host is not allowed to install packages, the user is directed to Android's per-app unknown-sources settings. After successful installation, the host attempts to launch OMA.

The host manifest already declares `REQUEST_INSTALL_PACKAGES`. The installer currently handles first installation; it does **not** yet check the installed version or offer an in-place update. The dedicated `oma-latest` release is created/updated only by a successful build pushed to `main`; feature-branch builds upload workflow artifacts instead.

The OMA CI build installs the repository's persistent debug signing key before building. This is intended to keep the APK signing certificate stable between CI builds, so Android can accept a later APK as an update rather than requiring uninstall. Actual update behavior still needs device verification.

## Remaining implementation

- Add installed-version detection and a user-triggered OMA update path.
- Implement the Voice adapter and UI against the real upstream `VoiceSession` and OWL interfaces, without duplicating the session or bypassing approval prompts.
- Implement Universal Bridge IPC and a documented host API for shared Linux/USB capabilities.
- Verify first install and in-place update on Android 11.
