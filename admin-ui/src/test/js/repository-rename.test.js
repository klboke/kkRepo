const assert = require('node:assert/strict');
const test = require('node:test');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const loadModule = require('../../../../scripts/ui/module-fixture.cjs');

function fixture(overrides = {}) {
  const elements = new Map();
  const element = (id) => {
    if (!elements.has(id)) {
      const listeners = {};
      elements.set(id, { value: '', checked: false, disabled: false, innerHTML: '', listeners,
        addEventListener: (type, listener) => { listeners[type] = listener; } });
    }
    return elements.get(id);
  };
  const calls = [];
  const settle = () => new Promise((resolve) => setImmediate(resolve));
  const context = {
    document: { getElementById: element },
    window: { kkrepoConfirmDelete: async (options) => { calls.push(['confirm', options.details[1].value]); return true; } },
    escapeHtml: (value) => String(value).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/"/g, '&quot;'),
    lucideIcon: () => '',
    clearRequiredFieldErrors: () => {},
    validateRequiredFields: () => Boolean(element('repository-rename-name').value.trim()),
    openFormModal: (...args) => calls.push(['open', ...args]),
    closeFormModal: (...args) => calls.push(['close', ...args]),
    showToast: (...args) => calls.push(['toast', ...args]),
    loadRepositories: async () => calls.push(['reload']),
    listRepositoryAliases: async () => [],
    renameRepository: async (...args) => calls.push(['rename', ...args]),
    removeRepositoryAlias: async (...args) => calls.push(['remove', ...args]),
    ...overrides,
  };
  const module = loadModule('admin', 'repositories/rename', context);
  module.bindRepositoryRename();
  return { module, element, calls, settle,
    submit: () => { element('repository-rename-form').listeners.submit({ preventDefault() {} }); return settle(); },
    remove: (alias) => {
      element('repository-rename-aliases').listeners.click({ target: { closest: () => alias && { dataset: { alias } } } });
      return settle();
    } };
}

test('renames with an alias by default, then reloads the list', async () => {
  const { module, element, calls, submit } = fixture();
  await module.showRenameForm('old');
  assert.equal(element('repository-rename-current').value, 'old');
  assert.equal(element('repository-rename-aliases').innerHTML, '<li>No former names.</li>');
  element('repository-rename-name').value = ' new ';
  await submit();
  assert.deepEqual(calls.slice(1), [['rename', 'old', 'new', true], ['close', 'repository-rename-form'],
    ['reload'], ['toast', 'Repository renamed.', 'ok']]);
  assert.equal(element('repository-rename-save').disabled, false);
});

test('keeps the form open when the name is missing or refused', async () => {
  const { module, element, calls, submit } = fixture({
    renameRepository: async () => { throw new Error('Repository name already exists: new'); } });
  await module.showRenameForm('old');
  element('repository-rename-name').value = ' ';
  await submit();
  assert.equal(calls.length, 1);
  element('repository-rename-name').value = 'new';
  element('repository-rename-keep-alias').checked = false;
  await submit();
  assert.deepEqual(calls.slice(1), [['toast', 'Rename failed: Repository name already exists: new', 'error']]);
  assert.equal(element('repository-rename-save').disabled, false);
});

test('escapes aliases and deletes one only after confirmation', async () => {
  const { module, element, calls, remove } = fixture({ listRepositoryAliases: async () => [{ alias: 'a"<b>' }] });
  await module.showRenameForm('repo');
  assert.match(element('repository-rename-aliases').innerHTML, /data-i18n-skip>a&quot;&lt;b>/);
  await remove(null);
  assert.equal(calls.length, 1);
  await remove('former');
  assert.deepEqual(calls.slice(1), [['confirm', 'former'], ['remove', 'repo', 'former'], ['toast', 'Alias deleted.', 'ok']]);

  const cancelled = fixture({ window: { kkrepoConfirmDelete: async () => false } });
  await cancelled.module.showRenameForm('repo');
  await cancelled.remove('former');
  assert.equal(cancelled.calls.length, 1);

  const failing = fixture({ removeRepositoryAlias: async () => { throw new Error('gone'); } });
  await failing.module.showRenameForm('repo');
  await failing.remove('former');
  assert.deepEqual(failing.calls.at(-1), ['toast', 'Delete failed: gone', 'error']);
});

test('ignores a late alias response of another repository and reports load errors', async () => {
  let answer;
  const { module, element } = fixture({ listRepositoryAliases: (name) => name === 'slow'
    ? new Promise((resolve) => { answer = resolve; }) : Promise.reject(new Error('offline')) });
  const slow = module.showRenameForm('slow');
  await module.showRenameForm('fast');
  answer([{ alias: 'wrong' }]);
  await slow;
  assert.equal(element('repository-rename-aliases').innerHTML, '<li>Unable to load former names.</li>');
});

test('every visible text of the rename dialog is translated', () => {
  const root = join(__dirname, '../../..');
  const view = readFileSync(join(root, 'src/main/ui/views/repositories.html'), 'utf8');
  const start = view.indexOf('id="repository-rename-form-modal"');
  const dialog = view.slice(start, view.indexOf('id="repository-actions"', start));
  const texts = [...dialog.matchAll(/>([^<>]+)</g)].map((match) => match[1].trim()).filter((text) => text && text !== '*');
  const module = readFileSync(join(root, 'src/main/ui/js/repositories/rename.js'), 'utf8');
  texts.push(...[...module.matchAll(/(?:title|label|description): "([^"]+)"|showToast\("([^"]+)"|<li>([^<$]+)<\/li>/g)]
    .map((match) => match[1] || match[2] || match[3]));
  assert.ok(texts.length > 15);
  const engine = readFileSync(join(root, 'src/main/resources/META-INF/resources/login/assets/ui-i18n.js'), 'utf8');
  for (const text of texts) assert.ok(engine.includes(`\n    ${JSON.stringify(text)}: `), text);
});
