const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');

function form() {
  const elements = new Map();
  function element(id) {
    if (!elements.has(id)) elements.set(id, {
      id, value: '', dataset: {}, checked: true, disabled: false, required: false,
      classList: { remove() {}, toggle() {} },
      setAttribute() {}, focus() {},
    });
    return elements.get(id);
  }
  const context = {
    document: { getElementById: element, querySelectorAll: () => [] },
    updateRequiredMarker() {}, setFieldRequired: (input, required) => { input.required = required; },
    showToast() {}, openFormModal() {}, closeFormModal() {}, isFileBlobStore: store => store.engine === 'file',
    isAzureBlobStore: store => (store.engine || '').startsWith('azure'),
    lowerOrEmpty: value => (value || '').toLowerCase(),
  };
  declarations.context(context);
  vm.runInContext(`let blobStoreFormMode = 'create'; let editingBlobStoreId = null; let blobStores = [];\n`
    + declarations(
      "blobStoreS3RequiredFields", "blobStoreFileRequiredFields", "blobStoreAzureRequiredFields",
      "blobStoreAzureFields", "blobStoreS3DefaultEndpoint", "blobStoreFormFields",
    )
    + declarations(
      "blobStoreFormPayload", "azureBlobStoreFormPayload", "blobStoreAzureCredentialType",
      "azureIdentityFieldsVisible", "azureWorkloadFieldsVisible", "azureTokenFileVisible",
      "blobStoreCredentialSource", "activeBlobStoreRequiredFields", "activeAzureBlobStoreRequiredFields",
      "azureSecretRequired", "refreshBlobStoreRequiredMarkers", "validateBlobStoreForm",
      "clearBlobStoreFieldError", "clearBlobStoreFormErrors", "setBlobStoreFormTitle",
      "setSecretFieldMode", "setAccessFieldMode", "blobStoreFormModeControls",
      "bindBlobStoreFormModeControls", "refreshBlobStoreEngineControls",
      "refreshBlobStoreEndpointDefault", "setBlobStoreFieldLabel", "showCreateBlobStoreForm",
      "showEditBlobStoreForm", "hideBlobStoreForm", "blobStoreInitialFocusField", "normalizeBlobStoreEngine",
    ), context);
  context.showCreateBlobStoreForm();
  element('blobstore-name').value = 'test';
  element('blobstore-bucket').value = 'bucket';
  return { context, element, run: script => vm.runInContext(script, context) };
}

test('migration locks the target name for one creation and keeps the engine selectable', () => {
  const { context, element } = form();
  context.showCreateBlobStoreForm({ fixedName: 'default' });
  assert.equal(element('blobstore-name').disabled, true);
  assert.equal(context.blobStoreFormPayload().name, 'default');
  assert.equal(element('blobstore-engine').disabled, false);
  context.hideBlobStoreForm();
  context.showCreateBlobStoreForm();
  assert.equal(element('blobstore-name').disabled, false);
  assert.equal(element('blobstore-name').value, '');
});

test('engine selection is available only when creating a blob store', () => {
  const { context, element, run } = form();
  const picker = element('blobstore-engine');
  assert.equal(picker.disabled, false);
  for (const engine of ['file', 'azure', 'aws-s3', 'oss-native']) {
    run(`blobStores = [{ id: 1, name: 'empty', engine: '${engine}' }]`);
    context.showEditBlobStoreForm(1);
    context.refreshBlobStoreEngineControls();
    assert.equal(picker.disabled, true);
    assert.equal(context.blobStoreFormPayload().engine, engine);
    context.hideBlobStoreForm();
    assert.equal(picker.disabled, false);
    context.showCreateBlobStoreForm();
    assert.equal(picker.disabled, false);
    assert.equal(picker.value, 'aws-s3');
  }
});

test('AWS default credentials allow blank keys and discard hidden stale inputs from payload', () => {
  const { context, element } = form();
  assert.equal(context.validateBlobStoreForm(), true);
  assert.equal(element('blobstore-access-key').required, false);
  assert.equal(element('blobstore-secret-key').disabled, true);
  element('blobstore-access-key').value = 'old-key';
  element('blobstore-secret-key').value = 'old-secret';
  const payload = context.blobStoreFormPayload();
  assert.equal(payload.credentialSource, 'default');
  assert.equal(payload.accessKey, '');
  assert.equal(payload.secretKey, '');
});

