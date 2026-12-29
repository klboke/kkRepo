const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');

function form(repo) {
  const elements = new Map();
  const element = id => {
    if (!elements.has(id)) elements.set(id, {
      value: '', options: ['DIRECT', 'INHERIT', 'OVERRIDE'].map(value => ({ value })), checked: false, hidden: false, closest: () => ({}),
    });
    return elements.get(id);
  };
  const context = {
    window: { KkRoutingRules: { loadOptions: () => {} } },
    document: { getElementById: element, querySelectorAll: () => [] },
    repositories: repo ? [repo] : [],
    repositoryFormMode: 'create', repositoryRequiredFields: [],
    memberTransfer: { selected: [], highlight: { available: new Set(), selected: new Set() } },
    currentRecipe: () => ({ type: 'PROXY', format: element('repository-recipe').value.split('-')[0] }),
    textInputValue: id => element(id).value.trim(),
  };
  for (const name of ['refreshDockerConnectorControls', 'refreshAptControls', 'refreshAlpineControls',
    'refreshRepositoryBlobStoreLock', 'refreshRepositoryRemoteDefaults', 'updateRequiredMarkers',
    'syncRepositoryRecipeCombobox', 'refreshRepositoryBlobStoreOptions', 'clearRequiredFieldErrors',
    'openFormModal', 'setConanManifestSettings']) context[name] = () => {};
  declarations.context(context);
  context.proxySettings = require("../../../../scripts/ui/module-fixture.cjs")("admin", "proxy-settings", context);
  // admin.js declares this at top level; the fixtures only evaluate selected functions, so load the real one.
  vm.runInContext(declarations("MINIMUM_RELEASE_AGE_FORMATS", "proxyCommand", "proxyFormValues"), context);
  for (const name of ['refreshRepositoryRecipeControls', 'repositoryFormPayload',
    'setRepositoryFormDefaults', 'showEditRepositoryForm']) {
    vm.runInContext(declarations(name), context);
  }
  context.setRepositoryFormDefaults();
  element('repository-recipe').value = 'docker-hosted';
  return { context, element };
}

test('HTTPS form preserves both endpoints and can clear the named TLS override', () => {
  const { context, element } = form({ name: 'docker-a', recipe: 'docker-hosted', format: 'docker', type: 'hosted',
    docker: { connectorEnabled: true, connectorPort: 5000, httpsConnectorEnabled: true,
      httpsConnectorPort: 5443, tlsBundle: 'registry' } });
  context.showEditRepositoryForm('docker-a');
  let payload = context.repositoryFormPayload();
  assert.equal(payload.docker.connectorPort, 5000);
  assert.equal(payload.docker.httpsConnectorPort, 5443);
  assert.equal(payload.docker.tlsBundle, 'registry');
  element('repository-docker-tls-bundle').value = '';
  element('repository-docker-connector-enabled').checked = false;
  payload = context.repositoryFormPayload();
  assert.equal(payload.docker.tlsBundle, '');
  assert.equal(payload.docker.httpsConnectorEnabled, true);
  assert.equal(payload.docker.connectorEnabled, false);
});

test('connector URL reflects its actual transport independently of the console', () => {
  const context = { window: { location: { protocol: 'https:', hostname: 'registry.example' } },
    lowerOrEmpty: value => (value || '').toLowerCase() };
  declarations.context(context);

  vm.runInContext(declarations("repositoryDisplayUrl"), context);
  const repo = { format: 'docker', docker: { connectorEnabled: true, connectorPort: 5000 } };
  assert.equal(context.repositoryDisplayUrl(repo), 'http://registry.example:5000/v2/');
  repo.docker.httpsConnectorEnabled = true;
  repo.docker.httpsConnectorPort = 5443;
  assert.equal(context.repositoryDisplayUrl(repo), 'https://registry.example:5443/v2/');
  repo.docker.connectorPublicUrl = 'https://external.example';
  assert.equal(context.repositoryDisplayUrl(repo), 'https://external.example');
});

test('Docker group deployment is explicit, survives editing and never moves with the member order', () => {
  const { context, element } = form({ name: 'images', recipe: 'docker-group', format: 'docker', type: 'GROUP',
    group: { memberNames: ['one', 'two'], writableMember: 'one' } });
  context.currentRecipe = () => ({ type: 'GROUP', format: 'docker' });
  context.memberCandidates = () => [{ name: 'one', type: 'HOSTED' }, { name: 'two', type: 'HOSTED' },
    { name: 'remote', type: 'PROXY' }];
  context.renderMemberTransfer = () => {};
  const trigger = element('repository-writable-member');
  const candidate = element('writable-member-candidate');
  const panel = element('writable-member-popover');
  const hosted = element('writable-member-hosted');
  const readOnly = element('writable-member-none');
  for (const el of [trigger, hosted, readOnly, context.document, context.window]) {
    el.addEventListener = (event, listener) => { el[event] = listener; };
    el.setAttribute = (name, value) => { el[name] = value; };
    el.removeAttribute = name => { delete el[name]; };
    el.classList = { add() {}, remove() {} };
    el.scrollIntoView = el.focus = () => {};
  }
  context.placeAnchoredPanel = (anchor, popup, options) => {
    assert.equal(anchor, trigger);
    assert.equal(popup, panel);
    assert.equal(options.matchWidth, true);
    panel.hidden = false;
    return () => { panel.hidden = true; };
  };
  const key = key => trigger.keydown({ key, preventDefault() {}, stopPropagation() {} });
  vm.runInContext(declarations('syncWritableMember', 'bindWritableMemberPicker', 'refreshRepositoryMemberOptions'), context);
  context.bindWritableMemberPicker();

  context.showEditRepositoryForm('images');
  assert.equal(context.repositoryFormPayload().group.writableMember, 'one');
  context.memberTransfer.selected = ['two', 'one'];
  context.refreshRepositoryMemberOptions();
  assert.equal(context.repositoryFormPayload().group.writableMember, null);
  assert.equal(candidate.textContent, 'two');
  assert.equal(readOnly['aria-selected'], 'true');
  trigger.click();
  assert.equal(trigger['aria-expanded'], 'true');
  key('ArrowDown');
  key('Escape');
  assert.equal(trigger['aria-expanded'], 'false');
  assert.equal(panel.hidden, true);
  assert.equal(context.repositoryFormPayload().group.writableMember, null);
  key('End');
  key('Enter');
  assert.equal(hosted['aria-selected'], 'true');
  assert.equal(element('writable-member-name').textContent, 'two');
  trigger.click();
  readOnly.click();
  assert.equal(context.repositoryFormPayload().group.writableMember, null);
  trigger.click();
  hosted.click();
  context.refreshRepositoryMemberOptions();
  assert.equal(context.repositoryFormPayload().group.writableMember, 'two');
  context.memberTransfer.selected = ['remote', 'two'];
  context.refreshRepositoryMemberOptions();
  assert.equal(trigger.disabled, true);
  assert.equal(element('writable-member-name').hidden, true);
  assert.equal(context.repositoryFormPayload().group.writableMember, null);
});
