package com.github.klboke.kkrepo.server.cache;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;

/** The member dependency of a persisted group cache, including rows from older replicas. */
public interface GroupCachePolicy {
  RepositoryFormat format();

  /** Returns null for rows this policy does not own. */
  String memberPath(AssetRecord cache);

  /** A single matching member suffices to keep the cached row. */
  boolean matchesMember(AssetRecord cache, AssetRecord member);
}
