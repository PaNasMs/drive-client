package io.panas.drive;

import com.fasterxml.jackson.annotation.JsonProperty;

record Version(String id, long size, @JsonProperty("saved") long savedNs) { }
