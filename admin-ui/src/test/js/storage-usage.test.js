const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require('node:assert/strict');
const { join } = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const flush = () => new Promise(resolve => setImmediate(resolve));
function setup(fetch) {
  const elements = new Map();
  const element = id => {
    if (!elements.has(id)) elements.set(id, { value: '', innerHTML: '', textContent: '', getAttribute: () => null });
    return elements.get(id);
  };
  const context = {
    document: { documentElement: { lang: 'en' }, getElementById: element, querySelectorAll: () => [] },
    fetch, lucideIcon: () => '', responseErrorMessage: async () => 'unavailable', showToast() {},
    renderBlobStores() { context.blobRenders++; }, renderRepositories() { context.repoRenders++; },
    refreshRepositoryBlobStoreOptions() {}, refreshRepositoryMemberOptions() {}, autoCheckBlobStores() {},
    lowerOrEmpty: value => String(value || '').toLowerCase(), repositoryDisplayUrl: () => '',
    blobRenders: 0, repoRenders: 0,
  };
  declarations.context(context);
  vm.runInContext('var repositories = [], blobStores = [], repositoryUsage, blobStoreUsage; let repositoryLoadVersion = 0, blobStoreLoadVersion = 0; var repositorySort = {key:"name",direction:"asc"}, blobStoreSort = {key:"name",direction:"asc"};\n'
    + declarations("escapeHtml", "repositoryRequest", "listRepositoryRecipes", "listRepositories")
    + declarations("filteredRepositories", "repositorySortValue", "sortRepositories")
    + declarations("blobStoreSortValue", "sortBlobStores", "toggleBlobStoreSort")
    + declarations(
      "inventoryValue", "formatInventoryBytes", "renderInventoryMetric", "renderGroupUsage",
      "renderRepositoryMetric", "renderUsageSummary", "refreshRepositoryStoreFilter", "setRepositoryStoreFilter",
      "showBlobStoreRepositories",
      "fetchInventoryUsage", "loadBlobStores", "loadRepositoryRecipes", "loadRepositories",
    ), context);
  return { context, element, run: code => vm.runInContext(code, context) };
}
const response = value => ({ ok: true, json: async () => value });

