const declarations = require("../../../../scripts/ui/test-fixture.cjs")("browse");
const assert = require("node:assert/strict");
const test = require("node:test");
const vm = require("node:vm");

function load(globals = {}) {
  const context = declarations.context({
    URLSearchParams, encodeURIComponent, decodeURIComponent,
    repositoriesCache: [{ name: "releases", format: "maven2" }, { name: "images", format: "docker" }],
    window: { location: { hash: "" } },
    escapeHtml: (value) => String(value).replaceAll('"', "&quot;"),
    lucideIcon: () => "",
    ...globals,
  });
  vm.runInContext(declarations(
    "APP_HASH_PREFIX", "BROWSE_HASH", "DEFAULT_SEARCH_FORMAT", "ALL_SEARCH_FORMAT", "CUSTOM_SEARCH_FORMAT",
    "SEARCH_ROUTE_FORMAT", "FORMAT_ROUTE_SEGMENT", "normalizeSearchFormat", "normalizeCustomSearchFormat",
    "searchHash", "parseBrowseHash", "parseNexusSearchRoute",
    "SEARCH_CRITERIA", "CRITERION_SEPARATOR", "parseSearchCriteria", "encodeSearchCriteria", "unquoted",
    "searchCriterionProblem", "hasCoordinateCriteria", "criteriaSearchParams", "criterionRow",
    "searchCriterionChoices", "addSearchCriterion",
    "CRITERIA_PAGE_SIZE", "fetchCriteriaComponents",
  ), context);
  return context;
}

const plain = (value) => JSON.parse(JSON.stringify(value));

test("the criterion menu uses the input labels and Nexus IDs for the selected format", () => {
  const context = load({ document: { querySelectorAll: () => [] } });
  const choices = format => plain(context.searchCriterionChoices(format)).map(({ id, label }) => [id, label]);
  assert.deepEqual(choices("maven2"), [
    ["repository_name", "Repository"], ["attributes.maven2.groupId", "Group ID"],
    ["attributes.maven2.artifactId", "Artifact ID"], ["version", "Version"],
  ]);
  assert.deepEqual(choices("npm"), [
    ["repository_name", "Repository"], ["group.raw", "Group"], ["name.raw", "Name"], ["version", "Version"],
  ]);
});

test("choosing a new criterion appends and focuses the matching search field", () => {
  let inserted, focused = false;
  const container = {
    insertAdjacentHTML: (position, html) => { inserted = { position, html }; },
    lastElementChild: { querySelector: () => ({ focus: () => { focused = true; } }) },
  };
  const context = load({ document: { querySelectorAll: () => [], getElementById: () => container } });
  const artifact = context.searchCriterionChoices("maven2").find(choice => choice.label === "Artifact ID");
  context.addSearchCriterion(artifact, "maven2");
  assert.equal(inserted.position, "beforeend");
  assert.match(inserted.html, /data-search-criterion="attributes\.maven2\.artifactId" value=""/);
  assert.equal(focused, true);
});

test("choosing a criterion already present in a Nexus link focuses its field without duplicating it", () => {
  let focused;
  const fields = ["group", "attributes.nuget.id"].map(id => ({
    dataset: { searchCriterion: id }, focus: () => { focused = id; },
  }));
  const context = load({ document: { querySelectorAll: () => fields } });
  const choices = context.searchCriterionChoices("nuget");
  context.addSearchCriterion(choices.find(choice => choice.id === "group.raw"), "nuget");
  assert.equal(focused, "group");
  context.addSearchCriterion(choices.find(choice => choice.id === "name.raw"), "nuget");
  assert.equal(focused, "attributes.nuget.id");
  assert.equal(choices.find(choice => choice.id === "version").field, undefined);
});

function open(context, hash) {
  context.window.location.hash = hash;
  return plain(context.parseBrowseHash());
}

/** The link the search form writes for the criteria of a route. */
function rewritten(context, route) {
  const keyword = route.keyword ? [{ id: "keyword", value: route.keyword }] : [];
  return context.searchHash(route.searchFormat, [...keyword, ...route.criteria], route.customSearchFormat);
}

