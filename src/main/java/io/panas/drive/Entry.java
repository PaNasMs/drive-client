package io.panas.drive;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
record Entry(String path, String id, String revision, long size, long modifiedNs, boolean directory, boolean deleted) { }
