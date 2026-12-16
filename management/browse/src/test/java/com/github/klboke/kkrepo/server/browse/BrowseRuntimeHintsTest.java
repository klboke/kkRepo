package com.github.klboke.kkrepo.server.browse;

import static com.github.klboke.kkrepo.server.support.BindingAssertions.assertRecordBinding;

import com.github.klboke.kkrepo.server.management.NexusAssetController;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;

class BrowseRuntimeHintsTest {
  @Test
  void registersBrowseSearchDeletionAndAssetPayloads() {
    var hints = new RuntimeHints();
    new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(
        hints, BrowseController.class,
        BrowseContentDeleteController.class,
        BrowseDirectoryDeletionController.class,
        ComponentSearchController.class,
        NexusAssetController.class);
    for (var type : List.of(
        BrowseController.BrowseListing.class,
        BrowseController.BrowseEntry.class,
        BrowseAssetDetailService.BrowseAssetDetail.class,
        BrowseContentDeleteController.BrowseDeleteResult.class,
        BrowseDirectoryDeletionService.Command.class,
        BrowseDirectoryDeletionService.Item.class,
        BrowseDirectoryDeletionService.Preview.class,
        BrowseDirectoryDeletionService.Result.class,
        ComponentSearchController.ComponentSearchResponse.class,
        ComponentSearchController.ComponentSearchItem.class,
        NexusAssetManagementService.AssetSummaryView.class,
        NexusAssetManagementService.AssetDetailView.class,
        NexusAssetManagementService.AssetPage.class)) {
      assertRecordBinding(hints, type);
    }
  }
}
