package io.panas.drive;

import java.util.List;

record Page(List<Entry> changes, String cursor, boolean more) { }
