## [1.0.0-dev.51](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.50...v1.0.0-dev.51) (2026-12-23)

### ✨ New Features

* Name the FilesPlus trash after its contents and restore single items ([a17146b](https://github.com/yak9909/FilesPlus/commit/a17146bb89cf99be6ab5ec0f481a4b076cb24e5f))

### 🐛 Bug Fixes

* Clean up after a trash restore that was cut short ([5b32cb0](https://github.com/yak9909/FilesPlus/commit/5b32cb0e2d2d70a4bb04fcc7757eb1f048e43f03))
* Do not keep the FilesPlus trash waiting for its folder names ([d83d450](https://github.com/yak9909/FilesPlus/commit/d83d450cc702f3f54d2b18c7948cfa1cc0261e82))
* Keep trash names, counts and undo right when a restore is partial ([8a0ec26](https://github.com/yak9909/FilesPlus/commit/8a0ec2688a6f2dc40ecc328801040d40a8512986))
* Restore many files from the FilesPlus trash without the journal ([e4db2fb](https://github.com/yak9909/FilesPlus/commit/e4db2fb62da8f45e56c458d14bfe37423767fd59))
* Sync a trash restore before it counts as done ([4615d12](https://github.com/yak9909/FilesPlus/commit/4615d121fce070548ea505522e2dc5fa4849f446))

## [1.0.0-dev.50](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.49...v1.0.0-dev.50) (2026-12-22)

### 🐛 Bug Fixes

* Keep SMB videos in libVLC steady when the network hangs or drops ([1477071](https://github.com/yak9909/FilesPlus/commit/1477071540a9211d628e0a09c66cca3f46e3cca6))

## [1.0.0-dev.49](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.48...v1.0.0-dev.49) (2026-12-22)

### ✨ New Features

* Play 4K and unsupported videos with libVLC ([2da5f08](https://github.com/yak9909/FilesPlus/commit/2da5f08db9ac923e96f0dda421d80a48e0b12f66))

## [1.0.0-dev.48](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.47...v1.0.0-dev.48) (2026-12-22)

### 🐛 Bug Fixes

* Close the SMB file even when no thread can be started ([1152b53](https://github.com/yak9909/FilesPlus/commit/1152b5329fbb4fef7ffeab93b3a6e09788c97744))
* Read SMB files ahead in parallel and keep what was read across seeks ([4abbbb9](https://github.com/yak9909/FilesPlus/commit/4abbbb9dc2079455cc632d3960eb5fda98f5c317))
* Recover faster from a silent SMB server and never read ahead on repeated reads ([a6972c1](https://github.com/yak9909/FilesPlus/commit/a6972c1c48a2145a5eaea1fef5b5da2be195c3ae))

## [1.0.0-dev.47](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.46...v1.0.0-dev.47) (2026-12-22)

### ✨ New Features

* Paste and send files from the device to SMB folders ([92276c9](https://github.com/yak9909/FilesPlus/commit/92276c9d1a9b62c44ab5f09caf4a69e6986ec03b))

### 🐛 Bug Fixes

* Close a paste record when the server goes away before the first copy ([d4cb890](https://github.com/yak9909/FilesPlus/commit/d4cb890d86dcaa07aed8e7aa1914399dbbd442b5))
* Keep server copies that changed before the paste ended when undoing ([e8f3937](https://github.com/yak9909/FilesPlus/commit/e8f3937e88a9a401cf98b7a3166e26e463370131))
* Keep the recovery notice quiet while a server is off ([ee2acec](https://github.com/yak9909/FilesPlus/commit/ee2acec7a786d220490428b9f47871747d66ba35))

## [1.0.0-dev.46](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.45...v1.0.0-dev.46) (2026-12-16)

### ✨ New Features

* Add a safety test to the diagnostics ([31db81b](https://github.com/yak9909/FilesPlus/commit/31db81b92613db838a532578f77748a48cf16a79))

### 🐛 Bug Fixes

* Never delete a user's file that ended up in a safety test folder ([8db589c](https://github.com/yak9909/FilesPlus/commit/8db589c41d6ac09ebcc0b8507d3cafafa4ada3e2))

## [1.0.0-dev.45](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.44...v1.0.0-dev.45) (2026-12-15)

### ✨ New Features

* Offer undo for the last paste or send ([9249656](https://github.com/yak9909/FilesPlus/commit/924965651be48bb72ceb69f2b1b34f7486c06b41))

### 🐛 Bug Fixes

* Give an undone item its original name back and keep a newer paste's undo ([bcbff24](https://github.com/yak9909/FilesPlus/commit/bcbff2419bbf6824c9c80a66bc2008afb2718058))

## [1.0.0-dev.44](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.43...v1.0.0-dev.44) (2026-12-15)

### ✨ New Features

* Add the FilesPlus trash with restore, permanent delete and expiry ([2491a00](https://github.com/yak9909/FilesPlus/commit/2491a009aad7a456bc60de0f8045d357f3bbd119))

### 🐛 Bug Fixes

* Keep purging the other expired trash items when one is refused ([410be65](https://github.com/yak9909/FilesPlus/commit/410be65d1320890f621fa7ce3f8607c20d39b523))

## [1.0.0-dev.43](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.42...v1.0.0-dev.43) (2026-12-15)

### ✨ New Features

* Run large pastes in the background with progress and cancel ([de9991b](https://github.com/yak9909/FilesPlus/commit/de9991b3aa234b7c448a51a11ee19c8e005acea2))

### 🐛 Bug Fixes

* Keep cut and send responsive while a paste runs ([3f5eb5e](https://github.com/yak9909/FilesPlus/commit/3f5eb5e672905699c99cd6961617253603762d91))
* Keep the clipboard and retries right after large pastes ([2ce70cf](https://github.com/yak9909/FilesPlus/commit/2ce70cf5245fe48c28d0564fbd8d7c80e5894aa1))

## [1.0.0-dev.42](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.41...v1.0.0-dev.42) (2026-12-15)

### ✨ New Features

* Clear the send-to history from the settings ([ceee60c](https://github.com/yak9909/FilesPlus/commit/ceee60c6822fe6f2dbae378c743f8f91541164a1))
* Keep a list of recent paste destinations ([6aea757](https://github.com/yak9909/FilesPlus/commit/6aea7571da0ce4988f63eabc291ef9354a782b88))
* Send files to a recent folder ([313b28c](https://github.com/yak9909/FilesPlus/commit/313b28c35b7ce924e21e2f1ec090b550096cfe21))

### 🐛 Bug Fixes

* Close the selection mode after a send from the folder picker ([410ce1a](https://github.com/yak9909/FilesPlus/commit/410ce1a82f19401b5afee3de4fae9a9f9a48689c))

## [1.0.0-dev.41](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.40...v1.0.0-dev.41) (2026-12-11)

### 🐛 Bug Fixes

* Play GIFs from SMB shares as video ([56c9bf2](https://github.com/yak9909/FilesPlus/commit/56c9bf236b098787939c5b369e9f7c9e6d47ecf2))

## [1.0.0-dev.40](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.39...v1.0.0-dev.40) (2026-12-11)

### ✨ New Features

* Let double-taps reach the ends of short GIFs ([df36c18](https://github.com/yak9909/FilesPlus/commit/df36c1849964cd82525aa92bf5c9a648b9d7bff8))

## [1.0.0-dev.39](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.38...v1.0.0-dev.39) (2026-12-10)

### ✨ New Features

* Play animated GIFs on the preview's video page ([f0c73d5](https://github.com/yak9909/FilesPlus/commit/f0c73d55bc073d992fa37989fe903ba577ab40ec))

### 🐛 Bug Fixes

* Harden GIF as video after review ([872f13f](https://github.com/yak9909/FilesPlus/commit/872f13faed75fa251ba38cb688fa504c6d30b7d6))
* Keep music playing and let the screen sleep on GIF pages ([e669586](https://github.com/yak9909/FilesPlus/commit/e6695860325fed2be8494ffa45922e138136e11d))

## [1.0.0-dev.38](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.37...v1.0.0-dev.38) (2026-12-10)

### ✨ New Features

* Show file names on video tiles in the storage browser grid ([88a5a9a](https://github.com/yak9909/FilesPlus/commit/88a5a9a82df42d4d7ebcf0e7b7e825234581c74a))

## [1.0.0-dev.37](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.36...v1.0.0-dev.37) (2026-12-10)

### ✨ New Features

* Journal file operations and recover interrupted pastes ([63f18b0](https://github.com/yak9909/FilesPlus/commit/63f18b062750d084a79e4f51b534baf8e21edb2e))

## [1.0.0-dev.36](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.35...v1.0.0-dev.36) (2026-12-09)

### 🐛 Bug Fixes

* Open the tapped file in the storage browser preview ([d1af96f](https://github.com/yak9909/FilesPlus/commit/d1af96ff04ffa5d98cd6924c29d7b97366ffd4b5))

## [1.0.0-dev.35](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.34...v1.0.0-dev.35) (2026-12-09)

### 🐛 Bug Fixes

* Retry SMB folder listing once when the server closes the handle ([b47c060](https://github.com/yak9909/FilesPlus/commit/b47c060fd706aaa0718bbe32cffb3c8f95dd72ae))

## [1.0.0-dev.34](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.33...v1.0.0-dev.34) (2026-11-24)

### ✨ New Features

* Copy files and folders into the clipboard and paste verified copies ([4a9a5cf](https://github.com/yak9909/FilesPlus/commit/4a9a5cf8430b94ac80e61130c67e0d38fb8669c9))

## [1.0.0-dev.33](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.32...v1.0.0-dev.33) (2026-11-24)

### ✨ New Features

* Move folders to and from the SD card with SHA-256 verification ([1e6e631](https://github.com/yak9909/FilesPlus/commit/1e6e631f74da343328946a6ad36c07e5499fa2eb))

## [1.0.0-dev.32](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.31...v1.0.0-dev.32) (2026-11-24)

### ✨ New Features

* Move files to and from the SD card with SHA-256 verification ([2be4868](https://github.com/yak9909/FilesPlus/commit/2be486849a07820a715d192e66ded8e9e56827d0))

## [1.0.0-dev.31](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.30...v1.0.0-dev.31) (2026-11-24)

### ✨ New Features

* Show folder names under the icon in narrow grid columns ([3a4964f](https://github.com/yak9909/FilesPlus/commit/3a4964fbbed74bcec36e6867404fe4c38526d808))

## [1.0.0-dev.30](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.29...v1.0.0-dev.30) (2026-11-24)

### ✨ New Features

* Choose grid columns for folders and files in the storage browser ([850f964](https://github.com/yak9909/FilesPlus/commit/850f964c79060befe577741cc2fd5c45e6a4c950))

## [1.0.0-dev.29](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.28...v1.0.0-dev.29) (2026-11-24)

### ✨ New Features

* Let Back return to the screen you switched from ([c369201](https://github.com/yak9909/FilesPlus/commit/c36920187a71f3ba6f5e630620cab1c8c1814b6f))

## [1.0.0-dev.28](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.27...v1.0.0-dev.28) (2026-11-24)

### ✨ New Features

* Save SMB settings as you edit and show changes at once ([392e30f](https://github.com/yak9909/FilesPlus/commit/392e30f633f1bfacbf55b30144ec0914f6d9b618))

## [1.0.0-dev.27](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.26...v1.0.0-dev.27) (2026-11-24)

### 🐛 Bug Fixes

* Record SMB timings and stop idle closes from stalling the share list ([4f44616](https://github.com/yak9909/FilesPlus/commit/4f446162dda029ae3ab94953aa5b328a3bf9fe15))

## [1.0.0-dev.26](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.25...v1.0.0-dev.26) (2026-11-24)

### ✨ New Features

* Keep generated video thumbnails and reuse them ([53b0e82](https://github.com/yak9909/FilesPlus/commit/53b0e82983e0ab0e69ce36d96c349558207bedbd))

## [1.0.0-dev.25](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.24...v1.0.0-dev.25) (2026-11-23)

### ✨ New Features

* Select files by long-pressing them in the preview ([bab10a2](https://github.com/yak9909/FilesPlus/commit/bab10a2bf3f95f9a766e31de3d9b1809cc26303a))

## [1.0.0-dev.24](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.23...v1.0.0-dev.24) (2026-11-23)

### ✨ New Features

* Add an Archives filter chip to the Downloads category ([e3d05e6](https://github.com/yak9909/FilesPlus/commit/e3d05e633cf1cd5e5d6b768e20f0196803ec1163))

## [1.0.0-dev.23](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.22...v1.0.0-dev.23) (2026-11-23)

### ✨ New Features

* Show empty folder tabs only in Downloads, judged by real contents ([dcd46b9](https://github.com/yak9909/FilesPlus/commit/dcd46b93df11f0d69d238803f666babeb6afb820))

## [1.0.0-dev.22](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.21...v1.0.0-dev.22) (2026-11-23)

### ✨ New Features

* Open SMB shares in the original storage browser ([d6c32db](https://github.com/yak9909/FilesPlus/commit/d6c32dbd413d536094133d8e07a3d2ad9e386238))

## [1.0.0-dev.21](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.20...v1.0.0-dev.21) (2026-11-23)

### 🐛 Bug Fixes

* Stop the crash when opening a category or the storage browser menus ([0ab7f89](https://github.com/yak9909/FilesPlus/commit/0ab7f89c541f7fe093f2969c476f46aaab719d4a))

## [1.0.0-dev.20](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.19...v1.0.0-dev.20) (2026-11-23)

### ✨ New Features

* Switch between the storage and media browsers (Task 6) ([5cd589d](https://github.com/yak9909/FilesPlus/commit/5cd589d0d54cd68d5d663ad7a32cc166003d45b1))

## [1.0.0-dev.19](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.18...v1.0.0-dev.19) (2026-11-23)

### ✨ New Features

* Move FilesPlus settings into the app's settings screen and remove the look-alike screens ([cc51db4](https://github.com/yak9909/FilesPlus/commit/cc51db4884f31d9194b3ecc3a52fba07a85653a5))
* Paste the clipboard from both browsers (Task 5b) ([b013584](https://github.com/yak9909/FilesPlus/commit/b01358402c013e91d2ff16109b44d65819b3d082))

## [1.0.0-dev.18](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.17...v1.0.0-dev.18) (2026-11-12)

### ✨ New Features

* Add FilesLook (reuse the app's layouts by name) and a UI sample in diagnostics ([1c5f14d](https://github.com/yak9909/FilesPlus/commit/1c5f14d9e13476a0ad96833b2fa5e2aba2e2bf32))
* Add the browse core (Location, BrowseSource, LocalSource, ThumbLoader) ([a8a168e](https://github.com/yak9909/FilesPlus/commit/a8a168e9a09234835faee6c75c13073d594f2bf8))
* Add the destination browser (BrowseActivity, pick mode) with a diagnostics test entry ([2801de1](https://github.com/yak9909/FilesPlus/commit/2801de174bf13a9f9f625cf290ee00021deba850))

### 🐛 Bug Fixes

* Republish the pre-release after the failed dev.18 release run ([9b0ec9c](https://github.com/yak9909/FilesPlus/commit/9b0ec9caf23ab72b4502fa2353bf7c6d0071faf9))

## [1.0.0-dev.18](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.17...v1.0.0-dev.18) (2026-11-12)

### ✨ New Features

* Add FilesLook (reuse the app's layouts by name) and a UI sample in diagnostics ([1c5f14d](https://github.com/yak9909/FilesPlus/commit/1c5f14d9e13476a0ad96833b2fa5e2aba2e2bf32))
* Add the browse core (Location, BrowseSource, LocalSource, ThumbLoader) ([a8a168e](https://github.com/yak9909/FilesPlus/commit/a8a168e9a09234835faee6c75c13073d594f2bf8))
* Add the destination browser (BrowseActivity, pick mode) with a diagnostics test entry ([2801de1](https://github.com/yak9909/FilesPlus/commit/2801de174bf13a9f9f625cf290ee00021deba850))

## [1.0.0-dev.18](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.17...v1.0.0-dev.18) (2026-11-12)

### ✨ New Features

* Add FilesLook (reuse the app's layouts by name) and a UI sample in diagnostics ([1c5f14d](https://github.com/yak9909/FilesPlus/commit/1c5f14d9e13476a0ad96833b2fa5e2aba2e2bf32))
* Add the browse core (Location, BrowseSource, LocalSource, ThumbLoader) ([a8a168e](https://github.com/yak9909/FilesPlus/commit/a8a168e9a09234835faee6c75c13073d594f2bf8))
* Add the destination browser (BrowseActivity, pick mode) with a diagnostics test entry ([2801de1](https://github.com/yak9909/FilesPlus/commit/2801de174bf13a9f9f625cf290ee00021deba850))

## [1.0.0-dev.18](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.17...v1.0.0-dev.18) (2026-11-12)

### ✨ New Features

* Add FilesLook (reuse the app's layouts by name) and a UI sample in diagnostics ([1c5f14d](https://github.com/yak9909/FilesPlus/commit/1c5f14d9e13476a0ad96833b2fa5e2aba2e2bf32))
* Add the browse core (Location, BrowseSource, LocalSource, ThumbLoader) ([a8a168e](https://github.com/yak9909/FilesPlus/commit/a8a168e9a09234835faee6c75c13073d594f2bf8))

## [1.0.0-dev.18](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.17...v1.0.0-dev.18) (2026-11-12)

### ✨ New Features

* Add FilesLook (reuse the app's layouts by name) and a UI sample in diagnostics ([1c5f14d](https://github.com/yak9909/FilesPlus/commit/1c5f14d9e13476a0ad96833b2fa5e2aba2e2bf32))

## [1.0.0-dev.17](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.16...v1.0.0-dev.17) (2026-11-12)

### ✨ New Features

* Restyle Mod settings like the original Files settings and collapse the diagnostics log ([da1eb8a](https://github.com/yak9909/FilesPlus/commit/da1eb8a14357110cd31a30fd5551a13de9f745a6))

## [1.0.0-dev.16](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.15...v1.0.0-dev.16) (2026-11-11)

### 🐛 Bug Fixes

* Log how each folder tab resolves to a folder in the diagnostics ([ff9975c](https://github.com/yak9909/FilesPlus/commit/ff9975c850d752917d392686a9649cb028ab8bcd))

## [1.0.0-dev.15](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.14...v1.0.0-dev.15) (2026-11-11)

### 🐛 Bug Fixes

* Move files by reserving the target name and renaming, never copy and delete ([d44d730](https://github.com/yak9909/FilesPlus/commit/d44d7304b009301199d06362572b2945e3cccf25))

## [1.0.0-dev.14](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.13...v1.0.0-dev.14) (2026-11-11)

### ✨ New Features

* Move deleted folders to a recoverable trash instead of deleting them ([bdbddd4](https://github.com/yak9909/FilesPlus/commit/bdbddd4774df53a15031b3f0f93d790926429216))

## [1.0.0-dev.13](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.12...v1.0.0-dev.13) (2026-11-11)

### ✨ New Features

* Make the SMB share optional and list the server shares ([bfcd5e3](https://github.com/yak9909/FilesPlus/commit/bfcd5e309bdf236d7230c70fe821c3ed928cd1d3))

### 🐛 Bug Fixes

* Protect camera and screenshot folders from deletion and show exact counts ([250a8ad](https://github.com/yak9909/FilesPlus/commit/250a8ad7a34c7f9ed170d6d8365b85e1aa929624))

## [1.0.0-dev.12](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.11...v1.0.0-dev.12) (2026-11-11)

### 🐛 Bug Fixes

* Run folder tab hooks after the original method instead of before return-void ([4f53e67](https://github.com/yak9909/FilesPlus/commit/4f53e674b39ed03dfd19ed3d851b1236bf1d23a2))

## [1.0.0-dev.11](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.10...v1.0.0-dev.11) (2026-11-11)

### ✨ New Features

* Add a read-only SMB documents provider ([2bca39f](https://github.com/yak9909/FilesPlus/commit/2bca39f1cd793438778341c9aba4abcee24d4cc1))

## [1.0.0-dev.10](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.9...v1.0.0-dev.10) (2026-11-11)

### ✨ New Features

* Save SMB connections and add the SMB file layer ([8d48560](https://github.com/yak9909/FilesPlus/commit/8d48560359e5001608dd94706f03e9c9cc8f508a))

## [1.0.0-dev.9](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.8...v1.0.0-dev.9) (2026-11-11)

### ✨ New Features

* Add smbj and an SMB connection test to the diagnostics ([835eb5d](https://github.com/yak9909/FilesPlus/commit/835eb5da0b6edc4b0c9397d70c5fe040a0d69992))

## [1.0.0-dev.8](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.7...v1.0.0-dev.8) (2026-11-11)

### ✨ New Features

* Add move destination history and background move queue ([5d9bf82](https://github.com/yak9909/FilesPlus/commit/5d9bf82e93fd1cd52d1ba7c3b4f0148f266f38d2))
* Remove the moved file from the preview pager ([0758e18](https://github.com/yak9909/FilesPlus/commit/0758e1817f3d9f87f0a00a99511dd29595e3c0cb))
* Send the preview file or selection to a chosen folder ([aa96fe1](https://github.com/yak9909/FilesPlus/commit/aa96fe1697106e9ee7d4ef30f671f4adb20bb39f))

## [1.0.0-dev.7](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.6...v1.0.0-dev.7) (2026-11-11)

### ✨ New Features

* Add select items to the preview menu ([c3ebb16](https://github.com/yak9909/FilesPlus/commit/c3ebb16d9b0a5745459bf10348636aa7d48a51d0))
* Hand the preview selection over to the list selection mode ([040ad54](https://github.com/yak9909/FilesPlus/commit/040ad545991f410e33d2accca363565cd7aead55))
* Show a check mark on selected files in the preview ([30527c7](https://github.com/yak9909/FilesPlus/commit/30527c76cb65b44ac876c122d81cd4c756eb2c40))

### 🐛 Bug Fixes

* Keep the preview selection across rotation and recreation ([7cb9a03](https://github.com/yak9909/FilesPlus/commit/7cb9a035ee0d22f4c41afc59c72575b9cc6378ec))

## [1.0.0-dev.6](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.5...v1.0.0-dev.6) (2026-11-11)

### ✨ New Features

* Move selected files to the current folder tab ([640b222](https://github.com/yak9909/FilesPlus/commit/640b222dffdc03dc21392fb32a4b41fe31b8c265))

## [1.0.0-dev.5](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.4...v1.0.0-dev.5) (2026-11-11)

### ✨ New Features

* Optionally show empty folders as category tabs ([c7b0e88](https://github.com/yak9909/FilesPlus/commit/c7b0e88c7e7bb4b82a6848384cc5e470e377a5df))

## [1.0.0-dev.4](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.3...v1.0.0-dev.4) (2026-11-11)

### ✨ New Features

* Allow double-tap rewind near the start to go to the start ([70586c4](https://github.com/yak9909/FilesPlus/commit/70586c4c96783b4ff9cc732064a19dcf0a8cfbd7))
* Delete the current folder from category tabs ([3db74df](https://github.com/yak9909/FilesPlus/commit/3db74df0b3128011fbca7af220762101812a8756))

## [1.0.0-dev.3](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.2...v1.0.0-dev.3) (2026-11-11)

### 🐛 Bug Fixes

* Show app ABI in diagnostics and label audio tracks correctly ([3216e4b](https://github.com/yak9909/FilesPlus/commit/3216e4b6247f69cb477078880cf23b5381c61154))

## [1.0.0-dev.2](https://github.com/yak9909/FilesPlus/compare/v1.0.0-dev.1...v1.0.0-dev.2) (2026-11-10)

### ✨ New Features

* Rename project to FilesPlus ([4c42152](https://github.com/yak9909/FilesPlus/commit/4c4215235018b3a9a1d8bf6745fe6fa9ff8d7411))

## 1.0.0-dev.1 (2026-11-10)

### ✨ New Features

* Add change package name patch ([114c711](https://github.com/yak9909/ModdedFiles/commit/114c7117a24a6a6e88908a2f845c2eb0b3e539aa))
* Add custom skip duration patch ([6f9b2f9](https://github.com/yak9909/ModdedFiles/commit/6f9b2f951f03586ce3f9f337daf2d0478873a58b))
* Add high-resolution playback patch ([866dda9](https://github.com/yak9909/ModdedFiles/commit/866dda91f319a564f309a10194a97243d451e3b2))
* Add ModKit integration and Mod settings screen ([be2b0d6](https://github.com/yak9909/ModdedFiles/commit/be2b0d68b98bf77b1baba5fdfdcc621af28f7e51))