test('the store picker lists each visible store once and keeps literal store names', () => {
  const { context: c, element, run } = setup();
  run('repositories = ["z", "a", "a", "x&y", null].map(blobStoreName => ({blobStoreName}))');
  c.setRepositoryStoreFilter('x&y');
  c.refreshRepositoryStoreFilter();
  const html = element('repository-store-options').innerHTML;
  assert.deepEqual(Array.from(html.matchAll(/data-value="([^"]*)"/g), match => match[1]), ['', 'a', 'x&amp;y', 'z']);
  assert.match(html, /aria-selected="true" data-value="x&amp;y"/);
  assert.match(html, /data-i18n-skip>x&amp;y<\/span>/);
  assert.equal(element('repository-store-name').textContent, 'x&y');
  assert.equal(element('repository-store-all').hidden, true);
  assert.equal(c.filteredRepositories().length, 1);
});

test('a drill-down to an unused store survives reload and can be cleared', () => {
  const { context: c, element, run } = setup();
  c.switchView = view => assert.equal(view, 'repositories');
  run('repositories = [{ blobStoreName: "default" }]');
  element('repository-filter').value = 'old keyword';
  c.showBlobStoreRepositories('empty');
  c.refreshRepositoryStoreFilter();
  assert.equal(element('repository-filter').value, '');
  assert.equal(c.filteredRepositories().length, 0);
  assert.match(element('repository-store-options').innerHTML, /aria-selected="true" data-value="empty"/);
  c.setRepositoryStoreFilter('');
  assert.equal(element('repository-store-all').hidden, false);
  assert.equal(c.filteredRepositories().length, 1);
});

test('decimal-string JSON metrics preserve the full long range and reject already-rounded numbers', () => {
  const { context: c } = setup();
  const snapshot = JSON.parse('{"usage":{"1":{"assetCount":"9007199254740993","totalBytes":"9223372036854775807","unknownSizeCount":"0"}}}');
  assert.equal(c.inventoryValue(snapshot, 1, 'assetCount'), 9007199254740993n);
  assert.equal(c.inventoryValue(snapshot, 1, 'totalBytes'), 9223372036854775807n);
  assert.equal(c.renderInventoryMetric(snapshot, 1, 'assetCount'), '9,007,199,254,740,993');
  assert.equal(c.renderInventoryMetric(snapshot, 1, 'totalBytes', true), '8 EiB');
  assert.equal(c.renderInventoryMetric({usage:{1:{assetCount:'0'}}}, 1, 'assetCount'), '0');
  assert.equal(c.inventoryValue({usage:{1:{assetCount:Number.MAX_SAFE_INTEGER}}}, 1, 'assetCount'), 9007199254740991n);
  for (const value of [9007199254740992, -1, -1n, '', '-1', '1.5', '1e3', 'injected', null]) {
    assert.equal(c.inventoryValue({usage:{1:{assetCount:value}}}, 1, 'assetCount'), null);
  }
});
test('byte formatting rounds with integer arithmetic and preserves localized large integer parts', () => {
  const { context: c } = setup();
  assert.equal(c.formatInventoryBytes(1536n), '1.5 KiB');
  assert.equal(c.formatInventoryBytes(1048n), '1 KiB');
  assert.equal(c.formatInventoryBytes(1080n), '1.1 KiB');
  assert.equal(c.formatInventoryBytes(9007199254740993n), '8 PiB');
  const large = 1234567890123456789n * (1024n ** 6n) + (1024n ** 6n) / 2n;
  assert.equal(c.formatInventoryBytes(large), '1,234,567,890,123,456,789.5 EiB');
  c.document.documentElement.lang = 'de-DE';
  assert.equal(c.formatInventoryBytes(large), '1.234.567.890.123.456.789,5 EiB');
});
test('filtered summaries remain exact above the safe integer limit and even beyond a single Java long', () => {
  const { context: c, element } = setup();
  for (const kind of ['repository', 'blobstore']) {
    const key = kind === 'repository' ? 'assetCount' : 'blobCount';
    const rows = [{id:1}, {id:2}];
    const safe = '4503599627370497';
    const usage = Object.fromEntries(rows.map(row => [row.id, {[key]:safe,totalBytes:safe,pendingDeletionBytes:safe,unknownSizeCount:'0'}]));
    c.renderUsageSummary(kind, rows, {usage});
    assert.equal(element(`${kind}-usage-count`).innerHTML, '9,007,199,254,740,994');
    assert.equal(element(`${kind}-usage-size`).innerHTML, '8 PiB');
    if (kind === 'blobstore') assert.equal(element('blobstore-usage-pending').innerHTML, '8 PiB');
    for (const row of rows) usage[row.id] = {[key]:'9223372036854775807',totalBytes:'9223372036854775807',pendingDeletionBytes:'9223372036854775807',unknownSizeCount:'0'};
    c.renderUsageSummary(kind, rows, {usage});
    assert.equal(element(`${kind}-usage-count`).innerHTML, '18,446,744,073,709,551,614');
    assert.equal(element(`${kind}-usage-size`).innerHTML, '16 EiB');
    if (kind === 'blobstore') assert.equal(element('blobstore-usage-pending').innerHTML, '16 EiB');
    c.renderUsageSummary(kind, [rows[0]], {usage});
    assert.equal(element(`${kind}-usage-count`).innerHTML, '9,223,372,036,854,775,807');
    usage[1].unknownSizeCount = '1';
    c.renderUsageSummary(kind, [rows[0]], {usage});
    assert.match(element(`${kind}-usage-size`).innerHTML, /≥ 8 EiB/);
  }
});
test('usage sorting distinguishes adjacent large integers instead of comparing rounded or lexical values', () => {
  const { context: c, run } = setup();
  const rows = [{id:1,name:'z'},{id:2,name:'a'},{id:3,name:'middle'},{id:4,name:'small'}];
  for (const kind of ['repository', 'blobstore']) {
    for (const key of kind === 'repository' ? ['assetCount','totalBytes'] : ['blobCount','totalBytes','pendingDeletionBytes']) {
      const state = kind === 'repository' ? 'repository' : 'blobStore';
      run(`${state}Usage={usage:{1:{${key}:"9007199254740992"},2:{${key}:"9007199254740993"},3:{${key}:"9223372036854775807"},4:{${key}:"99"}}}; ${state}Sort={key:"${key}",direction:"asc"};`);
      const sort = kind === 'repository' ? c.sortRepositories : c.sortBlobStores;
      assert.equal(sort(rows).map(r=>r.id).join(','), '4,1,2,3');
      run(`${state}Sort.direction="desc"`);
      assert.equal(sort(rows).map(r=>r.id).join(','), '3,2,1,4');
    }
  }
});
test('blob store headers sort numbers in both directions with zero before unavailable values', () => {
  const { context: c, run } = setup();
  const rows = [{id:1,name:'store-2'},{id:2,name:'store-10'},{id:3,name:'zero'},{id:4,name:'unavailable'}];
  for (const key of ['blobCount', 'totalBytes', 'pendingDeletionBytes']) {
    run(`blobStoreUsage={usage:{1:{${key}:9},2:{${key}:100},3:{${key}:0}}}; blobStoreSort={key:'${key}',direction:'desc'};`);
    assert.equal(c.sortBlobStores(rows).map(r=>r.id).join(','), '2,1,3,4');
    run('blobStoreSort.direction="asc"');
    assert.equal(c.sortBlobStores(rows).map(r=>r.id).join(','), '3,1,2,4');
  }
  run('blobStoreSort={key:"name",direction:"asc"}');
  assert.equal(c.sortBlobStores(rows).map(r=>r.id).join(','), '1,2,4,3');
  run('blobStoreSort.direction="desc"');
  assert.equal(c.sortBlobStores(rows).map(r=>r.id).join(','), '3,4,2,1');
  assert.equal(rows.map(r=>r.id).join(','), '1,2,3,4');
});
test('blob header clicks toggle direction and new metric columns start largest first', () => {
  const { context: c, run } = setup();
  c.toggleBlobStoreSort('name');
  assert.equal(run('blobStoreSort.direction'), 'desc');
  for (const key of ['blobCount', 'totalBytes', 'pendingDeletionBytes']) {
    c.toggleBlobStoreSort(key);
    assert.equal(run('blobStoreSort.key'), key);
    assert.equal(run('blobStoreSort.direction'), 'desc');
    c.toggleBlobStoreSort(key);
    assert.equal(run('blobStoreSort.direction'), 'asc');
  }
  c.toggleBlobStoreSort('name');
  assert.equal(run('blobStoreSort.direction'), 'asc');
  assert.equal(c.blobRenders, 8);
});
test('distinguishes pending, failed, missing and zero usage; formats binary units and unknown sizes', () => {
  const { context: c } = setup();
  assert.match(c.renderInventoryMetric(undefined, 1, 'assetCount'), /…/);
  assert.match(c.renderInventoryMetric(null, 1, 'assetCount'), /—/);
  assert.match(c.renderInventoryMetric({usage:{}}, 1, 'assetCount'), /—/);
  assert.equal(c.renderInventoryMetric({usage:{1:{assetCount:0}}}, 1, 'assetCount'), '0');
  assert.equal(c.renderInventoryMetric({usage:{1:{assetCount:1000000}}}, 1, 'assetCount'), '1,000,000');
  assert.equal(c.formatInventoryBytes(0), '0 B');
  assert.equal(c.formatInventoryBytes(1024 ** 3), '1 GiB');
  assert.match(c.renderInventoryMetric({usage:{1:{totalBytes:1024,unknownSizeCount:1}}}, 1, 'totalBytes', true), /≥ 1 KiB/);
  assert.match(c.renderInventoryMetric({usage:{1:{assetCount:'injected'}}}, 1, 'assetCount'), /—/);
});
test('summary follows filtered rows and does not turn partial missing statistics into zero', () => {
  const { context: c, element } = setup();
  c.renderUsageSummary('repository', [{id:1}], {usage:{1:{assetCount:2,totalBytes:2048,unknownSizeCount:0},2:{assetCount:99,totalBytes:999}},calculatedAt:'2026-09-19T10:00:00Z'});
  assert.equal(element('repository-usage-matching').textContent, '1');
  assert.equal(element('repository-usage-count').innerHTML, '2');
  assert.equal(element('repository-usage-size').innerHTML, '2 KiB');
  c.renderUsageSummary('repository', [{id:1},{id:3}], {usage:{1:{assetCount:2,totalBytes:2048}},calculatedAt:'2026-09-19T10:00:00Z'});
  assert.match(element('repository-usage-size').innerHTML, /—/);
});
test('group usage is not applicable even with cached assets or unavailable statistics', () => {
  const { context: c } = setup();
  const snapshot = {usage:{1:{assetCount:7,totalBytes:2048}}};
  for (const state of [undefined, null, snapshot]) {
    for (const type of ['group', 'GROUP']) {
      for (const key of ['assetCount', 'totalBytes']) {
        const rendered = c.renderRepositoryMetric(state, {id:1,type}, key, key === 'totalBytes');
        assert.match(rendered, /Not applicable to group repositories/);
        assert.match(rendered, />—</);
        assert.doesNotMatch(rendered, /Loading|unavailable|2048|7/);
      }
    }
  }
  assert.equal(c.renderRepositoryMetric(snapshot, {id:1,type:'hosted'}, 'assetCount'), '7');
  assert.equal(c.renderRepositoryMetric(snapshot, {id:1,type:'proxy'}, 'totalBytes', true), '2 KiB');
});
test('repository totals exclude groups but matching count includes them, including group-only filters', () => {
  const { context: c, element } = setup();
  const rows = [{id:1,type:'hosted'}, {id:2,type:'proxy'}, {id:3,type:'GROUP'}];
  const snapshot = {usage:{1:{assetCount:2,totalBytes:2048},2:{assetCount:0,totalBytes:0},3:{assetCount:100,totalBytes:9999,unknownSizeCount:1}}};
  c.renderUsageSummary('repository', rows, snapshot);
  assert.equal(element('repository-usage-matching').textContent, '3');
  assert.equal(element('repository-usage-count').innerHTML, '2');
  assert.equal(element('repository-usage-size').innerHTML, '2 KiB');
  delete snapshot.usage[3];
  c.renderUsageSummary('repository', rows, snapshot);
  assert.equal(element('repository-usage-count').innerHTML, '2');
  for (const state of [undefined, null, snapshot]) {
    c.renderUsageSummary('repository', [rows[2]], state);
    assert.equal(element('repository-usage-matching').textContent, '1');
    assert.match(element('repository-usage-count').innerHTML, /Not applicable.*>—</);
    assert.match(element('repository-usage-size').innerHTML, /Not applicable.*>—</);
  }
  c.renderUsageSummary('repository', [], snapshot);
  assert.equal(element('repository-usage-count').innerHTML, '0');
  assert.equal(element('repository-usage-size').innerHTML, '0 B');
  c.renderUsageSummary('blobstore', [{id:3,type:'group'}], {usage:{3:{blobCount:100,totalBytes:9999,pendingDeletionBytes:0}}});
  assert.equal(element('blobstore-usage-count').innerHTML, '100');
});
test('group cache values never affect ascending or descending usage sorting', () => {
  const { context: c, run } = setup();
  const rows = [{id:1,name:'hosted',type:'hosted'},{id:2,name:'proxy',type:'proxy'},{id:3,name:'group',type:'group'}];
  run('repositoryUsage = {usage:{1:{assetCount:9,totalBytes:9},2:{assetCount:100,totalBytes:100},3:{assetCount:999,totalBytes:999}}};');
  for (const key of ['assetCount', 'totalBytes']) {
    run(`repositorySort={key:'${key}',direction:'desc'};`);
    assert.equal(c.sortRepositories(rows).map(r=>r.id).join(','), '2,1,3');
    run(`repositorySort={key:'${key}',direction:'asc'};`);
    assert.equal(c.sortRepositories(rows).map(r=>r.id).join(','), '1,2,3');
  }
});
test('refresh updates the timestamp without replacing the summary and its help trigger', () => {
  const { context: c, element } = setup();
  element('blobstore-usage-summary').innerHTML = 'existing help trigger';
  c.renderUsageSummary('blobstore', [{id:1}], undefined);
  assert.equal(element('blobstore-usage-updated').textContent, '…');
  c.renderUsageSummary('blobstore', [{id:1}], {usage:{1:{blobCount:2,totalBytes:2048,pendingDeletionBytes:1024}},calculatedAt:'2026-09-20T10:00:00Z'});
  assert.equal(element('blobstore-usage-updated').textContent, new Date('2026-09-20T10:00:00Z').toLocaleTimeString('en'));
  assert.equal(element('blobstore-usage-pending').innerHTML, '1 KiB');
  c.renderUsageSummary('blobstore', [{id:1}], null);
  assert.equal(element('blobstore-usage-updated').textContent, '—');
  assert.equal(element('blobstore-usage-updated').title, 'Usage unavailable. Refresh to retry.');
  assert.equal(element('blobstore-usage-summary').innerHTML, 'existing help trigger');
});
for (const kind of ['repository', 'blobstore']) {
  test(`${kind} list renders before slow statistics and ignores a stale refresh`, async () => {
    const pending = [];
    const { context: c, run } = setup(async url => {
      if (url.endsWith('/statistics/usage')) return new Promise(resolve => pending.push(resolve));
      return response(kind === 'repository' ? [{id:1,name:'repo',blobStoreName:'store'}] : {stores:[{id:1,name:'store'}]});
    });
    const load = () => kind === 'repository' ? c.loadRepositories() : c.loadBlobStores();
    const loading = load();
    if (kind === 'repository') assert.equal(c.repoRenders, 1, 'empty list shows loading immediately');
    await loading;
    assert.equal(c[kind === 'repository' ? 'repoRenders' : 'blobRenders'], kind === 'repository' ? 2 : 1);
    assert.equal(run(kind === 'repository' ? 'repositoryUsage' : 'blobStoreUsage'), undefined);
    await load();
    pending[1](response({usage:{1:{assetCount:20,blobCount:20}}}));
    await flush();
    pending[0](response({usage:{1:{assetCount:1,blobCount:1}}}));
    await flush();
    assert.equal(run(`${kind === 'repository' ? 'repositoryUsage' : 'blobStoreUsage'}.usage[1].${kind === 'repository' ? 'assetCount' : 'blobCount'}`), 20);
  });
  test(`${kind} failed statistics keep the configuration list usable`, async () => {
    const { context: c, run } = setup(async url => {
      if (url.endsWith('/statistics/usage')) throw new Error('offline');
      return response(kind === 'repository' ? [{id:1,name:'repo'}] : {stores:[{id:1,name:'store'}]});
    });
    await (kind === 'repository' ? c.loadRepositories() : c.loadBlobStores());
    await flush();
    assert.equal(run(kind === 'repository' ? 'repositories.length' : 'blobStores.length'), 1);
    assert.equal(run(kind === 'repository' ? 'repositoryUsage' : 'blobStoreUsage'), null);
  });
}
test('repository usage sorts numerically with unavailable rows last and filters exact store membership', () => {
  const { context: c, run, element } = setup();
  run('repositoryUsage = {usage:{1:{totalBytes:9},2:{totalBytes:100}}}; repositorySort={key:"totalBytes",direction:"desc"};');
  assert.equal(c.sortRepositories([{id:1,name:'one'},{id:2,name:'two'},{id:3,name:'three'}]).map(r=>r.id).join(','), '2,1,3');
  run('repositories=[{id:1,name:"one",blobStoreName:"store"},{id:2,name:"two",blobStoreName:"store-backup"}];');
  element('repository-store-filter').value='store';
  assert.equal(c.filteredRepositories().map(r=>r.id).join(','),'1');
});
