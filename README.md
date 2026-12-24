# PaNas Drive Client

Sync files directly with the [PaNas Drive server](https://github.com/PaNasMs/module-drive) on a PaNasMs NAS. You can keep a full copy of one folder and open files on demand in another. Each connection has its own NAS address, token, local path, direction, exclusions and speed limit.

## Install

Choose an installer from [Releases](https://github.com/PaNasMs/drive-client/releases). Each includes a Java runtime. Compare the SHA-256 checksum with `SHA256SUMS`. These builds have no platform code signature or Apple notarization. Local security policy may block them.

| System | Package | Files on demand |
| --- | --- | --- |
| Linux x86-64 | DEB or RPM | Install FUSE 2 compatibility libraries and a working fusermount helper. On Ubuntu 24.04 use libfuse2t64 and fuse3. |
| Windows x64 | MSI or EXE | Install [WinFsp](https://winfsp.dev/) with FUSE support. Choose an unused drive letter. |
| macOS | DMG for Apple silicon or Intel | Install and approve [macFUSE](https://macfuse.github.io/). The macOS mount needs hardware testing. |

Linux needs GTK 3, `secret-tool` and an unlocked Secret Service keyring. Windows uses DPAPI under the signed-in user account. macOS uses Keychain. Full copies work without a filesystem driver. The client can start at sign-in. On desktops with a supported system tray, closing the window keeps the client running. Choose **Quit PaNas Drive** to stop it. On other desktops, keep the window open.

## Connect a folder

1. Open **PaNas Drive → Folders** on the NAS. Add the NAS folder, select **Connect device** and copy the token. Use a separate token for each computer and folder.
2. In the desktop app select **Connect folder**, enter a name, the NAS address and the token. Use HTTPS with a trusted certificate. Direct HTTP works on a trusted private network and exposes the token and files to anyone who can read the connection.
3. Choose a local folder and sync direction. Start with an empty folder to avoid merging existing files. Two-way sync propagates deletions. NAS-side Cloud Sync tasks may send them to other services. An existing GitHub backup accepts writes only if the NAS administrator enabled auto-push.
4. To save disk space, enable **Files on demand** for this connection. Use an empty local mount point or a free Windows drive letter. Upload-only connections require a full copy.
5. Add any excluded relative paths, one per line, using forward slashes. Set the speed limit in KiB/s or use zero for unlimited transfers. Check the first sync in **Activity**.

Each run checks the NAS for new revisions. Local file events trigger earlier scans. A separate periodic scan catches missed events. The server scans the tree for each changes page, so the first sync of a large folder can take time. A busy NAS or network interruption triggers a retry. If access expires, remove the connection, revoke its token on the NAS, and connect with a new one.

## Switch storage modes

Use **Edit connection**. Close open files, resume the connection and let pending changes sync first. An unreachable NAS or an unresolved local change blocks the switch. Keep the local data and the destination on the same filesystem.

- **Full copy to files on demand.** The client moves the local tree into a cache. Files you already have stay available offline while the client is running. Newly listed files download when an application reads their content. Linux and macOS can keep the same path. Windows needs a free drive letter.
- **Files on demand to full copy.** The cache becomes the local tree. The client downloads missing files in the background. Allow space for the full selection. On Windows choose an empty folder. On Linux and macOS you can keep the same path.
- **Free up space.** This separate action checks the NAS, then removes unchanged, synced copies from the cache. It never requests deletion on the NAS. The next read downloads the file again. New opens wait during cleanup.

The virtual view uses a mounted filesystem. It downloads whole files when applications read them. Previewers and indexers may also trigger downloads. Closing an editor can trigger an upload. Exclusions stop sync, and existing local files can remain on disk. A disconnected mount has no online access. Keep the client running to see cached files through the virtual folder.

## Recovery and limits

Keep backups. Files on the NAS remain after you remove a connection. Local data also stays on disk. The app keeps connection state under `~/.panas-drive`. Unix mount caches normally live next to the mount point in a hidden `.panasms-cache-<id>` directory. New Windows virtual connections use a cache under their connection state. A converted full copy keeps its cache beside the original location. Do not edit the cache or remove `.panasms-drive-root` manually.

The client preserves conflicting edits as `Drive conflict <id>` copies. A synced file removed on the NAS goes to the local `.panasms-trash` folder. Choose **File versions** and enter a relative path to inspect or restore a saved NAS revision. Stop and review unexpected bulk deletions. Restoring missing local files allows sync to continue. Unsupported names, symbolic links, case collisions, `.git` and reserved PaNasMs paths are excluded from normal sync. Avoid overlapping connections.

The client checks GitHub for newer releases when automatic checks are enabled. You choose when to install an update. The NAS handles cloud providers and GitHub pushes independently of the desktop client.

## Build and test

Use JDK 25, Maven, Python 3 and the native packaging tools for your OS. Run each check separately.

    mvn checkstyle:check
    mvn pmd:check
    mvn test
    mvn clean package
    python3 packaging/build.py

To run the Linux mount tests, use `mvn -Dpanas.test.fuse=true test` with access to /dev/fuse. On Windows use `mvn "-Dpanas.test.winfsp=true" test` with WinFsp installed. The packaging script opens a temporary test window using the bundled runtime before it creates installers. CI builds each target on its own OS. Artifacts are in `target/release`.

## Publish a release

Set the project version in `pom.xml` to a new three-part version and merge the pull request into `main`. GitHub Actions builds and tests all platforms, tags the tested commit and publishes the six installers with `SHA256SUMS`. Pull requests and manual dispatches only build and test. A push to a matching version tag also supports the existing release process.

A repeat build leaves published versions intact. If an upload fails, rerun the failed job on the original commit to finish the draft.

See [LICENSE](LICENSE) and [NOTICE](NOTICE) for the terms covering original code. Bundled dependencies retain their own licenses.
