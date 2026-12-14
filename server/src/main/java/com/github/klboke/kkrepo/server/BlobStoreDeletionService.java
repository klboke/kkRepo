package com.github.klboke.kkrepo.server;

import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BlobStoreDao.DeleteResult;
import com.github.klboke.kkrepo.server.runtime.BlobStorageRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BlobStoreDeletionService {
  private static final Logger log = LoggerFactory.getLogger(BlobStoreDeletionService.class);
  private final BlobStoreDao blobStoreDao;
  private final BlobStorageRegistry registry;
  private final TransactionTemplate transactions;

  public BlobStoreDeletionService(
      BlobStoreDao blobStoreDao,
      BlobStorageRegistry registry,
      PlatformTransactionManager transactionManager) {
    this.blobStoreDao = blobStoreDao;
    this.registry = registry;
    this.transactions = new TransactionTemplate(transactionManager);
  }

  public void deleteEmpty(long id) {
    DeleteResult result;
    try {
      result = transactions.execute(status -> blobStoreDao.deleteEmptyById(id));
    } catch (DataIntegrityViolationException conflict) {
      // Covers references added concurrently or by a newer schema version.
      throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Blob store is still referenced and cannot be deleted", conflict);
    }
    switch (result) {
      case DELETED -> {
        // The database commit is already final. A cache or watermark outage must not
        // turn a successful DELETE into a 500; every replica also reconciles on schedule.
        try {
          registry.invalidate(id);
        } catch (RuntimeException error) {
          log.warn("Failed evicting deleted blob-store client {}; scheduled refresh will retry", id, error);
        }
        try {
          registry.refreshAllAndBroadcast();
        } catch (RuntimeException error) {
          log.warn("Failed broadcasting deleted blob-store {}; scheduled refresh will retry", id, error);
        }
      }
      case NOT_FOUND -> throw new ResponseStatusException(HttpStatus.NOT_FOUND,
          "Blob store not found");
      case REPOSITORY_IN_USE -> throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Blob store is still used by a repository");
      case BLOBS_REMAIN -> throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Blob store still has registered blobs, including pending deletions");
      case UPLOADS_IN_PROGRESS -> throw new ResponseStatusException(HttpStatus.CONFLICT,
          "Blob store still has upload sessions");
    }
  }
}