test('static credentials require a complete pair and preserve entered keys', () => {
  const { context, element } = form();
  element('blobstore-credential-source').value = 'static';
  context.refreshBlobStoreEngineControls();
  assert.equal(context.validateBlobStoreForm(), false);
  element('blobstore-access-key').value = 'key';
  assert.equal(context.validateBlobStoreForm(), false);
  element('blobstore-secret-key').value = 'secret';
  assert.equal(context.validateBlobStoreForm(), true);
  assert.equal(context.blobStoreFormPayload().secretKey, 'secret');
});

test('editing static credentials allows preserving secrets and explicitly switching to the default chain', () => {
  const { context, element, run } = form();
  run(`blobStores = [{ id: 1, name: 'existing', engine: 'aws-s3', endpoint: 'https://s3.us-east-1.amazonaws.com',
    region: 'us-east-1', bucket: 'bucket', credentialSource: 'static', accessKeyConfigured: true, secretConfigured: true }];`);
  context.showEditBlobStoreForm(1);
  assert.equal(context.validateBlobStoreForm(), true);
  assert.equal(context.blobStoreFormPayload().credentialSource, 'static');
  assert.equal(element('blobstore-secret-key').placeholder, 'Leave blank to keep existing');
  element('blobstore-credential-source').value = 'default';
  context.refreshBlobStoreEngineControls();
  assert.equal(context.validateBlobStoreForm(), true);
  assert.equal(context.blobStoreFormPayload().credentialSource, 'default');
});

test('switching an existing default store to static requires new keys', () => {
  const { context, element, run } = form();
  run(`blobStores = [{ id: 1, name: 'existing', engine: 'aws-s3', endpoint: 'https://s3.us-east-1.amazonaws.com',
    region: 'us-east-1', bucket: 'bucket', credentialSource: 'default', accessKeyConfigured: false, secretConfigured: false }];`);
  context.showEditBlobStoreForm(1);
  assert.equal(context.validateBlobStoreForm(), true);
  element('blobstore-credential-source').value = 'static';
  context.refreshBlobStoreEngineControls();
  assert.equal(context.validateBlobStoreForm(), false);
});

test('OSS Native starts with static keys and file storage does not require credentials', () => {
  const { context, element } = form();
  element('blobstore-engine').value = 'oss-native';
  context.refreshBlobStoreEngineControls();
  assert.equal(element('blobstore-credential-source').disabled, false);
  assert.equal(context.blobStoreFormPayload().credentialSource, 'static');
  assert.equal(context.validateBlobStoreForm(), false);
  element('blobstore-engine').value = 'file';
  context.refreshBlobStoreEngineControls();
  assert.equal(context.validateBlobStoreForm(), true);
  assert.equal(element('blobstore-secret-key').required, false);
});

test('OSS role edits preserve the mode and never send hidden static keys', () => {
  for (const role of ['ecs-ram-role', 'oidc-role-arn']) {
    const { context, element, run } = form();
    run(`blobStores = [{ id: 2, name: 'oss', engine: 'oss-native', endpoint: 'https://oss-cn-hangzhou.aliyuncs.com',
      region: 'cn-hangzhou', bucket: 'bucket', credentialSource: '${role}' }];`);
    context.showEditBlobStoreForm(2);
    assert.equal(context.validateBlobStoreForm(), true);
    assert.equal(element('blobstore-access-key').required, false);
    assert.equal(element('blobstore-secret-key').disabled, true);
    element('blobstore-access-key').value = 'hidden';
    element('blobstore-secret-key').value = 'hidden';
    const payload = context.blobStoreFormPayload();
    assert.equal(payload.credentialSource, role);
    assert.equal(payload.accessKey, '');
    assert.equal(payload.secretKey, '');
    element('blobstore-engine').value = 'file';
    context.refreshBlobStoreEngineControls();
    assert.equal(element('blobstore-credential-source').disabled, true);
    assert.equal(context.blobStoreFormPayload().accessKey, '');
    assert.equal(context.blobStoreFormPayload().secretKey, '');
    element('blobstore-engine').value = 'oss-native';
    context.refreshBlobStoreEngineControls();
    assert.equal(context.blobStoreFormPayload().credentialSource, role);
    element('blobstore-engine').value = 'aws-s3';
    context.refreshBlobStoreEngineControls();
    assert.equal(element('blobstore-credential-source').value, 'static');
    assert.equal(element('blobstore-access-key').required, true);
  }
});

