const test = require("node:test");
const assert = require("node:assert/strict");
const { repositoryStatus } = require("#ui-shared/repository-status.js");

test("repository status distinguishes access from manual and automatic remote blocks", () => {
  const proxy = { online: true, remoteAutoBlocked: true, proxy: { blockOutboundConnections: true } };
  assert.deepEqual(repositoryStatus({ ...proxy, online: false }), { label: "Offline", tone: "offline" });
  assert.deepEqual(repositoryStatus(proxy), { label: "Online - Remote Blocked", tone: "warn" });
  assert.deepEqual(repositoryStatus({ ...proxy, proxy: { autoBlock: true } }),
    { label: "Online - Remote Auto Blocked", tone: "bad" });
  assert.deepEqual(repositoryStatus({ online: true, proxy: { autoBlock: true } }), { label: "Online", tone: "ok" });
  assert.deepEqual(repositoryStatus({ online: true }), { label: "Online", tone: "ok" });
});
