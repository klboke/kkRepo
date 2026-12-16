import { escapeHtml } from "../details/format.js";
import { lucideIcon } from "../controls/icons.js";
import { listState } from "../repositories/list.js";
import { ALL_SEARCH_FORMAT } from "../shell/routes.js";

// Nexus criterion IDs, as written in its #browse/search links, and the /service/rest/v1/search
// parameter that evaluates each one. Any other ID is shown as unsupported and never searched.
const SEARCH_CRITERIA = {
  keyword: { label: "Keyword", parameter: "q" },
  repository_name: { label: "Repository", parameter: "repository" },
  group: { label: "Group", parameter: "group" },
  "group.raw": { label: "Group", parameter: "group" },
  "name.raw": { label: "Name", parameter: "name" },
  version: { label: "Version", parameter: "version" },
  "attributes.maven2.groupId": { label: "Group ID", parameter: "group", format: "maven2" },
  "attributes.maven2.artifactId": { label: "Artifact ID", parameter: "name", format: "maven2" },
  "attributes.nuget.id": { label: "ID", parameter: "name", format: "nuget" },
};

const CRITERION_SEPARATOR = " AND ";

/** Reads the encoded `id=value AND id=value` list of a Nexus search link. */
function parseSearchCriteria(encoded) {
  // Nexus appends the opened component and asset as further segments after an unencoded colon.
  const [list] = encoded.split(":");
  let text = list;
  try {
    text = decodeURIComponent(list);
  } catch {
    // A hand-written link may hold a bare percent sign.
  }
  const criteria = new Map();
  let lastId = "";
  for (const part of text.split(CRITERION_SEPARATOR)) {
    const separator = part.indexOf("=");
    if (separator > 0) {
      lastId = part.slice(0, separator).trim();
      criteria.set(lastId, part.slice(separator + 1));
    } else if (lastId) {
      criteria.set(lastId, `${criteria.get(lastId)}${CRITERION_SEPARATOR}${part}`);
    }
  }
  return Array.from(criteria, ([id, value]) => ({ id, value: value.trim() })).filter(({ value }) => value);
}

function encodeSearchCriteria(criteria) {
  return encodeURIComponent(criteria.map(({ id, value }) => `${id}=${value}`).join(CRITERION_SEPARATOR));
}

function unquoted(value) {
  return value.length > 1 && value.startsWith('"') && value.endsWith('"') ? value.slice(1, -1) : value;
}

/** Why a criterion cannot be evaluated for this format, or an empty string. */
function searchCriterionProblem({ id, value }, format) {
  const definition = Object.hasOwn(SEARCH_CRITERIA, id) ? SEARCH_CRITERIA[id] : null;
  if (id === "format") return `Repository format not supported: ${value}`;
  if (!definition) return `Search criterion not supported: ${id}`;
  if (id === "keyword") return "";
  const repository = id === "repository_name"
    && listState.repositoriesCache.find((candidate) => candidate.name === unquoted(value));
  if (format === "docker" || repository?.format === "docker") {
    return "Docker images can only be searched by keyword";
  }
  if (definition.format && format !== ALL_SEARCH_FORMAT && format !== definition.format) {
    return `${definition.label} does not apply to this format`;
  }
  return "";
}

/** Whether the criteria need more than the keyword and format search of /internal/search. */
function hasCoordinateCriteria(criteria) {
  return criteria.some(({ id }) => id !== "keyword");
}

/** Builds the /service/rest/v1/search parameters; throws when a criterion cannot be honored. */
function nexusSearchParams(criteria, format) {
  const params = new URLSearchParams();
  let effectiveFormat = format;
  for (const criterion of criteria) {
    const problem = searchCriterionProblem(criterion, effectiveFormat);
    if (problem) throw new Error(problem);
    const { label, parameter, format: criterionFormat } = SEARCH_CRITERIA[criterion.id];
    if (criterionFormat) effectiveFormat = criterionFormat;
    const value = unquoted(criterion.value);
    if (/\?|\*./.test(value)) throw new Error(`${label} only supports a single * at the end`);
    if (params.has(parameter)) throw new Error(`${label} is set twice`);
    params.set(parameter, parameter === "q" ? keywordQuery(criterion.value) : value);
  }
  if (effectiveFormat !== ALL_SEARCH_FORMAT) params.set("format", effectiveFormat);
  return params;
}

/**
 * The endpoint takes one term whose words must all match. As in a search without other criteria,
 * an unquoted keyword also matches longer words.
 */
function keywordQuery(keyword) {
  const value = unquoted(keyword);
  const term = value.trim().replace(/\s+/g, "-");
  return value !== keyword || term.includes(":") || term.endsWith("*") ? term : `${term}*`;
}

function criterionRow({ id, value }, format) {
  const problem = searchCriterionProblem({ id, value }, format);
  const label = Object.hasOwn(SEARCH_CRITERIA, id) ? SEARCH_CRITERIA[id].label : id === "format" ? "Format" : id;
  return `
    <div class="search-criterion${problem ? " is-unsupported" : ""}">
      <label>
        <span>${escapeHtml(label)}</span>
        <input type="search" data-search-criterion="${escapeHtml(id)}" value="${escapeHtml(value)}"
            placeholder="Any" title="${escapeHtml(problem)}"${problem ? ' aria-invalid="true"' : ""}>
      </label>
      <button class="row-action" type="button" data-remove-criterion aria-label="Remove" title="Remove">${lucideIcon("x")}</button>
    </div>`;
}

function showSearchCriteria(criteria, format) {
  document.getElementById("component-criteria").innerHTML =
    criteria.filter(({ id }) => id !== "keyword").map((criterion) => criterionRow(criterion, format)).join("");
}

/** The criteria entered in the form, with the keyword first; blank ones are left out. */
function enteredSearchCriteria() {
  const fields = Array.from(document.querySelectorAll("[data-search-criterion]"),
    (input) => ({ id: input.dataset.searchCriterion, value: input.value.trim() }));
  return [{ id: "keyword", value: document.getElementById("component-keyword").value.trim() }, ...fields]
    .filter(({ value }) => value);
}

function addSearchCriterion(name, format) {
  const ids = format === "maven2"
    ? { group: "attributes.maven2.groupId", name: "attributes.maven2.artifactId" }
    : { group: "group.raw", name: "name.raw" };
  const id = ids[name] || name;
  const container = document.getElementById("component-criteria");
  const field = () => container.querySelector(`[data-search-criterion="${id}"]`);
  if (!field()) container.insertAdjacentHTML("beforeend", criterionRow({ id, value: "" }, format));
  field().focus();
}

export {
  addSearchCriterion,
  encodeSearchCriteria,
  enteredSearchCriteria,
  hasCoordinateCriteria,
  nexusSearchParams,
  parseSearchCriteria,
  showSearchCriteria,
};
