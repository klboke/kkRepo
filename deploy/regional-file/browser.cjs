const assert = require('node:assert/strict');
const fs = require('node:fs');
const { chromium } = require(require.resolve('playwright-core', { paths: ['.local', '.'] }));

const origin = 'http://127.0.0.1:39271';
const mode = process.argv[2] || 'edit';

async function verify() {
  const password = fs.readFileSync('.local/lab.env', 'utf8').match(/^ADMINPASS=(.*)$/m)[1];
  const browser = await chromium.launch({ channel: 'chrome', headless: true });
  try {
    const page = await browser.newPage({ viewport: { width: 1440, height: 940 } });
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(10000);
    const field = name => page.locator('#blob-sync-' + name);
    const status = text => page.waitForFunction(t =>
      document.getElementById('blob-sync-status').textContent.includes(t), text);
    const api = origin + '/internal/replication';
    const refresh = async () => {
      const completed = page.waitForResponse(r => r.url() === api);
      await field('refresh').click();
      await completed;
      await page.locator('#blob-sync-refresh:enabled').waitFor();
    };
    const save = async () => {
      await field('save').click();
      await status('Settings saved.');
      await page.reload();
      await field('fields').waitFor();
    };
    await page.request.get(origin + '/internal/security/basic/login', {
      headers: { authorization: 'Basic ' + Buffer.from('admin:' + password).toString('base64') },
      maxRedirects: 0
    });
    await page.goto(origin + '/admin/replication');
    await page.locator('.side-item[data-view="blob-sync"].is-active').waitFor();
    assert.equal(new URL(page.url()).hash, '#admin/system/blob-sync');
    const heading = page.getByRole('heading', { name: 'Blob Sync', exact: true });
    await heading.waitFor();
    if (mode === 'edit') {
      await page.goto(origin + '/admin/#admin/system/regional-storage');
      await page.reload();
      await heading.waitFor();
      await page.locator('.side-item[data-view="download-offload"]').click();
      await heading.waitFor({state: 'hidden'});
      await page.getByRole('button', { name: 'Blob Sync', exact: true }).click();
      await heading.waitFor();
      assert.equal(new URL(page.url()).hash, '#admin/system/blob-sync');
    }
    if (mode === 'offline') {
      await status('Cannot reach');
      assert.equal(await field('worker').innerText(), 'Unavailable');
      assert(await field('fields').isHidden());
      assert(await field('run').isHidden());
      assert(await field('save').isDisabled());
    } else {
      await field('fields').waitFor();
      assert.equal(await field('stores').innerText(), 'default, packages');
      assert.equal(await field('database').innerText(), process.env.DB_ENGINE === 'mysql' ? 'MySQL' : 'PostgreSQL');
      if (mode === 'locked') {
        for (const id of ['transport', 'schedule', 'save']) assert(await field(id).isDisabled());
        assert(await field('bandwidth').isEnabled());
        assert.equal(await field('transport').inputValue(), 'sftp');
        await page.getByText('Managed by TRANSPORT', { exact: true }).waitFor();
      } else {
        const original = (await (await page.request.get(api)).json()).worker.values;
        try {
          await field('schedule').selectOption('custom');
          await field('interval').fill('-1');
          assert(await field('save').isDisabled());
          await status('Seconds between runs');
          await field('interval').fill('301');
          assert(await field('save').isEnabled());
          await field('discard').click();
          assert.equal(await field('schedule').inputValue(), '0');
          await field('concurrency').fill('17');
          assert(await field('save').isDisabled());
          await status('Parallel transfers');
          await field('concurrency').fill('2');
          assert(await field('run').isDisabled());

          // Simulate a lost worker, a remote edit and a new deployment lock during an edit.
          const data = await (await page.request.get(api)).json();
          const reply = async json => {
            await page.route(api, route => route.fulfill({ json }), {times: 1});
            await refresh();
          };
          await reply({ ...data, worker: null });
          assert.equal(await field('worker').innerText(), 'Unavailable');
          assert(await field('save').isDisabled() && await field('run').isDisabled());
          await reply({ ...data, worker: { ...data.worker, values: { ...original, batchSize: 333 } } });
          assert.equal(await field('batchSize').inputValue(), '333');
          assert.equal(await field('concurrency').inputValue(), '2');
          await reply({ ...data, worker: { ...data.worker, locked: ['concurrency'] } });
          assert(await field('concurrency').isDisabled() && await field('save').isDisabled());
          assert.equal(await field('concurrency').inputValue(), String(original.concurrency));
          await reply({ ...data, editable: false });
          assert(await field('concurrency').isDisabled() && await field('actions').isHidden());
          assert(await field('run').isHidden());
          await refresh();

          await field('transport').selectOption('sftp');
          await field('batchSize').fill('128');
          await field('bandwidth').fill('64');
          await field('concurrency').fill('2');
          await page.locator('label.form-switch:has(#blob-sync-verifyAll)').click();
          await refresh();
          await save();
          for (const [k,v] of Object.entries({ transport: 'sftp', concurrency: '2', batchSize: '128', bandwidth: '64' })) {
            assert.equal(await field(k).inputValue(), v);
          }
          assert(await field('verifyAll').isChecked());
          const started = page.waitForResponse(r => r.url() === api && r.request().method() === 'POST');
          await field('run').click();
          assert.equal((await started).status(), 200);
          await field('stats').waitFor();
          await page.waitForFunction(() => document.getElementById('blob-sync-worker').textContent === 'Idle');
          await page.getByText('Last successful sync', {exact: true}).waitFor();
          assert.equal(await field('mode').innerText(), 'SFTP');
          assert.notEqual(await field('present').innerText(), '0');
          assert.equal(await field('skipped').innerText(), '0');
          await screenshots(page);
        } finally {
          const reset = await page.evaluate(async data => (await fetch('/internal/replication', {
            method: 'PUT',
            headers: { 'X-KkRepo-Settings': 'replication', 'Content-Type': 'application/json' },
            body: JSON.stringify(data)
          })).status, original);
          assert.equal(reset, 200);
        }
      }
    }
    if (mode !== 'edit') await screenshots(page);
    assert.deepEqual(errors, []);
    console.log('Blob Sync UI', mode, 'OK');
  } finally {
    await browser.close();
  }
}

async function screenshots(page) {
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  await page.screenshot({path: '.local/' + mode + '-desktop.png'});
  await page.setViewportSize({width: 380, height: 780});
  await page.locator('#blob-sync-refresh').scrollIntoViewIfNeeded();
  await page.locator('#blob-sync-refresh').click({trial:true});
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth &&
    ![...document.querySelectorAll('#blob-sync-view, #blob-sync-view .blobstore-form')]
      .some(el => el.scrollWidth > el.clientWidth + 1)));
  await page.setViewportSize({width: 380, height: 1700});
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
  await page.screenshot({path: '.local/' + mode + '-mobile.png'});
}

verify().catch(err => { console.error(err); process.exitCode = 1; });
