const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');

function harness() {
  const fields = new Map();
  const element = id => {
    if (!fields.has(id)) fields.set(id, { id, value: '', hidden: false, dataset: {},
      setAttribute(key, value) { this[key] = value; }, removeAttribute(key) { delete this[key]; },
      get valueAsNumber() { return this.value === '' ? NaN : Number(this.value); } });
    return fields.get(id);
  };
  const context = { document: { getElementById: element }, editingCleanupPolicyId: null, activeFieldHelpTrigger: null,
    repositories: [{ id: 1, name: 'hosted', format: 'maven2', type: 'hosted' },
      { id: 2, name: 'proxy', format: 'maven2', type: 'proxy' },
      { id: 3, name: 'group', format: 'maven2', type: 'group' }],
    lowerOrEmpty: value => (value || '').toLowerCase(),
    cleanupCapability: () => ({ retainCountSupported: true, lastDownloadedSupported: true, executeSupported: true }),
    setCleanupFieldHelp() {}, cleanupSelectedRepositoryIds: () => [1],
    cleanupPolicyView: () => null, escapeHtml: value => String(value),
  };
  declarations.context(context);
  vm.runInContext(declarations(
    "cleanupRuleBadges", "cleanupRepositoryCandidates", "refreshCleanupCapabilityHelp",
    "cleanupOptionalNumber", "cleanupPolicyPayload", "cleanupRunRuleSnapshot", "cleanupRunNotes",
    "showEditCleanupPolicyForm", "saveCleanupPolicy", "cleanupDecisionReason",
  ), context);
  element('cleanup-policy-format').value = 'maven2';
  element('cleanup-policy-mode').value = 'MAVEN_SNAPSHOT_BUILDS';
  element('cleanup-policy-retain-count').value = '5';
  element('cleanup-policy-published-days').value = '10';
  element('cleanup-policy-downloaded-days').value = '7';
  element('cleanup-policy-scan-limit').value = '1000';
  element('cleanup-policy-delete-limit').value = '100';
  element('cleanup-policy-metadata-limit').value = '64';
  return { context, element };
}

test('editing a policy restores limits and keeps the metadata setting scoped to SNAPSHOT builds', () => {
  const { context, element } = harness();
  const policy = { name: 'snapshots', revision: 9, format: 'maven2',
    scanLimitPerRepository: 5000, deleteLimitPerRepository: 50,
    criteria: { mode: 'MAVEN_SNAPSHOT_BUILDS', snapshot: { retainCount: 3, metadataScanLimitPerRepository: 256 } } };
  Object.assign(context, {
    cleanupPolicyView: () => ({ policy }), populateCleanupTimeZoneOptions() {}, populateCleanupFormatOptions() {},
    refreshCleanupRepositoryOptions() {}, refreshCleanupScheduleFields() {}, scheduleCleanupSchedulePreview() {},
    openFormModal() {},
  });
  context.showEditCleanupPolicyForm(17);
  const payload = context.cleanupPolicyPayload();
  assert.equal(payload.revision, 9);
  assert.equal(payload.scanLimitPerRepository, 5000);
  assert.equal(payload.deleteLimitPerRepository, 50);
  assert.equal(payload.criteria.snapshot.metadataScanLimitPerRepository, 256);
  assert.equal(element('cleanup-policy-metadata-limit').disabled, false);
  delete policy.criteria.snapshot.metadataScanLimitPerRepository;
  context.showEditCleanupPolicyForm(18);
  assert.equal(context.cleanupPolicyPayload().criteria.snapshot.metadataScanLimitPerRepository, 64);
  element('cleanup-policy-mode').value = 'COMPONENT';
  context.refreshCleanupCapabilityHelp();
  assert.equal(element('cleanup-policy-metadata-limit-field').hidden, true);
  assert.equal(element('cleanup-policy-metadata-limit').disabled, true);
  const component = context.cleanupPolicyPayload();
  assert.equal(component.criteria.metadataScanLimitPerRepository, undefined);
  assert.equal(component.criteria.snapshot, undefined);
  assert.equal(component.scanLimitPerRepository, 5000);
});

test('an invalid execution limit reports the field error before saving', async () => {
  const { context, element } = harness();
  const limits = element('cleanup-policy-limits');
  let reported = false;
  limits.querySelector = selector => selector === 'input:invalid' ? {
    reportValidity() { reported = true; }
  } : null;
  await context.saveCleanupPolicy({ preventDefault() {} });
  assert.equal(reported, true);
});

