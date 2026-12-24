package io.panas.drive;

import java.io.IOException;

final class RemoteFailure extends IOException {
    private static final long serialVersionUID = 1L;
    private final int code;

    RemoteFailure(int status) {
        super(switch (status) {
            case 401, 403 -> "access";
            case 409, 410 -> "conflict";
            case 429, 503 -> "busy";
            case 507, 413 -> "storage";
            case 400, 404 -> "invalid";
            default -> "failed";
        });
        code = status;
    }

    int status() {
        return code;
    }
}