test("opens a quoted Nexus keyword link and writes it back unchanged", () => {
  const context = load();
  const hash = "#browse/search=keyword%3D%22acme-etl%22";
  const route = open(context, hash);
  assert.deepEqual(route, { view: "search", searchFormat: "all", keyword: '"acme-etl"', criteria: [] });
  assert.equal(rewritten(context, route), hash);
});

test("opens several criteria, including values holding separators", () => {
  const context = load();
  const hash = "#browse/search=keyword%3Da%3Db%20AND%20c%20AND%20repository_name%3Dreleases";
  const route = open(context, hash);
  assert.equal(route.keyword, "a=b AND c");
  assert.deepEqual(route.criteria, [{ id: "repository_name", value: "releases" }]);
  assert.equal(rewritten(context, route), hash);
});

test("maps the Nexus format filters and keeps their criteria", () => {
  const context = load();
  const maven = "#browse/search/maven=attributes.maven2.groupId%3Dorg.acme%20AND%20version%3D1.0";
  const route = open(context, maven);
  assert.equal(route.searchFormat, "maven2");
  assert.deepEqual(route.criteria,
    [{ id: "attributes.maven2.groupId", value: "org.acme" }, { id: "version", value: "1.0" }]);
  assert.equal(rewritten(context, route), maven);

  const custom = "#browse/search/custom=format%3Dnpm%20AND%20name.raw%3Dwidget";
  const customRoute = open(context, custom);
  assert.equal(customRoute.searchFormat, "custom");
  assert.equal(customRoute.customSearchFormat, "npm");
  assert.equal(rewritten(context, customRoute), custom);
  // Nexus lists every format until Custom names one.
  assert.equal(open(context, "#browse/search/custom=name.raw%3Dwidget").searchFormat, "all");
  // An explicit format wins over the filter, as in Nexus.
  assert.equal(open(context, "#browse/search/maven=format%3Dnpm").customSearchFormat, "npm");
});

test("drops the component Nexus appends to the link and tolerates unencoded text", () => {
  const context = load();
  assert.equal(open(context, "#browse/search=keyword%3Dacme%3Awidget:releases:abc").keyword, "acme:widget");
  assert.equal(open(context, "#browse/search=keyword=100%").keyword, "100%");
  assert.deepEqual(open(context, "#browse/search=").criteria, []);
});

test("still opens the previous kkrepo links", () => {
  const context = load();
  const route = open(context, "#browse/search/npm?q=a%3Db");
  assert.equal(route.searchFormat, "npm");
  assert.equal(route.keyword, "a=b");
  assert.equal(open(context, "#browse/search/maven2").searchFormat, "maven2");
  assert.equal(open(context, "#browse/search/custom?format=go&q=x").customSearchFormat, "go");
});

test("sends every criterion to the component search, with the keyword as typed", () => {
  const context = load();
  const params = (criteria, format = "all") => context.criteriaSearchParams(criteria, format).toString();
  assert.equal(
    params([{ id: "keyword", value: "acme" }, { id: "repository_name", value: "releases" }]),
    "q=acme&repository=releases");
  assert.equal(
    params([{ id: "keyword", value: '"acme etl"' }, { id: "version", value: "1.*" }], "npm"),
    "q=%22acme+etl%22&version=1.*&format=npm");
  assert.equal(params([{ id: "keyword", value: "org.acme:widget" }, { id: "version", value: "1" }]),
    "q=org.acme%3Awidget&version=1");
  assert.equal(
    params([{ id: "attributes.maven2.groupId", value: "org.acme" },
      { id: "attributes.maven2.artifactId", value: "widget" }]),
    "group=org.acme&name=widget&format=maven2");
});

