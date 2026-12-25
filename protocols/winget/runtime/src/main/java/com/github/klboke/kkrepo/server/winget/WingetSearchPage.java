package com.github.klboke.kkrepo.server.winget;

import com.github.klboke.kkrepo.protocol.winget.WingetPackage;

import java.util.List;

/**
 * One WinGet manifest search page plus the cursor of the next one, or {@code null} when no result
 * remains. Group searches aggregate their members and never return a cursor.
 */
public record WingetSearchPage(List<WingetPackage> packages, WingetSearchCursor next) {
  public WingetSearchPage {
    packages = packages == null ? List.of() : List.copyOf(packages);
  }

  public static WingetSearchPage empty() {
    return new WingetSearchPage(List.of(), null);
  }
}