test('run notes show the repository reasons even if the aggregate message was shortened', () => {
  const { context } = harness();
  const notes = context.cleanupRunNotes({ errorSummary: 'shortened' }, [
    { repositoryName: 'builds', errorSummary: 'SNAPSHOT metadata scan limit reached (64)' },
    { repositoryName: 'packages', errorSummary: 'Delete limit reached (100)' },
  ]);
  assert.match(notes, /builds.*metadata scan limit reached/);
  assert.match(notes, /packages.*Delete limit reached/);
  assert.doesNotMatch(notes, /shortened/);
  assert.equal(context.cleanupRunNotes({}, []), '');
});

test('snapshot rules use a nested discriminator while legacy payloads keep their contract', () => {
  const { context, element } = harness();
  const criteria = context.cleanupPolicyPayload().criteria;
  assert.equal(criteria.mode, 'MAVEN_SNAPSHOT_BUILDS');
  assert.equal(criteria.retainCount, undefined);
  assert.equal(criteria.snapshot.retainCount, 5);
  assert.equal(criteria.snapshot.publishedOlderThanDays, 10);
  assert.equal(criteria.snapshot.lastDownloadedOlderThanDays, 7);
  element('cleanup-policy-mode').value = 'COMPONENT';
  assert.equal(context.cleanupPolicyPayload().criteria.retainCount, 5);
  assert.equal(context.cleanupPolicyPayload().criteria.mode, undefined);
});

test('snapshot mode permits hosted repositories and requires at least one build', () => {
  const { context, element } = harness();
  assert.deepEqual(Array.from(context.cleanupRepositoryCandidates(), repo => repo.id), [1]);
  context.refreshCleanupCapabilityHelp();
  assert.equal(element('cleanup-policy-retain-count').min, '1');
  assert.equal(element('cleanup-policy-retain-count').required, true);
  assert.match(element('cleanup-policy-retain-label').textContent, /builds per SNAPSHOT/);
  element('cleanup-policy-mode').value = 'COMPONENT';
  context.refreshCleanupCapabilityHelp();
  assert.deepEqual(Array.from(context.cleanupRepositoryCandidates(), repo => repo.id), [1, 2]);
  assert.equal(element('cleanup-policy-retain-count').min, '0');
  assert.equal(element('cleanup-policy-retain-count').required, false);
});

test('switching away from SNAPSHOT builds dismisses the open help and clears the description', () => {
  const { context, element } = harness();
  const mode = element('cleanup-policy-mode');
  const help = element('cleanup-policy-snapshot-help');
  context.refreshCleanupCapabilityHelp();
  assert.equal(help.hidden, false);
  assert.equal(mode['aria-describedby'], help.id);
  context.activeFieldHelpTrigger = help;
  context.hideFieldHelpPopover = () => { context.activeFieldHelpTrigger = null; };
  mode.value = 'COMPONENT';
  context.refreshCleanupCapabilityHelp();
  assert.equal(help.hidden, true);
  assert.equal(mode['aria-describedby'], undefined);
  assert.equal(context.activeFieldHelpTrigger, null);
});

test('changing to another format clears snapshot mode', () => {
  const { context, element } = harness();
  element('cleanup-policy-format').value = 'npm';
  context.refreshCleanupCapabilityHelp();
  assert.equal(element('cleanup-policy-mode').value, 'COMPONENT');
  assert.equal(element('cleanup-policy-mode-field').hidden, true);
  assert.equal(element('cleanup-policy-snapshot-help').hidden, true);
});

test('policy and run summaries display the nested snapshot rules', () => {
  const { context } = harness();
  const criteria = context.cleanupPolicyPayload().criteria;
  assert.match(context.cleanupRuleBadges(criteria), /snapshot builds/i);
  assert.match(context.cleanupRuleBadges(criteria), /10/);
  assert.match(context.cleanupRunRuleSnapshot(criteria), /5/);
  assert.match(context.cleanupRunRuleSnapshot(criteria), /builds/);
});

test('Docker retention uses publication order per image and keeps the component payload', () => {
  const { context, element } = harness();
  const help = new Map();
  context.setCleanupFieldHelp = (id, message) => help.set(id, message);
  element('cleanup-policy-format').value = 'docker';
  context.refreshCleanupCapabilityHelp();
  assert.equal(element('cleanup-policy-retain-count').disabled, false);
  assert.match(element('cleanup-policy-retain-label').textContent, /per image name/);
  assert.match(help.get('cleanup-policy-retain-help'), /Aliases count once/);
  assert.match(help.get('cleanup-policy-retain-help'), /publication\/update time/);
  assert.equal(context.cleanupPolicyPayload().criteria.retainCount, 5);
  assert.equal(context.cleanupPolicyPayload().criteria.mode, undefined);
});

