import { escapeHtml, formatBytes } from "#ui-shared/markup.js";

function formatBytesDetail(size) {
  if (size == null || isNaN(size)) return "-";
  return `${formatBytes(Number(size))} (${Number(size)} bytes)`;
}

function formatInstant(text) {
  if (!text) return "";
  try { return new Date(text).toLocaleString(); } catch { return text; }
}

function pathSegments(path) {
  return (path || "").split("/").filter(Boolean);
}

function latestVersion(versions) {
  return versions
    .filter(Boolean)
    .sort((a, b) => a.localeCompare(b, undefined, { numeric: true, sensitivity: "base" }))
    .at(-1) || "";
}

export {
  escapeHtml,
  formatBytes,
  formatBytesDetail,
  formatInstant,
  latestVersion,
  pathSegments,
};
