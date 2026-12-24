'use strict';
Admin.addTab({
  id: 'outbox', title: '审核发送',
  async render() {
    const {h, api, run, field, select, form, panel, time, tag, button} = Admin;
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

    const active = groups.filter(g => g.collectionEnabled);
    const group = select(active.map(g => ({value: g.id, label: g.displayName})), undefined, {required: true});
    const project = h('select');
    const fillProjects = () => {
      const chosen = active.find(g => String(g.id) === group.value);
      project.replaceChildren(new Option('不指定项目', ''), ...(chosen?.projects || []).map(p => new Option(p.name, p.id)));
    };
    group.addEventListener('change', fillProjects);
    fillProjects();
    const body = h('textarea', {required: true, rows: 5, maxLength: 10000});
    const draft = form('提交审核', [
      field('目标群', group), field('项目', project), field('消息内容', body, '最多约 3300 个汉字。', true)
    ], () => api('/api/admin/outbox', 'POST', {
      groupId: Number(group.value), projectId: project.value ? Number(project.value) : null, body: body.value
    }), '已提交审核');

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
            [item.projectName, item.createdBy, time(item.createdAt)].filter(Boolean).join(' · '))),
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

    return [
      panel('待审核与发送记录', delivery, items.length ? items : h('p', {class: 'empty'}, '还没有待发送的消息。')),
      panel('新建消息', active.length ? null : '请先在“群与项目”登记群聊。', draft)
    ];
  }
});
