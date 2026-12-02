const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');
const source = declarations;
const browse = require("../../../../scripts/ui/test-fixture.cjs")("browse", "admin");
const extract = (name, text = source) => text(name);
function setup(permissions = ['nexus:security-scanning:read']) {
  const elements = new Map();
  const writes = [];
  const policyButton = { hidden: true, disabled: false, dataset: { scanPermission: 'nexus:security-scanning:update' } };
  const refresh = { disabled: false, dataset: {} };
  function element(id) {
    if (!elements.has(id)) elements.set(id, {
      innerHTML: '', value: '1', classList: { toggle() {} }, setAttribute() {}, replaceChildren() {},
      querySelectorAll: selector => selector === '[data-scan-permission]' ? [policyButton]
        : selector === 'button, input, select, textarea' ? [policyButton, refresh] : [],
    });
    return elements.get(id);
  }
  const context = declarations.context({
    securityScanState: { deploymentEnabled: true,
      tasks: [{ id: 1, assetId: 1, status: 'FAILED', canManage: false, canRescan: false }],
      repositories: [{ id: 1, canConfigure: false, config: {} }],
      findings: [{ id: 1, canCreateWaiver: false }],
      policies: [{ id: 1, latestRevision: true }], waivers: [{ id: 1, canDelete: false }],
    },
    document: { getElementById: element }, URLSearchParams,
    formatDateTime: () => '-', formatSecurityScanValidity: () => '-',
    securityScanTone: () => '', bindFieldHelpTooltips() {},
    fetch: async (...args) => { writes.push(args); throw new Error('Unexpected request'); },
  });
  require('./authorization-fixture')(context, permissions);
  for (const name of ['escapeHtml', 'applySecurityScanDeploymentState', 'renderSecurityScanTasks',
    'renderSecurityScanTaskAsset', 'renderSecurityScanFindingWaiverAction',
    'renderSecurityScanFindingActions', 'renderSecurityScanPolicies', 'renderSecurityScanWaivers',
    'editSecurityScanRepository', 'saveSecurityScanRepository', 'showCreateSecurityScanPolicyForm',
    'showEditSecurityScanPolicyForm', 'saveSecurityScanPolicy', 'deleteSecurityScanPolicy',
    'showCreateSecurityScanWaiverForm', 'createSecurityScanWaiver', 'deleteSecurityScanWaiver',
    'securityScanTaskAction', 'securityScanRescan']) vm.runInContext(extract(name), context);
  return { context, element, writes, policyButton, refresh };
}

test('readers keep detail and browse controls but see no mutation actions', () => {
  const { context, element } = setup();
  context.renderSecurityScanTasks();
  context.renderSecurityScanPolicies();
  context.renderSecurityScanWaivers();
  assert.doesNotMatch(element('security-scan-task-table').innerHTML, /task-retry|task-cancel|asset-rescan/);
  assert.doesNotMatch(element('security-scan-policy-table').innerHTML, /policy-edit|policy-delete/);
  assert.doesNotMatch(element('security-scan-waiver-table').innerHTML, /waiver-delete/);
  const actions = context.renderSecurityScanFindingActions({ id: 1, canCreateWaiver: false });
  assert.match(actions, /finding-view/);
  assert.doesNotMatch(actions, /finding-waive/);
});

test('deployment pending disabled and available transitions cannot reveal reader write controls', () => {
  const { context, policyButton, refresh } = setup();
  for (const [enabled, options] of [[false, { pending: true }], [false, {}], [true, {}]]) {
    context.applySecurityScanDeploymentState(enabled, options);
    assert.equal(policyButton.hidden, true);
    assert.equal(refresh.disabled, !enabled);
  }
});

test('update and waiver grants remain independent and deployment must also be enabled', () => {
  const { context, policyButton } = setup(['nexus:security-scanning:read,update']);
  context.applySecurityScanDeploymentState(true);
  assert.equal(policyButton.hidden, false);
  assert.equal(context.securityScanCanMutate(), true);
  assert.equal(context.securityScanCanMutate('nexus:security-scanning-waivers:create'), false);
  context.currentAdminPermissions = ['nexus:security-scanning:read', 'nexus:security-scanning-waivers:create'];
  context.applySecurityScanDeploymentState(true);
  assert.equal(policyButton.hidden, true);
  assert.equal(context.securityScanCanMutate(), false);
  assert.equal(context.securityScanCanMutate('nexus:security-scanning-waivers:create'), true);
  context.securityScanState.deploymentEnabled = false;
  assert.equal(context.securityScanCanMutate('nexus:security-scanning-waivers:create'), false);
});

