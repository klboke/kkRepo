const assert = require('node:assert/strict');
const fs = require('node:fs');
const { chromium } = require(require.resolve('playwright-core', { paths: ['.local', '.'] }));

async function verify() {
  const password = fs.readFileSync('.local/lab.env', 'utf8').match(/^ADMINPASS=(.*)$/m)[1];
  const browser = await chromium.launch({ channel: 'chrome', headless: true });
  try {
    const page = await browser.newPage({
      httpCredentials: { username: 'admin', password, origin: 'http://127.0.0.1:39171' },
      viewport: { width: 1050, height: 650 }
    });
    const errors = [];
    page.on('pageerror', e => errors.push(e.message));
    page.setDefaultTimeout(7500);
    await page.goto('http://127.0.0.1:39171/admin/replication');
    const mode = process.argv[2] || 'edit';
    if (mode === 'offline') {
      await page.getByText('Unavailable', { exact: true }).waitFor();
      assert(await page.locator('#fields').isHidden());
      assert(await page.locator('#save').isDisabled());
    } else {
      await page.waitForSelector('#fields:visible');
      assert.equal(await page.locator('#role').innerText(), 'Read-only');
      assert.equal(await page.locator('#stores').innerText(), 'default, packages');
      if (mode === 'locked') {
        for (const id of ['transport', 'interval', 'onDemand', 'save']) {
          assert(await page.locator('#' + id).isDisabled());
        }
        assert.equal(await page.locator('#transport').inputValue(), 'sftp');
        assert.equal(await page.locator('#transport-source').innerText(), 'Managed by TRANSPORT');
      } else {
        for (const transport of ['sftp', 'https']) {
          await page.selectOption('#transport', transport);
          await page.click('#save');
          await page.getByText('Settings saved.').waitFor();
          await page.reload();
          await page.waitForSelector('#fields:visible');
          assert.equal(await page.locator('#transport').inputValue(), transport);
        }
        await page.fill('#interval', '-1');
        assert(await page.locator('#save').isDisabled());
        await page.click('#discard');
        assert.equal(await page.locator('#interval').inputValue(), '0');
      }
    }
    await page.screenshot({path: '.local/' + mode + '-desktop.png', fullPage: true});
    await page.setViewportSize({width: 380, height: 780});
    await page.screenshot({path: '.local/' + mode + '-mobile.png', fullPage: true});
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
    assert.deepEqual(errors, []);
    console.log('Replication UI', mode, 'OK');
  } finally {
    await browser.close();
  }
}

verify().catch(err => { console.error(err); process.exitCode = 1; });
