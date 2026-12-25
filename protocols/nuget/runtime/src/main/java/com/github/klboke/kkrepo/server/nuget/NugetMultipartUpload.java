package com.github.klboke.kkrepo.server.nuget;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;

/** Locates the package sent by {@code dotnet nuget push} and {@code nuget.exe push}. */
public final class NugetMultipartUpload {
  private NugetMultipartUpload() {
  }

  public static Part packagePart(HttpServletRequest request) throws IOException {
    try {
      Part firstFile = null;
      for (Part part : request.getParts()) {
        if (part == null || part.getSize() <= 0) {
          continue;
        }
        boolean namedPackage = "package".equals(part.getName());
        boolean hasFilename = part.getSubmittedFileName() != null
            && !part.getSubmittedFileName().isBlank();
        if (namedPackage) {
          return part;
        }
        if (firstFile == null && hasFilename) {
          firstFile = part;
        }
      }
      if (firstFile != null) {
        return firstFile;
      }
      throw new RepositoryExceptions.LayoutPolicyViolation("NuGet multipart upload requires a package file part");
    } catch (ServletException e) {
      throw new RepositoryExceptions.LayoutPolicyViolation("Invalid NuGet multipart upload");
    }
  }
}
