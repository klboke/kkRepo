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
    "searchCriterionProblem", "hasCoordinateCriteria", "nexusSearchParams", "keywordQuery", "criterionRow",
    "fetchCriteriaComponents",
  ), context);
  return context;
}

const plain = (value) => JSON.parse(JSON.stringify(value));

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

test("sends every criterion to the Nexus search endpoint", () => {
  const context = load();
  const params = (criteria, format = "all") => context.nexusSearchParams(criteria, format).toString();
  assert.equal(
    params([{ id: "keyword", value: "acme" }, { id: "repository_name", value: "releases" }]),
    "q=acme*&repository=releases");
  assert.equal(
    params([{ id: "keyword", value: '"acme etl"' }, { id: "version", value: "1.*" }], "npm"),
    "q=acme-etl&version=1.*&format=npm");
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
    assert.throws(() => context.nexusSearchParams(criteria, format), { message });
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

test("reads the pages of the Nexus search endpoint", async () => {
  const requests = [];
  const context = load({
    fetch: async (url) => {
      requests.push(url);
      return { ok: true, json: async () => ({
        items: [
          { repository: "releases", format: "maven2", group: "org.acme", name: "widget", version: "1",
            assets: [{ path: "org/acme/widget/1/widget-1.jar" }] },
          { repository: "harmony", format: "ohpm", group: "acme", name: "ui", version: "2", assets: [{ path: "x.har" }] },
        ],
        continuationToken: "next",
      }) };
    },
  });
  const page = plain(await context.fetchCriteriaComponents([{ id: "version", value: "1" }], "all", "token"));
  assert.deepEqual(requests, ["/service/rest/v1/search?version=1&continuationToken=token"]);
  assert.equal(page.continuationToken, "next");
  assert.deepEqual(page.items.map(({ browsePath }) => browsePath),
    ["org/acme/widget/1/widget-1.jar", "@acme/ui/2"]);
  assert.ok(!("assets" in page.items[0]));
});
