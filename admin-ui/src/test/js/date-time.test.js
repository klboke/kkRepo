const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const declarations = require("../../../../scripts/ui/test-fixture.cjs")("admin");
const { localDateTime, wallTime } = require("../../../../scripts/ui/module-fixture.cjs")("admin", "../shared/date-time", { Date, Intl });

test("date and time fields accept minutes or seconds without normalizing invalid dates", () => {
  assert.equal(localDateTime("  "), "");
  assert.equal(localDateTime(" 2024-02-29 23:59 "), "2024-02-29T23:59");
  assert.equal(localDateTime("2026-12-31T23:59:59"), "2026-12-31T23:59:59");
  for (const value of ["2023-02-29 09:10", "2024-02-30 09:10", "2024-04-31 09:10",
    "2024-01-01 24:00", "2024-01-01 01:60", "2024-01-01", "2024-01-01T00:00Z"]) {
    assert.equal(localDateTime(value), null, value);
  }
});

test("audit shortcuts use server wall time, including date boundaries and daylight saving", () => {
  const instant = new Date("2026-03-08T07:00:00Z");
  assert.equal(wallTime(instant, "America/New_York"), "2026-03-08 03:00:00");
  assert.equal(wallTime(new Date(instant - 3600000), "America/New_York"), "2026-03-08 01:00:00");
  assert.equal(wallTime(new Date("2026-12-31T16:00:00Z"), "Asia/Shanghai"), "2027-01-01 00:00:00");
});

test("audit queries reject reversed bounds and retain local times without offsets", () => {
  const from = { value: "2024-02-29 12:30:00" };
  const to = { value: "2024-02-29 12:30" };
  let invalid;
  const auditLogParams = vm.runInNewContext(declarations("auditLogParams") + "auditLogParams", {
    localDateTime, URLSearchParams, invalidTime: field => { invalid = field; },
    document: { getElementById: id => ({ "audit-log-from": from, "audit-log-to": to }[id] || { value: "15" }) }
  });
  assert.equal(auditLogParams(0).get("from"), "2024-02-29T12:30:00");
  to.value = "2024-02-29 12:29";
  assert.equal(auditLogParams(0), null);
  assert.equal(invalid, to);
  from.value = "";
  assert.equal(auditLogParams(0).has("from"), false);
  assert.equal(auditLogParams(0).get("to"), "2024-02-29T12:29");
});

test("metadata sync distinguishes cleared, invalid and browser-local date times", () => {
  const original = process.env.TZ;
  try {
    process.env.TZ = "America/New_York";
    const instant = vm.runInNewContext(declarations("dateTimeInstantValue") + "dateTimeInstantValue",
      { localDateTime, wallTime, Date });
    assert.equal(instant(""), null);
    assert.equal(instant("invalid"), undefined);
    assert.equal(instant("2026-03-08 02:30"), undefined);
    assert.equal(instant("2026-03-08 03:30:40"), "2026-03-08T07:30:40.000Z");
  } finally {
    if (original === undefined) delete process.env.TZ;
    else process.env.TZ = original;
  }
});
