package io.panas.drive;

import java.nio.file.Path;
import java.util.List;

record Folder(String id, String name, String address, Path local, boolean onDemand, Mode mode,
              List<String> excludes, int limitKiB, boolean paused) {
    Folder {
        excludes = List.copyOf(excludes);
    }

    Folder paused(boolean value) {
        return new Folder(id, name, address, local, onDemand, mode, excludes, limitKiB, value);
    }
}
