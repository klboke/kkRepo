package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.util.List;
import java.util.Map;

public interface CacheVersionDao {
  long bump(String name);

  long current(String name);

  long sum(List<String> names);

  Map<String, Long> select(List<String> names);
}
