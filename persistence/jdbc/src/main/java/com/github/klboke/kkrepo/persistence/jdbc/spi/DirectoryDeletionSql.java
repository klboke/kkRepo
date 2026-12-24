package com.github.klboke.kkrepo.persistence.jdbc.spi;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Bounded, exact-ID statements for directory deletion. Bind the sorted IDs as a JSON array,
 * then the repository ID and (for Browse leaves only) the parent ID. The child probe checks
 * all references to the locked parents, so it takes only the ID array.
 */
public record DirectoryDeletionSql(
    String lockComponents, String lockAssets, String lockLeaves, String findChild,
    String deleteLeaves, String deleteAssets, String deleteEmptyComponents) {
  public static String ids(List<Long> values) {
    return values.stream().map(String::valueOf).collect(Collectors.joining(",", "[", "]"));
  }
}