test('scanning controls and lists become available while the summary is still pending', async () => {
  const { context, element, refresh } = setup(['nexus:security-scanning:read,update']);
  const requests = [];
  let resolveSummary;
  context.securityScanListEndpoints = { tasks: 'tasks' };
  context.fetchJson = async path => {
    requests.push(path);
    if (path.endsWith('/capability')) return { deploymentEnabled: true };
    return new Promise(resolve => { resolveSummary = resolve; });
  };
  context.loadSecurityScanList = async key => { requests.push(key); };
  vm.runInContext(declarations(
    "securityScanLoadVersion", "loadSecurityScanning", "renderSecurityScanSummary"), context);

  const load = context.loadSecurityScanning();
  assert.equal(refresh.disabled, true);
  await new Promise(setImmediate);
  assert.equal(refresh.disabled, false);
  assert.equal(context.securityScanCanMutate(), true);
  assert.deepEqual(requests, [
    '/internal/security/scanning/capability', '/internal/security/scanning/summary', 'tasks',
  ]);
  assert.equal(element('security-scan-status').textContent, 'Loading summary…');

  resolveSummary(null);
  await load;
  assert.equal(element('security-scan-status').textContent, 'Scan summary unavailable');
  assert.equal(refresh.disabled, false);
  assert.equal(context.securityScanCanMutate(), true);
});

test('direct mutation handlers send no requests for a reader', async () => {
  const { context, writes } = setup();
  const event = { preventDefault() {} };
  await context.editSecurityScanRepository(1);
  await context.saveSecurityScanRepository(event);
  context.showCreateSecurityScanPolicyForm();
  context.showEditSecurityScanPolicyForm(1);
  await context.saveSecurityScanPolicy(event);
  await context.deleteSecurityScanPolicy(1);
  await context.showCreateSecurityScanWaiverForm(1);
  await context.createSecurityScanWaiver(event);
  await context.deleteSecurityScanWaiver(1);
  await context.securityScanTaskAction('retry', 1);
  await context.securityScanRescan(1);
  assert.deepEqual(writes, []);
});

for (const [permissions, expected] of [
  [[], false], [['nexus:security-scanning:read'], true], [['nexus:security-scanning:read,update'], true],
  [['nexus:selectors:read'], true], [['nexus:*'], true], [['nexus:security-scanning:*'], true],
  [['nexus:security-scanning:update'], false], [['nexus:security-scanning-waivers:create'], false],
  [['nexus:settings:read'], true], [['nexus:settings:read,update'], true], [['nexus:settings:update'], false],
  [['nexus:settings:read', 'nexus:selectors:read'], true],
]) {
  test(`Browse Admin entry agrees with Admin routing for ${permissions}`, () => {
    const { context } = setup(permissions);
    const browseContext = declarations.context({ currentPermissions: permissions });
    for (const name of ['permissionPartMatches', 'permissionMatches', 'can', 'adminEntryUrl'])
      vm.runInContext(extract(name, browse), browseContext);
    assert.equal(Boolean(browseContext.adminEntryUrl()), expected);
    if (permissions.includes('nexus:*')) assert.equal(browseContext.adminEntryUrl(), '/admin/');
    else if (context.canAccessAdminView('security-scanning'))
      assert.equal(browseContext.adminEntryUrl(), '/admin/#admin/security/artifact-scanning');
    else if (context.canAccessAdminView('content-selectors'))
      assert.equal(browseContext.adminEntryUrl(), '/admin/#admin/repository/content-selectors');
    else if (expected) assert.equal(browseContext.adminEntryUrl(), '/admin/#admin/system/proxy-settings');
    assert.equal(context.canAccessAdminView('security-scanning')
      || context.canAccessAdminView('content-selectors') || context.canAccessAdminView('proxy-settings'), expected);
  });
}

for (const text of [source, browse]) {
  test(`action aliases match backend semantics in ${text === source ? 'Admin' : 'Browse'}`, () => {
    const context = declarations.context({});
    for (const name of ['permissionPartMatches', 'permissionMatches'])
      vm.runInContext(extract(name, text), context);
    for (const [granted, requested, allowed] of [
      ['nexus:security-scanning:edit,read', 'nexus:security-scanning:update', true],
      ['nexus:security-scanning:update', 'nexus:security-scanning:edit', true],
      ['nexus:security-scanning:all', 'nexus:security-scanning:read', true],
      ['nexus:security-scanning:all', 'nexus:security-scanning:*', false],
      ['nexus:security-scanning:all', 'nexus:*', false],
      ['nexus:security-scanning-waivers:add', 'nexus:security-scanning-waivers:create', true],
      ['nexus:security-scanning:read', 'nexus:security-scanning:update', false],
      ['nexus:edit:read', 'nexus:update:read', false],
      ['nexus:repository-admin:raw:edit:read', 'nexus:repository-admin:raw:update:read', false],
      ['nexus:repository-admin:raw:releases:edit', 'nexus:repository-admin:raw:releases:update', true],
      ['nexus:repository-content-selector:edit:raw:releases:read',
        'nexus:repository-content-selector:update:raw:releases:read', false],
      ['nexus:repository-content-selector:team:raw:releases:edit',
        'nexus:repository-content-selector:team:raw:releases:update', true],
    ]) assert.equal(context.permissionMatches(granted, requested), allowed, `${granted} -> ${requested}`);
  });
}

test('custom edit aliases enable scan policy controls and mutation guards', () => {
  const { context, policyButton, element } = setup(['nexus:security-scanning:read', 'nexus:security-scanning:edit']);
  context.applySecurityScanDeploymentState(true);
  context.renderSecurityScanPolicies();
  assert.equal(policyButton.hidden, false);
  assert.equal(context.securityScanCanMutate(), true);
  assert.match(element('security-scan-policy-table').innerHTML, /policy-edit/);
});
