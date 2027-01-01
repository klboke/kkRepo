package com.github.klboke.kkrepo.server.routing;

/**
 * Marker for controllers that serve repository content URLs.
 *
 * <p>{@link RepositoryErrorAdvice} maps the shared repository exceptions to their HTTP statuses for
 * every controller that carries this marker, so a staging session URL answers 404 for missing
 * content exactly like the normal repository URL.
 */
public interface RepositoryHttpController {
}
