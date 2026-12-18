/*
 * Staging session rules shared by the admin view and the Node tests.
 *
 * Kept free of DOM access so the lifecycle table and the report rendering rules can be exercised
 * without a browser.
 */

const ACTIONS = {
  OPEN: [["preflight", "Preflight"], ["approve", "Approve"], ["close", "Close"], ["cancel", "Cancel"]],
  FROZEN: [["preflight", "Preflight"], ["approve", "Approve"], ["cancel", "Cancel"]],
  PREFLIGHTED: [["promote", "Promote"], ["approve", "Approve"], ["preflight", "Re-preflight"], ["cancel", "Cancel"]],
  PROMOTING: [],
  PROMOTED: [["compensate", "Compensate"]],
  FAILED: [["cancel", "Cancel"]],
  CANCELLED: [],
};

function approval(session) {
  const attributes = session?.attributes || {};
  if (attributes.approvedByUserId) return `approved by ${attributes.approvedByUserId}`;
  if (attributes.approvalRequired === true) return "required — pending";
  return "not required";
}

function formatBytes(value) {
  if (value == null || value === "") return "—";
  const size = Number(value);
  if (!Number.isFinite(size) || size < 0) return "—";
  if (size < 1024) return `${size} B`;
  const units = ["KiB", "MiB", "GiB", "TiB"];
  let scaled = size / 1024;
  let unit = 0;
  while (scaled >= 1024 && unit < units.length - 1) {
    scaled /= 1024;
    unit += 1;
  }
  return `${scaled.toFixed(scaled >= 10 ? 0 : 1)} ${units[unit]}`;
}

// Preflight rows expose `status` while promotion rows expose `result`. Rendering only `result`
// shows "Conflicts 0" for a preflight that actually reported CONFLICT rows.
function reportOutcome(row) {
  if (!row) return "—";
  const value = row.result === undefined || row.result === null || row.result === ""
    ? row.status
    : row.result;
  return value == null || value === "" ? "—" : String(value);
}

function reportConflicts(rows) {
  return (Array.isArray(rows) ? rows : []).filter((row) => {
    const value = reportOutcome(row).toLowerCase();
    return value.includes("conflict") || value === "failed";
  });
}

export { ACTIONS, approval, formatBytes, reportConflicts, reportOutcome };
