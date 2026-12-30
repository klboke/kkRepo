import { pathSegments } from "../details/format.js";
import { usageSnippet } from "../details/pane.js";
import { repositoryBaseUrl } from "../repositories/list.js";
import { state } from "../tree/browser.js";

function wingetUsageDetail(entry) {
  const [id, version] = pathSegments(entry.path);
  if (!id) return null;
  const source = state.repo;
  const quote = value => "'" + value.replaceAll("'", "''") + "'";
  const match = " --source " + quote(source) + " --id " + quote(id) + " --exact";
  const summaryRows = [["Repository", source], ["Format", "WinGet"], ["Package identifier", id]];
  if (version) summaryRows.push(["Version", version]);
  return {
    crumbText: entry.path,
    summaryRows,
    snippets: [
      usageSnippet("Add source", "winget source add --name " + quote(source)
        + " --arg " + quote(repositoryBaseUrl()) + " --type Microsoft.Rest",
        "Run in an elevated PowerShell session with a trusted HTTPS source."),
      usageSnippet("Show versions", "winget show" + match + " --versions"),
      usageSnippet("Install", "winget install" + match + (version ? " --version " + quote(version) : "")),
    ],
  };
}

export { wingetUsageDetail };
