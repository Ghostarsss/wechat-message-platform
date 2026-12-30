'use strict';
Workspace.mount('overview');
(() => {
  const $ = id => document.getElementById(id);
  const icon = Workspace.icon;
  function el(tag, cls, ...children) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    n.append(...children);
    return n;
  }
  function button(label, action, cls = 'btn small') {
    const b = el('button', cls, label);
    b.type = 'button';
    b.onclick = action;
    return b;
  }
  const refresh = button('刷新', () => { loadOptions(); load(); }, 'btn');
  refresh.id = 'refreshBtn';
  refresh.prepend(icon('refresh'));
  $('pageActions').append(refresh);
  $('keyword').parentNode.prepend(icon('search'));
  $('moreFilters').prepend(icon('filter'));
  $('emptyState').prepend(icon('message'));
  $('closeDetail').append(icon('close'));

  const types = {1:'文字',3:'图片',34:'语音',37:'好友请求',42:'名片',43:'视频',47:'表情',48:'位置',49:'应用 / 文件',50:'通话',62:'短视频',10000:'系统',10002:'系统通知'};
  for (const [value, label] of Object.entries(types)) $('type').add(new Option(label, value));
  const states = {STORED:'已入库',SUCCESS:'成功',COMPLETED:'已完成',DONE:'已完成',PROCESSED:'已处理',FAILED:'失败',ERROR:'错误',PENDING:'待处理',CHANGED_LOCALLY:'本机修改'};
  const source = {LIVE:'实时',CATCH_UP:'断线补收',HISTORY:'历史导入',REPAIR:'重新处理'};
  const reply = {QUEUED:'已加入回复队列',NOT_LIVE:'不是实时消息，只存档',NOT_TEXT:'此类型不自动回复',DISABLED:'AI 回复未开启',WAITING_AUTHOR:'等待桌面端确认发言人',SELF:'机器人自己的消息',NOT_MENTIONED:'没有 @ 机器人',EXPIRED:'确认发言人太晚，未回复'};
  const fmtTime = value => value ? String(value).replace('T',' ').slice(0,19) : '—';
  const size = 20;
  let page = 1, requestId = 0, loading = false, optionsToken = 0;
  let groups = new Map(), members = new Map(), conversations = [];
  const groupName = id => groups.get(id) || id || '未知会话';
  const memberName = id => members.get(id) || id || '未知发送人';
  const filters = {keyword:'关键词',conversation:'会话',type:'类型',project:'项目',sender:'发送人',from:'开始时间',to:'结束时间'};
  const params = {conversation:'conversationId',type:'messageType',project:'projectId',sender:'senderId'};
  const applied = new Map();
  let selection = null, detailToken = 0, previewUrl, previewToken = 0;

  async function request(path, options) {
    const res = await Auth.fetch(path, options);
    if (res.status === 401 || res.status === 403) throw new Error('当前账号没有访问权限');
    if (!res.ok) throw new Error((await res.json().catch(() => null))?.message || '请求失败（HTTP '+res.status+'）');
    return res;
  }
  const api = (path, options) => request(path, options).then(r => r.json());
  function options(id, entries) {
    const select = $(id), current = select.value;
    if (current && !entries.some(o => o.value === current)) entries.push(new Option(select.selectedOptions[0].text, current));
    select.replaceChildren(select.options[0], ...entries);
    select.value = current;
  }
  async function loadOptions() {
    const token = ++optionsToken;
    const [g,m,p,c] = await Promise.allSettled(['/api/admin/groups','/api/admin/members','/api/admin/projects','/api/conversations'].map(path => api(path)));
    if (token !== optionsToken) return;
    if (g.value) groups = new Map(g.value.map(item => [item.conversationId,item.displayName]));
    if (m.value) members = new Map(m.value.members.filter(item => item.displayName).map(item => [item.wechatId,item.displayName]));
    if (p.value) options('project', p.value.map(item => new Option(item.name,item.id)));
    if (c.value) conversations = c.value;
    options('conversation', conversations.map(item => new Option(groupName(item.conversationId)+' · '+item.messageCount+' 条', item.conversationId)));
  }
  async function status(token) {
    try {
      const s = await api('/api/collector/status');
      if (token !== requestId) return;
      const ok = ['RUNNING','CONNECTED','ACTIVE','STARTED'].includes(s.state);
      $('pulse').className = 'health-symbol '+(ok?'working':s.lastError?'broken':'');
      $('collectorState').textContent = ok ? '采集器运行中' : ({CONNECTING:'正在连接',DISABLED:'直连已关闭',NOT_CONFIGURED:'采集器未配置',STOPPED:'采集器已停止',RECONNECTING:'正在重连'}[s.state] || s.state || '状态未知');
      $('collectorState').title = s.state || '';
      $('collectorHint').textContent = s.lastError ? '最近错误：'+s.lastError : ok ? '实时接收群聊消息' : '请在采集设置中查看连接';
      $('modeValue').textContent = s.mode || '—';
      $('positionValue').textContent = s.persistedPosition ?? '—';
      $('receivedValue').textContent = s.receivedCount ?? '—';
    } catch (err) {
      if (token !== requestId) return;
      $('pulse').className = 'health-symbol broken';
      $('collectorState').textContent = '采集状态暂不可用';
      $('collectorHint').textContent = err.message;
      for (const id of ['modeValue','positionValue','receivedValue']) $(id).textContent = '—';
    }
  }
  function displayFilters() {
    const host = $('activeFilters');
    host.hidden = !applied.size;
    host.replaceChildren();
    for (const [id, entry] of applied) {
      const chip = button(filters[id]+'：'+entry.text+' ×', () => {
        $(id).value = '';
        applied.delete(id);
        page = 1;
        displayFilters();
        load();
      }, '');
      chip.setAttribute('aria-label','取消'+filters[id]+'筛选：'+entry.text);
      host.append(chip);
    }
  }
  $('moreFilters').onclick = () => {
    $('advanced').hidden = !$('advanced').hidden;
    $('moreFilters').setAttribute('aria-expanded', String(!$('advanced').hidden));
  };
  $('filters').onsubmit = e => {
    e.preventDefault();
    if ($('from').value && $('to').value && $('from').value > $('to').value) {
      if ($('advanced').hidden) $('moreFilters').click();
      $('to').setCustomValidity('结束时间不能早于开始时间');
      $('to').reportValidity();
      $('to').setCustomValidity('');
      return;
    }
    applied.clear();
    for (const id of Object.keys(filters)) {
      const input = $(id), value = input.value.trim();
      if (!value) continue;
      const time = input.type === 'datetime-local';
      applied.set(id, {text:input.selectedOptions?.[0]?.text || (time ? value.replace('T',' ') : value), value:time ? value.replace('T',' ')+':00' : value});
    }
    page = 1;
    displayFilters();
    load();
  };
  $('filters').onreset = () => { applied.clear(); page = 1; displayFilters(); load(); };
  $('prev').onclick = () => { if (page > 1) { page--; load(); } };
  $('next').onclick = () => { page++; load(); };

  function renderRow(node, m) {
    const sender = memberName(m.senderId), group = groupName(m.conversationId);
    const time = fmtTime(m.occurredAt || m.messageTime), type = types[m.messageType] || '其他';
    const key = JSON.stringify([sender,group,time,m.messageType,m.contentText,m.position,m.processingStatus]);
    if (node.dataset.key === key) return;
    node.dataset.key = key;
    const avatar = el('span','feed-avatar',Array.from(m.senderId ? sender : group)[0].toUpperCase());
    avatar.setAttribute('aria-hidden','true');
    avatar.dataset.color = String([...sender].reduce((sum,ch) => sum + ch.codePointAt(0),0)%5);
    const person = el('span','feed-user',avatar,el('span','feed-name',el('strong','',sender),el('small','',group)));
    person.title = sender+' · '+group;
    const badge = el('span','feed-type',type);
    badge.dataset.kind = m.messageType;
    badge.title = type+' · '+m.messageType;
    const snippet = el('span','feed-snippet',badge,m.contentText || (m.messageType===34?'等待语音转写':'查看'+type+'详情'));
    const code = m.processingStatus || 'PENDING';
    const color = ['FAILED','ERROR'].includes(code) ? 'bad' : ['STORED','SUCCESS','COMPLETED','DONE','PROCESSED'].includes(code) ? 'ok' : 'warn';
    const state = el('span','feed-state '+color,states[code] || code);
    state.title = code;
    node.replaceChildren(person,snippet,state,el('span','feed-position',String(m.position ?? '—')),el('time','',time.slice(11),el('small','',time.slice(0,10))));
  }
  function renderRows(records) {
    const host = $('rows');
    const old = new Map([...host.children].map(n => [n.dataset.id,n]));
    records.forEach((m,i) => {
      const key = String(m.id);
      const row = old.get(key) || button('',() => showDetail(m.id),'feed-grid');
      row.dataset.id = key;
      renderRow(row,m);
      if (host.children[i] !== row) host.insertBefore(row,host.children[i] || null);
      old.delete(key);
      if (selection === m.id && m.messageType === 34 && m.contentText) $('transcriptText').textContent = m.contentText;
    });
    old.forEach(node => node.remove());
  }
  async function load(silent = false) {
    if (silent && loading) return;
    const token = ++requestId;
    loading = true;
    if (!silent) {
      $('next').disabled = $('prev').disabled = true;
      $('syncState').textContent = '同步中…';
    }
    status(token);
    const query = new URLSearchParams({page,size});
    applied.forEach(({value},id) => query.set(params[id] || id,value));
    try {
      const data = await api('/api/messages?'+query);
      if (token !== requestId) return;
      const total = data.total || 0, pages = Math.max(1,Math.ceil(total/size));
      if (page > pages) { page = pages; return load(); }
      renderRows(data.records || []);
      $('emptyState').hidden = !!data.records?.length;
      $('emptyTitle').textContent = applied.size ? '未找到匹配的消息' : '暂无消息记录';
      $('emptyHint').textContent = applied.size ? '请调整筛选条件，或点击重置查看全部消息。' : '请确认群聊已开启采集，或前往历史导入加载已有消息。';
      $('resultCount').textContent = total.toLocaleString('zh-CN')+' 条';
      $('pageInfo').textContent = '第 '+page+' / '+pages+' 页';
      $('prev').disabled = page <= 1;
      $('next').disabled = page >= pages;
      $('syncState').dataset.live = 'yes';
      $('syncState').textContent = '每 4 秒自动更新';
    } catch (err) {
      if (token !== requestId) return;
      $('syncState').dataset.live = 'no';
      $('syncState').textContent = '同步失败，正在重试';
      if (!silent || !$('rows').children.length || err.message.includes('权限')) {
        renderRows([]);
        $('emptyState').hidden = false;
        $('emptyTitle').textContent = '消息加载失败';
        $('emptyHint').textContent = err.message;
        $('resultCount').textContent = '—';
        $('pageInfo').textContent = '';
      }
    } finally { if (token === requestId) loading = false; }
  }

  function notify(text) {
    $('detailNotice').textContent = text;
    $('detailNotice').hidden = !text;
  }
  function action(label, fn, cls) {
    const b = button(label, async () => {
      const token = detailToken;
      b.disabled = true;
      try {
        const text = await fn();
        if (text && token === detailToken) notify(text);
      } catch (err) { if (token === detailToken) notify(label+'失败：'+err.message); }
      finally { b.disabled = false; }
    },cls);
    return b;
  }
  async function loadProjects(id, token) {
    const host = $('messageProjects'), path = '/api/admin/messages/'+id+'/projects';
    host.textContent = '读取中…';
    try {
      const data = await api(path);
      if (token !== detailToken) return;
      const chosen = new Set(data.assigned.map(p => p.id));
      const all = new Map([...data.available,...data.assigned].map(p => [p.id,p.name]));
      host.replaceChildren();
      if (!all.size) { host.append('此群还没有关联项目。',Object.assign(el('a','','管理群与项目'),{href:'admin.html#groups'})); return; }
      const boxes = [];
      all.forEach((name,id) => {
        const box = Object.assign(el('input'),{type:'checkbox',value:id,checked:chosen.has(id)});
        boxes.push(box);
        host.append(el('label','',box,name));
      });
      host.append(action('保存归类',async () => {
        const projectIds = boxes.filter(b => b.checked).map(b => Number(b.value));
        await request(path,{method:'PUT',headers:{'Content-Type':'application/json'},body:JSON.stringify({projectIds})});
        load();
        return '项目归类已保存';
      },'btn small primary'));
    } catch (err) { if (token === detailToken) host.textContent = '项目信息加载失败：'+err.message; }
  }
  function clearPreview() {
    previewToken++;
    if (previewUrl) URL.revokeObjectURL(previewUrl);
    previewUrl = null;
    $('preview').replaceChildren();
    $('preview').hidden = true;
  }
  async function preview(a, path) {
    clearPreview();
    const token = previewToken;
    const blob = await (await request(path+'?inline=true')).blob();
    if (token !== previewToken) return;
    const type = blob.type.toLowerCase().split(';')[0];
    const tag = type.startsWith('image/') ? 'img' : type.startsWith('video/') ? 'video' : type.startsWith('audio/') ? 'audio' : type === 'application/pdf' ? 'iframe' : ({IMAGE:'img',VIDEO:'video',VOICE:'audio'})[a.mediaKind];
    if (!tag) return '暂不支持该类型的预览，请下载查看。';
    const media = el(tag);
    media.title = a.originalName || '附件预览';
    media.controls = true;
    media.preload = 'metadata';
    previewUrl = URL.createObjectURL(blob);
    media.src = previewUrl;
    $('preview').append(el('div','',el('strong','','附件预览'),button('关闭',clearPreview)),media);
    $('preview').hidden = false;
    $('preview').scrollIntoView({block:'nearest'});
  }
  function attachment(a) {
    const path = '/api/attachments/'+a.id, actions = el('div','actions');
    const n = a.sizeBytes;
    const bytes = n == null ? '大小未知' : n < 1024 ? n+' B' : n < 1048576 ? (n/1024).toFixed(1)+' KB' : (n/1048576).toFixed(2)+' MB';
    const summary = [a.mediaKind,a.status,bytes,'重试 '+(a.retryCount??0)+' 次',a.lastError].filter(Boolean).join(' · ');
    if (a.status === 'SUCCESS') {
      actions.append(action('预览',() => preview(a,path+'/download')),action('下载',async () => {
        const blob = await (await request(path+'/download')).blob();
        const url = URL.createObjectURL(blob);
        const link = Object.assign(el('a'),{href:url,download:a.originalName || 'attachment-'+a.id});
        document.body.append(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(url),60000);
      }));
    }
    if (a.status !== 'SUCCESS' || (a.mediaKind === 'VOICE' && a.transcriptStatus !== 'DONE')) {
      actions.append(action(a.status === 'SUCCESS' ? '重新转写' : '重试下载',async () => {
        await request(path+'/retry',{method:'POST'});
        return '已提交重试，请稍后刷新详情。';
      }));
    }
    return el('div','feed-file',el('strong','',a.originalName || a.mediaKind || '附件'),el('small','',summary),actions);
  }
  function voiceState(a) {
    if (!a) return '没有语音附件记录。';
    if (a.status !== 'SUCCESS') return (a.status === 'UNSUPPORTED' ? '语音文件无法取得，不能转写。' : '正在等待桌面端下载语音。')+(a.lastError || '');
    return ({PENDING:'等待转写，稍后刷新查看。',FAILED:'转写失败，可点击重新转写。',UNAVAILABLE:'请在桌面端安装离线识别模型后重新转写。'}[a.transcriptStatus] || '还没有转写。')+(a.transcriptError || '');
  }
  const detail = $('detail');
  async function showDetail(id) {
    const token = ++detailToken;
    selection = id;
    clearPreview();
    $('detailBody').hidden = true;
    $('original').open = false;
    notify('正在读取消息…');
    if (!detail.open) detail.showModal();
    detail.scrollTop = 0;
    try {
      const path = '/api/messages/'+id;
      const [m,atts] = await Promise.all([api(path),api(path+'/attachments')]);
      if (token !== detailToken) return;
      notify('');
      $('detailBody').hidden = false;
      const voice = m.messageType === 34;
      $('textHeading').textContent = voice ? '语音转写' : '消息内容';
      $('transcriptText').textContent = m.contentText || (voice ? voiceState(atts.find(a => a.mediaKind === 'VOICE')) : '这条消息没有文字内容。');
      const timeNote = {ASSUMED:'（原始时间没有时区，按服务器时区推定）',INGEST:'（没有发言时间，显示的是收到时间）'}[m.timeQuality] || '';
      const fields = [
        ['发送人',members.get(m.senderId) ? memberName(m.senderId)+' · '+m.senderId : memberName(m.senderId)],
        ['群聊 / 会话',groups.get(m.conversationId) ? groupName(m.conversationId)+' · '+m.conversationId : groupName(m.conversationId)],
        ['消息时间',fmtTime(m.occurredAt || m.messageTime)+timeNote],['消息类型',(types[m.messageType] || '其他')+' · '+m.messageType],
        ['来源',source[m.eventKind] || '升级前采集'],['消息位置',m.position],['处理状态',m.processingStatus],['自动回复',reply[m.replyReason] || m.replyReason || '未判定']
      ];
      $('messageMeta').replaceChildren(...fields.map(([label,v]) => el('div','',el('small','',label),String(v ?? '—'))));
      $('attachments').replaceChildren(...(atts.length ? atts.map(attachment) : ['暂无附件']));
      let raw = m.rawJson ?? m;
      if (typeof raw === 'string') { try { raw = JSON.parse(raw); } catch { /* 保留原始文本 */ } }
      $('raw').textContent = typeof raw === 'string' ? raw : JSON.stringify(raw,null,2);
      loadProjects(id,token);
    } catch (err) { if (token === detailToken) notify('详情读取失败：'+err.message); }
  }
  $('detailReload').onclick = () => showDetail(selection);
  $('closeDetail').onclick = () => detail.close();
  detail.onclick = e => { if (e.target === detail && e.clientX < detail.getBoundingClientRect().left) detail.close(); };
  detail.onclose = () => { detailToken++; selection = null; clearPreview(); };
  Auth.ready().then(async () => {
    await loadOptions();
    load();
    setInterval(() => { if (!document.hidden) load(true); },4000);
    setInterval(() => { if (!document.hidden) loadOptions(); },20000);
    document.addEventListener('visibilitychange',() => { if (!document.hidden) load(true); });
  }).catch(err => { $('emptyTitle').textContent = '登录状态读取失败'; $('emptyHint').textContent = err.message; });
})();
