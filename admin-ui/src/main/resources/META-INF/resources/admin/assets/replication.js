(() => {
  const get = id => document.getElementById(id);
  const api = '/internal/replication';
  const fields = { transport: 'TRANSPORT', interval: 'INTERVAL', onDemand: 'ON_DEMAND' };
  let snapshot;

  function changes() {
    const values = {
      transport: get('transport').value,
      interval: get('interval').valueAsNumber,
      onDemand: get('onDemand').checked
    };
    return Object.fromEntries(Object.entries(values).filter(([name, value]) =>
      !get(name).disabled && value !== snapshot.worker.values[name]));
  }

  function buttons() {
    const dirty = Boolean(snapshot?.worker && snapshot.editable && Object.keys(changes()).length);
    get('discard').disabled = !dirty;
    get('save').disabled = !dirty || !get('settings').checkValidity();
    get('refresh').disabled = dirty;
  }

  function render(data) {
    snapshot = data;
    const { worker: w, configured, editable, readOnly } = data;
    const run = w?.lastRun;
    get('admin').hidden = readOnly;
    get('role').textContent = readOnly ? 'Read-only' : 'Read/write';
    get('database').textContent = data.database;
    get('worker').textContent = !configured ? 'Not configured' : !w ? 'Unavailable'
      : w.running ? 'Syncing' : w.lastFailure || 'Idle';
    get('last').textContent = run ? new Date(run.completedAt * 1000).toLocaleString() : '—';
    get('stores').textContent = w?.stores?.join(', ') || '—';
    for (const key of ['present', 'copied', 'skipped']) get(key).textContent = run?.[key] ?? '—';
    get('fields').hidden = !w;
    get('fields').disabled = !w || !editable;
    if (w) {
      for (const [key, env] of Object.entries(fields)) {
        const locked = w.locked.includes(key);
        get(key).disabled = locked;
        get(key)[key === 'onDemand' ? 'checked' : 'value'] = w.values[key];
        get(key + '-source').textContent = locked ? 'Managed by ' + env
          : w.configured.includes(key) ? 'Saved on this node' : 'Default';
      }
    }
    get('status').textContent = !readOnly ? 'Configure transfers on a read-only node.'
      : !configured ? 'Configure the worker URL and token at startup.'
      : !w ? 'Cannot contact the transfer worker. Check its connection and refresh.'
      : !editable ? 'Your account can view these settings.'
      : 'Changes apply to new transfers. Current transfers will finish.';
    buttons();
  }

  async function load(save) {
    const body = save && changes();
    for (const id of ['fields', 'save', 'discard', 'refresh']) get(id).disabled = true;
    try {
      const result = await fetch(api, save ? {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json', 'X-KkRepo-Settings': 'replication' },
        body: JSON.stringify(body)
      } : { cache: 'no-store' });
      if (!result.ok) throw new Error(result.status === 409
        ? 'Settings are managed externally. Discard changes and refresh.'
        : 'Request failed (HTTP ' + result.status + ').');
      const data = await result.json();
      render(save ? { ...snapshot, worker: data } : data);
      if (save) get('status').textContent = 'Settings saved.';
    } catch (error) {
      get('status').textContent = error.message;
      get('fields').disabled = !snapshot?.editable;
      buttons();
    }
  }

  get('settings').addEventListener('input', buttons);
  get('settings').addEventListener('submit', event => {
    event.preventDefault();
    if (!get('save').disabled) load(true);
  });
  get('discard').addEventListener('click', () => render(snapshot));
  get('refresh').addEventListener('click', () => load(false));
  load(false);
})();
