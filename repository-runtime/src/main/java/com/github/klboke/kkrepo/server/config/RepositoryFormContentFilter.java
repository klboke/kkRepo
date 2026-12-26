package com.github.klboke.kkrepo.server.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.servlet.filter.OrderedFormContentFilter;
import org.springframework.stereotype.Component;

/**
 * Replaces the filter Spring Boot auto-configures to expose the fields of PUT, PATCH and DELETE
 * forms as request parameters. That filter consumes the body, which on a repository URL is the
 * content to store or to hand to a plugin, so those URLs keep their original stream. Every other
 * endpoint keeps the default behavior.
 */
@Component
@ConditionalOnBooleanProperty(name = "spring.mvc.formcontent.filter.enabled", matchIfMissing = true)
class RepositoryFormContentFilter extends OrderedFormContentFilter {

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return request.getRequestURI()
        .startsWith(request.getContextPath() + RepositoryUrlPrefix.path(request));
  }
}
