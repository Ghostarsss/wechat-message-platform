'use strict';

function messageComposer(groups, data) {
  const {h, field, button, panel, api, notice} = Admin;
  const active = groups.filter(g => g.collectionEnabled && g.conversationId.endsWith('@chatroom'));
  const label = g => `${g.displayName} · ${g.conversationId} · ${g.accountId}`;
  const search = h('input', {type: 'search', placeholder: '群名、群 ID 或微信账号'});
  const group = h('select', {required: true});
  const project = h('select');
  const body = h('textarea', {required: true, rows: 7, maxLength: 10000, placeholder: '输入要发到群里的文字'});
  const count = h('small');
  const hint = h('p', {class: 'hint wide'});
  const selected = () => active.find(g => String(g.id) === group.value);
  const send = button('预览发送', preview, 'primary');
  const draft = button('提交审核', () => submit(false));
  const editor = h('div', {class: 'form'}, field('搜索群聊', search), field('关联项目（可选）', project),
    field('目标群聊', group, null, true), field('消息内容', body, count, true), hint,
    h('div', {class: 'actions wide'}, send, draft));
  const review = h('div', {hidden: true});
  const encoder = new TextEncoder();
  let busy = false;
  function update() {
    const target = selected();
    const text = body.value.trim();
    const bytes = encoder.encode(text).length;
    count.textContent = `${bytes} / 10000 字节` + (bytes > 10000 ? '，请缩短内容' : '');
    const mismatch = data.delivery === 'direct' && target && target.accountId !== data.directAccountId;
    draft.disabled = busy || !target || !text || bytes > 10000;
    send.disabled = draft.disabled || data.delivery === 'off' || mismatch;
    hint.textContent = mismatch ? '所选群不属于当前直连账号，请切换群聊。'
      : data.delivery === 'off' ? '直连发送未开启。请检查 WeRC 配置和 WERC_SEND_ENABLED，当前只能提交审核。'
      : data.delivery === 'collector' ? '确认后排队，需 Windows 采集端和后台均允许发送。采集端离线时会等待。'
      : '确认后由本机 WeRC 发送。提交审核则需稍后在“审核发送”中批准。';
  }
  function changeGroup() {
    project.replaceChildren(new Option('不指定项目', ''),
      ...(selected()?.projects || []).map(p => new Option(p.name, p.id)));
    update();
  }
  function filter() {
    const query = search.value.trim().toLowerCase();
    const matches = active.filter(g => label(g).toLowerCase().includes(query));
    group.replaceChildren(new Option(matches.length ? `请选择群聊（${matches.length}）` : '没有匹配的群聊', ''),
      ...matches.map(g => new Option(label(g), g.id)));
    changeGroup();
  }
  function preview() {
    const target = selected();
    editor.hidden = true;
    review.hidden = false;
    review.replaceChildren(h('h3', {}, target.displayName), h('p', {class: 'meta'},
      `群 ID：${target.conversationId} · 发送账号：${target.accountId}`),
      h('p', {class: 'body-text'}, body.value.trim()),
      h('p', {class: 'hint'}, '确认即以当前管理员身份批准这条消息并加入发送队列。'),
      h('div', {class: 'actions'}, button('确认发送', () => submit(true), 'primary'),
        button('返回修改', () => { review.hidden = true; editor.hidden = false; })));
  }
  async function submit(approve) {
    if (busy) return;
    busy = true;
    const payload = {groupId: Number(group.value), projectId: project.value ? Number(project.value) : null,
      body: body.value.trim()};
    for (const control of [...editor.querySelectorAll('input, select, textarea, button'), ...review.querySelectorAll('button')]) {
      control.disabled = true;
    }
    let id;
    try {
      ({id} = await api('/api/admin/outbox', 'POST', payload));
      if (approve) {
        // Only approve the initial version. A concurrent edit requires fresh review.
        await api(`/api/admin/outbox/${id}/review`, 'POST', {decision: 'approve', revision: 1});
      }
      editor.hidden = true;
      review.hidden = false;
      review.replaceChildren(h('p', {}, `消息 #${id} ` + (approve ? '已加入发送队列，尚未确认送达。' : '已提交审核。')),
        h('div', {class: 'actions'}, h('a', {href: '#outbox'}, '查看审核与发送记录'), button('再写一条', Admin.refresh)));
    } catch (error) {
      if (id || !error.httpStatus || error.httpStatus >= 500) {
        editor.hidden = true;
        review.hidden = false;
        review.replaceChildren(h('p', {}, (id ? `消息 #${id} 已创建，批准结果未确认。` : '提交结果未确认。') + error.message),
          h('a', {href: '#outbox'}, '请先核对发送记录，避免重复提交'));
        return;
      }
      busy = false;
      editor.hidden = false;
      review.hidden = true;
      for (const control of editor.querySelectorAll('input, select, textarea')) control.disabled = false;
      update();
      notice(error.message, true);
    }
  }
  search.addEventListener('input', filter);
  group.addEventListener('change', changeGroup);
  body.addEventListener('input', update);
  filter();
  return panel('发送消息', active.length ? null : '暂无可发送的群聊，请先在“群与项目”登记群聊并开启采集。', editor, review);
}

