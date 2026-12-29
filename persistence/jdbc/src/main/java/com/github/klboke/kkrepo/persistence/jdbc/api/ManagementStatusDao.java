package com.github.klboke.kkrepo.persistence.jdbc.api;

import java.util.List;

public interface ManagementStatusDao {
  boolean writable();

  List<String> activeSchedulers(String schedulerName, long nowMillis);
}
