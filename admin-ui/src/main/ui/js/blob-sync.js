import { responseErrorMessage } from "./shell/http.js";

const el = id => document.getElementById("blob-sync-" + id);
const api = "/internal/replication";
const env = {
  transport: "TRANSPORT", interval: "INTERVAL", concurrency: "SYNC_CONCURRENCY",
  batchSize: "SYNC_BATCH_SIZE", bandwidth: "SYNC_BANDWIDTH_MIB", verifyAll: "SYNC_VERIFY_ALL"
};
let snapshot;
let unsaved = {};
let timer;
let active;

function controls() {
  const values = {
    transport: el("transport").value,
    interval: el("schedule").value === "custom" ? el("interval").valueAsNumber : Number(el("schedule").value),
    concurrency: el("concurrency").valueAsNumber,
    batchSize: el("batchSize").valueAsNumber,
    bandwidth: el("bandwidth").valueAsNumber,
    verifyAll: el("verifyAll").checked
  };
  return Object.fromEntries(Object.entries(values).filter(([key, value]) =>
    !snapshot.worker.locked.includes(key) && value !== snapshot.worker.values[key]));
}

function feedback() {
  const invalid = el("form").querySelector("input:invalid");
  if (invalid) {
    const label = invalid.closest("label").querySelector("span").textContent;
    return label + " — " + invalid.validationMessage;
  }
  return Object.keys(unsaved).length ? "Unsaved settings. Discard or save before starting a sync."
    : "Changes apply to this node on the next transfer.";
}

function buttons() {
  const pending = Object.keys(unsaved).length > 0;
  const worker = snapshot?.worker;
  const disabled = !worker || !snapshot.editable;
  const custom = el("schedule").value === "custom";
  el("custom").hidden = !custom;
  el("interval").disabled = !custom || el("schedule").disabled;
  el("fields").disabled = el("tuning").disabled = disabled || Boolean(active?.saving);
  el("actions").hidden = el("run").hidden = disabled;
  el("discard").disabled = !pending || Boolean(active?.saving);
  el("save").disabled = disabled || !pending || Boolean(active) || !el("form").checkValidity();
  el("refresh").disabled = Boolean(active);
  el("run").disabled = disabled || pending || worker.running || Boolean(active);
  el("run").textContent = worker?.running ? "Syncing…" : "Sync now";
}

function populate(worker) {
  for (const [key, name] of Object.entries(env)) {
    const field = el(key === "interval" ? "schedule" : key);
    const value = worker.values[key];
    if (Object.hasOwn(unsaved, key) && !worker.locked.includes(key)) continue;
    if (key === "interval") {
      field.value = [...field.options].some(o => o.value === String(value)) ? String(value) : "custom";
      el("interval").value = value || 300;
    } else if (key === "verifyAll") {
      field.checked = value;
    } else {
      field.value = value;
    }
    const label = field.closest("label").querySelector("span");
    label.querySelector(".blob-sync-lock")?.remove();
    field.disabled = worker.locked.includes(key);
    if (field.disabled) {
      const source = document.createElement("small");
      source.className = "blob-sync-lock";
      source.textContent = "Managed by " + name;
      label.append(source);
    }
  }
}

function time(seconds) {
  return new Date(seconds * 1000).toLocaleString(undefined, {
    month: "short", day: "numeric", hour: "2-digit", minute: "2-digit", second: "2-digit"
  });
}

function bytes(value) {
  const units = ["B", "KiB", "MiB", "GiB", "TiB"];
  let i = 0;
  while (value >= 1024 && i < units.length - 1) { value /= 1024; i++; }
  return value.toLocaleString(undefined, { maximumFractionDigits: 1 }) + " " + units[i];
}