test('Escape dismisses credential help before closing the form and preserves unsaved values', () => {
  const { context, element } = form();
  const listeners = new Map();
  const trigger = element('blobstore-credential-help');
  const popover = element('field-help-popover');
  const modal = element('blobstore-form-modal');
  trigger.dataset.tooltip = 'Default AWS credentials';
  trigger.addEventListener = (type, listener) => listeners.set(type, listener);
  trigger.removeAttribute = () => {};
  trigger.getBoundingClientRect = () => ({ left: 100, top: 100, bottom: 118, width: 18 });
  popover.hidden = true;
  popover.style = {};
  popover.addEventListener = () => {};
  popover.getBoundingClientRect = () => ({ width: 200, height: 60 });
  modal.hidden = false;
  modal.dataset.formId = 'blobstore-form';
  context.document.querySelectorAll = selector => selector === '.field-help' ? [trigger] : [];
  context.document.addEventListener = () => {};
  context.window = { innerWidth: 1200, innerHeight: 800, addEventListener() {} };
  context.clearTimeout = clearTimeout;
  context.activeFormModal = () => modal.hidden ? null : modal;
  context.dismissFormModal = formId => {
    assert.equal(formId, 'blobstore-form');
    modal.hidden = true;
    element('blobstore-name').value = '';
  };
  vm.runInContext(`let activeFieldHelpTrigger = null; let fieldHelpHideTimer = null;\n`
    + declarations(
      "clearFieldHelpHideTimer", "positionFieldHelpPopover", "showFieldHelpPopover",
      "hideFieldHelpPopover", "scheduleFieldHelpPopoverHide", "bindFieldHelpTrigger",
      "bindFieldHelpTooltips",
    )
    + declarations("handleFormModalKeydown"), context);
  context.bindFieldHelpTooltips();

  function press(key) {
    const event = {
      key, defaultPrevented: false, propagationStopped: false,
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() { this.propagationStopped = true; },
    };
    listeners.get('keydown')(event);
    if (!event.propagationStopped) context.handleFormModalKeydown(event);
    return event;
  }

  element('blobstore-name').value = 'unsaved-store';
  listeners.get('focus')();
  assert.equal(popover.hidden, false);
  assert.equal(press('Enter').defaultPrevented, false);
  assert.equal(popover.hidden, false);

  const firstEscape = press('Escape');
  assert.equal(popover.hidden, true);
  assert.equal(modal.hidden, false, 'dismissing the tooltip must leave the form open');
  assert.equal(element('blobstore-name').value, 'unsaved-store');
  assert.equal(firstEscape.defaultPrevented, true);

  const secondEscape = press('Escape');
  assert.equal(secondEscape.propagationStopped, false);
  assert.equal(modal.hidden, true, 'Escape must still close the form once the tooltip is hidden');
});

test('native confirmation dialogs retain Escape and Tab above a form modal', () => {
  const context = declarations.context({
    trapFocusInFormModal() { throw new Error('must not trap the native dialog focus'); },
    activeFormModal() { throw new Error('must not dismiss the underlying form'); }
  });
  vm.runInContext(declarations("handleFormModalKeydown"), context);
  for (const key of ['Escape', 'Tab']) {
    const event = { key, target: { closest: selector => selector === 'dialog[open]' ? {} : null },
      preventDefault() { throw new Error('must let the native dialog handle the key'); } };
    assert.equal(context.handleFormModalKeydown(event), true);
  }
});
