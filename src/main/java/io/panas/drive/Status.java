package io.panas.drive;

import java.time.Instant;

record Status(String key, String detail, boolean busy, long bytes, long total, Instant lastSync) { }
