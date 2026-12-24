package io.panas.drive;

import java.time.Instant;

record Activity(Instant time, String id, String key, String path) { }