test('format-specific cleanup fields round trip through the payload and preview', () => {
  const { context, element } = harness();
  element('cleanup-policy-format').value = 'docker';
  element('cleanup-policy-docker-target').value = 'tag';
  element('cleanup-policy-tag').value = 'ci-*';
  element('cleanup-policy-protected-tag').value = 'prod*';
  context.refreshCleanupCapabilityHelp();
  assert.equal(element('cleanup-policy-tag').required, true);
  let rules = context.cleanupPolicyPayload().criteria;
  assert.equal(rules.tagPattern, 'ci-*');
  assert.equal(rules.protectedTagPattern, 'prod*');
  assert.match(context.cleanupRunRuleSnapshot(rules), /Matching tags only/);
  element('cleanup-policy-docker-target').value = 'manifest';
  assert.equal(context.cleanupPolicyPayload().criteria.tagPattern, undefined);

  element('cleanup-policy-format').value = 'npm';
  element('cleanup-policy-release').value = 'PRERELEASE';
  context.cleanupCapability = () => ({ releaseTypeSupported: true, retainCountSupported: true });
  context.refreshCleanupCapabilityHelp();
  rules = context.cleanupPolicyPayload().criteria;
  assert.equal(rules.protectedTagPattern, undefined);
  assert.equal(rules.releaseType, 'PRERELEASE');
  assert.match(context.cleanupRunRuleSnapshot(rules), /PRERELEASE/);
});

test('only a configured component download rule can opt in to using update times', () => {
  const { context, element } = harness();
  const field = element('cleanup-policy-download-fallback-field');
  const checkbox = element('cleanup-policy-download-fallback');
  checkbox.checked = true;
  context.refreshCleanupCapabilityHelp();
  assert.equal(field.hidden, true);
  assert.equal(context.cleanupPolicyPayload().criteria.snapshot.useLastUpdatedForMissingDownloads, undefined);

  element('cleanup-policy-mode').value = 'COMPONENT';
  context.refreshCleanupCapabilityHelp();
  assert.equal(field.hidden, false);
  assert.equal(checkbox.disabled, false);
  const rules = context.cleanupPolicyPayload().criteria;
  assert.equal(rules.useLastUpdatedForMissingDownloads, true);
  assert.match(context.cleanupRunRuleSnapshot(rules), /Enabled/);
  checkbox.checked = false;
  assert.equal(context.cleanupPolicyPayload().criteria.useLastUpdatedForMissingDownloads, false);

  element('cleanup-policy-downloaded-days').value = '';
  context.refreshCleanupCapabilityHelp();
  assert.equal(field.hidden, true);
  assert.equal(context.cleanupPolicyPayload().criteria.useLastUpdatedForMissingDownloads, undefined);
});

test('editing legacy policies never enables the fallback left checked by another form', () => {
  const { context, element } = harness();
  const policy = { name: 'apk', format: 'alpine',
    criteria: { lastDownloadedOlderThanDays: 7, useLastUpdatedForMissingDownloads: true } };
  Object.assign(context, {
    cleanupPolicyView: () => ({ policy }), populateCleanupTimeZoneOptions() {}, populateCleanupFormatOptions() {},
    refreshCleanupRepositoryOptions() {}, refreshCleanupScheduleFields() {}, scheduleCleanupSchedulePreview() {},
    openFormModal() {},
  });
  context.showEditCleanupPolicyForm(3);
  assert.equal(element('cleanup-policy-download-fallback').checked, true);
  delete policy.criteria.useLastUpdatedForMissingDownloads;
  context.showEditCleanupPolicyForm(4);
  assert.equal(context.cleanupPolicyPayload().criteria.useLastUpdatedForMissingDownloads, false);
  assert.match(context.cleanupRunRuleSnapshot(policy.criteria), /Disabled/);
});

test('run decisions identify the date used and preserve escaped reasons for other rules and historical runs', () => {
  const { context } = harness();
  context.formatDateTime = value => 'formatted ' + value;
  context.escapeHtml = value => String(value).replaceAll('<', '&lt;');
  const reason = { downloadAgeAt: '2026-08-24', downloadAgeSource: 'LAST_UPDATED', protectionReason: '<hold>' };
  const html = context.cleanupDecisionReason({ reason });
  assert.match(html, /Last updated.*formatted 2026-08-24/);
  assert.match(html, /&lt;hold>/);
  assert.doesNotMatch(html, /LAST_UPDATED|<hold>/);
  reason.downloadAgeSource = 'LAST_DOWNLOADED';
  assert.match(context.cleanupDecisionReason({ reason }), /Last downloaded/);
  assert.equal(context.cleanupDecisionReason({ reason, errorSummary: '<failed>' }), '&lt;failed>');
  assert.equal(context.cleanupDecisionReason({ reason: { retainCount: 1 } }), '{"retainCount":1}');
});
