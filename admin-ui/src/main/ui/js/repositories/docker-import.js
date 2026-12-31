import { listRepositories } from "./api.js";
import { responseErrorMessage } from "../shell/http.js";
import { canAdmin } from "../shell/session.js";

const field = name => document.getElementById("docker-import-" + name);
let busy = false;

function populate(select, repositories, type) {
  select.replaceChildren(new Option("—", ""));
  for (const repo of repositories) {
    if (!repo.online || repo.format.toLowerCase() !== "docker" || repo.type.toLowerCase() !== type) continue;
    const option = new Option(repo.name, repo.name);
    option.dataset.i18nSkip = "";
    select.add(option);
  }
  return select.options.length > 1;
}

function requestValues() {
  const image = field("image").value.trim();
  return {
    sourceRepository: field("source").value,
    targetRepository: field("target").value,
    image,
    tag: field("tag").value.trim(),
    targetImage: field("destination").value.trim() || image,
  };
}

async function loadDockerImport() {
  const panel = document.getElementById("docker-import");
  panel.hidden = !canAdmin("nexus:repository-admin:docker:*:edit");
  if (panel.hidden || busy) return;

  const form = field("form");
  const fields = form.querySelector("fieldset");
  const status = field("status");
  const reference = field("reference");
  const apply = field("apply");
  let preview;

  function reset() {
    preview = null;
    apply.disabled = true;
    reference.textContent = "";
    status.textContent = "";
  }

  async function run(confirm) {
    if (busy) return;
    const values = requestValues();
    const selection = JSON.stringify(values);
    if (confirm && preview?.selection !== selection) return reset();
    const body = confirm ? { ...values, digest: preview.digest } : values;
    reset();
    busy = fields.disabled = true;
    status.textContent = confirm ? "Importing image…" : "Loading preview…";
    try {
      const response = await fetch("/internal/docker/import/" + (confirm ? "apply" : "preview"), {
        method: "POST",
        headers: { "Content-Type": "application/json", Accept: "application/json" },
        body: JSON.stringify(body),
      });
      if (!response.ok) throw new Error(await responseErrorMessage(response));
      const result = await response.json();
      if (JSON.stringify(requestValues()) !== selection) return reset();
      if (!/^sha256:[0-9a-f]{64}$/.test(result.digest)
          || (confirm && result.digest !== body.digest)) throw new Error("Failed");
      const messages = {
        READY: "Preview complete.",
        UNCHANGED: "The target tag already has this digest.",
        CONFLICT: "The target tag has a different digest. Nothing was overwritten.",
        IMPORTED: "Image imported.",
      };
      status.textContent = messages[result.status] || "Failed";
      reference.textContent = values.targetRepository + " / " + values.targetImage + ":" + values.tag + " @ " + result.digest;
      if (!confirm && result.status === "READY") {
        preview = { selection, digest: result.digest };
        apply.disabled = false;
      }
    } catch (error) {
      status.textContent = error.message || "Failed";
    } finally {
      busy = fields.disabled = false;
    }
  }

  form.oninput = form.onchange = form.onreset = reset;
  form.onsubmit = event => {
    event.preventDefault();
    return run(false);
  };
  apply.onclick = () => run(true);
  form.reset();
  busy = fields.disabled = true;
  status.textContent = "Loading repositories...";
  try {
    const repositories = await listRepositories();
    const proxies = populate(field("source"), repositories, "proxy");
    const targets = populate(field("target"), repositories, "hosted");
    fields.disabled = !proxies || !targets;
    status.textContent = fields.disabled ? "An online Docker proxy and hosted repository are required." : "";
  } catch (error) {
    status.textContent = error.message || "Failed";
  } finally {
    busy = false;
  }
}

export { loadDockerImport };
