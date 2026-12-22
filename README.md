# 🧩 yak9909 Files Patches

Morphe patches for Files by Google (`com.google.android.apps.nbu.files`).

## ❓ About

Patches that add features to Files by Google while keeping its UI: configurable skip duration,
folder-tab actions (delete folder, show empty folders, move selection to the current tab),
multi-select and move queue while previewing, SMB storage, and better high-resolution playback.

Design documents (Japanese): [docs/DESIGN.md](docs/DESIGN.md), [docs/BUILD_PROCEDURE.md](docs/BUILD_PROCEDURE.md)

### How to use these patches

Click the button below, or manually add this repo url to Morphe Manager: https://github.com/yak9909/FilesPlus

<a href="https://morphe.software/add-source?github=yak9909/FilesPlus">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

## 🩹 Patches list

<!-- PATCHES_START EXPANDED -->
> **[v1.0.0-dev.50](https://github.com/yak9909/FilesPlus/releases/tag/v1.0.0-dev.50)**&nbsp;&nbsp;•&nbsp;&nbsp;`dev`&nbsp;&nbsp;•&nbsp;&nbsp;18 patches total
<details open>
<summary>📦 Files by Google&nbsp;&nbsp;•&nbsp;&nbsp;18 patches</summary>
<br>

**Package name:** `com.google.android.apps.nbu.files`

**🎯 Supported versions:**

| 1.13157.1011540316.0-release |
| :---: |

| 💊&nbsp;Patch | 📜&nbsp;Description | ⚙️&nbsp;Options |
|----------|----------------|-----------|
| [Archives filter](#archives-filter) | Add a native Archives filter chip to the Downloads tabs. |  |
| [Change package name](#change-package-name) | Install Files alongside the system app with a different package name and label. | • Package name<br>• App label |
| [Clipboard](#clipboard) | Cut and paste files from the app's browsers and preview. |  |
| [Custom skip duration](#custom-skip-duration) | Customize double-tap and button skip durations; long-press a skip button to change its duration. Optionally, a double-tap rewind near the start goes to the start. |  |
| [Delete folder from tabs](#delete-folder-from-tabs) | Move the current folder to the FilesPlus trash (kept 30 days) from category tabs, with confirmation and protected folders. |  |
| [FilesPlus settings](#filesplus-settings) | Put FilesPlus settings and diagnostics in the app's original settings screens. |  |
| [FilesPlus trash](#filesplus-trash) | Shows the FilesPlus trash (folders deleted from the folder tabs, sources of moves) in the storage browser, with restore, permanent delete and expiry. |  |
| [GIF as video](#gif-as-video) | Opens animated GIFs on the preview's video page, with the seek bar, play/pause and speed. |  |
| [High-resolution playback](#high-resolution-playback) | Try videos beyond reported decoder limits, enable decoder fallback, and log playback diagnostics. |  |
| [Multi-select in preview](#multi-select-in-preview) | Add Select / Deselect items to the preview screen's menu to collect files while previewing, and select them in the list when you go back. |  |
| [Open folder stack](#open-folder-stack) | Lets the storage browser open with a folder stack (volume root down to a folder) so that back and the breadcrumb work. Used by the other features that open the app's own screens. |  |
| [SMB in storage browser](#smb-in-storage-browser) | Browse saved SMB connections from All storage in the native read-only storage browser. |  |
| [Show empty folder tabs](#show-empty-folder-tabs) | Remember category folders and optionally append tabs for known folders with no matching files. |  |
| [Storage grid columns](#storage-grid-columns) | Choose folder and file columns separately in the storage browser's grid. |  |
| [Switch view](#switch-view) | Switch between the app's storage and media browsers from the top overflow. |  |
| [VLC playback engine](#vlc-playback-engine) | Plays videos larger than the device's decoders can handle (such as 4K) with libVLC, on the app's own video page. Adds about 20 MB. |  |
| [Video names in storage grid](#video-names-in-storage-grid) | Shows the file name on video tiles in the storage browser's grid, like audio and documents. |  |
| [Video thumbnail cache](#video-thumbnail-cache) | Keep thumbnails for local videos across cache cleanups. |  |

</details>

<!-- PATCHES_END -->

### 🛠️ Building locally

- Run `./gradlew buildAndroid`
- The built patches .mpp file is found in `patches/build/libs/patches-*.mpp`
- Patch the mpp file using [Morphe-Desktop](https://github.com/MorpheApp/morphe-desktop)
  like any other patch bundle.

See the [Morphe documentation](https://github.com/MorpheApp/morphe-documentation) for more information.

## 📜 License

yak9909 Files Patches are licensed under the [GNU General Public License v3.0](LICENSE)