test("refuses what the endpoint cannot honor instead of ignoring it", () => {
  const context = load();
  const refused = (criteria, format, message) =>
    assert.throws(() => context.criteriaSearchParams(criteria, format), { message });
  refused([{ id: "assets.attributes.maven2.extension", value: "jar" }], "maven2",
    "Search criterion not supported: assets.attributes.maven2.extension");
  refused([{ id: "constructor", value: "x" }], "all", "Search criterion not supported: constructor");
  refused([{ id: "group.raw", value: "a" }, { id: "attributes.maven2.groupId", value: "b" }], "maven2",
    "Group ID is set twice");
  refused([{ id: "attributes.maven2.groupId", value: "a" }], "npm", "Group ID does not apply to this format");
  refused([{ id: "name.raw", value: "*a" }], "all", "Name only supports a single * at the end");
  refused([{ id: "name.raw", value: "a" }], "docker", "Docker images can only be searched by keyword");
  refused([{ id: "repository_name", value: "images" }], "all", "Docker images can only be searched by keyword");

  const route = open(context, "#browse/search/p2=name.raw%3Dplugin");
  refused(route.criteria, route.searchFormat, "Repository format not supported: p2");
});

test("shows an unsupported criterion as such", () => {
  const context = load();
  const row = context.criterionRow({ id: "tags", value: 'a"b' }, "all");
  assert.match(row, /is-unsupported/);
  assert.match(row, /title="Search criterion not supported: tags"/);
  assert.match(row, /value="a&quot;b"/);
  assert.doesNotMatch(context.criterionRow({ id: "version", value: "1" }, "all"), /is-unsupported/);
});

test("reads the pages of the component search", async () => {
  const requests = [];
  const response = { items: [{ name: "widget" }], continuationToken: "next" };
  const context = load({
    fetch: async (url) => {
      requests.push(url);
      return { ok: true, json: async () => response };
    },
  });
  const page = await context.fetchCriteriaComponents([{ id: "version", value: "1" }], "all", "token");
  assert.deepEqual(requests, ["/internal/search/components?version=1&limit=50&continuationToken=token"]);
  assert.equal(page, response);
});

/** Runs the real search against a server that answers one page per format and token. */
function searchPage(pages) {
  const requests = [];
  const opened = [];
  const elements = {
    "component-keyword": { value: "" }, "component-total": {},
    "component-result-note": {}, "component-criteria-note": {},
    "component-table": { innerHTML: "", insertAdjacentHTML(_, html) { this.innerHTML += html; } },
    "component-pager": {}, "continue-search": {}, "component-page-error": {},
  };
  const fields = [{ dataset: { searchCriterion: "name.raw" }, value: "widget*" }];
  const context = load({
    searchRequestSeq: 0, componentsCache: [], activeCustomSearchFormat: "maven2", activeSearchFormat: "custom",
    componentBrowsePath: () => "path", openSearchResult: (component) => opened.push(component.name),
    window: { location: { pathname: "/browse/", search: "", hash: "" }, history: { replaceState() {} } },
    document: {
      getElementById: (id) => elements[id],
      querySelectorAll: (selector) => selector === "[data-search-criterion]" ? fields : [],
    },
    fetch: async (url) => {
      const params = new URL(url, "http://repo.example").searchParams;
      requests.push(params);
      return { ok: true, json: async () => pages(params) };
    },
  });
  vm.runInContext(declarations(
    "enteredSearchCriteria", "selectedSearchFormat", "renderSearch", "handleSearchResult"), context);
  return {
    context, requests, fields, elements, opened,
    more: () => elements["continue-search"].onclick(),
    table: () => elements["component-table"].innerHTML,
  };
}

const formatPage = (params) => ({
  items: [{ name: `${params.get("format")}-${params.get("continuationToken") || "first"}` }],
  continuationToken: params.has("continuationToken") ? null : "second",
});

test("the Docker exclusion note only appears for cross-format criteria", async () => {
  const page = searchPage(formatPage);
  await page.context.renderSearch("custom", "maven2");
  assert.equal(page.elements["component-criteria-note"].hidden, true);
  assert.equal(page.elements["component-result-note"].hidden, true);
  page.context.activeSearchFormat = "all";
  await page.context.renderSearch("all");
  assert.equal(page.elements["component-criteria-note"].hidden, false);
});

