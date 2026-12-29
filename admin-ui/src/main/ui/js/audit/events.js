import { bindDateTime, setDateTime, wallTime } from "#ui-shared/date-time.js";
import { auditLogPage, auditLogTotalPages, loadAuditLogs, resetAuditLogFilters } from "./log.js";

export function bindAuditEvents() {
  const form = document.getElementById("audit-log-filter-form");
  const from = document.getElementById("audit-log-from");
  const to = document.getElementById("audit-log-to");
  function onRange(hours) {
    const end = Date.now();
    setDateTime(from, wallTime(new Date(end - hours * 3600000), form.dataset.timeZone));
    setDateTime(to, wallTime(new Date(end), form.dataset.timeZone));
    form.requestSubmit();
  }
  bindDateTime(from.id, { onRange, startOfDay: true });
  bindDateTime(to.id, { onRange });
  // Editing either boundary can correct a reversed range.
  from.addEventListener("input", () => {
    to.setCustomValidity("");
    to.removeAttribute("aria-invalid");
  });
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    loadAuditLogs(0);
  });
  document.getElementById("audit-log-reset-button").addEventListener("click", resetAuditLogFilters);
  document.getElementById("audit-log-prev-page").addEventListener("click", () => {
    if (auditLogPage.page > 0) loadAuditLogs(auditLogPage.page - 1);
  });
  document.getElementById("audit-log-next-page").addEventListener("click", () => {
    if (auditLogPage.page < auditLogTotalPages() - 1) loadAuditLogs(auditLogPage.page + 1);
  });
  document.getElementById("audit-log-size").addEventListener("change", () => loadAuditLogs(0));
}