Admin.addTab({
  id: 'compose', title: '发送消息',
  async render() {
    const [groups, data] = await Promise.all([Admin.api('/api/admin/groups'), Admin.api('/api/admin/outbox/delivery')]);
    return messageComposer(groups, data);
  }
});

Admin.addTab({
  id: 'outbox', title: '审核发送',
  async render() {
    const {h, api, run, field, panel, time, tag, button} = Admin;
    const [data, groups] = await Promise.all([api('/api/admin/outbox'), api('/api/admin/groups')]);
    const status = {
      pending_review: ['待审核', 'warn'], approved: ['待发送', ''], sending: ['发送中', ''],
      submitted: ['桌面端排队中', ''], sent: ['微信服务端已受理', 'ok'], confirmed: ['接收端已确认', 'ok'],
      rejected: ['已驳回', ''], failed: ['没有发出', 'bad'], unknown: ['结果未知', 'bad']
    };
    const delivery = {
      direct: '批准后由本服务通过 WeRC 发送。',
      collector: '批准后由 Windows 采集端发送，采集端需要设置 collector.send-enabled=true。',
      off: '发送未开启。批准的消息会一直等待，设置 WERC_SEND_ENABLED=true 并重启服务后才会发出。'
    }[data.delivery];

    const targets = new Map(groups.map(g => [g.id, g]));

    const items = data.items.map(item => {
      const [label, kind] = status[item.status] || [item.status, ''];
      const base = '/api/admin/outbox/' + item.id;
      const actions = [];
      if (item.status === 'pending_review') {
        const note = h('input', {maxLength: 1000, placeholder: '审核备注（可选）', 'aria-label': '审核备注'});
        const review = (decision, message) => e =>
          run(() => api(base + '/review', 'POST', {decision, note: note.value, revision: item.draftRevision}), message, e.target);
        const text = h('textarea', {rows: 4, maxLength: 10000, 'aria-label': '修改内容'});
        text.value = item.body;
        actions.push(h('details', {}, h('summary', {}, '修改内容'), text, button('保存修改', e =>
          run(() => api(base, 'PUT', {body: text.value, revision: item.draftRevision}), '内容已修改，请再审核', e.target))),
          field('审核备注', note),
          button('批准发送', review('approve', '已批准'), 'primary'), button('驳回', review('reject', '已驳回')));
      }
      if (item.status === 'failed' || item.status === 'unknown') {
        actions.push(button('重试', e => run(() => api(base + '/retry', 'POST', {}), '已重新加入发送队列', e.target)));
      }
      if (item.status === 'failed' && item.sendMode === 'QUOTE') {
        actions.push(button('改用普通文字发送', e => {
          if (!confirm('引用方式没有发出。改用普通文字后，群里看不到回复的是哪条消息。确定发送？')) return;
          run(() => api(base + '/as-text', 'POST', {}), '已改用普通文字，等待发送', e.target);
        }));
      }
      return h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          h('div', {}, h('h3', {}, item.groupName), h('div', {class: 'meta'},
            ['#' + item.id, targets.get(item.groupId)?.conversationId, targets.get(item.groupId)?.accountId,
              item.projectName, item.createdBy, time(item.createdAt)].filter(Boolean).join(' · '))),
          tag(label, kind)),
        item.sourceMessageId ? h('div', {class: 'meta'}, '引用回复：' + (item.sourceText || '原消息已清理')) : null,
        h('p', {class: 'body-text'}, item.body),
        item.warnings.length ? h('div', {class: 'meta'}, tag('需要核对', 'bad'), ' ' + item.warnings.join('；')) : null,
        item.evidence.length ? h('details', {open: item.status === 'pending_review'}, h('summary', {}, '依据（' + item.evidence.length + ' 条，不会发到群里）'),
          item.evidence.map(e => h('div', {class: 'item'}, h('div', {class: 'meta'}, e.seq + '. ' + e.title + ' ',
            e.cited ? tag('已采用', 'ok') : null, e.valid === false ? tag('已失效', 'bad') : null), h('div', {}, e.excerpt)))) : null,
        item.reviewedAt ? h('div', {class: 'meta'}, '审核：' + item.reviewedBy + ' · ' + time(item.reviewedAt)
          + (item.reviewNote ? ' · ' + item.reviewNote : '')) : null,
        item.deliveryNote ? h('div', {class: 'meta'}, item.deliveryNote) : null,
        item.status === 'approved' && !item.groupEnabled ? h('div', {class: 'meta'}, '这个群已暂停，恢复采集后才会发送。') : null,
        actions.length ? h('div', {class: 'actions'}, actions) : null);
    });

    return panel('待审核与发送记录', delivery, h('a', {href: '#compose'}, '新建消息'),
      items.length ? items : h('p', {class: 'empty'}, '还没有待发送的消息。'));
  }
});
