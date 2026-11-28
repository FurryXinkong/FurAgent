/*
 * FurAgent Browser Bridge - service worker.
 *
 * Compatible with Playwright's extension relay protocol: the relay opens
 * chrome-extension://<this-id>/connect.html?mcpRelayUrl=ws://127.0.0.1:PORT/extension/UUID
 * and waits for an `extension.initialized` event. From then on Playwright
 * talks CDP to us through four chrome.debugger / chrome.tabs commands.
 *
 * The extension id is pinned in manifest.json, so Playwright finds this page.
 */
// CDP methods that change BROWSER state rather than the owned tab must be blocked:
// a client attached to one tab must not grant global permissions, change download
// behavior, or open/close unrelated tabs.
// Mirrors Playwright's official extension cdpPolicy. Per-site cookie methods stay
// available because browser(op=cookie) manages them in extension mode.
const BLOCKED_CDP_METHODS = new Set([
  // NOTE: Storage/Network cookie methods are intentionally NOT blocked: FurAgent's
  // browser(op=cookie) uses them for normal per-site cookie management in extension mode.
  // Only block operations that escape the owned tab entirely.
  'Browser.grantPermissions', 'Browser.resetPermissions', 'Browser.setPermission',
  'Browser.setDownloadBehavior',
  'Target.createTarget', 'Target.closeTarget',
  'Target.attachToTarget', 'Target.activateTarget',
]);

const sessions = new Map();
const pendingByTab = new Map();
let nextSessionId = 1;
let keepaliveTimer = null;

function touch() {
  if (!keepaliveTimer) {
    keepaliveTimer = setInterval(() => {
      chrome.runtime.getPlatformInfo().catch(() => {});
    }, 20000);
  }
}

function maybeStop() {
  if (sessions.size === 0 && pendingByTab.size === 0 && keepaliveTimer) {
    clearInterval(keepaliveTimer);
    keepaliveTimer = null;
  }
}

class Channel {
  static async open(url) {
    const ws = new WebSocket(url);
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('Connection timeout')), 5000);
      ws.onopen = () => { clearTimeout(timer); resolve(); };
      ws.onerror = () => { clearTimeout(timer); reject(new Error('WebSocket error')); };
    }).catch(error => {
      ws.close();
      throw new Error('Failed to connect to FurAgent relay: ' + error.message);
    });
    return new Channel(ws);
  }

  constructor(ws) {
    this.ws = ws;
    this.closed = false;
    this.onCommand = null;
    this.onClose = null;
    ws.onmessage = event => void this._onMessage(event.data);
    ws.onclose = () => this._didClose();
  }

  sendEvent(method, params) {
    this._send({ method, params });
  }

  close(reason) {
    try { this.ws.close(1000, reason || ''); } catch (_) {}
    this._didClose();
  }

  _send(message) {
    if (!this.closed && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(message));
    }
  }

  async _onMessage(data) {
    let message;
    try {
      message = JSON.parse(data);
    } catch (error) {
      this.close('Invalid relay message');
      return;
    }
    try {
      const result = this.onCommand
        ? await this.onCommand(message.method, message.params || [])
        : {};
      this._send({ id: message.id, result: result === undefined ? {} : result });
    } catch (error) {
      this._send({ id: message.id, error: String(error && error.message || error) });
    }
  }

  _didClose() {
    if (this.closed) return;
    this.closed = true;
    if (this.onClose) this.onClose();
  }
}

function cleanup(session) {
  if (!session.alive) return;
  session.alive = false;
  sessions.delete(session.id);
  for (const tabId of session.attached) {
    void chrome.debugger.detach({ tabId }).catch(() => {});
    void showBadge(tabId, false);
  }
  maybeStop();
}

async function showBadge(tabId, attached) {
  await Promise.all([
    chrome.action.setBadgeText({ tabId, text: attached ? '✓' : '' }),
    chrome.action.setBadgeBackgroundColor({ tabId, color: '#4CAF50' }),
    chrome.action.setTitle({ tabId, title: attached ? 'Connected to FurAgent' : '' })
  ]).catch(() => {});
}

// A restarted service worker has no owner for debuggers attached by the previous one.
async function detachStale() {
  const targets = await chrome.debugger.getTargets().catch(() => []);
  await Promise.all(targets.filter(t => t.tabId !== undefined && t.attached).map(async t => {
    await chrome.debugger.detach({ tabId: t.tabId }).catch(() => {});
    await showBadge(t.tabId, false);
  }));
}
void detachStale();

function findSession(tabId) {
  for (const session of sessions.values()) {
    if (session.tabs.has(tabId)) return session;
  }
  return null;
}

