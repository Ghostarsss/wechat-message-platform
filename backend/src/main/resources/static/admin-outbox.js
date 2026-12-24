'use strict';
Admin.addTab({
  id: 'outbox', title: '审核发送',
  async render() {
    const {h, api, run, field, select, form, panel, time, tag, button} = Admin;
    const [data, groups] = await Promise.all([api('/api/admin/outbox'), api('/api/admin/groups')]);
    const status = {
      pending_review: ['待审核', 'warn'], approved: ['待发送', ''], sent: ['已交给 WeRC', 'ok'],
      rejected: ['已驳回', ''], failed: ['发送失败', 'bad'], unknown: ['结果未知', 'bad']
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
          run(() => api(base + '/review', 'POST', {decision, note: note.value}), message, e.target);
        actions.push(field('审核备注', note),
          button('批准发送', review('approve', '已批准'), 'primary'), button('驳回', review('reject', '已驳回')));
      }
      if (item.status === 'failed' || item.status === 'unknown') {
        actions.push(button('重试', e => run(() => api(base + '/retry', 'POST', {}), '已重新加入发送队列', e.target)));
      }
      return h('div', {class: 'item'},
        h('div', {class: 'item-head'},
          h('div', {}, h('h3', {}, item.groupName), h('div', {class: 'meta'},
            [item.projectName, item.createdBy, time(item.createdAt)].filter(Boolean).join(' · '))),
          tag(label, kind)),
        h('p', {class: 'body-text'}, item.body),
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
