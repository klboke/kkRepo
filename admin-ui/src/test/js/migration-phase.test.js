const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');

function phase(payload, total, completed) {
  const context = {};
  declarations.context(context);
  vm.runInContext(declarations('numberOrZero', 'repositoryDataMigrationPhase'), context);
  return context.repositoryDataMigrationPhase({ packageMigrationEnabled: true, ...payload }, [], total, completed);
}

test('the final check has its own phase, and only while it runs', () => {
  assert.equal(phase({ active: true, verifying: true }, 2, 2), 'Verifying');
  assert.equal(phase({ active: true, verifying: true, failedAssets: 1 }, 2, 2), 'Verifying');
  // Files that are not imported yet come first, for example in another repository of the job.
  assert.equal(phase({ active: true, verifying: true }, 2, 1), 'Syncing packages');
});

test('an active job with all files processed is not verifying without a running check', () => {
  // The check stopped, or another format finishes its work.
  assert.equal(phase({ active: true, verifying: false }, 2, 2), 'Running');
  assert.equal(phase({ active: true, verifying: false, failedAssets: 1 }, 2, 2), 'Running');
});

test('the end of the final check shows its result', () => {
  assert.equal(phase({ active: false, verifying: false }, 2, 2), 'Completed');
  assert.equal(phase({ active: false, verifying: false, failedAssets: 1 }, 2, 2), 'Completed with failures');
});

test('the phase and the progress header show the same text', () => {
  const result = { hidden: true, innerHTML: '' };
  const context = {
    document: { getElementById: () => result },
    repositoryDataMigrationJobId: null,
    escapeHtml: String, shortText: String, formatDateTime: String,
    renderMigrationProfile: () => '', renderMigrationPlan: () => '', renderMigrationPlanItems: () => '',
    renderMigrationList: () => ''
  };
  declarations.context(context);
  vm.runInContext(declarations('numberOrZero', 'repositoryDataMigrationPhase', 'renderRepositoryDataMigrationStatus',
    'progressPercent', 'formatPercent', 'compactNumber', 'renderProgressBar'), context);
  context.renderRepositoryDataMigrationStatus({ jobId: 7, status: 'running', active: true, verifying: true,
    packageMigrationEnabled: true, totalAssets: 2, migratedAssets: 2 });
  assert.match(result.innerHTML, /<span>Status<\/span><strong>running</);
  assert.match(result.innerHTML, /<span>Phase<\/span><strong>Verifying</);
  assert.match(result.innerHTML, /migration-progress-head">\s*<span>Verifying<\/span>\s*<strong>100%</);
});
