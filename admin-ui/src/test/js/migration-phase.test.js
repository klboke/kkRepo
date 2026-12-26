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

test('a job is not completed while it examines its files after the last transfer', () => {
  assert.equal(phase({ active: true }, 2, 2), 'Running');
  assert.equal(phase({ active: true, failedAssets: 1 }, 2, 2), 'Running');
  assert.equal(phase({ active: false }, 2, 2), 'Completed');
  assert.equal(phase({ active: false, failedAssets: 1 }, 2, 2), 'Completed with failures');
  assert.equal(phase({ active: true }, 2, 1), 'Syncing packages');
});
