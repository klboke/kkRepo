import { criteriaSearchParams } from "./criteria.js";
import { ALL_SEARCH_FORMAT, COMPONENT_SEARCH_LIMIT, CUSTOM_SEARCH_FORMAT, DEFAULT_SEARCH_FORMAT, normalizeCustomSearchFormat, normalizeSearchFormat } from "../shell/routes.js";

const CRITERIA_PAGE_SIZE = 50;

function componentSearchParams(format, keyword, customFormat = DEFAULT_SEARCH_FORMAT) {
  const params = new URLSearchParams();
  const q = (keyword || "").trim();
  if (q) params.set("q", q);
  const normalizedFormat = normalizeSearchFormat(format);
  const effectiveFormat = normalizedFormat === CUSTOM_SEARCH_FORMAT
    ? normalizeCustomSearchFormat(customFormat)
    : normalizedFormat;
  if (effectiveFormat !== ALL_SEARCH_FORMAT) params.set("format", effectiveFormat);
  params.set("limit", String(COMPONENT_SEARCH_LIMIT));
  return params;
}

async function fetchSearchComponents(format, keyword, customFormat = DEFAULT_SEARCH_FORMAT, dockerCursor = null) {
  const params = componentSearchParams(format, keyword, customFormat);
  if (dockerCursor) params.set("dockerCursor", dockerCursor);
  const res = await fetch(`/internal/search/components?${params.toString()}`, {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (!res.ok) throw new Error(`Search failed: ${res.status}`);
  return res.json();
}

/** The same search narrowed by coordinates, page by page. */
async function fetchCriteriaComponents(criteria, format, continuationToken = null) {
  const params = criteriaSearchParams(criteria, format);
  params.set("limit", String(CRITERIA_PAGE_SIZE));
  if (continuationToken) params.set("continuationToken", continuationToken);
  const res = await fetch(`/internal/search/components?${params.toString()}`, {
    headers: { Accept: "application/json" },
    cache: "no-store",
  });
  if (!res.ok) throw new Error(String(res.status));
  return res.json();
}

export { fetchCriteriaComponents, fetchSearchComponents };
