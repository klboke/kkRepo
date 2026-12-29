// The configured switch controls client access. Manual and temporary remote
// blocks only affect upstream requests, so cached content can still be served.
function repositoryStatus(repo) {
  if (!repo.online) return { label: "Offline", tone: "offline" };
  if (repo.proxy?.blockOutboundConnections) return { label: "Online - Remote Blocked", tone: "warn" };
  if (repo.remoteAutoBlocked) return { label: "Online - Remote Auto Blocked", tone: "bad" };
  return { label: "Online", tone: "ok" };
}

export { repositoryStatus };