// Playwright MCP learns about a tab only when we re-announce it as onCreated.
// Chrome resets debugger targets on navigation, so a tab that was announced
// before a navigate() becomes stale — the client then reports
// "Target page, context or browser has been closed". Announce again after
// navigation / target_closed so the client re-attaches to the live target.
const REANNOUNCE_DELAY_MS = 150;
const REANNOUNCE_COOLDOWN_MS = 3000;
function announceTab(session, tabId) {
  if (!session || !session.alive || !session.tabs.has(tabId) || session.channel.closed) return;
  void chrome.tabs.get(tabId).then(tab => {
    if (tab && session.tabs.has(tabId) && session.alive)
      session.channel.sendEvent('chrome.tabs.onCreated', [tab]);
  }).catch(() => {});
}
function reannounceLater(session, tabId) {
  if (!session || !session.alive) return;
  const now = Date.now();
  if (now - (session.lastReannounce || 0) < REANNOUNCE_COOLDOWN_MS) return;
  session.lastReannounce = now;
  setTimeout(() => announceTab(session, tabId), REANNOUNCE_DELAY_MS);
}

async function handleCommand(session, method, params) {
  switch (method) {
    case 'chrome.debugger.attach': {
      const [target, requiredVersion] = params;
      const tabId = Number(target && target.tabId);
      if (!session.tabs.has(tabId)) throw new Error('Tab ' + tabId + ' is not owned by this session');
      await chrome.debugger.attach({ tabId }, requiredVersion || '1.3');
      session.attached.add(tabId);
      await showBadge(tabId, true);
      return {};
    }
    case 'chrome.debugger.detach': {
      const [target] = params;
      const tabId = Number(target && target.tabId);
      if (!session.tabs.has(tabId)) throw new Error('Tab ' + tabId + ' is not owned by this session');
      await chrome.debugger.detach({ tabId });
      session.attached.delete(tabId);
      await showBadge(tabId, false);
      return {};
    }
    case 'chrome.debugger.sendCommand': {
      const [target, cdpMethod, cdpParams] = params;
      if (BLOCKED_CDP_METHODS.has(cdpMethod))
        throw new Error(cdpMethod + ' is not allowed: it changes browser state, not the owned tab');
      const tabId = Number(target && target.tabId);
      if (!session.tabs.has(tabId)) throw new Error('Tab ' + tabId + ' is not owned by this session');
      // A service-worker restart may detach the debugger while the MCP session
      // still thinks it is attached. Re-attach on demand so navigation does not
      // fail with "Target page, context or browser has been closed".
      if (!session.attached.has(tabId)) {
        try {
          await chrome.debugger.attach({ tabId }, '1.3');
          session.attached.add(tabId);
          await showBadge(tabId, true);
        } catch (e) {
          // Tab is genuinely gone: drop it from the session and report clearly.
          session.tabs.delete(tabId);
          throw new Error('Tab ' + tabId + ' is closed or no longer debuggable: ' +
            (e && e.message || e));
        }
      }
      const debuggee = { tabId };
      if (target.sessionId) debuggee.sessionId = target.sessionId;
      try {
        return await chrome.debugger.sendCommand(debuggee, cdpMethod, cdpParams || {});
      } catch (e) {
        // CDP target disappeared mid-command (tab closed/navigated cross-origin).
        const msg = String(e && e.message || e);
        if (msg.includes('Cannot find session') || msg.includes('No target with given id') ||
            msg.includes('Target closed') || msg.includes('target closed')) {
          session.attached.delete(tabId);
          void showBadge(tabId, false);
          reannounceLater(session, tabId);
        }
        throw e;
      }
    }
    case 'chrome.tabs.create': {
      const options = params[0] || {};
      const tab = await chrome.tabs.create({
        url: options.url || 'about:blank',
        active: options.active !== false
      });
      session.tabs.add(tab.id);
      // The client must learn about this tab before it can attach/navigate it.
      session.channel.sendEvent('chrome.tabs.onCreated', [tab]);
      return tab;
    }
    case 'chrome.tabs.remove': {
      const raw = params[0];
      const ids = (Array.isArray(raw) ? raw : [raw]).map(Number);
      for (const id of ids) {
        if (!session.tabs.has(id)) throw new Error('Tab ' + id + ' is not owned by this session');
      }
      await chrome.tabs.remove(ids);
      return {};
    }
    default:
      throw new Error('Unknown method: ' + method);
  }
}

function isLoopbackRelay(url) {
  try {
    const parsed = new URL(url);
    const host = parsed.hostname;
    const loopback = host === '127.0.0.1' || host === 'localhost' ||
      host === '::1' || host === '[::1]';
    return loopback && (parsed.protocol === 'ws:' || parsed.protocol === 'wss:');
  } catch (_) {
    return false;
  }
}

