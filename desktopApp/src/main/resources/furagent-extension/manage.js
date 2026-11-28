const root = document.getElementById('sessions');

function render(sessions) {
  if (!sessions.length) {
    root.className = 'empty';
    root.textContent = '当前没有 FurAgent 连接。';
    return;
  }
  root.className = '';
  root.innerHTML = '';
  for (const s of sessions) {
    const box = document.createElement('div');
    box.className = 'session';
    const btn = document.createElement('button');
    btn.textContent = '断开';
    btn.addEventListener('click', async () => {
      await chrome.runtime.sendMessage({ type: 'disconnect', sessionId: s.id });
      void refresh();
    });
    const title = document.createElement('div');
    title.textContent = (s.clientName || 'FurAgent') + ' · 会话 ' + s.id;
    title.style.fontWeight = '600';
    const tabs = document.createElement('div');
    tabs.textContent = '控制 ' + s.tabIds.length + ' 个标签页';
    tabs.style.color = '#7a849c';
    tabs.style.marginTop = '4px';
    box.append(btn, title, tabs);
    root.append(box);
  }
}

async function refresh() {
  try {
    const result = await chrome.runtime.sendMessage({ type: 'getStatus' });
    render(result && result.sessions || []);
  } catch (error) {
    root.className = 'empty';
    root.textContent = '读取状态失败：' + error.message;
  }
}

void refresh();
setInterval(() => void chrome.runtime.sendMessage({ type: 'keepalive' }), 15000);