test("Show more continues an unchanged search", async () => {
  const page = searchPage(formatPage);
  await page.context.renderSearch("custom", "maven2");
  page.elements["component-table"].innerHTML += "<!-- existing row -->";
  await page.more();
  assert.match(page.table(), /existing row/);
  assert.equal(page.elements["component-pager"].hidden, true);
  assert.equal(page.requests[1].get("continuationToken"), "second");
  assert.match(page.table(), /maven2-first[\s\S]*maven2-second/);
});

test("Show more starts over once the custom format or a criterion changed", async () => {
  for (const change of [
    (page) => page.context.setCustomFormat("raw"),
    (page) => { page.fields[0].value = "gadget"; },
  ]) {
    const page = searchPage(formatPage);
    vm.runInContext("setCustomFormat = (format) => { formatsState.activeCustomSearchFormat = format; }", page.context);
    await page.context.renderSearch("custom", "maven2");
    change(page);
    await page.more();
    const format = page.context.selectedSearchFormat();
    assert.equal(page.requests[1].get("format"), format);
    assert.equal(page.requests[1].get("continuationToken"), null);
    assert.equal(page.requests[1].get("name"), page.fields[0].value);
    assert.equal(page.table().match(/component-result-row/g).length, 1);
    assert.match(page.table(), new RegExp(`${format}-first`));
  }
});

test("clicks and keyboard events open the matching result across appended pages", async () => {
  const page = searchPage(formatPage);
  await page.context.renderSearch("custom", "maven2");
  await page.more();
  const indices = Array.from(page.table().matchAll(/data-component-result-index="(\d+)"/g), match => match[1]);
  assert.deepEqual(indices, ["0", "1"]);
  const target = (index) => ({ closest: () => ({ dataset: { componentResultIndex: index } }) });
  page.context.handleSearchResult({ type: "click", target: target("0") });
  page.context.handleSearchResult({ type: "keydown", key: "Tab", target: target("1") });
  for (const key of ["Enter", " "]) {
    let prevented = false;
    page.context.handleSearchResult({ type: "keydown", key, target: target("1"),
      preventDefault() { prevented = true; } });
    assert.equal(prevented, true);
  }
  assert.deepEqual(page.opened, ["maven2-first", "maven2-second", "maven2-second"]);
});

test("a failed continuation keeps the previous rows and allows retrying the same cursor", async () => {
  let failed = false;
  const page = searchPage(params => {
    if (params.has("continuationToken") && !failed) {
      failed = true;
      throw new Error("Try again");
    }
    return formatPage(params);
  });
  await page.context.renderSearch("custom", "maven2");
  const first = page.table();
  const next = page.more();
  assert.equal(page.elements["continue-search"].disabled, true);
  assert.equal(page.table(), first);
  await next;
  assert.equal(page.table(), first);
  assert.equal(page.elements["component-total"].textContent, "1");
  assert.equal(page.elements["component-page-error"].textContent, "Search failed: Try again");
  assert.equal(page.elements["continue-search"].disabled, false);
  await page.more();
  assert.equal(page.requests[2].get("continuationToken"), "second");
  assert.equal(page.elements["component-page-error"].textContent, "");
  assert.equal(page.elements["component-total"].textContent, "2");
});

test("a late continuation cannot append to a new search or change its pager", async () => {
  let finish;
  const page = searchPage(params => params.has("continuationToken")
    ? new Promise(resolve => { finish = resolve; }) : formatPage(params));
  await page.context.renderSearch("custom", "maven2");
  const pending = page.more();
  await page.context.renderSearch("custom", "raw");
  finish({ items: [{ name: "stale" }] });
  await pending;
  assert.doesNotMatch(page.table(), /stale|maven2/);
  assert.match(page.table(), /raw-first/);
  assert.equal(page.elements["component-pager"].hidden, false);
  assert.equal(page.elements["continue-search"].disabled, false);
});