function render(data) {
  if (!data.editable || !data.configured) unsaved = {};
  snapshot = data;
  const { worker: w, configured, editable } = data;
  el("node").hidden = false;
  el("database").textContent = data.database === "MYSQL" ? "MySQL" : "PostgreSQL";
  el("worker").textContent = !configured ? "Disabled" : !w ? "Unavailable"
    : w.running ? "Syncing" : w.lastFailure ? "Failed" : "Idle";
  el("worker").className = "state-badge compact " + (!w || w.lastFailure ? "" : w.running ? "checking" : "ok");
  for (const id of ["store-row", "next-row", "activity", "fields", "controls"]) el(id).hidden = !w;
  el("failure").hidden = !w?.lastFailure;
  if (w) {
    populate(w);
    unsaved = editable ? controls() : {};
    el("stores").textContent = w.stores.join(", ");
    el("next").textContent = w.nextRun ? time(w.nextRun) : w.values.interval ? "After this run" : "Manual";
    el("failure").textContent = w.lastFailure ? "Last sync failed (" + w.lastFailure + "). Check the worker log." : "";
    const run = w.currentRun || w.lastRun;
    el("summary").textContent = w.running ? "Current sync" : "Last successful sync";
    el("empty").hidden = Boolean(run);
    el("stats").hidden = !run;
    if (run) {
      el("time-label").textContent = w.running ? "Started" : "Finished";
      el("time").textContent = time(w.running ? run.startedAt : run.completedAt);
      el("mode").textContent = run.mode.toUpperCase();
      for (const name of ["copied", "present", "skipped"]) el(name).textContent = run[name].toLocaleString();
      el("bytes").textContent = bytes(run.bytes);
      el("elapsed").textContent = run.elapsed.toLocaleString() + " s";
    }
  }
  buttons();
  el("status").textContent = !configured ? "Blob sync is disabled on this node."
    : !w ? "Cannot reach the transfer worker. Check its connection and refresh."
      + (Object.keys(unsaved).length ? " Your unsaved changes are kept here." : "")
    : !editable ? "Your account can view these settings."
    : feedback();
}

async function request(method = "GET") {
  if (active) return;
  clearTimeout(timer);
  const controller = new AbortController();
  const saving = method === "PUT";
  const draft = saving ? controls() : null;
  active = { controller, saving };
  buttons();
  try {
    const response = await fetch(api, {
      method, signal: controller.signal, cache: "no-store",
      headers: method === "GET" ? {} : { "X-KkRepo-Settings": "replication", "Content-Type": "application/json" },
      body: saving ? JSON.stringify(draft) : undefined
    });
    if (response.status === 409 && !controller.signal.aborted) {
      el("status").textContent = saving ? "Settings changed externally. Refresh to check managed fields."
        : "A sync is already running. Refresh to check progress.";
      return;
    }
    if (!response.ok) throw new Error(await responseErrorMessage(response));
    const data = await response.json();
    if (controller.signal.aborted) return;
    if (saving) unsaved = {};
    render(method === "GET" ? data : { ...snapshot, worker: data });
    if (saving) el("status").textContent = "Settings saved.";
  } catch (error) {
    if (controller.signal.aborted) return;
    if (snapshot) render({ ...snapshot, worker: null });
    el("worker").textContent = "Unavailable";
    el("status").textContent = "Request failed. " + error.message + " Refresh to retry.";
  } finally {
    if (!controller.signal.aborted) {
      active = null;
      buttons();
      const worker = snapshot?.worker;
      if (worker?.running || worker?.values.interval) {
        timer = setTimeout(() => request(), worker.running ? 1200 : 15000);
      }
    }
  }
}

export function bind() {
  el("form").addEventListener("input", () => {
    unsaved = controls();
    buttons();
    el("status").textContent = feedback();
  });
  el("form").addEventListener("submit", event => {
    event.preventDefault();
    if (!el("save").disabled) request("PUT");
  });
  el("discard").addEventListener("click", () => { unsaved = {}; render(snapshot); });
  el("run").addEventListener("click", () => request("POST"));
  el("refresh").addEventListener("click", () => request());
}

export function load() {
  return request();
}

export function leave() {
  clearTimeout(timer);
  active?.controller.abort();
  active = null;
  snapshot = null;
  unsaved = {};
  for (const id of ["fields", "controls", "node", "activity", "failure", "actions", "run"]) el(id).hidden = true;
  el("worker").textContent = "Loading";
  el("status").textContent = "Loading settings…";
}
