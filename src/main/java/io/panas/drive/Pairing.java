package io.panas.drive;

import java.nio.file.Path;

record Pairing(Folder folder, String storage, String grantHash) {
    Path root() {
        return Path.of(storage);
    }
}