async function connect(connectTabId, selection, options, relayUrlFallback) {
  const relayUrl = pendingByTab.get(connectTabId) || relayUrlFallback;
  if (!relayUrl) throw new Error('Connection request expired. Reopen the FurAgent connect page.');
  // The relay always runs on the local machine. Refusing non-loopback URLs keeps a
  // crafted chrome-extension:// link from attaching this debugger to a remote server.
  if (!isLoopbackRelay(relayUrl)) throw new Error('Relay must be a loopback WebSocket URL.');

  const channel = await Channel.open(relayUrl);
  // Keep the pending URL until the channel is actually open, so a failed attempt
  // can be retried from the same page without reopening it.
  pendingByTab.delete(connectTabId);
  const session = {
    id: nextSessionId++,
    channel,
    tabs: new Set(),
    attached: new Set(),
    alive: true,
    clientName: (options && options.clientName) || 'FurAgent'
  };
  sessions.set(session.id, session);
  channel.onCommand = (method, params) => handleCommand(session, method, params);
  channel.onClose = () => cleanup(session);

  let tabIds = [];
  try {
    if (selection && Array.isArray(selection.tabIds)) tabIds = selection.tabIds.map(Number);
    if (!tabIds.length) {
      // Official Playwright behavior: turn the connect page itself into the blank
      // controlled tab. The relay keeps this tab (it is now the owned target) and
      // will not close it, so navigation never hits a closed target.
      const tab = await chrome.tabs.update(connectTabId, { url: 'about:blank' }).catch(() => null);
      if (tab) tabIds = [tab.id];
    }
    if (!tabIds.length) {
      const [active] = await chrome.tabs.query({ active: true, currentWindow: true });
      if (active) tabIds = [active.id];
    }
    if (!tabIds.length) {
      const tab = await chrome.tabs.create({ url: 'about:blank' });
      tabIds = [tab.id];
    }
    for (const tabId of tabIds) {
      session.tabs.add(tabId);
      const tab = await chrome.tabs.get(tabId).catch(() => null);
      if (tab) channel.sendEvent('chrome.tabs.onCreated', [tab]);
    }
    channel.sendEvent('extension.initialized', []);
    touch();
    return { sessionId: session.id, tabIds };
  } catch (error) {
    cleanup(session);
    throw error;
  }
}

function status() {
  return [...sessions.values()].map(s => ({
    id: s.id,
    clientName: s.clientName,
    tabIds: [...s.tabs]
  }));
}

chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
  void (async () => {
    try {
      let result = {};
      switch (message.type) {
        case 'connectionRequested':
          if (!sender.tab || sender.tab.id === undefined) throw new Error('Missing connect tab');
          if (!isLoopbackRelay(message.mcpRelayUrl)) throw new Error('Relay must be a loopback WebSocket URL.');
          pendingByTab.set(sender.tab.id, message.mcpRelayUrl);
          touch();
          break;
        case 'connect':
          if (!sender.tab || sender.tab.id === undefined) throw new Error('Missing connect tab');
          result = await connect(sender.tab.id, message.selection, message.options, message.mcpRelayUrl);
          break;
        case 'getStatus':
          result = { sessions: status() };
          break;
        case 'disconnect': {
          const session = sessions.get(Number(message.sessionId));
          if (session) session.channel.close('User disconnected');
          break;
        }
        case 'keepalive':
          touch();
          break;
        default:
          throw new Error('Unknown message: ' + message.type);
      }
      sendResponse({ success: true, ...result });
    } catch (error) {
      sendResponse({ success: false, error: String(error && error.message || error) });
    }
  })();
  return true;
});

chrome.debugger.onEvent.addListener((source, method, params) => {
  if (!source || source.tabId === undefined) return;
  const session = findSession(Number(source.tabId));
  if (session && session.attached.has(Number(source.tabId))) {
    session.channel.sendEvent('chrome.debugger.onEvent', [source, method, params]);
  }
});

chrome.debugger.onDetach.addListener((source, reason) => {
  if (!source || source.tabId === undefined) return;
  const tabId = Number(source.tabId);
  const session = findSession(tabId);
  if (!session) return;
  session.attached.delete(tabId);
  void showBadge(tabId, false);
  session.channel.sendEvent('chrome.debugger.onDetach', [source, reason]);
  // Chrome reports target_closed for a tab that stays open (e.g. subframe
  // navigating to an unknown scheme). Re-announce so the client re-attaches.
  if (reason === 'target_closed') reannounceLater(session, tabId);
});

chrome.tabs.onUpdated.addListener((tabId, changeInfo, tab) => {
  // Navigation resets the debugger target; re-announce so the client stays in sync.
  if (changeInfo.url !== undefined) {
    const session = findSession(tabId);
    if (session) announceTab(session, tabId);
  }
});

chrome.tabs.onRemoved.addListener((tabId, removeInfo) => {
  for (const session of sessions.values()) {
    if (session.tabs.has(tabId)) {
      session.tabs.delete(tabId);
      session.channel.sendEvent('chrome.tabs.onRemoved', [tabId, removeInfo]);
    }
  }
});

chrome.action.onClicked.addListener(() => {
  void (async () => {
    const url = chrome.runtime.getURL('manage.html');
    const [tab] = await chrome.tabs.query({ url });
    if (tab) {
      await chrome.tabs.update(tab.id, { active: true });
      await chrome.windows.update(tab.windowId, { focused: true });
    } else {
      await chrome.tabs.create({ url });
    }
  })();
});
