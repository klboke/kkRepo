package com.github.klboke.kkrepo.protocol.yum;

public record RpmDependency(String name, String flags, String epoch, String version, String release, boolean pre) {
}
