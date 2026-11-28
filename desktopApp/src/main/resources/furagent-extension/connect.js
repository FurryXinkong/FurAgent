const params = new URLSearchParams(location.search);
const relayUrl = params.get('mcpRelayUrl') || '';
const clientRaw = params.get('client') || '{}';
let clientName = 'FurAgent';
try { clientName = JSON.parse(clientRaw).name || clientName; } catch (_) {}
const backgroundMode = params.get('background') === 'true';
const statusEl = document.getElementById('status');
const listEl = document.getElementById('tabs');
const connectBtn = document.getElementById('connect');
let candidates = [];

function setStatus(text, kind) {
  statusEl.textContent = text;
  statusEl.className = kind || '';
}

function render() {
  if (!candidates.length) {
    listEl.textContent = '没有可控制的标签页，将自动新建空白标签页。';
    return;
  }
  listEl.innerHTML = '';
  for (const tab of candidates) {
    const row = document.createElement('label');
    row.className = 'tab';
    const box = document.createElement('input');
    box.type = 'checkbox';
    box.checked = tab.active;
    box.dataset.tabId = String(tab.id);
    const body = document.createElement('div');
    body.className = 'body';
    const title = document.createElement('div');
    title.className = 'title';
    title.textContent = tab.title || '(无标题)';
    const url = document.createElement('div');
    url.className = 'url';
    url.textContent = tab.url || '';
    body.append(title, url);
    row.append(box, body);
    listEl.append(row);
  }
}

function selectedIds() {
  return [...listEl.querySelectorAll('input[data-tab-id]:checked')].map(el => Number(el.dataset.tabId));
}

async function send(message) {
  return new Promise((resolve, reject) => {
    chrome.runtime.sendMessage(message, response => {
      if (chrome.runtime.lastError) reject(new Error(chrome.runtime.lastError.message));
      else if (!response || !response.success) reject(new Error(response && response.error || 'Extension error'));
      else resolve(response);
    });
  });
}

async function doConnect(selection, auto) {
  connectBtn.disabled = true;
  setStatus(auto ? '正在自动连接 FurAgent…' : '正在连接 FurAgent…');
  try {
    const result = await send({
      type: 'connect',
      mcpRelayUrl: relayUrl,
      selection,
      options: { clientName, background: backgroundMode }
    });
    setStatus('已连接：' + result.tabIds.length + ' 个标签页已交给 FurAgent，此页面会自动关闭。', 'ok');
  } catch (error) {
    setStatus('连接失败：' + error.message + '。可在下方手动选择标签页重试。', 'error');
    connectBtn.disabled = false;
  }
}

connectBtn.addEventListener('click', () => {
  const ids = selectedIds();
  if (!ids.length) {
    setStatus('请至少选择一个标签页。', 'error');
    return;
  }
  void doConnect({ tabIds: ids }, false);
});

document.getElementById('newtab').addEventListener('click', async () => {
  const tab = await chrome.tabs.create({ url: 'about:blank' });
  await doConnect({ tabIds: [tab.id] }, false);
});

// Automatic handshake: Playwright opens this page for every MCP connection.
// Pick the active debuggable tab (or create a blank one), connect immediately,
// and let the relay close this page. Manual buttons stay as a fallback.
(async () => {
  if (!relayUrl) {
    setStatus('缺少 mcpRelayUrl 参数，请从 FurAgent 重新发起连接。', 'error');
    connectBtn.disabled = true;
    return;
  }
  try {
    await send({ type: 'connectionRequested', mcpRelayUrl: relayUrl });
    const tabs = await chrome.tabs.query({ currentWindow: true });
    candidates = tabs.filter(tab => tab.id !== undefined && tab.url &&
      !/^(chrome|edge|about|chrome-extension|moz-extension|devtools):/i.test(tab.url));
    render();
    // Prefer a REAL page the user already has open. A freshly-created about:blank
    // is a special browser page: it can be read and can run JS, but its CDP target
    // gets discarded on navigation — Playwright then reports
    // "Target page, context or browser has been closed" and location.href silently
    // snaps back to about:blank. Attaching an ordinary http(s) tab has a stable
    // target that navigates normally, and its login state is already there.
    const realTab = candidates.find(tab => tab.active) || candidates[0];
    if (realTab) {
      await doConnect({ tabIds: [realTab.id] }, true);
    } else {
      // No real page open: fall back to the connect tab turned blank.
      await doConnect({}, true);
    }
  } catch (error) {
    setStatus('初始化失败：' + error.message, 'error');
    connectBtn.disabled = true;
  }
})();
