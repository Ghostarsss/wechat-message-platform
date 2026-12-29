'use strict';
(() => {
  const {h, api, run, notice, field, select, checkbox, form, panel, table, time, tag, button, refresh} = Admin;
  const CHUNK = 8 * 1024 * 1024;
  const states = {UPLOADING: ['等待上传', 'warn'], CHECKING: ['检查中', 'warn'], READY: ['等待确认', 'warn'],
    COMMITTING: ['入库中', 'warn'], COMMITTED: ['已导入', 'ok'], CANCELED: ['已取消', ''], REVOKING: ['清理中', 'warn'],
    REVOKED: ['已撤销', ''], FAILED: ['失败', 'bad']};
  const busy = ['CHECKING', 'COMMITTING', 'REVOKING'];

  async function upload(batch, file) {
    if (file.size !== batch.sizeBytes) throw new Error('请选择同一个文件继续上传');
    let offset = batch.receivedBytes;
    while (offset < file.size) {
      const response = await Auth.fetch('/api/admin/imports/' + batch.id + '/content?offset=' + offset, {
        method: 'PUT', headers: {'Content-Type': 'application/octet-stream'}, body: file.slice(offset, offset + CHUNK)});
      const result = await response.json().catch(() => null);
      if (!response.ok) throw new Error(result?.message || '上传中断，可以在批次中继续上传');
      offset = result.receivedBytes;
      notice('正在上传 ' + Math.floor(offset * 100 / file.size) + '%');
    }
  }

  function resume(batch) {
    const input = h('input', {type: 'file', accept: '.jsonl', hidden: true, onchange: () => {
      if (input.files[0]) run(() => upload(batch, input.files[0]), '上传完成，正在检查');
    }});
    return [input, button('选择文件继续上传', () => input.click(), 'primary')];
  }

  function preview(batch) {
    const p = batch.preview;
    if (!p) return null;
    const rows = [['将导入', p.accepted, '时间范围内、属于这个群的消息'],
      ['其中已存在', p.existing, '编号相同，只登记来源，不重复保存'], ['文件内重复', p.duplicateInFile, ''],
      ['没有可靠编号', p.withoutId, '无法判断是否与已有消息重复，会全部导入'],
      ['本机修改过', p.changedLocally, '会标注，不能当作原始依据'], ['没有发言人', p.unknownSender, ''],
      ['图片、语音、视频等', p.withoutMedia, '只有记录，没有原文件'], ['不在所选日期', p.outOfRange, '不导入'],
      ['超过保留天数', p.beyondRetention, p.retentionDays ? '这个群只保留 ' + p.retentionDays + ' 天，不导入' : ''],
      ['属于清理过的时间段', p.purged, '不导入'], ['其他会话', p.otherConversations, '混有其他会话时不能提交'],
      ['格式错误', p.invalid, '不导入']].filter((row, i) => i === 0 || row[1] > 0);
    return h('details', {open: batch.status === 'READY'}, h('summary', {}, '检查结果'),
      table(['项目', '条数', '说明'], rows.map(r => [r[0], String(r[1]), r[2]])),
      p.earliest ? h('div', {class: 'meta'}, '时间：' + time(p.earliest) + ' 至 ' + time(p.latest) + '。每月条数：'
        + Object.entries(p.months).map(([m, n]) => m + '（' + n + '）').join('、')) : null,
      p.problems.length ? h('div', {class: 'meta'}, '格式错误的行：'
        + p.problems.map(x => '第 ' + x.line + ' 行 ' + x.reason).join('；')) : null);
  }

  function item(batch) {
    const [label, kind] = states[batch.status] || [batch.status, ''];
    const post = (path, body, message) => e => run(() => api('/api/admin/imports/' + batch.id + '/' + path, 'POST', body), message, e.target);
    const actions = [];
    if (batch.status === 'UPLOADING') actions.push(...resume(batch));
    if (batch.status === 'READY') actions.push(
      button('确认导入', post('commit', {previewVersion: batch.previewVersion, manifestHash: batch.sha256}, '开始导入'), 'primary'),
      button('重新检查', post('preview', {}, '正在重新检查')));
    if (['UPLOADING', 'CHECKING', 'READY', 'FAILED'].includes(batch.status)) actions.push(button('取消', post('cancel', {}, '已取消')));
    if (['COMMITTING', 'COMMITTED'].includes(batch.status)) actions.push(button('撤销导入', e => {
      if (confirm('将删除只由这个批次提供的消息，不能恢复，需要重新上传才能找回。确定撤销？')) post('revoke', {}, '正在撤销')(e);
    }));
    return h('div', {class: 'item'},
      h('div', {class: 'item-head'}, h('div', {}, h('h3', {}, batch.groupName + ' · ' + batch.fileName),
        h('div', {class: 'meta'}, time(batch.rangeFrom).slice(0, 10) + ' 至 ' + time(batch.rangeUntil).slice(0, 10)
          + '（不含） · 提供者 ' + batch.provider + ' · ' + batch.createdBy + ' 创建于 ' + time(batch.createdAt))), tag(label, kind)),
      batch.createdCount || batch.linkedCount ? h('div', {class: 'meta'}, '新增 ' + batch.createdCount + ' 条，已有 '
        + batch.linkedCount + ' 条') : null,
      batch.errorMessage ? h('div', {class: 'meta'}, '原因：' + batch.errorMessage) : null,
      preview(batch), h('div', {class: 'actions'}, actions));
  }

  const recoveryStates = {RUNNING: ['加载中', 'warn'], DONE: ['已完成', 'ok'], FAILED: ['失败', 'bad']};

  function recoveryPanel(groups, recovery) {
    const hint = '从采集端自动补读本机微信已保存的聊天记录，只入库已注册群；个人聊天和未注册群不保存。'
      + '历史只覆盖本机已保存的记录，可能不完整（采集端 historical_complete 恒为 false）。'
      + '加载的消息只存档检索，不触发自动回复、提醒或订阅；附件只有名称、大小等元数据，没有原文件。';
    if (!recovery || recovery.error) {
      return panel('自动加载历史数据', hint,
        h('p', {class: 'empty'}, '状态读取失败：' + ((recovery && recovery.error) || '未知错误')));
    }
    const job = recovery.job;
    const scope = select([{value: '', label: '全部已注册群（从断点续拉）'}]
      .concat(groups.map(g => ({value: g.id, label: '只加载：' + g.displayName + '（从头扫描该群）'}))));
    const restart = checkbox('全部群时从头重新扫描（新注册的群补旧数据用，已入库的自动去重）', false);
    const load = button(recovery.running ? '正在加载…' : '加载历史数据', e => {
      const groupId = scope.value ? Number(scope.value) : null;
      run(() => api('/api/admin/history-recovery/start', 'POST',
        {groupId, restart: !groupId && restart.input.checked}),
        '已开始加载，进度会自动刷新', e.target);
    }, 'primary');
    load.disabled = recovery.running || !recovery.configured || !groups.length;
    const lines = [];
    if (!recovery.configured) lines.push(h('div', {class: 'meta'}, '采集端未配置（werc.base-url / account-id / token），暂时不能加载。'));
    if (!groups.length) lines.push(h('p', {class: 'empty'}, '请先登记群，再加载历史数据。'));
    lines.push(h('div', {class: 'meta'}, '断点游标：已处理到补读批 ' + recovery.cursor
      + '。再次点击只拉新增批次；指定群加载不推进这个游标。'));
    if (job) {
      const [label, kind] = recoveryStates[job.status] || [job.status, ''];
      const total = job.collectorPages;
      const progress = total ? '已处理批 ' + job.cursorAfter + ' / 采集端已保存 ' + total + ' 批' : '已处理批 ' + job.cursorAfter;
      lines.push(h('div', {class: 'item-head'},
        h('div', {}, h('h3', {}, (job.conversationId ? '指定群加载' : '全部已注册群加载')
          + (job.restart ? '（从头扫描）' : '')),
          h('div', {class: 'meta'}, job.createdBy + ' 于 ' + time(job.createdAt) + ' 触发 · ' + progress)),
        tag(label, kind)));
      lines.push(table(['项目', '条数', '说明'], [
        ['拉取', job.fetched, '本次从采集端读到的行（含私聊和未注册群）'],
        ['新增入库', job.inserted, '已注册群的新消息'],
        ['重复', job.duplicates, '已有消息，不重复保存；已清空的不会恢复'],
        ['失败', job.failed, '格式错误或入库失败的行'],
        ['跳过未注册群', job.skippedUnregistered, '先登记群，再指定该群加载或从头扫描'],
        ['跳过个人聊天', job.skippedPersonal, '默认不采集'],
        ['跳过其他', job.skippedOther, '指定群之外、已清理区间或超过保留天数']
      ].map(r => [r[0], String(r[1]), r[2]])));
      if (job.collectorRows !== null && job.collectorRows !== undefined) {
        lines.push(h('div', {class: 'meta'}, '采集端已保存补读 ' + job.collectorRows + ' 行'
          + (job.pendingSources ? '，仍有 ' + job.pendingSources + ' 个来源在补读，稍后再点一次加载增量' : '')
          + (job.observedThrough ? '，补读水位 ' + time(new Date(job.observedThrough * 1000).toISOString()) : '')
          + '。历史可能不完整。'));
      }
      if (job.errorMessage) lines.push(h('div', {class: 'meta'}, '原因：' + job.errorMessage));
    }
    return panel('自动加载历史数据', hint,
      h('div', {class: 'form'}, field('加载范围', scope), restart.node,
        h('div', {class: 'actions wide'}, load)),
      lines);
  }

  Admin.addTab({
    id: 'history', title: '历史导入',
    async render() {
      const [groups, batches, recovery] = await Promise.all([api('/api/admin/groups'),
        api('/api/admin/imports'),
        api('/api/admin/history-recovery/status').catch(e => ({error: e.message}))]);
      if (batches.some(b => busy.includes(b.status)) || (recovery && recovery.running)) {
        setTimeout(() => { if (location.hash === '#history' && !document.querySelector('#view form :focus')) refresh(); }, 3000);
      }
      const group = select(groups.map(g => ({value: g.id, label: g.displayName})));
      const file = h('input', {type: 'file', accept: '.jsonl', required: true});
      const from = h('input', {type: 'date', required: true});
      const until = h('input', {type: 'date', required: true});
      const provider = h('input', {required: true, maxLength: 128});
      const purged = checkbox('允许重新导入管理员清理过的时间段', false);
      const create = form('上传并检查', [field('群', group), field('WeRC 导出的 .jsonl 文件', file), field('开始日期', from),
        field('结束日期', until, '不包含这一天'), field('资料提供者', provider, '谁提供了这份记录'), purged.node], async () => {
        const chosen = file.files[0];
        const batch = await api('/api/admin/imports', 'POST', {groupId: Number(group.value), fileName: chosen.name,
          sizeBytes: chosen.size, from: from.value, until: until.value, provider: provider.value,
          includePurged: purged.input.checked});
        await upload(batch, chosen);
      }, '上传完成，正在检查');
      return [recoveryPanel(groups, recovery),
        panel('导入群聊历史', '导入的消息只用于查看、检索和总结，不会触发自动回复。先检查，确认后才入库。',
        groups.length ? create : h('p', {class: 'empty'}, '请先登记群。')),
        panel('导入批次', null, batches.length ? batches.map(item) : h('p', {class: 'empty'}, '还没有导入过。'))];
    }
  });

  const types = {3: '图片', 34: '语音', 43: '视频', 47: '表情', 48: '位置', 49: '文件或卡片', 62: '视频', 10000: '系统消息'};
  const sources = {HISTORY: '历史导入', CATCH_UP: '断线补收', REPAIR: '重新处理'};
  const sending = {submitted: '已交给桌面端，未获回显', sent: '微信已受理', confirmed: '已确认送达', failed: '发送失败', unknown: '结果未知'};
  let chosen = null;
  Admin.addTab({
    id: 'timeline', title: '会话时间线',
    async render() {
      const groups = await api('/api/admin/groups');
      if (!groups.length) return h('p', {class: 'empty'}, '请先登记群。');
      const groupId = groups.some(g => g.id === chosen) ? chosen : groups[0].id;
      const months = await api('/api/admin/conversations/' + groupId + '/months');
      const group = select(groups.map(g => ({value: g.id, label: g.displayName})), groupId,
        {onchange: () => { chosen = Number(group.value); refresh(); }});
      const day = h('input', {type: 'date', value: new Date(Date.now() - new Date().getTimezoneOffset() * 60000).toISOString().slice(0, 10)});
      const list = h('div', {});
      async function load(after) {
        try {
          if (!day.value) return;
          const page = await api('/api/admin/conversations/' + groupId + '/timeline?day=' + day.value
            + (after ? '&after=' + encodeURIComponent(after) : ''));
          const rows = page.items.map(m => h('div', {class: 'item'},
            h('div', {class: 'meta'}, time(m.at) + ' · ' + (m.kind === 'SENT' ? '平台发送' : m.senderName || m.senderId || '未知发言人')
              + (sources[m.eventKind] ? ' · ' + sources[m.eventKind] : '') + (m.kind === 'SENT' ? ' · ' + (sending[m.status] || m.status) : '')
              + (m.status === 'CHANGED_LOCALLY' ? ' · 导出前在本机修改过' : '')),
            h('div', {}, (types[m.messageType] ? '[' + types[m.messageType] + '] ' : '') + (m.text || ''))));
          if (page.next) rows.push(button('继续加载', e => { e.target.remove(); load(page.next); }));
          if (after) list.append(...rows);
          else list.replaceChildren(...(rows.length ? rows : [h('p', {class: 'empty'}, '这一天没有保存的消息。')]));
        } catch (error) { notice(error.message, true); }
      }
      day.onchange = () => load();
      load();
      return [panel('会话时间线', '实时消息、历史导入和平台发送合并显示。', h('div', {class: 'form'}, field('群', group), field('日期', day))),
        panel('有记录的月份', '没有列出的月份只表示平台没有记录。', table(['月份', '消息数', '其中历史导入', ''],
          months.map(m => [m.month, String(m.total), String(m.imported),
            button('查看', () => { day.value = m.month + '-01'; load(); })]), '还没有消息。')),
        panel('消息', null, list)];
    }
  });
})();
